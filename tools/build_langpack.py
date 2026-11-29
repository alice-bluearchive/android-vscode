#!/usr/bin/env python3
"""从 Termux 官方仓库拉取指定包及全部依赖，重打成 App 可用的 <id>-langpack.tar.gz。

用法：
  python tools/build_langpack.py            # 默认打 python（含 pip / ensurepip wheels）
  LANGPACK_ID=node python tools/build_langpack.py


设计要点：
1. 不解压到 Windows 文件系统，而是把每个 .deb 里的 data.tar.* 流式转写进目标 tar.gz。
   Windows 上创建 symlink 需要特权，直接落盘会把 bin/python3 -> python3.14 这类链接弄坏。
2. 把 Termux 的固定前缀 data/data/com.termux/files/usr/ 剥掉，使包根就是 bin/ lib/ share/。
3. bin/ 里的脚本 shebang 改写成 /usr/bin/env xxx 占位，App 安装时会再改成本机绝对路径
   （Android 上没有 /usr/bin/env，所以最终必须在安装期改写）。
"""
import gzip
import io
import json
import lzma
import os
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import time
import urllib.request

BASE = "https://packages.termux.dev/apt/termux-main/"
WORK = os.environ.get(
    "LANGPACK_WORK",
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "_work"),
)
DEBS = os.path.join(WORK, "debs")
PKG_ID = os.environ.get("LANGPACK_ID", "python")
OUT = os.path.join(WORK, f"{PKG_ID}-langpack.tar.gz")
ROOT_NAME = PKG_ID           # 包内顶层目录
PREFIXES = (
    "./data/data/com.termux/files/usr/",
    "data/data/com.termux/files/usr/",
)
TERMUX_USR = "/data/data/com.termux/files/usr"

# 每个语言包的起点包与裁剪规则
#   python：本体 + pip + 离线 wheel（保证 pip install 能开箱用）
#   c     ：clang 工具链 + compiler-rt + lld + make
PRESETS = {
    "python": {
        "roots": ["python", "python-pip", "python-ensurepip-wheels"],
        # 图形/Tk 相关体积大且手机无 X11
        "skip": {"python-tkinter", "tk", "x11-repo", "libx11"},
    },
    "c": {
        # clang 的 driver 会按自身路径找 lib/clang/21 资源目录，这里不需要 llvm 那套命令行工具
        "roots": ["clang", "libcompiler-rt", "make"],
        "skip": {"llvm", "python"},
    },
}

PRESET = PRESETS[PKG_ID]
ROOTS = PRESET["roots"]
SKIP = PRESET["skip"]

# 只有部分语言包需要补齐「指向系统库」的软链（Termux 里这些也是软链，不在 deb 内）
ANDROID_LIB_LINKS = {
    "c": ["libc.so", "libm.so", "libdl.so", "liblog.so"],
}

# 同理，deb 里的软链目录也要补。ndk-sysroot 的 include/asm 是软链，
# 真实文件在 include/<arch>/asm 下。
ANDROID_INCLUDE_LINKS = {
    "c": [("asm", "aarch64-linux-android/asm")],
}

# 包里明显用不到的重量级文件，按正则裁掉（c 包 419 MB → 体积能砍掉三成）
EXCLUDE_PATTERNS = {
    "c": [
        # libclang.so 是 C API（给 IDE 插件用），命令行编译完全不需要，33 MB
        r"^lib/libclang\.so",
        # 语言服务 / 静态分析器：本包只求「能编译能跑」
        r"^bin/clangd", r"^bin/clang-tidy",
        r"^bin/clang-(apply-replacements|change-namespace|check|doc|extdef-mapping|"
        r"include-cleaner|include-fixer|installapi|linker-wrapper|move|query|rename|"
        r"scan-deps|format|tidy)",
        r"^bin/clang-tools",
        r"^bin/(scan-build|scan-view|analyze-build|intercept-build|diagtool)",
        r"^bin/(amdgpu-arch|nvptx-arch|offload-arch)",
        # sanitizer 运行时二十多 MB，只保留 builtins（链接任何程序都要）
        r"^lib/clang/\d+/lib/linux/libclang_rt\.(?!builtins).*\.a$",
        r"^lib/liblld[A-Z].*\.a$",          # lld 的静态库，命令行只用 ld.lld
        r"^include/llvm/Testing/",          # 5 MB 的测试数据
    ],
}


