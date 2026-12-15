"""BBSTerm launcher icon: one geometry, emitted as Android vector drawables and as SVG (for previews/PNG)."""
import os, sys

OUT = sys.argv[1] if len(sys.argv) > 1 else "."

# 5x7 pixel font (only what we need)
FONT = {
    "B": ["11110", "10001", "10001", "11110", "10001", "10001", "11110"],
    "S": ["01111", "10000", "10000", "01110", "00001", "00001", "11110"],
    ">": ["10000", "01000", "00100", "00010", "00100", "01000", "10000"],
}

GREEN = "#3DFF7A"
GLOW = "#1EE860"

shapes_fg = []   # (kind, attrs) in draw order


def rr(x, y, w, h, r):
    """rounded rect path"""
    return (f"M{x+r},{y}h{w-2*r}a{r},{r} 0 0 1 {r},{r}v{h-2*r}a{r},{r} 0 0 1 -{r},{r}"
            f"h-{w-2*r}a{r},{r} 0 0 1 -{r},-{r}v-{h-2*r}a{r},{r} 0 0 1 {r},-{r}z")


def text_path(s, x0, y0, px, grow=0.0):
    parts = []
    x = x0
    for ch in s:
        g = FONT[ch]
        for r, row in enumerate(g):
            c = 0
            while c < 5:
                if row[c] == "1":
                    c2 = c
                    while c2 < 5 and row[c2] == "1":
                        c2 += 1
                    xx = x + c * px - grow
                    yy = y0 + r * px - grow
                    parts.append(f"M{xx:.2f},{yy:.2f}h{(c2-c)*px+2*grow:.2f}v{px+2*grow:.2f}h-{(c2-c)*px+2*grow:.2f}z")
                    c = c2
                else:
                    c += 1
        x += 6 * px
    return "".join(parts)


def add(path, fill=None, alpha=None, stroke=None, sw=None, grad=None):
    shapes_fg.append(dict(path=path, fill=fill, alpha=alpha, stroke=stroke, sw=sw, grad=grad))


# ---- geometry (108 x 108 adaptive canvas; keep inside the 66dp safe circle as much as possible) ----
# stand
add("M47,76h14l3,6h-20z", grad=("lin", 54, 76, 54, 82, "#3A4352", "#1A1F28"))
add(rr(36, 81, 36, 5, 2.5), grad=("lin", 54, 81, 54, 86, "#4A5465", "#1C212A"))
# monitor body
add(rr(22, 23, 64, 55, 10), grad=("lin", 54, 23, 54, 78, "#56607A", "#232937"))
add(rr(22.8, 23.8, 62.4, 53.4, 9.4), stroke="#8C97B0", sw=0.8, alpha=0.45)
# screen bezel recess
add(rr(27, 28, 54, 42, 7), fill="#0B0F16")
# screen
add(rr(29, 30, 50, 38, 6), grad=("rad", 54, 49, 32, "#0C3A1E", "#020A05"))
# text: big BBS, then prompt + cursor
px = 2.3
bx = 54 - (17 * px) / 2
by = 34.2
add(text_path("BBS", bx, by, px, grow=0.9), fill=GLOW, alpha=0.28)
add(text_path("BBS", bx, by, px), fill=GREEN)
p2 = 1.15
ly = 55.0
lx = bx
add(text_path(">", lx, ly, p2, grow=0.6), fill=GLOW, alpha=0.28)
add(text_path(">", lx, ly, p2), fill=GREEN)
cx = lx + 6 * p2 + 1.2
add(f"M{cx-0.6:.2f},{ly-0.6:.2f}h{5*p2+1.2:.2f}v{7*p2+1.2:.2f}h-{5*p2+1.2:.2f}z", fill=GLOW, alpha=0.28)
add(f"M{cx:.2f},{ly:.2f}h{5*p2:.2f}v{7*p2:.2f}h-{5*p2:.2f}z", fill=GREEN)
# a dim "connected" line of dots after the cursor, like text still arriving
dots = "".join(f"M{cx+8+i*3.2:.2f},{ly+5.6:.2f}h1.6v1.6h-1.6z" for i in range(5))
add(dots, fill=GREEN, alpha=0.55)
# scanlines over the screen
sl = "".join(f"M29,{y:.2f}h50v0.55h-50z" for y in [30.6 + i * 1.5 for i in range(25)])
add(sl, fill="#000000", alpha=0.22)
# glass glare (top-left)
add("M34,31.5h22c-6,1.5 -13,5 -17,10.5c-2,2.8 -3.5,6 -4.5,9.5h-1.5v-15c0,-2.8 0.5,-5 1,-5z", fill="#FFFFFF", alpha=0.07)
# screen edge glow
add(rr(29, 30, 50, 38, 6), stroke=GREEN, sw=0.6, alpha=0.35)
# power LED + logo strip on the chin
add("M73.5,72.6m-1.4,0a1.4,1.4 0 1 0 2.8,0a1.4,1.4 0 1 0 -2.8,0z", fill="#4DFF7F")
add("M73.5,72.6m-2.6,0a2.6,2.6 0 1 0 5.2,0a2.6,2.6 0 1 0 -5.2,0z", fill="#4DFF7F", alpha=0.18)
add(rr(33, 71.8, 14, 1.6, 0.8), fill="#8C97B0", alpha=0.5)

