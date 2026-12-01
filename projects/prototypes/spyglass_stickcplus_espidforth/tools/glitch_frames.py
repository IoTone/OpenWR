"""Stand-in captures and the Spyglass glitch pipeline, for the UX spec images.

Scenes are synthetic (no photo is used). The glitch steps follow the brief:
crop 16:7 -> 128x56, channel split, grey, band shifts, scanline drops,
block moves, contrast, ordered dither, 8-row caption. 1 = lit pixel.
"""
import random
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

OUT = Path(sys.argv[1])
OUT.mkdir(parents=True, exist_ok=True)

W, H = 480, 270

PALETTES = [
    # sky top, sky low, sun, far ridge, mid ridge, near ridge, trees
    ((38, 70, 110), (240, 150, 100), (255, 226, 150), (120, 110, 150), (70, 80, 110), (36, 60, 60), (18, 40, 34)),
    ((90, 150, 200), (210, 230, 235), (255, 250, 220), (140, 170, 180), (80, 130, 120), (40, 96, 70), (20, 60, 40)),
    ((30, 34, 60), (160, 90, 120), (255, 190, 140), (90, 70, 110), (60, 50, 90), (34, 34, 60), (16, 20, 36)),
    ((110, 160, 190), (235, 220, 190), (255, 240, 200), (170, 160, 150), (130, 120, 100), (90, 80, 60), (50, 60, 40)),
    ((40, 90, 130), (250, 170, 90), (255, 235, 170), (130, 100, 120), (80, 70, 100), (40, 56, 70), (16, 36, 40)),
]


def ridge(rng, base, rough, n=W):
    y = base
    pts = []
    v = 0.0
    for x in range(n):
        v = v * 0.9 + rng.uniform(-rough, rough)
        y += v
        y += (base - y) * 0.02
        pts.append((x, y))
    return pts


