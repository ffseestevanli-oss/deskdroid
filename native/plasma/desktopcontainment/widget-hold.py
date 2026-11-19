#!/usr/bin/env python3
"""Desktop widgets move only in edit mode: a press and hold on a widget no
longer picks it up (or puts the desktop in edit mode), which a touch that
rests too long, or scrolls slowly, did by accident.

Plasma's desktop picks a widget up after a press and hold
(editModeCondition AfterPressAndHold, for the layout and each widget's
container). Manual leaves it to edit mode, which the desktop's menu, the
toolbox and System Settings turn on and the app drawer (and Back) turn off.

widget-hold.py <org.kde.desktopcontainment package dir>"""
import pathlib
import sys

p = pathlib.Path(sys.argv[1]) / "contents" / "ui" / "main.qml"
t = p.read_text()


def edit(old, new):
    global t
    if t.count(old) != 1:
        sys.exit(f"widget-hold.py: main.qml changed near {old[:60]!r}")
    t = t.replace(old, new)


edit("""                    : ContainmentLayoutManager.AppletsLayout.AfterPressAndHold
""", """                    : ContainmentLayoutManager.AppletsLayout.Manual // DeskDroid: widgets move in edit mode only (widget-hold.py)
""")
edit("""                    : ContainmentLayoutManager.ItemContainer.AfterPressAndHold
""", """                    : ContainmentLayoutManager.ItemContainer.Manual // DeskDroid: widgets move in edit mode only (widget-hold.py)
""")
p.write_text(t)
