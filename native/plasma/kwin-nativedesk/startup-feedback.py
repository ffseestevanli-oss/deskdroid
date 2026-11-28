#!/usr/bin/env python3
"""DeskDroid's change to KWin's launch feedback (the Startup Feedback effect):
the app's icon bouncing next to the pointer while a program starts.

Plasma asks KWin for an activation token as it starts a program (KIO's
KProcessRunner, xdg-activation-v1), and KWin hands the token's start to the
effect. Upstream the effect gives up when the pointer is hidden, which KWin
does as soon as a finger touches the screen: in Direct touch, on the phone
or a monitor, there was no feedback at all. Here, with the pointer hidden,
the icon bounces just above where the finger last landed (the tap that
started the program), twice the pointer size so it shows beside a finger,
and it stays inside the screen. With a mouse or the touchpad it's KDE's
usual bouncing icon at the pointer.
"""
import pathlib
import sys

kwin = pathlib.Path(sys.argv[1])
p = kwin / "src/plugins/startupfeedback/startupfeedback.cpp"
s = p.read_text()


def edit(old, new):
    global s
    if s.count(old) != 1:
        sys.exit(f"startup-feedback.py: expected one '{old.strip()[:70]}'")
    s = s.replace(old, new)


edit('#include "effect/effecthandler.h"\n',
     '#include "effect/effecthandler.h"\n'
     '#include "input.h" // DeskDroid: where the finger landed\n'
     '#include "touch_input.h"\n')

# Where the icon goes with the pointer hidden (touch), taken as the startup
# begins: the last touch point, else the middle of the active screen.
edit("static const int s_startupDefaultTimeout = 5;\n",
     "static const int s_startupDefaultTimeout = 5;\n"
     "\n"
     "// DeskDroid: feedback for touch, where the pointer is hidden.\n"
     "static bool s_touchFeedback = false;\n"
     "static QPointF s_touchAnchor;\n"
     "static QPointF touchAnchor()\n"
     "{\n"
     "    if (input() && input()->touch()) {\n"
     "        const QPointF pos = input()->touch()->position();\n"
     "        if (!pos.isNull() && effects->screenAt(pos.toPoint())) {\n"
     "            return pos;\n"
     "        }\n"
     "    }\n"
     "    const LogicalOutput *screen = effects->activeScreen();\n"
     "    return screen ? QPointF(screen->geometry().center()) : QPointF();\n"
     "}\n")

# Don't stop the feedback when the pointer hides (a finger touched).
edit("    if (m_active && effects->isCursorHidden()) {\n        stop();\n    }\n",
     "    if (m_active && effects->isCursorHidden() != s_touchFeedback) {\n"
     "        // DeskDroid: switched between touch and pointer: start again in the\n"
     "        // other style, after this frame (start() makes new textures).\n"
     "        s_touchFeedback = effects->isCursorHidden();\n"
     "        QTimer::singleShot(0, this, [this] {\n"
     "            if (m_active && m_startups.contains(m_currentStartup)) {\n"
     "                start(m_startups[m_currentStartup]);\n"
     "            }\n"
     "        });\n"
     "    }\n")

# A new startup with the pointer hidden still gets feedback.
edit("    if (Cursors::self()->isCursorHidden()) {\n        return;\n    }\n\n"
     "    const Cursor *mouse = Cursors::self()->mouse();\n"
     "    if (mouse->source() && mouse->source()->isBlank()) {\n",
     "    const Cursor *mouse = Cursors::self()->mouse();\n"
     "    if (!Cursors::self()->isCursorHidden() && mouse->source() && mouse->source()->isBlank()) { // DeskDroid: hidden is touch\n")

edit("    if (m_type == NoFeedback || m_splashVisible || effects->isCursorHidden()) {\n        return;\n    }\n\n"
     "    const LogicalOutput *output = effects->screenAt(effects->cursorPos().toPoint());\n",
     "    if (m_type == NoFeedback || m_splashVisible) {\n        return;\n    }\n"
     "    // DeskDroid: with the pointer hidden, at the finger instead.\n"
     "    s_touchFeedback = effects->isCursorHidden();\n"
     "    if (s_touchFeedback) {\n"
     "        s_touchAnchor = touchAnchor();\n"
     "    }\n"
     "    const LogicalOutput *output = effects->screenAt(s_touchFeedback ? s_touchAnchor.toPoint() : effects->cursorPos().toPoint());\n")

# Twice the size for a finger.
edit("    int iconSize = m_cursorSize / 1.5;\n",
     "    int iconSize = m_cursorSize / 1.5;\n"
     "    if (s_touchFeedback) {\n"
     "        iconSize *= 2; // DeskDroid: beside a finger\n"
     "    }\n")

