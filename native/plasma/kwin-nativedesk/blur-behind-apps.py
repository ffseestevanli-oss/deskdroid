#!/usr/bin/env python3
"""DeskDroid's change to KWin's Blur effect: blur behind the see-through parts
of apps that don't ask for it.

A Wayland app asks KWin for blur behind its window with a protocol
(org_kde_kwin_blur, ext-background-effect); Qt and KDE apps do, Firefox
doesn't yet (Mozilla bug 1893890). Etherium's tab strip is see-through so it
carries on the DD Party Glass title bar's frosted glass (native/firefox/
etherium: widget.transparent-windows and userChrome.css), and without blur
the desktop would show through it sharp.

For the apps named in [Effect-blur] BlurBehindApps (kwinrc; Etherium,
app_id "firefox", by default), KWin blurs behind every part of the window
that the app doesn't mark opaque. Firefox marks everything solid as opaque
(the address bar, bookmarks, the page), so the blur is only drawn under the
tab strip, and follows it as the window's layout changes.
"""
import pathlib
import sys

kwin = pathlib.Path(sys.argv[1])
blur = kwin / "src/plugins/blur"


def edit(path, old, new):
    p = blur / path
    s = p.read_text()
    if s.count(old) != 1:
        sys.exit(f"blur-behind-apps.py: expected one '{old.strip()[:70]}' in {path}")
    p.write_text(s.replace(old, new))


edit("blur.cpp", "#include <cmath> // for ceil()\n", "#include <algorithm> // DeskDroid: std::any_of\n#include <cmath> // for ceil()\n")

edit("blur.kcfg",
     '        <entry name="Saturation" type="Int">\n'
     '            <default>150</default>\n'
     '        </entry>\n',
     '        <entry name="Saturation" type="Int">\n'
     '            <default>150</default>\n'
     '        </entry>\n'
     '        <!-- DeskDroid: apps blurred behind whatever they leave see-through -->\n'
     '        <entry name="BlurBehindApps" type="StringList">\n'
     '            <default>firefox,etherium</default>\n'
     '        </entry>\n')

# The see-through part of a listed app's window: all of it but what the app
# marks opaque, in the surface's own coordinates, as a blur region is.
edit("blur.cpp",
     "    if (auto internal = w->internalWindow()) {\n"
     "        const auto property = internal->property(\"kwin_blur\");\n",
     "    // DeskDroid: apps that are see-through but don't ask for blur.\n"
     "    if (!content.has_value()) {\n"
     "        if (SurfaceInterface *surface = w->surface()) {\n"
     "            const QStringList apps = BlurConfig::blurBehindApps();\n"
     "            const QStringList names = w->windowClass().split(QLatin1Char(' '), Qt::SkipEmptyParts);\n"
     "            const bool listed = std::any_of(names.cbegin(), names.cend(), [&apps](const QString &name) {\n"
     "                return std::any_of(apps.cbegin(), apps.cend(), [&name](const QString &app) {\n"
     "                    const QString a = app.trimmed();\n"
     "                    return !a.isEmpty() && (name.compare(a, Qt::CaseInsensitive) == 0\n"
     "                                            || name.startsWith(a + QLatin1Char('-'), Qt::CaseInsensitive));\n"
     "                });\n"
     "            });\n"
     "            if (listed) {\n"
     "                const RegionF clear = RegionF(RectF(QPointF(0, 0), surface->size())).subtracted(surface->opaque());\n"
     "                if (!clear.isEmpty()) { // an empty region would mean the whole window\n"
     "                    content = clear;\n"
     "                }\n"
     "            }\n"
     "        }\n"
     "    }\n"
     "\n"
     "    if (auto internal = w->internalWindow()) {\n"
     "        const auto property = internal->property(\"kwin_blur\");\n")

# Follow the app's opaque region: it changes with the window's size and its
# toolbars, and it comes after the app_id, which a Wayland app may set late.
edit("blur.cpp",
     "        windowBlurChangedConnections[w] = connect(surf, &SurfaceInterface::blurChanged, this, [this, w]() {\n"
     "            if (w) {\n"
     "                updateBlurRegion(w);\n"
     "            }\n"
     "        });\n",
     "        windowBlurChangedConnections[w] = connect(surf, &SurfaceInterface::blurChanged, this, [this, w]() {\n"
     "            if (w) {\n"
     "                updateBlurRegion(w);\n"
     "            }\n"
     "        });\n"
     "        // DeskDroid: BlurBehindApps (w as the context: gone with the window).\n"
     "        connect(surf, &SurfaceInterface::opaqueChanged, w, [this, w]() {\n"
     "            updateBlurRegion(w);\n"
     "        });\n"
     )
