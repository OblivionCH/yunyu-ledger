#!/usr/bin/env python3
"""生成云屿记账 Android 图标与启动图 —— 直接复刻 H5 首页左上角的品牌图标：
青绿对角渐变圆角方块（#4e9a6a → #2f6e49）+ 白色线描新芽（同一段 SVG path）。

用法：python tools/make-icons.py
依赖：Pillow（python -m pip install pillow）
输出：
  android/app/src/main/res/mipmap-*/ic_launcher.png | ic_launcher_round.png | ic_launcher_foreground.png
  android/app/src/main/res/drawable*/splash.png
  android/app/src/main/res/values/ic_launcher_background.xml
  assets/icon-512.png / assets/icon-foreground-512.png（README / 软件中心展示用）
"""
import math
import os

from PIL import Image, ImageDraw, ImageFont, ImageOps

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..'))
RES = os.path.join(ROOT, 'android', 'app', 'src', 'main', 'res')
ASSETS = os.path.join(ROOT, 'assets')

# 与 H5 变量一致：--brand:#4e9a6a  --deep:#2f6e49  --sky1:#eef7f0
BRAND = (78, 154, 106)
DEEP = (47, 110, 73)
SPLASH_BG = (246, 248, 245)
TITLE = (35, 64, 47)
MUTED = (108, 133, 111)

FONT_CANDIDATES = [
    'C:/Windows/Fonts/msyhbd.ttc',
    'C:/Windows/Fonts/simhei.ttf',
    'C:/Windows/Fonts/Dengb.ttf',
    'C:/Windows/Fonts/msyh.ttc',
]
FONT_BOLD = next((f for f in FONT_CANDIDATES if os.path.exists(f)), FONT_CANDIDATES[0])
FONT_REG = 'C:/Windows/Fonts/msyh.ttc' if os.path.exists('C:/Windows/Fonts/msyh.ttc') else FONT_BOLD

# 各密度传统图标边长（48dp 基准）与自适应前景边长（108dp 基准）
ICON_SIZES = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
FG_SIZES = {'mdpi': 108, 'hdpi': 162, 'xhdpi': 216, 'xxhdpi': 324, 'xxxhdpi': 432}

ROUND_RATIO = 0.26       # 圆角方块圆角比例（对齐首页 .bicon 圆角观感）
SPAN_ICON = 0.64         # 传统图标里 24 单位 viewBox 占画布比例
SPAN_FG = 0.60           # 自适应前景里 viewBox 占画布比例（白芽落在安全区内）


def cubic(p0, p1, p2, p3, n=96):
    """三次贝塞尔采样为折线点"""
    pts = []
    for i in range(n + 1):
        t = i / n
        u = 1 - t
        x = u ** 3 * p0[0] + 3 * u * u * t * p1[0] + 3 * u * t * t * p2[0] + t ** 3 * p3[0]
        y = u ** 3 * p0[1] + 3 * u * u * t * p1[1] + 3 * u * t * t * p2[1] + t ** 3 * p3[1]
        pts.append((x, y))
    return pts


# 与首页左上角 <svg viewBox="0 0 24 24"> 相同的三条路径（24 单位坐标系）：
#   M12 21V8
#   M12 13C8 13 5 10 5 6c4 0 7 2 7 7Z
#   m0-3c0-4 3-7 7-7 0 4-3 7-7 7Z   （相对 M12 10）
STEM = [(12, 21), (12, 8)]
LEFT_LEAF = (cubic((12, 13), (8, 13), (5, 10), (5, 6))
             + cubic((5, 6), (9, 6), (12, 8), (12, 13)))
RIGHT_LEAF = (cubic((12, 10), (12, 6), (15, 3), (19, 3))
              + cubic((19, 3), (19, 7), (16, 10), (12, 10)))


def diag_gradient(S, c1, c2, angle_deg=145.0):
    """CSS linear-gradient(145deg, c1, c2)：左上亮青绿 → 右下深绿"""
    N = 256
    g = Image.new('L', (N, N))
    px = g.load()
    rad = math.radians(angle_deg)
    dx, dy = math.sin(rad), -math.cos(rad)
    pmin = min(0.0, dx) + min(0.0, dy)
    pmax = max(0.0, dx) + max(0.0, dy)
    for y in range(N):
        ny = (y + 0.5) / N
        for x in range(N):
            proj = (x + 0.5) / N * dx + ny * dy
            t = (proj - pmin) / (pmax - pmin)
            px[x, y] = int(max(0.0, min(1.0, t)) * 255)
    g = g.resize((S, S), Image.BICUBIC)
    return ImageOps.colorize(g, black=c1, white=c2).convert('RGBA')


