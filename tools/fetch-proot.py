#!/usr/bin/env python3
"""从 Termux 官方源拉 proot 及依赖，落地到 app/src/main/assets/proot/。

为什么不用 Termux 现成环境：proot 是 Termux 打的 bionic 构建，也能在我们的
App 里跑 —— 它只依赖 libtalloc / libandroid-shmem，二者都是 bionic 库。
用到的可配置项（都已确认存在于二进制字符串里）：

    PROOT_LOADER     指向我们自己的 libexec/proot/loader（默认写死 termux 路径）
    PROOT_TMP_DIR    必需的临时目录
    PROOT_L2S_DIR    --link2symlink 的工作目录

RPATH 里写死的 /data/data/com.termux/files/usr/lib 不存在时，动态链接器会继续
按 LD_LIBRARY_PATH 找，所以 libtalloc 放我们的 lib/ 下就行，不需要 patchelf。

用法：
    python tools/fetch-proot.py
"""

import io
import os
import struct
import tarfile
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BASE = "https://packages.termux.dev/apt/termux-main"
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "proot")

PACKAGES = [
    ("pool/main/p/proot/proot_5.1.107.105_aarch64.deb", "proot"),
    ("pool/main/libt/libtalloc/libtalloc_2.5.0_aarch64.deb", "libtalloc"),
    ("pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb", "libandroid-shmem"),
]

# deb 里 data 部分的路径前缀
TERMUX_PREFIX = "data/data/com.termux/files/usr/"


def read_deb(data: bytes) -> dict:
    """ar 归档 → 取 data.tar.*，返回 {(包内路径): 字节}"""
    assert data[:8] == b"!<arch>\n", "不是 ar 归档"
    i = 8
    payload = None
    while i + 60 <= len(data):
        hdr = data[i:i + 60]
        name = hdr[:16].decode().strip().rstrip("/")
        size = int(hdr[48:58].decode().strip())
        body = data[i + 60:i + 60 + size]
        i += 60 + size + (size % 2)
        if name.startswith("data.tar"):
            payload = body
            break
    if payload is None:
        raise RuntimeError("deb 里没有 data.tar")

    files = {}
    with tarfile.open(fileobj=io.BytesIO(payload)) as tf:
        for m in tf.getmembers():
            if not m.isfile():
                continue
            f = tf.extractfile(m)
            if f:
                name = m.name[2:] if m.name.startswith("./") else m.name
                files[name] = f.read()
    return files


def main() -> None:
    wanted = {
        "proot": ("bin/proot",),
        "libtalloc": ("lib/libtalloc.so.2", "lib/libtalloc.so.2.5.0", "lib/libtalloc.so"),
        "libandroid-shmem": ("lib/libandroid-shmem.so",),
    }
    # proot 运行时会 exec 的 loader（写死路径，用 PROOT_LOADER 覆盖）
    extra = {"proot": ("libexec/proot/loader",)}

    os.makedirs(os.path.join(OUT, "bin"), exist_ok=True)
    os.makedirs(os.path.join(OUT, "lib"), exist_ok=True)
    os.makedirs(os.path.join(OUT, "libexec", "proot"), exist_ok=True)

    total = 0
    for rel, pkg in PACKAGES:
        url = f"{BASE}/{rel}"
        print(f"下载 {url}")
        with urllib.request.urlopen(url, timeout=120) as resp:
            data = resp.read()
        files = read_deb(data)
        keep = wanted[pkg] + extra.get(pkg, ())
        for key in keep:
            src = TERMUX_PREFIX + key
            if src not in files:
                print(f"  ! 缺 {src}")
                continue
            body = files[src]
            dest = os.path.join(OUT, *key.split("/"))
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "wb") as f:
                f.write(body)
            try:
                os.chmod(dest, 0o755 if "/bin/" in dest or dest.endswith("/loader") else 0o644)
            except OSError:
                pass
            total += len(body)
            print(f"  + {key}  {len(body) / 1024:.0f} KB")

    # DT_NEEDED 写的是 libtalloc.so.2，deb 里只有 libtalloc.so.2.5.0（symlink 不入 tar）
    real = os.path.join(OUT, "lib", "libtalloc.so.2.5.0")
    alias = os.path.join(OUT, "lib", "libtalloc.so.2")
    if os.path.isfile(real) and not os.path.exists(alias):
        with open(real, "rb") as src, open(alias, "wb") as dst:
            dst.write(src.read())
        total += os.path.getsize(alias)
        print(f"  + lib/libtalloc.so.2（DT_NEEDED 用的名字）")

    print(f"\n合计 {total / 1024:.0f} KB → {OUT}")
    print("部署到设备时保持同样目录结构，启动前设置：")
    print("  PROOT_LOADER=<prefix>/libexec/proot/loader")
    print("  PROOT_TMP_DIR=<prefix>/tmp  PROOT_L2S_DIR=<prefix>/tmp/l2s")
    print("  LD_LIBRARY_PATH=<prefix>/lib")


if __name__ == "__main__":
    main()
