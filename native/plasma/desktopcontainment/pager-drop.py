#!/usr/bin/env python3
"""The desktop's side of the Widget Pager (org.deskdroid.widgetpager): a
widget already on the desktop, dragged onto a pager in edit mode, moves into
it as a page.

Plasma's desktop only hands a dragged widget over to another containment when
that containment has a window of its own (a panel); the pager is a containment
inside the desktop (CustomEmbedded), so the desktop keeps the widget. Here the
desktop looks for a pager under the dragged widget's centre, lights it up
(its dropHighlight), and on release gives the widget to it (its adopt()).

pager-drop.py <org.kde.desktopcontainment package dir>"""
import pathlib
import sys

p = pathlib.Path(sys.argv[1]) / "contents" / "ui" / "main.qml"
t = p.read_text()


def edit(old, new):
    global t
    if t.count(old) != 1:
        sys.exit(f"pager-drop.py: main.qml changed near {old[:60]!r}")
    t = t.replace(old, new)


edit("""    property int handleDelay: 800
    property real haloOpacity: 0.5
""", """    property int handleDelay: 800
    property real haloOpacity: 0.5

    // DeskDroid: dragging a desktop widget onto a Widget Pager puts it in
    // the pager (desktopcontainment/pager-drop.py).
    property Item ddPagerTarget: null
    function ddPagerAt(pos) {
        const applets = Plasmoid.applets;
        for (let i = 0; i < applets.length; i++) {
            if (applets[i].pluginName !== "org.deskdroid.widgetpager") continue;
            const item = root.itemFor(applets[i]);
            if (!item || !item.visible || typeof item.adopt !== "function") continue;
            const p = item.mapFromItem(root, pos.x, pos.y);
            if (p.x >= 0 && p.y >= 0 && p.x < item.width && p.y < item.height) return item;
        }
        return null;
    }
    function ddPagerHover(container, center) {
        let target = null;
        const applet = container.applet ? container.applet.plasmoid : null;
        if (applet && applet.pluginName !== "org.deskdroid.widgetpager") {
            target = ddPagerAt(container.mapToItem(root, center.x, center.y));
        }
        if (target === ddPagerTarget) return;
        if (ddPagerTarget) ddPagerTarget.dropHighlight = false;
        ddPagerTarget = target;
        if (target) target.dropHighlight = true;
    }
    function ddPagerDrop(container) {
        const target = ddPagerTarget;
        if (!target) return;
        target.dropHighlight = false;
        ddPagerTarget = null;
        const item = container.applet;
        if (!item || !item.plasmoid) return;
        const applet = item.plasmoid;
        // Once the release is over and the layout has placed the widget.
        Qt.callLater(() => target.adopt(applet, item));
    }
""")
edit("""                onUserDrag: (newPosition, dragCenter) => {
""", """                // DeskDroid: released over a Widget Pager.
                onDragActiveChanged: if (!dragActive) root.ddPagerDrop(appletContainer)

                onUserDrag: (newPosition, dragCenter) => {
                    root.ddPagerHover(appletContainer, dragCenter);
""")
p.write_text(t)