def scene(seed):
    rng = random.Random(seed)
    top, low, sun, far, mid, near, trees = PALETTES[seed % len(PALETTES)]
    img = Image.new("RGB", (W, H))
    d = ImageDraw.Draw(img)
    for y in range(H):
        t = min(1.0, y / (H * 0.7))
        d.line([(0, y), (W, y)], fill=tuple(int(top[i] + (low[i] - top[i]) * t) for i in range(3)))
    sx, sy = rng.randint(90, 390), rng.randint(50, 110)
    for r, a in ((46, 0.25), (34, 0.5), (24, 1.0)):
        c = tuple(int(low[i] + (sun[i] - low[i]) * a) for i in range(3))
        d.ellipse([sx - r, sy - r, sx + r, sy + r], fill=c)
    for col, base, rough in ((far, 130, 1.6), (mid, 165, 1.2), (near, 200, 0.8)):
        pts = ridge(rng, base + rng.randint(-12, 12), rough)
        d.polygon(pts + [(W, H), (0, H)], fill=col)
    for _ in range(rng.randint(5, 9)):
        x, h = rng.randint(10, W - 10), rng.randint(40, 90)
        b = H - rng.randint(0, 20)
        for k in range(3):
            w = (h // 4) * (k + 2) // 2
            yy = b - h + k * h // 4
            d.polygon([(x, yy), (x - w, yy + h // 2), (x + w, yy + h // 2)], fill=trees)
        d.rectangle([x - 2, b - h // 4, x + 2, b], fill=trees)
    return img


FONT = {  # 5x7, rows top to bottom, 5 bits each
    "0": [14, 17, 19, 21, 25, 17, 14], "1": [4, 12, 4, 4, 4, 4, 14], "2": [14, 17, 1, 2, 4, 8, 31],
    "3": [31, 2, 4, 2, 1, 17, 14], "4": [2, 6, 10, 18, 31, 2, 2], "5": [31, 16, 30, 1, 1, 17, 14],
    "6": [6, 8, 16, 30, 17, 17, 14], "7": [31, 1, 2, 4, 8, 8, 8], "8": [14, 17, 17, 14, 17, 17, 14],
    "9": [14, 17, 17, 15, 1, 2, 12], "#": [10, 10, 31, 10, 31, 10, 10], ":": [0, 12, 12, 0, 12, 12, 0],
    " ": [0] * 7,
}

BAYER = np.array([[0, 8, 2, 10], [12, 4, 14, 6], [3, 11, 1, 9], [15, 7, 13, 5]]) / 16.0 + 1 / 32


def glitch(img, n, level, caption):
    """level 0 clean, 1 glitch, 2 wrecked. Returns a 64x128 bool array."""
    rng = np.random.default_rng(n)  # seeded by the frame number
    w, h = img.size
    ch = int(w * 7 / 16)
    crop = img.crop((0, (h - ch) // 2, w, (h - ch) // 2 + ch)).resize((128, 56), Image.LANCZOS)
    a = np.asarray(crop).astype(float) / 255.0
    if level:
        off = 2 * level
        a[:, :, 0] = np.roll(a[:, :, 0], off, axis=1)
        a[:, :, 2] = np.roll(a[:, :, 2], -off, axis=1)
    g = a @ np.array([0.299, 0.587, 0.114])
    lo, hi = np.percentile(g, 2), np.percentile(g, 98)  # auto-level between the 2nd and 98th percentiles
    g = np.clip((g - lo) / max(1e-6, hi - lo), 0, 1)
    if level:
        for _ in range(3 * level):
            y0 = int(rng.integers(0, 52))
            hh = int(rng.integers(2, 7))
            g[y0:y0 + hh] = np.roll(g[y0:y0 + hh], int(rng.integers(-14, 15)) * level, axis=1)
        for _ in range(2 * level):
            g[int(rng.integers(0, 56))] = 0
        for _ in range(1 + level):
            y0, x0 = int(rng.integers(0, 44)), int(rng.integers(0, 100))
            bh, bw = int(rng.integers(6, 12)), int(rng.integers(16, 28))
            x1 = int(rng.integers(0, 128 - bw))
            g[y0:y0 + bh, x1:x1 + bw] = g[y0:y0 + bh, x0:x0 + bw].copy()
    g = np.clip((g - 0.5) * 1.4 + 0.5, 0, 1)
    bits = np.zeros((64, 128), dtype=bool)
    bits[:56] = g > np.tile(BAYER, (14, 32))
    x = 1
    for c in caption:
        for r, row in enumerate(FONT[c]):
            for b in range(5):
                if row >> (4 - b) & 1:
                    bits[57 + r, x + b] = True
        x += 6
    return bits


def save_bits(bits, colour, path, scale=4):
    rgba = np.zeros((64, 128, 4), dtype=np.uint8)
    rgba[bits] = (*colour, 255)
    Image.fromarray(rgba, "RGBA").resize((128 * scale, 64 * scale), Image.NEAREST).save(path)


caps = [scene(s) for s in (8, 9, 10, 11, 12)]
for i, c in enumerate(caps):
    c.save(OUT / f"cap{8 + i}.png")
latest = caps[-1]
BLUE, FOG = (111, 184, 255), (243, 244, 241)
for lvl, name in enumerate(("clean", "glitch", "wrecked")):
    save_bits(glitch(latest, 12, lvl, "#12 14:32"), BLUE, OUT / f"glass_{name}.png")
save_bits(glitch(latest, 12, 1, "#12 14:32"), FOG, OUT / "bits12_fog.png")
save_bits(glitch(caps[1], 9, 1, "#9 14:07"), BLUE, OUT / "glass_9.png")
bits = glitch(latest, 12, 1, "#12 14:32")
(OUT / "frame12.hex").write_text(np.packbits(bits, axis=1).tobytes().hex())
print("done", sorted(p.name for p in OUT.iterdir()))
