#!/usr/bin/env python3
"""The desktop's selection box (rubber band) only follows a held button.

Plasma's FolderView starts a selection box from a press it remembers
(pressX) and draws it on every pointer move, hover moves included. A press
whose release never reached it (a touch the phone took back for a hold, a
switch between Touchpad and Direct touch mid-press, a release that went to
another window) left that press remembered: the box then drew with no button
held, and a real press only got it back in step for a moment, so it looked
inverted. Here a move with no button held drops any remembered press and
any box, so the desktop is back in step at the first hover move.

marquee-reset.py <org.kde.desktopcontainment package dir>"""
import pathlib
import sys

p = pathlib.Path(sys.argv[1]) / "contents" / "ui" / "FolderView.qml"
t = p.read_text()


def edit(old, new):
    global t
    if t.count(old) != 1:
        sys.exit(f"marquee-reset.py: FolderView.qml changed near {old[:60]!r}")
    t = t.replace(old, new)


edit("""        onPositionChanged: mouse => {
            gridView.ctrlPressed = (mouse.modifiers & Qt.ControlModifier);
            gridView.shiftPressed = (mouse.modifiers & Qt.ShiftModifier);
""", """        onPositionChanged: mouse => {
            gridView.ctrlPressed = (mouse.modifiers & Qt.ControlModifier);
            gridView.shiftPressed = (mouse.modifiers & Qt.ShiftModifier);

            // DeskDroid: no button held, so no press is going on: a remembered
            // one lost its release, and the selection box goes with it.
            if (mouse.buttons === Qt.NoButton && (pressX !== -1 || main.rubberBand)) {
                pressCanceled();
            }
""")
p.write_text(t)