# The icon's place: centred just above the finger, inside its screen.
edit("    const QPoint cursorPos = effects->cursorPos().toPoint() + QPoint(xDiff, yDiff + yOffset);\n",
     "    QPoint cursorPos = effects->cursorPos().toPoint() + QPoint(xDiff, yDiff + yOffset);\n"
     "    if (s_touchFeedback) { // DeskDroid\n"
     "        const QSize size = feedbackIconSize();\n"
     "        const int gap = qRound(20 * m_bounceSizesRatio); // clear of the fingertip\n"
     "        const int margin = qRound(15 * m_bounceSizesRatio); // room for the bounce\n"
     "        QPoint anchor = s_touchAnchor.toPoint() - QPoint(size.width() / 2, size.height() + gap);\n"
     "        if (const LogicalOutput *screen = effects->screenAt(s_touchAnchor.toPoint())) {\n"
     "            const QRect area = screen->geometry();\n"
     "            if (anchor.y() < area.top() + margin) {\n"
     "                anchor.setY(s_touchAnchor.toPoint().y() + gap); // a tap at the top: below the finger\n"
     "            }\n"
     "            anchor.setX(std::clamp(anchor.x(), area.left(), std::max(area.left(), area.right() - size.width())));\n"
     "            anchor.setY(std::clamp(anchor.y(), area.top() + margin, std::max(area.top() + margin, area.bottom() - size.height() - margin)));\n"
     "        }\n"
     "        cursorPos = anchor + QPoint(0, yOffset);\n"
     "    }\n")

# Say in the log when a startup arrives and why it shows nothing, if so.
edit("void StartupFeedbackEffect::gotNewStartup(const QString &id, const QIcon &icon)\n{\n",
     "void StartupFeedbackEffect::gotNewStartup(const QString &id, const QIcon &icon)\n{\n"
     "    qInfo(\"launch feedback: %s starting (%s, pointer %s, type %d%s)\", qPrintable(id), qPrintable(icon.name()),\n"
     "          Cursors::self()->isCursorHidden() ? \"hidden: touch\" : \"shown\", int(m_type), m_splashVisible ? \", splash up: waiting\" : \"\"); // DeskDroid\n")

if "#include <algorithm>" not in s:
    s = s.replace("#include <QApplication>\n", "#include <QApplication>\n#include <algorithm>\n", 1)
    assert "#include <algorithm>" in s
p.write_text(s)

# ---- the launch token -------------------------------------------------------
# Plasma asks for an activation token as it starts a program, and KWin only
# starts the feedback for a token it grants. It grants one to a client that
# may use Plasma's window management (plasmashell), else only to the active
# window. KWin tells by the interfaces it let the client bind; add-to-kwin.py
# lets plasmashell bind them by its command line instead, which never records
# them, so plasmashell counted as unprivileged: a launch from the panel, the
# task manager or a menu that had already closed got "not-granted-666" and no
# feedback. plasmashell counts as privileged here too, by the same test.
p = kwin / "src/xdgactivationv1.cpp"
s = p.read_text()
edit("#include <KDesktopFile>\n", "#include <KDesktopFile>\n#include <QFile>\n"
     "#include <QDBusConnection> // DeskDroid: org.deskdroid.LaunchFeedback\n#include <QDBusMessage>\n#include <QDBusVirtualObject>\n#include <QTimer>\n")