BG = dict(kind="rad", cx=54, cy=46, r=76, c0="#173055", c1="#050B16")

# monochrome (themed icon): silhouettes only
mono = [
    rr(22, 23, 64, 55, 10) + rr(29, 30, 50, 38, 6)[0:0],
]


def vd_fill(s):
    out = []
    a = s["alpha"]
    if s["grad"]:
        g = s["grad"]
        if g[0] == "lin":
            _, x1, y1, x2, y2, c0, c1 = g
            gx = (f'<gradient android:type="linear" android:startX="{x1}" android:startY="{y1}" '
                  f'android:endX="{x2}" android:endY="{y2}" android:startColor="{c0}" android:endColor="{c1}"/>')
        else:
            _, cx, cy, r, c0, c1 = g
            gx = (f'<gradient android:type="radial" android:centerX="{cx}" android:centerY="{cy}" '
                  f'android:gradientRadius="{r}" android:startColor="{c0}" android:endColor="{c1}"/>')
        out.append(f'    <path android:pathData="{s["path"]}">\n'
                   f'        <aapt:attr name="android:fillColor">\n            {gx}\n        </aapt:attr>\n    </path>')
    elif s["stroke"]:
        out.append(f'    <path android:pathData="{s["path"]}" android:strokeColor="{s["stroke"]}" '
                   f'android:strokeWidth="{s["sw"]}"' + (f' android:strokeAlpha="{a}"' if a else "") + " />")
    else:
        out.append(f'    <path android:pathData="{s["path"]}" android:fillColor="{s["fill"]}"' +
                   (f' android:fillAlpha="{a}"' if a else "") + " />")
    return "\n".join(out)


def svg_shape(s, i, defs):
    a = s["alpha"]
    if s["grad"]:
        g = s["grad"]
        gid = f"g{i}"
        if g[0] == "lin":
            _, x1, y1, x2, y2, c0, c1 = g
            defs.append(f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}">'
                        f'<stop offset="0" stop-color="{c0}"/><stop offset="1" stop-color="{c1}"/></linearGradient>')
        else:
            _, cx, cy, r, c0, c1 = g
            defs.append(f'<radialGradient id="{gid}" gradientUnits="userSpaceOnUse" cx="{cx}" cy="{cy}" r="{r}">'
                        f'<stop offset="0" stop-color="{c0}"/><stop offset="1" stop-color="{c1}"/></radialGradient>')
        return f'<path d="{s["path"]}" fill="url(#{gid})"/>'
    if s["stroke"]:
        return f'<path d="{s["path"]}" fill="none" stroke="{s["stroke"]}" stroke-width="{s["sw"]}"' + (f' stroke-opacity="{a}"' if a else "") + "/>"
    return f'<path d="{s["path"]}" fill="{s["fill"]}"' + (f' fill-opacity="{a}"' if a else "") + "/>"


