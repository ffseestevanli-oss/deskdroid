#!/usr/bin/env python3
"""DeskDroid's changes to plasma-desktop's settings pages (build_kcms_desktop).

Accessibility without X11: up to Plasma 6.4 the page looked up the X11 key
that turns Mouse Keys on (Xlib, XKB, KKeyServer) when it ran on X11; that
lookup and its headers were taken out here. Since Plasma 6.6 upstream has no
X11 code in the page, so nothing is left to change: this only checks that."""
import pathlib
import sys

ds = pathlib.Path(sys.argv[1])
t = (ds / "kcms/access/kcmaccess.cpp").read_text()
for x11 in ("X11/", "QX11Info", "qtx11extras_p.h"):
    if x11 in t:
        sys.exit(f"desktopkcms/patch.py: kcms/access/kcmaccess.cpp uses {x11} again")
