#!/usr/bin/env python3
"""生成音频坊桌面图标位图（方形圆角启动器兜底 + 512 预览图）。

自适应图标（圆形/方圆形遮罩那套）走的是纯矢量：
  res/drawable/ic_launcher_background.xml   渐变底
  res/drawable/ic_launcher_foreground.xml   五根圆头声波条
  res/mipmap-anydpi-v26/ic_launcher*.xml    adaptive-icon 装配
本脚本只负责矢量之外的那份位图兜底，改波形几何时两边都要同步改
（BARS 数组与 ic_launcher_foreground.xml 的 pathData 一一对应）。

用法：python3 tools/make_icons.py
"""
import os
from PIL import Image, ImageDraw

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "app", "src", "main", "res")

TOP = (0x2B, 0x53, 0xC9)
BOT = (0x0E, 0x8F, 0x86)
WHITE = (255, 255, 255)
ACC = (0x9B, 0xF2, 0xE4)
# 108 网格上的波形：(x, 顶端 y, 底端 y)，中间最高那根用薄荷青做记忆点
BARS = [(33, 46, 62), (43.5, 38, 70), (54, 30, 78), (64.5, 40, 68), (75, 48, 60)]


def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(3))


def gradient(S):
    g = Image.new("RGBA", (S, S))
    d = ImageDraw.Draw(g)
    for y in range(S):
        d.line([(0, y), (S, y)], fill=lerp(TOP, BOT, y / max(S - 1, 1)) + (255,))
    return g


def draw_bars(img, S, k):
    d = ImageDraw.Draw(img)
    w = 7.0 / 108.0 * S * k

    def pos(v):
        return S / 2.0 + (v - 54.0) / 108.0 * S * k

    for i, (x, y0, y1) in enumerate(BARS):
        d.rounded_rectangle([pos(x) - w / 2, pos(y0), pos(x) + w / 2, pos(y1)],
                            radius=w / 2, fill=(ACC if i == 2 else WHITE) + (255,))


def legacy(size, scale=1.40):
    """方形圆角版本：波形按 1.40 倍放大，正好铺满方形画布。"""
    S = size * 8
    g = gradient(S)
    mask = Image.new("L", (S, S), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, S - 1, S - 1], radius=int(S * 0.215), fill=255)
    g.putalpha(mask)
    draw_bars(g, S, scale)
    return g.resize((size, size), Image.LANCZOS)



def adaptive_layers(px):
    """自适应图标的两个图层，按位图提供。

    为什么不用矢量：OriginOS 通知卡片首行画的是 app 图标本身（不是 smallIcon），
    由 system_server 进程加载 mipmap-anydpi-v26 的 adaptive-icon。该结构里
    background 用了 <aapt:attr> + <gradient> 这种 AGP 编译期语法，前景与
    monochrome 也是 vector；系统侧解析这套图层失败时不报错，直接回落成
    "蓝紫网格 + 白机器人"占位图 —— 用户 1.6.6/1.6.7/1.6.8 三张截图都是它。
    证据：v1.6.7 下载通知的 smallIcon 用的是 android.R.drawable.stat_sys_download
    （系统内置资源，不可能解析失败），首行仍是同一个机器人，说明首行取的不是 smallIcon。
    位图图层不依赖任何跨进程矢量解析，是唯一稳的路径。
    """
    bg = gradient(px)
    fg = Image.new("RGBA", (px, px), (0, 0, 0, 0))
    # 波形按 108 网格原坐标落在 66dp 安全区内，k=1.0 即等比映射到画布
    draw_bars(fg, px, 1.0)
    return bg, fg



if __name__ == "__main__":
    for folder, size in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
                         ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]:
        os.makedirs(os.path.join(RES, folder), exist_ok=True)
        im = legacy(size)
        for name in ("ic_launcher.png", "ic_launcher_round.png"):
            im.save(os.path.join(RES, folder, name))
        print("ok", folder, size)
    # 自适应图标图层（位图）：108dp 画布按密度取像素
    for folder, px in [("mipmap-mdpi", 108), ("mipmap-hdpi", 162), ("mipmap-xhdpi", 216),
                       ("mipmap-xxhdpi", 324), ("mipmap-xxxhdpi", 432)]:
        d = os.path.join(RES, folder)
        os.makedirs(d, exist_ok=True)
        bg, fg = adaptive_layers(px)
        bg.save(os.path.join(d, "ic_launcher_bg.png"), optimize=True)
        fg.save(os.path.join(d, "ic_launcher_fg.png"), optimize=True)
        print("ok adaptive layers", folder, px)
    os.makedirs(os.path.join(ROOT, "docs"), exist_ok=True)
    legacy(512).save(os.path.join(ROOT, "docs", "app-icon-512.png"))
    print("preview: docs/app-icon-512.png")
