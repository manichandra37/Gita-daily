"""Draws the app icons (saffron background, white lotus). Run: python3 scripts/make_icons.py"""
from PIL import Image, ImageDraw
import math, os

SAFFRON = (232, 119, 46, 255)
WHITE = (255, 255, 255, 255)
OUT = os.path.join(os.path.dirname(__file__), "..", "src", "main", "resources", "static", "icons")

def lotus(size, bg=True, color=WHITE, scale=1.0):
    S = 4 * size  # draw big, then shrink for smooth edges
    img = Image.new("RGBA", (S, S), SAFFRON if bg else (0, 0, 0, 0))
    cx, cy = S / 2, S * 0.66
    r = S * 0.19 * scale
    for angle, length, width in [(-62, 0.8, 0.22), (62, 0.8, 0.22), (-31, 1.0, 0.26), (31, 1.0, 0.26), (0, 1.15, 0.30)]:
        petal = Image.new("RGBA", (S, S), (0, 0, 0, 0))
        d = ImageDraw.Draw(petal)
        L, W = r * length, r * width
        d.ellipse([cx - W, cy - 2 * L, cx + W, cy], fill=color)
        petal = petal.rotate(-angle, center=(cx, cy), resample=Image.BICUBIC)
        img.alpha_composite(petal)
    d = ImageDraw.Draw(img)
    d.rounded_rectangle([cx - r * 1.05, cy + r * 0.08, cx + r * 1.05, cy + r * 0.22], radius=r * 0.07, fill=color)
    return img.resize((size, size), Image.LANCZOS)

os.makedirs(OUT, exist_ok=True)
lotus(192).save(f"{OUT}/icon-192.png")
lotus(512).save(f"{OUT}/icon-512.png")
lotus(512, scale=0.75).save(f"{OUT}/icon-maskable-512.png")  # safe zone for Android masks
lotus(180).save(f"{OUT}/apple-touch-icon.png")
lotus(96, bg=False).save(f"{OUT}/badge-96.png")  # monochrome badge for the status bar
lotus(64).save(f"{OUT}/favicon-64.png")
print("icons written")
