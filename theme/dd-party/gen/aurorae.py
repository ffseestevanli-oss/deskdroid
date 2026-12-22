"""Aurorae window decoration "DDParty": chamfered top-left corner, a rainbow line
on the focused window, chamfered title-bar buttons, soft shadow."""
import math, os, sys, json, shutil
from palette import *
from ninepatch import Frame, chamfer_poly, hint, svg, fmt

P, PT, PB = 34, 26, 42       # how far the shadow reaches: sides, top, bottom
SHADOW = 0.32                # its strength at the window's edge
CUT = 12                     # top-left chamfer
TITLE = 29                   # TitleEdgeTop + TitleHeight + TitleEdgeBottom
# (the title text is centred in TitleHeight, the whole bar under the rainbow line)
# Title bar buttons, Windows 7 style: wide and short, side by side with no
# gaps, hanging from just under the rainbow line; close is the widest. The
# group keeps DD Party's chamfers: minimize's bottom-left corner and close's
# bottom-right are cut.
BTN_H = 20
# Each button's box runs the whole bar under the rainbow line (BTN_BOX), its
# shape drawn in the top BTN_H: so the window icon (the menu button, whose
# icon fills its box) is centred like the title text, and the buttons' click
# area reaches the bar's bottom, as on Windows 7.
BTN_BOX = TITLE - 3
MENU_W = 18                  # the window icon's size
BTN_W = {"close": 46, "minimize": 28, "maximize": 28, "restore": 28}
BTN_CUT = 6


def grown(poly, t, arc=8):
    """The outline moved out by t (0..1) of the shadow's reach, corners rounded."""
    cx = sum(x for x, _ in poly) / len(poly)
    cy = sum(y for _, y in poly) / len(poly)
    out = []
    for k, (x, y) in enumerate(poly):
        (ax, ay), (bx, by) = poly[k - 1], poly[(k + 1) % len(poly)]
        # Outward normals of the two edges meeting here (clockwise outline).
        a0 = math.atan2(-(x - ax), y - ay)
        a1 = math.atan2(-(bx - x), by - y)
        while a1 < a0:
            a1 += 2 * math.pi
        for i in range(arc + 1):
            a = a0 + (a1 - a0) * i / arc
            nx, ny = math.cos(a), math.sin(a)
            out.append((x + nx * P * t, y + ny * (PT if ny < 0 else PB) * t))
    return out


def soft_shadow(f, color, strength, reach=1.0, step=2 / 255):
    """Outlines stacked around the window, each adding the same faint step
    (at least 2/255, so 8-bit alpha can't round it away), spaced to fade as (1 - t)^2:
    the fade starts right at the edge and eases out, so its end can't be seen."""
    k = 1
    while (level := 1 - (1 - step) ** (k - 0.5)) < strength:
        t = 1 - math.sqrt(level / strength)
        f.add(("ring", grown(f.outline(), t * reach), f.outline()), color, round(step, 5))
        k += 1


def deco_frame(active):
    f = Frame((P + CUT, PT + 16, P + CUT, PB + 12), cuts=(CUT, 0, 0, 0), inset=(P, PT, P, PB))
    # The shadow and glow are drawn around the window only, so nothing but the
    # tint covers what shows through the title bar.
    soft_shadow(f, "#000000", SHADOW if active else SHADOW * 0.7)
    if active:
        # A faint glow in the accent colour, in coarser steps: at 2/255 the
        # colour itself would round to purple.
        soft_shadow(f, MAGENTA, 0.09, 0.45, 5 / 255)
    if GLASS:
        # A thin, saturated tint (magenta on the focused window) over the blur.
        f.ring("#B8105A" if active else BORDER, 1, 0.9)
        f.add(f.outline(1), MAGENTA if active else "#2A1030", 0.30 if active else 0.24)
    else:
        f.add(f.outline(), "#5A1A48" if active else BORDER)
        f.add(f.outline(1), HEADER)
    if active:
        f.band("top", 3, "rainbow-h")
    else:
        f.band("top", 2, "#3A1D40")
    return f


# A maximized window's bar: no edge above it, so the buttons sit on the
# screen's top edge (no gap to aim past) and the icon and title are centred in
# the whole bar.
MAX_TITLE = TITLE - 3


def maximized(active, y):
    h = MAX_TITLE
    band = (f'<rect x="0" y="{y}" width="40" height="3" fill="url(#rbh)"/>' if active
            else f'<rect x="0" y="{y}" width="40" height="2" fill="#3A1D40"/>')
    pid = "decoration-maximized" + ("" if active else "-inactive")
    # Glass: a maximized window's title bar sits on the screen's top edge,
    # where the blur repeats the top rows of what's behind it (another
    # maximized window's rainbow line), so the bar lit up as a full rainbow.
    # A see-through bar there shows nothing useful anyway, so it is solid: the
    # tint's colour over the dark base, with nothing showing through.
    base = f'<rect x="0" y="{y}" width="40" height="{h}" fill="{HEADER}"/>' if GLASS else ""
    return (f'<g id="{pid}-center">{base}<rect x="0" y="{y}" width="40" height="{h}" fill="{glass(HEADER, MAGENTA if active else "#2A1030")}" fill-opacity="{glass(1.0, 0.30 if active else 0.24)}"/>{band}</g>', h)


