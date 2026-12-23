#!/usr/bin/env python3
"""Plasma's desktop shell package (plasma-desktop's desktoppackage) parts
for DeskDroid's shell: the desktop and panel views with edit mode, the
panel and widget settings, and the Add Widgets sidebar. DeskDroid's own
shell files (layout, defaults, metadata) are laid over these.

The activity switcher is left out (Plasma's activities QML needs Boost,
which isn't built yet).

shell-from-desktop.py <plasma-desktop source dir> <shell package dir>"""
import pathlib
import shutil
import sys

src = pathlib.Path(sys.argv[1]) / "desktoppackage" / "contents"
out = pathlib.Path(sys.argv[2]) / "contents"

# Plasma 6.8: the logout screen is the shell package's (logout/), not the look-and-feel's.
for d in ("configuration", "explorer", "applet", "logout"):
    shutil.rmtree(out / d, ignore_errors=True)
    shutil.copytree(src / d, out / d)
(out / "views").mkdir(parents=True, exist_ok=True)
for f in ("Desktop.qml", "DesktopEditMode.qml", "Panel.qml", "PreviewBanner.qml"):
    shutil.copy(src / "views" / f, out / "views" / f)

p = out / "views" / "Desktop.qml"
t = p.read_text()


def cut(old, new=""):
    global t
    if old not in t:
        sys.exit(f"shell-from-desktop.py: Desktop.qml changed near {old[:60]!r}")
    t = t.replace(old, new, 1)


cut("import org.kde.plasma.activityswitcher as ActivitySwitcher\n")
cut('import "../activitymanager"\n')
start = t.index("    Connections {\n        target: ActivitySwitcher.Backend")
end = t.index("    function toggleWidgetExplorer")
t = t[:start] + t[end:]
cut("                ActivitySwitcher.Backend.shouldShowSwitcher = false;\n")
cut("item.showSwitcherOnly = ActivitySwitcher.Backend.shouldShowSwitcher;", "item.showSwitcherOnly = false;")
cut("item => !ActivitySwitcher.Backend.shouldShowSwitcher && !item.showingDialog,", "item => !item.showingDialog,")
if "ActivitySwitcher" in t:
    sys.exit("shell-from-desktop.py: Desktop.qml still uses ActivitySwitcher")
p.write_text(t)

# Edit mode draws the shrunken desktop (wallpaper included) through
# MultiEffect, a shader: plasmashell here draws with Qt Quick's software
# renderer, which has no shaders, so the desktop went blank in edit mode.
# A plain copy of the desktop (ShaderEffectSource, which the software
# renderer has) stands in: no blur behind, square corners.
p = out / "views" / "DesktopEditMode.qml"
t = p.read_text()
old_bg = """    MultiEffect {
        source: containment
        anchors.fill: parent
        blurEnabled: true
        blurMax: 64
        blur: 1.0
    }"""
new_bg = """    ShaderEffectSource { // DeskDroid: no shaders in the software renderer
        sourceItem: containment
        anchors.fill: parent
    }"""
fg_start = """        MultiEffect {
            anchors.fill: parent
            source: containment
"""
new_fg = """        ShaderEffectSource { // DeskDroid: no shaders in the software renderer
            anchors.fill: parent
            sourceItem: containment
            smooth: true
        }"""
if t.count(old_bg) != 1 or t.count(fg_start) != 1:
    sys.exit("shell-from-desktop.py: DesktopEditMode.qml changed near its MultiEffect")
t = t.replace(old_bg, new_bg)
# The foreground one, up to its closing brace (Plasma 6.6 names its sizes editModeItem.*).
i = t.index(fg_start)
j = t.index("\n        }\n", i) + len("\n        }")
t = t[:i] + new_fg + t[j:]
assert "MultiEffect" not in t
p.write_text(t)


# KDE's logout screen is DeskDroid's Session screen (Plasma 6.8 moved it into
# the shell package): Restart Desktop, End Session ("Log Out"; not as the home
# app, which can only restart), Lock Private Profile while the Private Space
# is unlocked, Cancel. deskdroidHome and deskdroidPrivate come from the greeter
# (plasmashell/add-to-workspace.py); no power options, the phone has those.
def edit_file(path, pairs):
    t = path.read_text()
    for old, new in pairs:
        if t.count(old) != 1:
            sys.exit(f"shell-from-desktop.py: {path.name} changed near {old.strip()[:60]!r}")
        t = t.replace(old, new)
    path.write_text(t)


edit_file(out / "logout" / "LogoutControls.qml", [
    ('                text: controls.showAllOptions ? i18nd("plasma_shell_org.kde.plasma.desktop", "&Log Out")\n'
     '                                          : i18nd("plasma_shell_org.kde.plasma.desktop", "&Log Out Now")\n',
     '                text: "End Session" // DeskDroid\n'),
    ("                visible: canLogout && (sdtype === ShutdownType.ShutdownTypeNone || controls.showAllOptions)\n",
     "                visible: canLogout && !deskdroidHome // DeskDroid\n"),
    ("            LogoutButton {\n                id: logoutButton\n",
     "            LogoutButton { // DeskDroid\n"
     "                id: restartDesktopButton\n"
     "                icon.name: \"system-reboot\"\n"
     "                text: \"Restart Desktop\"\n"
     "                onClicked: controls.hostRoot.rebootRequested()\n"
     "                focus: deskdroidHome\n"
     "            }\n"
     "            LogoutButton {\n                id: logoutButton\n"),
    ("            LogoutButton {\n                id: cancelButton\n",
     "            LogoutButton { // DeskDroid: the Private Space's apps keep memory\n"
     "                id: lockPrivateButton\n"
     "                icon.name: \"object-locked\"\n"
     "                text: \"Lock Private Profile\"\n"
     "                onClicked: controls.hostRoot.lockScreenRequested()\n"
     "                visible: deskdroidPrivate\n"
     "            }\n"
     "            LogoutButton {\n                id: cancelButton\n"),
    # No "Logging out in 30 seconds" line: the screen waits for a button.
    ("            opacity: controls.hostRoot.countingDown ? 1 : 0\n",
     "            visible: false // DeskDroid: no countdown\n            opacity: controls.hostRoot.countingDown ? 1 : 0\n"),
])
edit_file(out / "logout" / "Logout.qml", [
    ("        running: !showAllOptions\n", "        running: false // DeskDroid: no countdown\n"),
])
