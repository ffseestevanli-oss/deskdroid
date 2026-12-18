#!/usr/bin/env python3
"""DeskDroid: the first window opened after Plasma starts got an Aurorae title
bar with its text and icon but no frame and no buttons (every later window
was fine, and maximising didn't help): the theme's SVGs weren't drawn for the
first decoration. Each decoration and button now loads its SVG again shortly
after it's made, as a later window's does, so the first one draws too.

The reload goes straight to the same file under another spelling of its path
(".../DDPartyGlass/./decoration.svg"), which KSvg loads afresh. Clearing the
path first, as this did before, left every window's title bar without its
frame and buttons for a frame or two after it opened: a flicker.
Usage: reload-first-svgs.py <aurorae source folder>"""
import sys

src = sys.argv[1] + "/src/qml/"


def patch(name, anchor, svg_id, binding):
    p = src + name
    s = open(p).read()
    assert anchor in s, (name, anchor)
    timer = f'''
    // DeskDroid: load the SVG again once things are up (the first title bar
    // after Plasma starts drew nothing from it).
    Timer {{
        interval: 1500
        running: true
        onTriggered: {{
            {svg_id}.imagePath = Qt.binding(function() {{
                const p = {binding};
                return p.indexOf("/./") >= 0 ? p : p.replace(/\\/([^\\/]*)$/, "/./$1");
            }});
        }}
    }}
'''
    s = s.replace(anchor, anchor + timer, 1)
    open(p, "w").write(s)


patch("aurorae.qml", "        imagePath: auroraeTheme.decorationPath\n    }\n", "backgroundSvg", "auroraeTheme.decorationPath")
patch("AuroraeButton.qml", "        imagePath: pathForButton()\n    }\n", "buttonSvg", "pathForButton()")