def load_index(path):
    text = open(path, "r", encoding="utf-8", errors="replace").read()
    pkgs = {}
    for block in text.split("\n\n"):
        if not block.strip():
            continue
        d, key = {}, None
        for line in block.splitlines():
            if line[:1] in (" ", "\t"):
                continue
            if ":" in line:
                key, val = line.split(":", 1)
                d[key.strip()] = val.strip()
        if "Package" in d:
            pkgs[d["Package"]] = d
    return pkgs


def resolve(pkgs, roots):
    """BFS 解析依赖闭包，'a | b' 取第一个存在的候选。"""
    order, seen = [], set()
    queue = list(roots)
    missing = set()
    while queue:
        name = queue.pop(0)
        if name in seen or name in SKIP:
            continue
        seen.add(name)
        info = pkgs.get(name)
        if info is None:
            missing.add(name)
            continue
        order.append(name)
        for field in ("Depends", "Pre-Depends"):
            for clause in info.get(field, "").split(","):
                clause = clause.strip()
                if not clause:
                    continue
                for cand in clause.split("|"):
                    cand = re.sub(r"\(.*?\)", "", cand).strip()
                    if cand and cand not in seen:
                        queue.append(cand)
                        break
    return order, missing


_EXCLUDE_RE = [re.compile(p) for p in EXCLUDE_PATTERNS.get(PKG_ID, [])]


def excluded(path):
    return any(r.match(path) for r in _EXCLUDE_RE)


def fetch(url, dst):
    if os.path.exists(dst) and os.path.getsize(dst) > 0:
        return dst
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    tmp = dst + ".part"
    with urllib.request.urlopen(url, timeout=120) as r, open(tmp, "wb") as f:
        shutil.copyfileobj(r, f, 1 << 20)
    os.replace(tmp, dst)
    return dst


def ar_members(path):
    """解析 ar 归档（.deb），返回 [(name, bytes)]。"""
    data = open(path, "rb").read()
    assert data[:8] == b"!<arch>\n", "not an ar archive"
    pos, out = 8, []
    while pos + 60 <= len(data):
        hdr = data[pos:pos + 60]
        name = hdr[0:16].decode("ascii", "replace").strip().rstrip("/")
        size = int(hdr[48:58].decode("ascii").strip())
        body = data[pos + 60:pos + 60 + size]
        out.append((name, body))
        pos += 60 + size + (size % 2)
    return out


def open_data_tar(deb_path):
    """从 .deb 取 data.tar.* 并返回可读的 tarfile（支持 xz/gz/zst）。"""
    members = ar_members(deb_path)
    for name, body in members:
        if not name.startswith("data.tar"):
            continue
        if name.endswith(".xz"):
            return tarfile.open(fileobj=io.BytesIO(body), mode="r:xz")
        if name.endswith(".gz"):
            return tarfile.open(fileobj=io.BytesIO(body), mode="r:gz")
        if name.endswith(".zst"):
            raise RuntimeError("data.tar.zst 需要 zstd 支持：" + deb_path)
        return tarfile.open(fileobj=io.BytesIO(body), mode="r:")
    raise RuntimeError("no data.tar in " + deb_path)


def strip_prefix(name):
    n = name
    for p in PREFIXES:
        if n.startswith(p):
            return n[len(p):]
    if n.startswith("./"):
        n = n[2:]
    for p in ("data/data/com.termux/files/usr/",):
        if n.startswith(p):
            return n[len(p):]
    return n


SHEBANG = re.compile(rb"^#!(?:/data/data/com\.termux/files)?/usr/bin/([A-Za-z0-9._+-]+)")


def rewrite_shebang(buf):
    """把 Termux 绝对 shebang 改成 env 形式（App 安装期会再改成本机绝对路径）。"""
    if not buf.startswith(b"#!"):
        return buf
    nl = buf.find(b"\n")
    if nl < 0 or nl > 256:
        return buf
    m = SHEBANG.match(buf[:nl])
    if not m:
        return buf
    interp = m.group(1).decode("ascii", "replace")
    return b"#!/usr/bin/env " + interp.encode() + buf[nl:]


def ensure_index():
    """没有 Packages 索引就自己拉一份（arm64 / stable）。"""
    os.makedirs(WORK, exist_ok=True)
    idx = os.path.join(WORK, "Packages")
    if os.path.exists(idx):
        return idx
    url = BASE + "dists/stable/main/binary-aarch64/Packages.gz"
    gz = os.path.join(WORK, "Packages.gz")
    print("↓ 索引", url, flush=True)
    urllib.request.urlretrieve(url, gz)
    with gzip.open(gz, "rb") as f, open(idx, "wb") as o:
        shutil.copyfileobj(f, o)
    return idx