HEAD = ('<?xml version="1.0" encoding="utf-8"?>\n'
        '<!-- Generated by tools/icon/gen.py: edit that, not this file. -->\n'
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    xmlns:aapt="http://schemas.android.com/aapt"\n'
        '    android:width="108dp" android:height="108dp"\n'
        '    android:viewportWidth="108" android:viewportHeight="108">\n')

# shrink the artwork to sit inside the adaptive icon's 66dp safe circle
SCALE = 0.86
GROUP = f'    <group android:pivotX="54" android:pivotY="54.5" android:scaleX="{SCALE}" android:scaleY="{SCALE}">\n'
SVG_T = f'translate(54 54.5) scale({SCALE}) translate(-54 -54.5)'

os.makedirs(OUT, exist_ok=True)
with open(os.path.join(OUT, "ic_launcher_foreground.xml"), "w") as f:
    f.write(HEAD + GROUP + "\n".join(vd_fill(s) for s in shapes_fg) + "\n    </group>\n</vector>\n")

with open(os.path.join(OUT, "ic_launcher_background.xml"), "w") as f:
    f.write(HEAD + f'    <path android:pathData="M0,0h108v108h-108z">\n'
            f'        <aapt:attr name="android:fillColor">\n'
            f'            <gradient android:type="radial" android:centerX="{BG["cx"]}" android:centerY="{BG["cy"]}" '
            f'android:gradientRadius="{BG["r"]}" android:startColor="{BG["c0"]}" android:endColor="{BG["c1"]}"/>\n'
            f'        </aapt:attr>\n    </path>\n</vector>\n')

# monochrome (Android 13 themed icons): monitor outline with the screen cut out, BBS and cursor solid
mono_path = (rr(22, 23, 64, 55, 10) + rr(29, 30, 50, 38, 6) + "M47,76h14l3,6h-20z" + rr(36, 81, 36, 5, 2.5) +
             text_path("BBS", bx, by, px) + text_path(">", lx, ly, p2) +
             f"M{cx:.2f},{ly:.2f}h{5*p2:.2f}v{7*p2:.2f}h-{5*p2:.2f}z")
with open(os.path.join(OUT, "ic_launcher_monochrome.xml"), "w") as f:
    f.write(HEAD + GROUP + f'    <path android:pathData="{mono_path}" android:fillColor="#FFFFFF" android:fillType="evenOdd" />\n    </group>\n</vector>\n')

# SVG preview (full bleed, unmasked)
defs = [f'<radialGradient id="bg" gradientUnits="userSpaceOnUse" cx="{BG["cx"]}" cy="{BG["cy"]}" r="{BG["r"]}">'
        f'<stop offset="0" stop-color="{BG["c0"]}"/><stop offset="1" stop-color="{BG["c1"]}"/></radialGradient>']
body = ['<rect width="108" height="108" fill="url(#bg)"/>', f'<g transform="{SVG_T}">'] + [svg_shape(s, i, defs) for i, s in enumerate(shapes_fg)] + ['</g>']
svg = ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" width="108" height="108">'
       f'<defs>{"".join(defs)}</defs>{"".join(body)}</svg>')
open(os.path.join(OUT, "icon_full.svg"), "w").write(svg)
mono_svg = ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108"><rect width="108" height="108" fill="#2B3A2E"/>'
            f'<g transform="{SVG_T}"><path d="{mono_path}" fill="#CFEBD3" fill-rule="evenodd"/></g></svg>')
open(os.path.join(OUT, "icon_mono.svg"), "w").write(mono_svg)
print("ok")
