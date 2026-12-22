"""DD Party palette: the phone app's "party" colours (app/.../ui/Party.kt) with
Steven's magenta, #990045, for selection and focus."""

BG = "#07070D"
VIEW = "#0D0D16"
BUTTON = "#12121E"
HEADER = "#0C0C16"
CARD = "#10101B"
CARD_ON = "#1A0F22"
BORDER = "#2A2A3D"
BORDER_SOFT = "#262638"
TEXT = "#F2F2F7"
SOFT = "#C9C9DC"
MUTED = "#A6A6C0"
DIM = "#8A8AA6"
EMPTY = "#1E1E2E"

MAGENTA = "#990045"       # selection, focus fills
MAGENTA_HI = "#B8105A"    # hover on a magenta fill
MAGENTA_TEXT = "#FF4D94"  # magenta for small text and thin lines on near-black

RED = "#FF3B5C"
ORANGE = "#FF9F1C"
YELLOW = "#FFE14D"
GREEN = "#3DFF8B"
CYAN = "#2EC5FF"
PURPLE = "#8B5CFF"
PINK = "#FF4FD8"
RAINBOW = [RED, ORANGE, YELLOW, GREEN, CYAN, PURPLE, PINK]


def rgb(h):
    h = h.lstrip("#")
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4))


def kde(h):
    return ",".join(str(v) for v in rgb(h))


def mix(a, b, t):
    ra, rb = rgb(a), rgb(b)
    return "#%02X%02X%02X" % tuple(round(x + (y - x) * t) for x, y in zip(ra, rb))


def rainbow_at(t):
    n = len(RAINBOW) - 1
    p = max(0.0, min(1.0, t)) * n
    i = min(int(p), n - 1)
    return mix(RAINBOW[i], RAINBOW[i + 1], p - i)


def rainbow_stops(opacity=1):
    out = []
    for i, c in enumerate(RAINBOW):
        out.append(f'<stop offset="{i / (len(RAINBOW) - 1):.3f}" stop-color="{c}" stop-opacity="{opacity}"/>')
    return "".join(out)


# ---- Variants: "flat" (DD Party) and "glass" (DD Party Glass: see-through,
# blurred panels, popups, title bars and windows). DDP_VARIANT picks one;
# the colour scheme, icons, wallpaper and fonts are shared.
import os as _os
VARIANT = _os.environ.get("DDP_VARIANT", "flat")
GLASS = VARIANT == "glass"
NAME = "DD Party Glass" if GLASS else "DD Party"
CAMEL = "DDPartyGlass" if GLASS else "DDParty"        # Aurorae, Kvantum, Konsole profile
SLUG = "dd-party-glass" if GLASS else "dd-party"      # Plasma style
LNF_ID = "org.deskdroid.ddparty.glass" if GLASS else "org.deskdroid.ddparty"


# Follow the desktop's accent colour (System Settings > Colours > Accent
# colour) in the window borders and Plasma style: the magenta fills are drawn
# in KDE's Highlight colour, which is #990045 until an accent is picked. On
# DeskDroid too: its KWin runs with KDE's platform theme (NativeDesk.kt).
ACCENT = GLASS


# ---- Flavour: "party" (DD Party) or "sober" (DeskDroid Sober: DD Party Glass's
# shapes, blur and fonts in Graphite's greys with one steel-blue accent and no
# rainbow; sober.sh). DDP_FLAVOR=sober implies the glass variant.
FLAVOR = _os.environ.get("DDP_FLAVOR", "party")
SOBER = FLAVOR == "sober"
# Status colours (colour scheme, terminal): Party's own, Graphite's muted ones in Sober.
POSITIVE, NEUTRAL, NEGATIVE, LINK, VISITED = GREEN, ORANGE, RED, CYAN, PURPLE
if SOBER:
    GLASS = True
    BG, VIEW, BUTTON, HEADER, CARD, CARD_ON = "#141416", "#18181A", "#232326", "#1A1A1D", "#1F1F22", "#2A3340"
    BORDER, BORDER_SOFT = "#36363C", "#2E2E33"
    TEXT, SOFT, MUTED, DIM, EMPTY = "#E8E8EA", "#C8C8CD", "#9A9AA2", "#8A8A92", "#2E2E33"
    MAGENTA, MAGENTA_HI, MAGENTA_TEXT = "#3E5675", "#4A6588", "#8FA9C9"
    POSITIVE, NEUTRAL, NEGATIVE, LINK, VISITED = "#7FA77F", "#C2A46A", "#C76B6B", "#8FA9C9", "#A28FBA"
    # Red stays red (the close button, the trash); every other Party colour is
    # the accent, so icons and highlights come in one colour.
    RED = NEGATIVE
    ORANGE = YELLOW = GREEN = CYAN = PURPLE = PINK = MAGENTA_TEXT
    # Where Party draws the rainbow (lines, bars, progress): light steel to the accent.
    RAINBOW = ["#B7C8DC", "#A6BBD3", "#97AFCB", "#8FA9C9", "#7F9BBE", "#6F8DB2", "#5F7EA3"]
    NAME, CAMEL, SLUG, LNF_ID = "DeskDroid Sober", "SoberGlass", "sober-glass", "org.deskdroid.sober.glass"
    ACCENT = True


def glass(flat, see_through):
    """An opacity: the flat value, or the see-through one in DD Party Glass."""
    return see_through if GLASS else flat