# ---- launches KIO reports over D-Bus ----------------------------------------
# No launch in build 1129 asked for a token (only Plasma's popups did), so KIO
# (patches/kio/launch-feedback.py) also says "starting <app>" straight to KWin:
# Launch(appId) on org.deskdroid.LaunchFeedback, /org/deskdroid/LaunchFeedback.
# The icon bounces until the next app window opens (or the effect's timeout).
DBUS_CLASS = r"""
// DeskDroid: launch feedback for launches KIO reports over D-Bus.
class DeskDroidLaunchFeedback : public QDBusVirtualObject
{
public:
    explicit DeskDroidLaunchFeedback(QObject *parent)
        : QDBusVirtualObject(parent)
    {
        connect(Workspace::self(), &Workspace::windowAdded, this, [this](Window *window) {
            windowShown(window);
        });
    }
    QString introspect(const QString &) const override
    {
        return QStringLiteral("<interface name=\"org.deskdroid.LaunchFeedback\"><method name=\"Launch\"><arg name=\"appId\" type=\"s\" direction=\"in\"/></method></interface>");
    }
    bool handleMessage(const QDBusMessage &message, const QDBusConnection &connection) override
    {
        if (message.interface() != QLatin1String("org.deskdroid.LaunchFeedback") || message.member() != QLatin1String("Launch")
            || message.arguments().size() != 1) {
            return false;
        }
        launch(message.arguments().constFirst().toString());
        connection.send(message.createReply());
        return true;
    }

private:
    void launch(QString appId)
    {
        if (appId.endsWith(QLatin1String(".desktop"))) {
            appId.chop(8);
        }
        if (appId.isEmpty() || !effects) {
            return;
        }
        QIcon icon = QIcon::fromTheme(QStringLiteral("system-run"));
        bool notify = true;
        const QString desktopFilePath = Window::findDesktopFile(appId);
        if (!desktopFilePath.isEmpty()) {
            KDesktopFile df(desktopFilePath);
            const auto desktop = df.desktopGroup();
            notify = desktop.readEntry("X-KDE-StartupNotify", desktop.readEntry("StartupNotify", true));
            icon = QIcon::fromTheme(df.readIcon(), icon);
        }
        qInfo("launch feedback: KIO starts '%s', desktop file %s, %s", qPrintable(appId),
              desktopFilePath.isEmpty() ? "not found" : qPrintable(desktopFilePath),
              desktopFilePath.isEmpty() ? "not an app: no feedback" : notify ? "bouncing" : "StartupNotify=false: no feedback");
        // Only apps, as KWin does for tokens: a command a widget runs every
        // so often has no desktop file and bounced a bare system-run icon.
        if (!notify || desktopFilePath.isEmpty()) {
            return;
        }
        const QString id = QStringLiteral("deskdroid-launch-%1").arg(++m_next);
        m_startups.insert(id, appId);
        Q_EMIT effects->startupAdded(id, icon);
        // Programs that never open a window (or open one another way): the
        // effect stops by itself; forget it here too.
        QTimer::singleShot(std::chrono::seconds(30), this, [this, id] {
            finish(id);
        });
    }
    void windowShown(Window *window)
    {
        if (m_startups.isEmpty() || !window || window->isDesktop() || window->isDock() || window->isPopupWindow()
            || !(window->isNormalWindow() || window->isDialog())
            || window->resourceClass().contains(QLatin1String("plasmashell"))) {
            return;
        }
        qInfo("launch feedback: %s opened a window, stopping", qPrintable(window->desktopFileName().isEmpty() ? window->resourceClass() : window->desktopFileName()));
        const auto ids = m_startups.keys();
        for (const QString &id : ids) {
            finish(id);
        }
    }
    void finish(const QString &id)
    {
        if (m_startups.remove(id) && effects) {
            Q_EMIT effects->startupRemoved(id);
        }
    }
    QHash<QString, QString> m_startups;
    int m_next = 0;
};
"""
edit("static bool isPrivilegedInWindowManagement(const ClientConnection *client)\n",
     DBUS_CLASS + "\nstatic bool isPrivilegedInWindowManagement(const ClientConnection *client)\n")
edit("    : QObject(parent)\n{\n    connect(Workspace::self(), &Workspace::windowActivated,",
     "    : QObject(parent)\n{\n"
     "    { // DeskDroid: launches KIO reports (DeskDroidLaunchFeedback)\n"
     "        QDBusConnection bus = QDBusConnection::sessionBus();\n"
     "        const bool path = bus.registerVirtualObject(QStringLiteral(\"/org/deskdroid/LaunchFeedback\"), new DeskDroidLaunchFeedback(this));\n"
     "        const bool name = bus.registerService(QStringLiteral(\"org.deskdroid.LaunchFeedback\"));\n"
     "        qInfo(\"launch feedback: D-Bus %s\", path && name ? \"ready\" : qPrintable(bus.lastError().message()));\n"
     "    }\n"
     "    connect(Workspace::self(), &Workspace::windowActivated,")
edit("    auto requestedInterfaces = client->property(\"requestedInterfaces\").toStringList();\n",
     "    { // DeskDroid: plasmashell, as add-to-kwin.py tells it\n"
     "        QFile cmdline(QStringLiteral(\"/proc/%1/cmdline\").arg(client->processId()));\n"
     "        if (cmdline.open(QIODevice::ReadOnly) && cmdline.readAll().split('\\0').contains(QByteArrayLiteral(\"libplasmashell.so\"))) {\n"
     "            return true;\n"
     "        }\n"
     "    }\n"
     "    auto requestedInterfaces = client->property(\"requestedInterfaces\").toStringList();\n")
edit("            qCDebug(KWIN_CORE) << \"Cannot grant a token to\" << window;\n",
     "            qInfo(\"launch feedback: no token for %s (pid %d): not the active window\", qPrintable(appId), surface && surface->client() ? int(surface->client()->processId()) : -1); // DeskDroid\n")
# Each token in the log: for which app, and whether it shows feedback.
edit("    if (showNotify) {\n        Q_EMIT effects->startupAdded(newToken, icon);\n    }\n",
     "    qInfo(\"launch feedback: token %s for '%s'%s, desktop file %s, %s\", qPrintable(newToken), qPrintable(appId), isPrivileged ? \" (plasmashell)\" : \"\",\n"
     "          qPrintable(Window::findDesktopFile(appId).isEmpty() ? QStringLiteral(\"not found\") : Window::findDesktopFile(appId)),\n"
     "          showNotify ? \"feedback on\" : \"no feedback\"); // DeskDroid\n"
     "    if (showNotify) {\n        Q_EMIT effects->startupAdded(newToken, icon);\n    }\n")
p.write_text(s)
