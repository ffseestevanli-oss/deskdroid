#!/usr/bin/env python3
"""DeskDroid: DD Party's window titles in Orbitron, 7 pt bold, as on desktops.
KWin here has no KDE platform theme, so Aurorae's title font (options.titleFont,
Qt's default font) never follows kdeglobals' activeFont: with a DD Party
theme (DDParty, DDPartyGlass) the caption asks for Orbitron by name instead
(shipped in the desktop's data, share/fonts, which fonts.conf lists).
Usage: dd-party-title-font.py <aurorae source folder>"""
import os, sys

# Plasma 6.6 on: the QML Aurorae is in v1/ (before: src/).
p = next(f for f in (sys.argv[1] + "/v1/qml/aurorae.qml", sys.argv[1] + "/src/qml/aurorae.qml") if os.path.exists(f))
s = open(p).read()
a = "        font: options.titleFont\n"
assert s.count(a) == 1, a
s = s.replace(a, '        font: auroraeTheme.themeName.indexOf("DDParty") === 0\n'
                 '            ? Qt.font({ family: "Orbitron", pointSize: 7, weight: Font.Bold })\n'
                 '            : options.titleFont\n')
open(p, "w").write(s)
