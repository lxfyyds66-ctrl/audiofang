#!/usr/bin/env python3
"""把图标按真机启动器的几种遮罩渲染成预览图，用于肉眼确认不会被裁到波形。

用法：python3 tools/icon_preview.py   →  docs/app-icon-preview.png
"""
import os
from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")
S = 432
TOP, BOT = (0x2B, 0x53, 0xC9), (0x0E, 0x8F, 0x86)
BARS = [(33, 46, 62), (43.5, 38, 70), (54, 30, 78), (64.5, 40, 68), (75, 48, 60)]


def grad():
    g = Image.new("RGBA", (S, S))
    d = ImageDraw.Draw(g)
    for y in range(S):
        t = y / (S - 1)
        d.line([(0, y), (S, y)], fill=tuple(int(TOP[i] + (BOT[i] - TOP[i]) * t) for i in range(3)) + (255,))
    return g


def bars(scale=1.0, mono=None):
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    w = 7 / 108 * S * scale
    for i, (x, y0, y1) in enumerate(BARS):
        c = S / 2 + (x - 54) / 108 * S * scale
        a, b = S / 2 + (y0 - 54) / 108 * S * scale, S / 2 + (y1 - 54) / 108 * S * scale
        d.rounded_rectangle([c - w / 2, a, c + w / 2, b], radius=w / 2,
                            fill=mono or ((0x9B, 0xF2, 0xE4) if i == 2 else (255, 255, 255)) + (255,))
    return img


def crop(shape):
    base, fg = grad(), bars()
    m = Image.new("L", (S, S), 0)
    d = ImageDraw.Draw(m)
    if shape == "circle":
        d.ellipse([16, 16, S - 17, S - 17], fill=255)
    elif shape == "squircle":
        d.rounded_rectangle([16, 16, S - 17, S - 17], radius=int(S * 0.28), fill=255)
    else:
        d.rectangle([16, 16, S - 17, S - 17], fill=255)
    out = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    out.paste(base, (0, 0), m)
    out = Image.alpha_composite(out, Image.composite(fg, Image.new("RGBA", (S, S), (0, 0, 0, 0)), m))
    return out


tiles = [("圆角方", crop("square")), ("圆形遮罩", crop("circle")),
         ("方圆形", crop("squircle")), ("主题图标", bars(1.0, mono=(32, 36, 44))),
         ("位图兜底", Image.open(os.path.join(RES, "mipmap-xxxhdpi", "ic_launcher.png")).resize((S, S)))]
pad = 24
sheet = Image.new("RGBA", (pad + (S + pad) * len(tiles) - pad, S + pad * 2 + 40), (24, 28, 36, 255))
for i, (name, im) in enumerate(tiles):
    x = pad + i * (S + pad)
    sheet.alpha_composite(im, (x, pad))
d = ImageDraw.Draw(sheet)
for i, (name, _) in enumerate(tiles):
    d.text((pad + i * (S + pad) + 6, S + pad + 10), name, fill=(230, 235, 242, 255))
out = os.path.join(ROOT, "docs", "app-icon-preview.png")
sheet.convert("RGB").save(out)
print("preview:", out, sheet.size)