def decoration_svg():
    parts, y = [], 0
    for active in (True, False):
        f = deco_frame(active)
        prefix = "decoration" if active else "decoration-inactive"
        parts.append(f.render(prefix, 0, y))
        parts.append(hint(prefix + "-hint-stretch-borders", f.W + 4, y, 2, 2))
        y += f.H + 8
    if GLASS:
        # The window border's shape, which KWin blurs behind (Aurorae's "mask").
        m = Frame((P + CUT, PT + 16, P + CUT, PB + 12), cuts=(CUT, 0, 0, 0), inset=(P, PT, P, PB))
        m.add(m.outline(), "#000000")
        # The filler each piece gets (it keeps a piece's full size) fully clear
        # here: a mask is made from every pixel with any alpha, so the usual
        # near-invisible filler made the blur square at the cut corner.
        parts.append(m.render("mask", 0, y).replace('fill-opacity="0.004"', 'fill-opacity="0"'))
        y += m.H + 8
    for active in (True, False):
        s, h = maximized(active, y)
        parts.append(s)
        y += h + 8
    parts.append(hint("hint-stretch-borders", 0, y, 2, 2))
    return svg("\n".join(parts), 120, y + 4)


GLYPH = {
    "minimize": lambda c: f'<path d="M9,16 H19" stroke="{c}" stroke-width="1.8" fill="none"/>',
    # Maximize and restore as Windows 7 draws them: boxes with a thick top
    # edge, a little window's title bar.
    "maximize": lambda c: (f'<path d="M9.5,8.5 H18.5 V16.5 H9.5 Z" stroke="{c}" stroke-width="1.3" fill="none"/>'
                           f'<rect x="8.85" y="7.5" width="10.3" height="2.6" fill="{c}"/>'),
    "restore": lambda c: (f'<path d="M12,9.5 V6.5 H19.5 V13.5 H16.5" stroke="{c}" stroke-width="1.2" fill="none"/>'
                          f'<rect x="11.4" y="5.9" width="8.7" height="2.2" fill="{c}"/>'
                          f'<path d="M8.5,11.5 H16 V17.5 H8.5 Z" stroke="{c}" stroke-width="1.2" fill="none"/>'
                          f'<rect x="7.9" y="10.9" width="8.7" height="2.2" fill="{c}"/>'),
    "close": lambda c: f'<path d="M9.5,7.5 L18.5,16.5 M18.5,7.5 L9.5,16.5" stroke="{c}" stroke-width="1.9" fill="none"/>',
    "alldesktops": lambda c: f'<path d="M10,8 H18 V10 L15.5,12 V15 H12.5 V12 L10,10 Z M14,15 V18" stroke="{c}" stroke-width="1.4" fill="none"/>',
    "keepabove": lambda c: f'<path d="M9,15 L14,10 L19,15" stroke="{c}" stroke-width="1.8" fill="none"/>',
    "keepbelow": lambda c: f'<path d="M9,9 L14,14 L19,9" stroke="{c}" stroke-width="1.8" fill="none"/>',
    "shade": lambda c: f'<path d="M9,8 H19 M9,15 L14,11 L19,15" stroke="{c}" stroke-width="1.6" fill="none"/>',
    "help": lambda c: f'<path d="M11,9.5 C11,7.5 17,7.5 17,10 C17,12 14,12 14,14" stroke="{c}" stroke-width="1.6" fill="none"/><circle cx="14" cy="16.8" r="1.1" fill="{c}"/>',
}


