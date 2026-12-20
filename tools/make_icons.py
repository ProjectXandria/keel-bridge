#!/usr/bin/env python3
"""Generate launcher/notification icons from assets/keel-bridge-logo.png.

Adaptive foreground: full logo scaled into the visible viewport with a
feathered circular alpha edge blending into the obsidian background layer,
so pin + bridge arc + ring survive circle/squircle masks.
Monochrome/notification: pin silhouette thresholded from the master.
"""
import os
from PIL import Image, ImageDraw, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = os.path.join(ROOT, "android", "res")
PREV = os.path.join(ROOT, "previews")
master = Image.open(os.path.join(ROOT, "assets", "keel-bridge-logo.png")).convert("RGB")
W = master.width
# background color from corners
corners = [master.getpixel(p) for p in [(4, 4), (W - 5, 4), (4, W - 5), (W - 5, W - 5)]]
BG = tuple(sum(c[i] for c in corners) // 4 for i in range(3))
print("bg", "#%02X%02X%02X" % BG)


def save(im, *parts):
    p = os.path.join(RES, *parts)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    im.save(p)
    print(p, im.size)


def foreground(size):
    """Logo at ~70% of canvas (inside 72/108 visible viewport), feathered disc."""
    canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    inner = int(size * 0.70)
    logo = master.resize((inner, inner), Image.LANCZOS).convert("RGBA")
    # feathered circular alpha so square edges melt into background layer
    mask = Image.new("L", (inner, inner), 0)
    d = ImageDraw.Draw(mask)
    r = inner * 0.495
    d.ellipse([inner / 2 - r, inner / 2 - r, inner / 2 + r, inner / 2 + r], fill=255)
    mask = mask.filter(ImageFilter.GaussianBlur(inner * 0.012))
    logo.putalpha(mask)
    off = (size - inner) // 2
    canvas.alpha_composite(logo, (off, off))
    return canvas


def silhouette(size):
    """White pin silhouette on transparent, drawn from a pin profile
    (thresholding the master left ribbed neck stripes)."""
    SS = 4
    pw0, ph0 = 250 * SS, 560 * SS
    profile = [(0.00, 0.30), (0.03, 0.60), (0.08, 0.78), (0.15, 0.83),
               (0.25, 0.72), (0.35, 0.55), (0.45, 0.53), (0.55, 0.68),
               (0.70, 0.92), (0.85, 1.00), (0.96, 0.93), (1.00, 0.80)]
    pts = []
    for i in range(201):
        y = i / 200
        for (y0, w0), (y1, w1) in zip(profile, profile[1:]):
            if y0 <= y <= y1:
                t = (y - y0) / (y1 - y0) if y1 > y0 else 0
                t = t * t * (3 - 2 * t)
                hw = (w0 + (w1 - w0) * t) * pw0 / 2
                break
        pts.append((pw0 / 2 - hw, y * ph0))
    pts += [(pw0 - x, y) for x, y in reversed(pts)]
    mask = Image.new("L", (pw0, ph0), 0)
    d = ImageDraw.Draw(mask)
    d.polygon(pts, fill=255)
    # hollow eyes
    for cx in (0.36, 0.64):
        r = pw0 * 0.085
        d.ellipse([pw0 * cx - r, ph0 * 0.115 - r * 1.15,
                   pw0 * cx + r, ph0 * 0.115 + r * 1.15], fill=0)
    mask = mask.resize((250, 560), Image.LANCZOS)
    out = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    ph = int(size * 0.78)
    pw = int(ph * mask.width / mask.height)
    m = mask.resize((pw, ph), Image.LANCZOS)
    white = Image.new("RGBA", (pw, ph), (255, 255, 255, 255))
    white.putalpha(m)
    out.alpha_composite(white, ((size - pw) // 2, int(size * 0.08)))
    # bridge arc under pin
    d = ImageDraw.Draw(out)
    lw = max(2, size // 36)
    d.arc([size * 0.16, size * 0.62, size * 0.84, size * 1.06],
          start=200, end=340, fill=(255, 255, 255, 255), width=lw)
    for cx in (0.185, 0.815):
        r = size * 0.035
        d.ellipse([size * cx - r, size * 0.865 - r, size * cx + r, size * 0.865 + r],
                  fill=(255, 255, 255, 255))
    return out


DENS = [("mdpi", 1), ("hdpi", 1.5), ("xhdpi", 2), ("xxhdpi", 3), ("xxxhdpi", 4)]
for name, f in DENS:
    save(foreground(int(108 * f)), f"mipmap-{name}", "ic_launcher_foreground.png")
    save(silhouette(int(108 * f)), f"mipmap-{name}", "ic_launcher_monochrome.png")
    save(master.resize((int(48 * f), int(48 * f)), Image.LANCZOS).convert("RGBA"),
         f"mipmap-{name}", "ic_launcher.png")
    # round: circular alpha crop of full logo
    s = int(48 * f)
    rnd = master.resize((s, s), Image.LANCZOS).convert("RGBA")
    m = Image.new("L", (s, s), 0)
    ImageDraw.Draw(m).ellipse([0, 0, s - 1, s - 1], fill=255)
    rnd.putalpha(m)
    save(rnd, f"mipmap-{name}", "ic_launcher_round.png")
    save(silhouette(int(24 * f)), f"drawable-{name}", "ic_stat_keel.png")

# in-app header logo
save(master.resize((384, 384), Image.LANCZOS).convert("RGBA"),
     "drawable-xxhdpi", "ic_logo_header.png")

# ---- mask previews: simulate circle / squircle / rounded-square masks ----
os.makedirs(PREV, exist_ok=True)
S = 432
comp = Image.new("RGBA", (S, S), BG + (255,))
comp.alpha_composite(foreground(S))
# visible viewport is center 72/108
vp = comp.crop((S // 6, S // 6, S - S // 6, S - S // 6)).resize((360, 360), Image.LANCZOS)
panels = []
for kind in ("circle", "squircle", "rounded"):
    m = Image.new("L", (360, 360), 0)
    d = ImageDraw.Draw(m)
    if kind == "circle":
        d.ellipse([2, 2, 357, 357], fill=255)
    elif kind == "rounded":
        d.rounded_rectangle([2, 2, 357, 357], radius=80, fill=255)
    else:  # squircle approx via superellipse
        import math
        pts = []
        for i in range(720):
            t = i / 720 * 2 * math.pi
            c, s = math.cos(t), math.sin(t)
            x = 180 + 178 * math.copysign(abs(c) ** 0.55, c)
            y = 180 + 178 * math.copysign(abs(s) ** 0.55, s)
            pts.append((x, y))
        d.polygon(pts, fill=255)
    panel = Image.new("RGBA", (360, 360), (240, 240, 240, 255))
    panel.paste(vp, (0, 0), m)
    panels.append(panel)
# monochrome + notification on dark/light
mono = silhouette(360)
for bgc in ((30, 30, 30, 255), (235, 235, 235, 255)):
    p = Image.new("RGBA", (360, 360), bgc)
    tint = Image.new("RGBA", (360, 360), (255, 176, 0, 255) if bgc[0] < 100 else (40, 40, 40, 255))
    tint.putalpha(mono.split()[3])
    p.alpha_composite(tint)
    panels.append(p)
sheet = Image.new("RGBA", (360 * len(panels), 360), (255, 255, 255, 255))
for i, p in enumerate(panels):
    sheet.paste(p, (i * 360, 0))
sheet.convert("RGB").save(os.path.join(PREV, "icon-mask-preview.png"))
print("preview", sheet.size)
