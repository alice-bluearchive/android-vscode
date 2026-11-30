"""生成启动图标（VS Code 风格的蓝底白色 code 标记）。

不依赖 Pillow：自己写 PNG（zlib + struct），用 4x 超采样做抗锯齿。
形状与 res/drawable/ic_launcher_foreground.xml 里的矢量保持一致，
所以自适应图标和位图回退看起来一样。
"""
import math
import os
import struct
import zlib

BG = (0x00, 0x7A, 0xCC)      # VS Code 蓝
FG = (0xFF, 0xFF, 0xFF)

# 归一化几何（画布 108 视图里的坐标 ÷ 108）
CHEVRON_L = [(40 / 108, 41 / 108), (28 / 108, 54 / 108), (40 / 108, 67 / 108)]
SLASH = [(58 / 108, 37 / 108), (48 / 108, 71 / 108)]
CHEVRON_R = [(68 / 108, 41 / 108), (80 / 108, 54 / 108), (68 / 108, 67 / 108)]
STROKE = 6.5 / 108

SS = 4          # 每像素 4x4 采样
DENSITIES = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}


def dist_seg(px, py, ax, ay, bx, by):
    dx, dy = bx - ax, by - ay
    L2 = dx * dx + dy * dy
    if L2 <= 1e-12:
        return math.hypot(px - ax, py - ay)
    t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / L2))
    return math.hypot(px - (ax + t * dx), py - (ay + t * dy))


def polyline_dist(x, y, pts):
    return min(dist_seg(x, y, *pts[i], *pts[i + 1]) for i in range(len(pts) - 1))


def inside_shape(x, y, round_icon):
    """圆角方（或圆形）遮罩，坐标归一化 0..1"""
    if round_icon:
        return math.hypot(x - 0.5, y - 0.5) <= 0.5
    r = 0.22
    cx = min(max(x, r), 1 - r)
    cy = min(max(y, r), 1 - r)
    return math.hypot(x - cx, y - cy) <= r


def render(size, round_icon):
    half = STROKE / 2
    rows = bytearray()
    step = 1.0 / (size * SS)
    for py in range(size):
        row = bytearray()
        for px in range(size):
            inside = 0
            ink = 0
            for sy in range(SS):
                for sx in range(SS):
                    x = (px + (sx + 0.5) / SS) / size
                    y = (py + (sy + 0.5) / SS) / size
                    if not inside_shape(x, y, round_icon):
                        continue
                    inside += 1
                    d = min(
                        polyline_dist(x, y, CHEVRON_L),
                        polyline_dist(x, y, SLASH),
                        polyline_dist(x, y, CHEVRON_R),
                    )
                    if d <= half:
                        ink += 1
            n = SS * SS
            if inside == 0:
                row += bytes((0, 0, 0, 0))
                continue
            a = inside / n
            k = ink / inside if inside else 0.0
            col = tuple(round(BG[i] * (1 - k) + FG[i] * k) for i in range(3))
            row += bytes((col[0], col[1], col[2], round(a * 255)))
        rows += b"\x00" + row
    return bytes(rows)


def write_png(path, size, raw):
    def chunk(tag, data):
        return (struct.pack(">I", len(data)) + tag + data
                + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF))
    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(raw, 9))
    png += chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def main():
    root = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res")
    for dens, size in DENSITIES.items():
        d = os.path.normpath(os.path.join(root, "mipmap-" + dens))
        os.makedirs(d, exist_ok=True)
        for name, rnd in (("ic_launcher", False), ("ic_launcher_round", True)):
            write_png(os.path.join(d, name + ".png"), size, render(size, rnd))
        print("生成", dens, size, "px")


if __name__ == "__main__":
    main()
