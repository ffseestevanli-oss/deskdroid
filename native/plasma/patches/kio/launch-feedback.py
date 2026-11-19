#!/usr/bin/env python3
"""Launch feedback (KDE's bouncing app icon) for every program KDE starts.

On Linux, KIO's KProcessRunner asks KWin for an xdg-activation token as it
starts a program, and KWin bounces the app's icon until the program's window
shows. Here no launch ever asked for one (build 1129's log: KWin got tokens
for Plasma's own popups, never for Dolphin, Konsole, Firefox...), so there
was no feedback. KProcessRunner now also tells KWin directly, over D-Bus
(Launch on org.deskdroid.LaunchFeedback, a D-Bus name KWin owns:
kwin-nativedesk/startup-feedback.py adds), and says in the log what it did
about the token, so the next log shows why that part stays silent.
"""
import sys

p = sys.argv[1] + "/src/gui/kprocessrunner.cpp"
t = open(p).read()


def edit(old, new):
    global t
    if t.count(old) != 1:
        sys.exit(f"launch-feedback.py: expected one '{old.strip()[:70]}'")
    t = t.replace(old, new)


edit("#include <QDBusReply>\n", "#include <QDBusReply>\n#include <QDBusMessage> // DeskDroid\n")

edit("#if HAVE_WAYLAND\n    if (KWindowSystem::isPlatformWayland()) {\n",
     "    { // DeskDroid: the launch feedback, straight from KWin (launch-feedback.py)\n"
     "        const QString app = resolveServiceAlias();\n"
     "        qInfo(\"launch feedback: starting '%s' (%s, startup id '%s', %s)\", qPrintable(app),\n"
     "              KWindowSystem::isPlatformWayland() ? \"wayland\" : qPrintable(QGuiApplication::platformName()), asn.constData(),\n"
     "              qGuiApp && (qGuiApp->focusWindow() || !qGuiApp->allWindows().isEmpty()) ? \"has a window for a token\" : \"no window for a token\");\n"
     "#ifdef WITH_QTDBUS\n"
     "        if (!app.isEmpty()) {\n"
     "            QDBusMessage launch = QDBusMessage::createMethodCall(QStringLiteral(\"org.deskdroid.LaunchFeedback\"), QStringLiteral(\"/org/deskdroid/LaunchFeedback\"),\n"
     "                                                                 QStringLiteral(\"org.deskdroid.LaunchFeedback\"), QStringLiteral(\"Launch\"));\n"
     "            launch << app;\n"
     "            QDBusConnection::sessionBus().asyncCall(launch);\n"
     "        }\n"
     "#endif\n"
     "    }\n"
     "#if HAVE_WAYLAND\n    if (KWindowSystem::isPlatformWayland()) {\n")

edit("                        if (tokenSerial == launchedSerial) {\n",
     "                        if (tokenSerial == launchedSerial) {\n"
     "                            qInfo(\"launch feedback: token '%s'\", qPrintable(token)); // DeskDroid\n")

open(p, "w").write(t)
