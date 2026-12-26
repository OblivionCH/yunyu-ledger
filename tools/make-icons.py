#!/usr/bin/env python3
"""生成云屿记账 Android 图标与启动图（青绿底 + 白币 ¥ + 双叶新芽），可重复运行。

用法：python tools/make-icons.py
依赖：Pillow（python -m pip install pillow）
输出：
  android/app/src/main/res/mipmap-*/ic_launcher.png | ic_launcher_round.png | ic_launcher_foreground.png
  android/app/src/main/res/drawable*/splash.png
  android/app/src/main/res/values/ic_launcher_background.xml
  assets/icon-512.png（README / 软件中心展示用）
"""
import math
import os

from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..'))
RES = os.path.join(ROOT, 'android', 'app', 'src', 'main', 'res')
ASSETS = os.path.join(ROOT, 'assets')

# 与 H5 主色一致：#4e9a6a（青绿）
BG_TOP = (102, 184, 134)
BG_BOT = (47, 110, 73)
DEEP = (38, 84, 58)
PAPER = (255, 253, 245)
MINT = (214, 241, 222)
MINT_DARK = (158, 216, 176)
SPLASH_BG = (246, 248, 245)
TITLE = (35, 64, 47)
MUTED = (107, 131, 117)

FONT_CANDIDATES = [
    'C:/Windows/Fonts/msyhbd.ttc',
    'C:/Windows/Fonts/simhei.ttf',
    'C:/Windows/Fonts/Dengb.ttf',
    'C:/Windows/Fonts/msyh.ttc',
]
FONT_BOLD = next((f for f in FONT_CANDIDATES if os.path.exists(f)), FONT_CANDIDATES[0])
FONT_REG = 'C:/Windows/Fonts/msyh.ttc' if os.path.exists('C:/Windows/Fonts/msyh.ttc') else FONT_BOLD

# 各密度图标边长（dp=48）与自适应前景边长（108dp）
ICON_SIZES = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
FG_SIZES = {'mdpi': 108, 'hdpi': 162, 'xhdpi': 216, 'xxhdpi': 324, 'xxxhdpi': 432}


def font(path, size):
    return ImageFont.truetype(path, max(6, int(size)))


def vgrad(size, top, bottom, radius_ratio=0.0, scale=4):
    """垂直渐变；radius_ratio>0 时裁成圆角矩形（scale 为超采样倍数）"""
    S = size * scale if radius_ratio > 0 else size
    grad = Image.new('RGBA', (S, S))
    gd = ImageDraw.Draw(grad)
    for y in range(S):
        k = y / max(1, S - 1)
        c = tuple(int(top[i] + (bottom[i] - top[i]) * k) for i in range(3)) + (255,)
        gd.line([(0, y), (S, y)], fill=c)
    if radius_ratio > 0:
        mask = Image.new('L', (S, S), 0)
        ImageDraw.Draw(mask).rounded_rectangle((0, 0, S - 1, S - 1), radius=int(S * radius_ratio), fill=255)
        out = Image.new('RGBA', (S, S), (0, 0, 0, 0))
        out.paste(grad, (0, 0), mask)
        return out
    return grad