def button_svg(kind):
    close = kind == "close"
    w, h = BTN_W.get(kind, 28), BTN_H
    # Where it sits in the group: minimize leads it, close ends it, and the
    # rest share their left edge with the button before them.
    first, last = kind == "minimize", close
    lone = kind not in BTN_W  # the extra buttons (help, keep above...) stand alone
    states = {
        "active": (BUTTON, BORDER_SOFT, SOFT, 1.0),
        "hover": (CARD_ON, MAGENTA_TEXT, TEXT, 1.0),
        "pressed": (MAGENTA, MAGENTA_TEXT, TEXT, 1.0),
        "inactive": (BUTTON, BORDER_SOFT, DIM, 0.55),
        "hover-inactive": (CARD_ON, MAGENTA_TEXT, TEXT, 1.0),
        "pressed-inactive": (MAGENTA, MAGENTA_TEXT, TEXT, 1.0),
        "deactivated": (BUTTON, BORDER_SOFT, DIM, 0.35),
        "deactivated-inactive": (BUTTON, BORDER_SOFT, DIM, 0.25),
    }
    if close:
        states.update({
            # Always filled red, as Windows 7's close button is; lighter on hover.
            "active": (RED, RED, "#FFFFFF", 1.0),
            "hover": ("#FF6B82", "#FF8A9C", "#FFFFFF", 1.0),
            "pressed": ("#B3203D", RED, "#FFFFFF", 1.0),
            "inactive": ("#7A1F33", "#7A1F33", "#F2C4CC", 0.8),
            "hover-inactive": ("#FF6B82", "#FF8A9C", "#FFFFFF", 1.0),
            "pressed-inactive": ("#B3203D", RED, "#FFFFFF", 1.0),
        })
    parts, y = [], 0
    for st, (fill, stroke, glyph, op) in states.items():
        bl = BTN_CUT if first or lone else 0
        br = BTN_CUT if last or lone else 0
        outer = chamfer_poly(0.5, 0, w - 0.5, h - 0.5, bl=bl, br=br)
        d = "M" + " L".join(f"{fmt(x)},{fmt(yy)}" for x, yy in outer) + " Z"
        # The outline without its left side where the previous button's right
        # side already draws it, so the seams stay 1 px.
        # (chamfer_poly starts at the top-left corner and ends at the bottom-left.)
        e = d if first or lone else d[:-2]
        fop = glass(1.0, 0.30) if fill in (BUTTON, "#2A0F18", "#1A0D14") else 1.0
        parts.append(f'<g id="{st}-center" opacity="{op}" transform="translate(0,{y})">'
                     f'<rect width="{w}" height="{BTN_BOX}" fill="#000" fill-opacity="0.004"/>'
                     f'<path d="{d}" fill="{fill}" fill-opacity="{fop}"/>'
                     f'<path d="{e}" fill="none" stroke="{stroke}" stroke-width="1"/>'
                     f'<g transform="translate({fmt((w - 28) / 2)},-2)">{GLYPH[kind](glyph)}</g></g>')
        y += BTN_BOX + 6
    return svg("\n".join(parts), w, y)


RC = """[General]
ActiveTextColor=242,242,247
InactiveTextColor=138,138,166
TitleAlignment=Left
TitleVerticalAlignment=Center
Animation=%d
UseTextShadow=false
Shadow=true

[Layout]
BorderLeft=1
BorderRight=1
BorderBottom=1
TitleEdgeTop=3
TitleEdgeBottom=0
TitleEdgeLeft=12
TitleEdgeRight=8
TitleEdgeTopMaximized=0
TitleEdgeBottomMaximized=0
TitleEdgeLeftMaximized=10
TitleEdgeRightMaximized=0
TitleBorderLeft=8
TitleBorderRight=10
TitleHeight=26
ButtonWidth=28
ButtonWidthMinimize=%d
ButtonWidthMaximizeRestore=%d
ButtonWidthClose=%d
ButtonWidthMenu=%d
ButtonHeight=%d
ButtonSpacing=0
ButtonMarginTop=0
ButtonMarginTopMaximized=0
ExplicitButtonSpacer=8
PaddingTop=%d
PaddingBottom=%d
PaddingLeft=%d
PaddingRight=%d
""" % (
    # DeskDroid's native Plasma: no fades. Aurorae's state fades (focused /
    # unfocused frame and buttons) can stop at the start there, leaving the
    # focused window's title bar without its frame and buttons; with 0 the
    # new state shows at once.
    0 if os.environ.get("DDP_NATIVE") else 150,
    BTN_W["minimize"], BTN_W["maximize"], BTN_W["close"], MENU_W, BTN_BOX, PT, PB, P, P)


if __name__ == "__main__":
    out = sys.argv[1] + f"/aurorae/themes/{CAMEL}"
    if os.path.exists(out):
        shutil.rmtree(out)
    os.makedirs(out)
    open(out + "/decoration.svg", "w").write(decoration_svg())
    for k in GLYPH:
        open(f"{out}/{k}.svg", "w").write(button_svg(k))
    open(out + f"/{CAMEL}rc", "w").write(RC)
    open(out + "/metadata.desktop", "w").write(
        f"[Desktop Entry]\nName={NAME}\nComment=Chamfered, rainbow-lit title bars from DeskDroid\n"
        f"X-KDE-PluginInfo-Author=DeskDroid\nX-KDE-PluginInfo-Name={CAMEL}\nX-KDE-PluginInfo-Version=1.5.9\n"
        "X-KDE-PluginInfo-License=GPL-2.0-or-later\nX-Plasma-API=declarativeappletscript\n")
    json.dump({"KPlugin": {"Authors": [{"Name": "DeskDroid"}], "Description": "Chamfered, rainbow-lit title bars from DeskDroid",
                           "Id": CAMEL, "License": "GPL-2.0-or-later", "Name": NAME, "Version": "1.5.9"},
               "X-Plasma-API": "declarativeappletscript"}, open(out + "/metadata.json", "w"), indent=2)
