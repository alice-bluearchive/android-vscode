#!/usr/bin/env python3
"""生成一个编辑器背景包（tar.gz，扩展名 .bgpack）。

包里只有两样东西：
    pack.json    {"id","name","version","image","opacity"}
    bg.png       图片本体

用法：
    python tools/make_bgpack.py                 # 默认生成 packs/bg-aurora.bgpack
    python tools/make_bgpack.py --image my.jpg  # 用现成图片（任意格式，原样打包）

生成后把包传到 GitHub（仓库或 Release），再把地址写进
app/src/main/assets/languages.json 里一条 type=background 的条目。
"""

import argparse
import json
import os
import struct
import tarfile
import tempfile
import zlib

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIR = os.path.join(ROOT, "packs")
NAME = "bg-aurora"


def chunk(tag: bytes, data: bytes) -> bytes:
    return (struct.pack(">I", len(data)) + tag + data
            + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))


def write_png(path: str, w: int, h: int) -> None:
    """纯 stdlib 写一张「深蓝 → 紫 → 青」的渐变图，左上角带一团光。"""
    raw = bytearray()
    for y in range(h):
        raw.append(0)                      # filter: none
        ty = y / (h - 1)
        if ty < 0.55:
            k = ty / 0.55
            r0 = 10 + (42 - 10) * k
            g0 = 16 + (27 - 16) * k
            b0 = 38 + (61 - 38) * k
        else:
            k = (ty - 0.55) / 0.45
            r0 = 42 + (14 - 42) * k
            g0 = 27 + (59 - 27) * k
            b0 = 61 + (74 - 61) * k
        dy = (y - h * 0.22) / (h * 0.52)
        dy = dy * dy
        for x in range(w):
            dx = (x - w * 0.30) / (w * 0.72)
            d = dx * dx + dy
            glow = (1.0 - d) if d < 1.0 else 0.0
            glow *= glow
            r = r0 + 66 * glow
            g = g0 + 88 * glow
            b = b0 + 118 * glow
            raw += bytes((
                min(255, int(r)),
                min(255, int(g)),
                min(255, int(b)),
            ))
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)
    with open(path, "wb") as f:
        f.write(b"\x89PNG\r\n\x1a\n")
        f.write(chunk(b"IHDR", ihdr))
        f.write(chunk(b"IDAT", zlib.compress(bytes(raw), 9)))
        f.write(chunk(b"IEND", b""))


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--image", help="用现成图片（跳过生成）")
    ap.add_argument("--name", default="极光")
    ap.add_argument("--id", default=NAME)
    ap.add_argument("--opacity", type=float, default=0.55)
    ap.add_argument("--out", default="")
    args = ap.parse_args()

    os.makedirs(OUT_DIR, exist_ok=True)
    out = args.out or os.path.join(OUT_DIR, f"{args.id}.bgpack")

    with tempfile.TemporaryDirectory() as tmp:
        if args.image:
            ext = os.path.splitext(args.image)[1] or ".png"
            image_name = "bg" + ext
            image_path = os.path.join(tmp, image_name)
            with open(args.image, "rb") as src, open(image_path, "wb") as dst:
                dst.write(src.read())
        else:
            image_name = "bg.png"
            image_path = os.path.join(tmp, image_name)
            write_png(image_path, 720, 1280)

        meta = {
            "id": args.id,
            "name": args.name,
            "version": "1.0",
            "image": image_name,
            "opacity": args.opacity,
        }
        meta_path = os.path.join(tmp, "pack.json")
        with open(meta_path, "w", encoding="utf-8") as f:
            json.dump(meta, f, ensure_ascii=False, indent=2)

        with tarfile.open(out, "w:gz") as tf:
            tf.add(meta_path, arcname="pack.json")
            tf.add(image_path, arcname=image_name)

    size = os.path.getsize(out)
    print(f"生成 {out}  ({size / 1024:.0f} KB)")
    print(f"清单里写：size={size}，downloadUrl 指向这个文件")


if __name__ == "__main__":
    main()