def leaf(w, h, color):
    """一片斜向上的叶子（返回 RGBA 图层，尺寸约 w×h）"""
    layer = Image.new('RGBA', (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    d.ellipse((0, 0, w - 1, h - 1), fill=color)
    return layer


def emblem(img, S, scale=1.0, cy_ratio=0.575):
    """在 img 中央绘制「白币 ¥ + 双叶新芽」徽标；S 为画布边长，scale 控制整体大小"""
    d = ImageDraw.Draw(img)
    cx = S * 0.5
    r = S * 0.252 * scale
    cy = S * cy_ratio + (S * 0.5 - S * cy_ratio) * (1 - scale) * 0.6

    # 新芽：两根短茎 + 两片叶子（在币后方）
    stem_w = max(2, int(S * 0.022 * scale))
    top_y = cy - r - S * 0.215 * scale
    d.line([(cx, cy - r * 0.55), (cx, cy - r - S * 0.06 * scale)], fill=DEEP, width=stem_w)
    lw, lh = int(S * 0.215 * scale), int(S * 0.105 * scale)
    for sign, deg, col in ((-1, 34, MINT), (1, -34, MINT_DARK)):
        lf = leaf(lw, lh, col + (255,))
        lf = lf.rotate(deg, expand=True, resample=Image.BICUBIC)
        lx = int(cx - lw * 0.50 + sign * lw * 0.48 - (lf.width - lw) / 2)
        ly = int(top_y + lh * 0.55 - lf.height / 2 + (6 if sign > 0 else 0) * (S / 100) * 0)
        if sign > 0:
            lx += int(lw * 0.06)
        else:
            lx -= int(lw * 0.06)
        img.alpha_composite(lf, (lx, ly))

    # 白币：柔和投影 + 圆面 + 内圈 + ¥
    shadow = Image.new('RGBA', (int(r * 2.5), int(r * 2.5)), (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow)
    pad = r * 0.25
    sd.ellipse((pad, pad + r * 0.10, pad + 2 * r, pad + 2 * r + r * 0.10), fill=(18, 52, 34, 110))
    shadow = shadow.filter(ImageFilter.GaussianBlur(r * 0.09))
    img.alpha_composite(shadow, (int(cx - r * 1.25), int(cy - r * 1.25)))
    d = ImageDraw.Draw(img)
    d.ellipse((cx - r, cy - r, cx + r, cy + r), fill=PAPER)
    # 内圈细环（币沿）
    rin = r * 0.855
    d.ellipse((cx - rin, cy - rin, cx + rin, cy + rin), outline=DEEP + (70,), width=max(2, int(S * 0.011 * scale)))
    # ¥ 符号
    f = font(FONT_BOLD, r * 1.32)
    glyph = '¥'
    box = d.textbbox((0, 0), glyph, font=f)
    tw, th = box[2] - box[0], box[3] - box[1]
    d.text((cx - tw / 2 - box[0], cy - th / 2 - box[1] + r * 0.02), glyph, font=f, fill=DEEP)
    return img


def full_icon(size, round_mask=False, scale=4):
    """传统图标（圆角方形 / 圆形），带纸色内描边与渐变底"""
    S = size * scale
    if round_mask:
        img = vgrad(S, BG_TOP, BG_BOT, 1.0, scale=1)  # 已是 S×S，圆角由下方圆形蒙版处理
        mask = Image.new('L', (S, S), 0)
        ImageDraw.Draw(mask).ellipse((0, 0, S - 1, S - 1), fill=255)
    else:
        img = vgrad(S, BG_TOP, BG_BOT, 0.225, scale=1)
        mask = None
    emblem(img, S, 0.98)
    d = ImageDraw.Draw(img)
    # 顶部高光弧，增加质感
    hl = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    hd = ImageDraw.Draw(hl)
    hd.ellipse((S * 0.10, -S * 0.55, S * 0.90, S * 0.42), fill=(255, 255, 255, 26))
    img.alpha_composite(hl)
    if round_mask:
        ring = Image.new('RGBA', (S, S), (0, 0, 0, 0))
        ImageDraw.Draw(ring).ellipse((S * 0.022, S * 0.022, S * 0.978, S * 0.978),
                                     outline=PAPER + (120,), width=max(2, S // 100))
        img.alpha_composite(ring)
    else:
        ring = Image.new('RGBA', (S, S), (0, 0, 0, 0))
        ImageDraw.Draw(ring).rounded_rectangle((S * 0.030, S * 0.030, S * 0.970, S * 0.970),
                                               radius=int(S * 0.205), outline=PAPER + (105,),
                                               width=max(2, S // 96))
        img.alpha_composite(ring)
    return img.resize((size, size), Image.LANCZOS)


def foreground(size, scale=4):
    """自适应图标前景（108dp 画布）：满幅渐变底 + 居中徽标，内容落在 66dp 安全圆内"""
    S = size * scale
    img = vgrad(S, BG_TOP, BG_BOT)
    # 中心柔光，提升小尺寸下的层次
    glow = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(glow).ellipse((S * 0.12, S * 0.02, S * 0.88, S * 0.80), fill=(255, 255, 255, 30))
    glow = glow.filter(ImageFilter.GaussianBlur(S * 0.06))
    img.alpha_composite(glow)
    emblem(img, S, 1.0)
    return img.resize((size, size), Image.LANCZOS)


def splash(w, h, scale=2):
    W, H = w * scale, h * scale
    img = Image.new('RGBA', (W, H), SPLASH_BG + (255,))
    d = ImageDraw.Draw(img)
    # 底部淡淡的弧形色块
    d.ellipse((-W * 0.35, H * 0.78, W * 0.65, H * 1.45), fill=(228, 241, 232, 255))
    d.ellipse((W * 0.55, H * 0.84, W * 1.45, H * 1.55), fill=(233, 244, 236, 255))
    side = int(min(W, H) * 0.26)
    icon = full_icon(side, False, scale=1)
    x, y = (W - side) // 2, int(H * 0.36)
    img.alpha_composite(icon, (x, y))
    ft = font(FONT_BOLD, min(W, H) * 0.078)
    text = '云屿记账'
    box = d.textbbox((0, 0), text, font=ft)
    d.text(((W - (box[2] - box[0])) / 2 - box[0], y + side + H * 0.035), text, font=ft, fill=TITLE)
    fs = font(FONT_REG, min(W, H) * 0.036)
    sub = '随手记 · 慢慢看'
    box = d.textbbox((0, 0), sub, font=fs)
    d.text(((W - (box[2] - box[0])) / 2 - box[0], y + side + H * 0.035 + (box[3] * 2.55)), sub, font=fs, fill=MUTED)
    return img.convert('RGB').resize((w, h), Image.LANCZOS)


def main():
    for name, size in ICON_SIZES.items():
        folder = os.path.join(RES, 'mipmap-' + name)
        os.makedirs(folder, exist_ok=True)
        full_icon(size, False).save(os.path.join(folder, 'ic_launcher.png'))
        full_icon(size, True).save(os.path.join(folder, 'ic_launcher_round.png'))
    for name, size in FG_SIZES.items():
        folder = os.path.join(RES, 'mipmap-' + name)
        os.makedirs(folder, exist_ok=True)
        foreground(size).save(os.path.join(folder, 'ic_launcher_foreground.png'))

    vals = os.path.join(RES, 'values')
    os.makedirs(vals, exist_ok=True)
    with open(os.path.join(vals, 'ic_launcher_background.xml'), 'w', encoding='utf-8') as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
                '    <color name="ic_launcher_background">#2F6E49</color>\n</resources>\n')
    # 旧版 drawable 兜底背景同步成主题色
    with open(os.path.join(RES, 'drawable', 'ic_launcher_background.xml'), 'w', encoding='utf-8') as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<shape xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <solid android:color="#2F6E49" />\n</shape>\n')

    for entry in sorted(os.listdir(RES)):
        if not entry.startswith('drawable'):
            continue
        folder = os.path.join(RES, entry)
        sp = os.path.join(folder, 'splash.png')
        if os.path.isfile(sp):
            with Image.open(sp) as im:
                w, h = im.size
            splash(w, h).save(sp)

    os.makedirs(ASSETS, exist_ok=True)
    full_icon(512, False, scale=2).save(os.path.join(ASSETS, 'icon-512.png'))
    foreground(512, scale=2).save(os.path.join(ASSETS, 'icon-foreground-512.png'))
    print('图标与启动图已生成：icon=%s foreground=%s splash=%s' % (ICON_SIZES, FG_SIZES, len([e for e in os.listdir(RES) if e.startswith('drawable')])))


if __name__ == '__main__':
    main()