def stroke(draw, pts, width, fill=(255, 255, 255, 255)):
    """圆头圆角折线描边（模拟 SVG stroke-linecap/linejoin=round）"""
    r = width / 2.0
    for i in range(len(pts) - 1):
        draw.line([pts[i], pts[i + 1]], fill=fill, width=int(round(width)))
    for p in pts:
        draw.ellipse((p[0] - r, p[1] - r, p[0] + r, p[1] + r), fill=fill)


def sprout_layer(S, span):
    """白色新芽线稿图层（S×S，viewBox 居中占 span 比例，SVG 线宽 2 单位保持等比）"""
    layer = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    k = S * span / 24.0
    ox = S / 2.0 - 12 * k
    oy = S / 2.0 - 12 * k

    def tr(pts):
        return [(ox + x * k, oy + y * k) for x, y in pts]

    w = 2.0 * k
    stroke(d, tr(STEM), w)
    stroke(d, tr(LEFT_LEAF), w)
    stroke(d, tr(RIGHT_LEAF), w)
    return layer


def full_icon(size, round_mask=False, span=SPAN_ICON, ss=4):
    """App 图标：青绿渐变底 + 白色新芽；可裁圆角方形或圆形（传统图标）"""
    S = size * ss
    img = diag_gradient(S, BRAND, DEEP)
    img.alpha_composite(sprout_layer(S, span))
    mask = Image.new('L', (S, S), 0)
    md = ImageDraw.Draw(mask)
    if round_mask:
        md.ellipse((0, 0, S - 1, S - 1), fill=255)
    else:
        md.rounded_rectangle((0, 0, S - 1, S - 1), radius=int(round(S * ROUND_RATIO)), fill=255)
    out = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    out.paste(img, (0, 0), mask)
    return out.resize((size, size), Image.LANCZOS)


def foreground(size, ss=4):
    """自适应图标前景（108dp 画布）：满幅渐变 + 居中白芽，系统蒙版裁形"""
    S = size * ss
    img = diag_gradient(S, BRAND, DEEP)
    img.alpha_composite(sprout_layer(S, SPAN_FG))
    return img.resize((size, size), Image.LANCZOS)


def splash(w, h, scale=3):
    W, H = w * scale, h * scale
    img = Image.new('RGBA', (W, H), SPLASH_BG + (255,))
    d = ImageDraw.Draw(img)
    side = int(min(W, H) * 0.27)
    icon = full_icon(side, False, ss=2)
    x, y = (W - side) // 2, int(H * 0.37)
    img.alpha_composite(icon, (x, y))
    ft = ImageFont.truetype(FONT_BOLD, max(8, int(min(W, H) * 0.078)))
    text = '云屿记账'
    box = d.textbbox((0, 0), text, font=ft)
    d.text(((W - (box[2] - box[0])) / 2 - box[0], y + side + int(H * 0.040)), text, font=ft, fill=TITLE)
    fs = ImageFont.truetype(FONT_REG, max(8, int(min(W, H) * 0.036)))
    sub = '随手记 · 慢慢看'
    box2 = d.textbbox((0, 0), sub, font=fs)
    d.text(((W - (box2[2] - box2[0])) / 2 - box2[0], y + side + int(H * 0.040) + int((box[3] - box[1]) * 1.75)),
           sub, font=fs, fill=MUTED)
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
                '    <color name="ic_launcher_background">#4E9A6A</color>\n</resources>\n')
    with open(os.path.join(RES, 'drawable', 'ic_launcher_background.xml'), 'w', encoding='utf-8') as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n<shape xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <solid android:color="#4E9A6A" />\n</shape>\n')

    n_splash = 0
    for entry in sorted(os.listdir(RES)):
        if not entry.startswith('drawable'):
            continue
        sp = os.path.join(RES, entry, 'splash.png')
        if os.path.isfile(sp):
            with Image.open(sp) as im:
                w, h = im.size
            splash(w, h).save(sp)
            n_splash += 1

    os.makedirs(ASSETS, exist_ok=True)
    full_icon(512, False, ss=2).save(os.path.join(ASSETS, 'icon-512.png'))
    foreground(512, ss=2).save(os.path.join(ASSETS, 'icon-foreground-512.png'))
    print('已按首页品牌图标重绘：icon=%s foreground=%s 启动图=%d 张' % (
        '/'.join(ICON_SIZES), '/'.join(FG_SIZES), n_splash))


if __name__ == '__main__':
    main()