def main():
    idx = ensure_index()
    pkgs = load_index(idx)
    order, missing = resolve(pkgs, ROOTS)
    print(f"依赖闭包 {len(order)} 个包：")
    total_deb = 0
    for n in order:
        total_deb += int(pkgs[n].get("Size", "0"))
        print(f"  {n:<28} {pkgs[n].get('Version',''):<34} {int(pkgs[n].get('Size','0'))/1024:>8.0f} KB")
    if missing:
        print("未在索引中找到（忽略）：", ", ".join(sorted(missing)))
    print(f"deb 合计 ≈ {total_deb/1048576:.1f} MiB")

    # 下载
    paths = []
    for n in order:
        fn = pkgs[n]["Filename"]
        url = BASE + fn
        # Windows 不允许 ':' 等字符，deb 版本号里常带 epoch（1:3.6.5），做一次净化
        safe = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", os.path.basename(fn))
        dst = os.path.join(DEBS, safe)
        print(f"↓ {n}", flush=True)
        paths.append((n, fetch(url, dst)))

    # 转写
    if os.path.exists(OUT):
        os.remove(OUT)
    written = 0
    skipped = 0
    with tarfile.open(OUT, "w:gz", compresslevel=9) as out:
        for pkg, deb in paths:
            try:
                tf = open_data_tar(deb)
            except RuntimeError as e:
                print("!!", e)
                raise
            with tf:
                for m in tf:
                    name = strip_prefix(m.name)
                    if not name or name in (".", "/"):
                        continue
                    if name.startswith(("../", "/")):
                        continue
                    if m.isdir():
                        continue
                    if excluded(name):
                        skipped += 1
                        continue
                    ti = tarfile.TarInfo(ROOT_NAME + "/" + name)
                    ti.mode = m.mode
                    ti.uid = ti.gid = 0
                    ti.uname = ti.gname = ""
                    ti.mtime = m.mtime
                    if m.issym():
                        ti.type = tarfile.SYMTYPE
                        ti.linkname = strip_prefix(m.linkname)
                        out.addfile(ti)
                        written += 1
                    elif m.islnk():
                        ti.type = tarfile.LNKTYPE
                        ti.linkname = ROOT_NAME + "/" + strip_prefix(m.linkname)
                        out.addfile(ti)
                        written += 1
                    elif m.isfile():
                        buf = tf.extractfile(m).read()
                        if "/bin/" in "/" + name and buf.startswith(b"#!"):
                            buf = rewrite_shebang(buf)
                        ti.size = len(buf)
                        out.addfile(ti, io.BytesIO(buf))
                        written += 1
                        if name in ("bin/python3.14", "bin/pip3"):
                            print(f"   + {name} {len(buf)/1048576:.1f} MiB mode={oct(ti.mode)}")
                    else:
                        skipped += 1

        # 补齐「指向 Android 系统库」的软链。
        # Termux 的 libc.so / libm.so 之类本来就不在 deb 里，是 bootstrap 建的软链，
        # 编译器要靠它们才能 -lc 成功，所以包内自己带上。
        for lib in ANDROID_LIB_LINKS.get(PKG_ID, []):
            ti = tarfile.TarInfo(f"{ROOT_NAME}/lib/{lib}")
            ti.type = tarfile.SYMTYPE
            ti.linkname = f"/system/lib64/{lib}"
            ti.mode = 0o777
            ti.uid = ti.gid = 0
            ti.uname = ti.gname = ""
            ti.mtime = int(time.time())
            out.addfile(ti)
            written += 1
            print(f"   + lib/{lib} -> /system/lib64/{lib}")

        # 补齐架构头软链。Termux 的 ndk-sysroot 里 include/asm 是指向
        # include/aarch64-linux-android/asm 的软链目录，流式转写时进不来，
        # 结果 #include <asm/types.h>（sys/types.h 第一件事）直接 fatal error。
        for link, target in ANDROID_INCLUDE_LINKS.get(PKG_ID, []):
            ti = tarfile.TarInfo(f"{ROOT_NAME}/include/{link}")
            ti.type = tarfile.SYMTYPE
            ti.linkname = target
            ti.mode = 0o777
            ti.uid = ti.gid = 0
            ti.uname = ti.gname = ""
            ti.mtime = int(time.time())
            out.addfile(ti)
            written += 1
            print(f"   + include/{link} -> {target}")

    size = os.path.getsize(OUT)
    print(f"\n✔ 写出 {OUT}")
    print(f"  条目 {written}，跳过特殊文件 {skipped}，体积 {size:,} B = {size/1048576:.1f} MiB")


if __name__ == "__main__":
    main()
