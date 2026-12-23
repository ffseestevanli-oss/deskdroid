// DeskDroid's Steam Installation Assistant: sets up Steam (FEX-Emu, its x86
// system, Valve's bootstrap) with a guide instead of a terminal, then stays as
// the place to look after Steam, FEX-Emu and Proton. Kirigami, in DeskDroid's
// party look (qml/Party.qml). Built as a library QtHost starts, like the
// desktop's other apps (bin/steam-assistant, native/nativedesk/qtapp.sh).
#include "backend.h"

#include <QApplication>
#include <QDir>
#include <QElapsedTimer>
#include <QFile>
#include <QFontDatabase>
#include <QIcon>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QTimer>
#include <QUrl>
#include <QtQml>

// steam-assistant --splash FILE: the window deskdroid-steam shows from the
// tap on Steam until Steam's first window (qml/Splash.qml). FILE's last line
// is what it says; a line "done" or "failed ..." closes it, and so do FILE
// going away and five minutes, so a launcher that died never leaves it up.
static int splashMain(QApplication &app, const QString &statusFile)
{
    QApplication::setApplicationDisplayName(QStringLiteral("Starting Steam"));
    QQmlApplicationEngine engine;
    // Steam's own icon, which steam-x86.sh keeps from Valve's package.
    const QString steamIcon = QDir::homePath() + QStringLiteral("/.local/share/icons/hicolor/256x256/apps/steam.png");
    engine.rootContext()->setContextProperty(QStringLiteral("splashIcon"),
        QFile::exists(steamIcon) ? QUrl::fromLocalFile(steamIcon) : QUrl(QStringLiteral("qrc:/icon.svg")));
    engine.load(QUrl(QStringLiteral("qrc:/qml/Splash.qml")));
    if (engine.rootObjects().isEmpty())
        return 1;
    QObject *root = engine.rootObjects().constFirst();
    QElapsedTimer age;
    age.start();
    QTimer poll;
    QObject::connect(&poll, &QTimer::timeout, &app, [&] {
        QFile f(statusFile);
        if (!f.open(QIODevice::ReadOnly)) {
            if (age.elapsed() > 5000)
                app.quit();
            return;
        }
        const QStringList lines = QString::fromUtf8(f.readAll()).split(QLatin1Char('\n'), Qt::SkipEmptyParts);
        for (const QString &l : lines) {
            const QString t = l.trimmed();
            if (t == QLatin1String("done") || t.startsWith(QLatin1String("failed"))) {
                app.quit();
                return;
            }
        }
        if (age.elapsed() > 5 * 60 * 1000) {
            app.quit();
            return;
        }
        if (!lines.isEmpty())
            root->setProperty("status", lines.constLast().trimmed());
        root->setProperty("seconds", int(age.elapsed() / 1000));
    });
    poll.start(300);
    return app.exec();
}

static int assistantMain(int argc, char **argv)
{
    QApplication app(argc, argv);
    QApplication::setApplicationName(QStringLiteral("steam-assistant"));
    QApplication::setApplicationDisplayName(QStringLiteral("Steam Installation Assistant"));
    QApplication::setOrganizationDomain(QStringLiteral("deskdroid.io"));
    QApplication::setDesktopFileName(QStringLiteral("org.deskdroid.steamassistant"));
    QApplication::setWindowIcon(QIcon::fromTheme(QStringLiteral("org.deskdroid.steamassistant"), QIcon(QStringLiteral(":/icon.svg"))));
    // DeskDroid's fonts (the phone app's Orbitron and Chakra Petch).
    for (const char *font : {":/fonts/Orbitron.ttf", ":/fonts/ChakraPetch-Regular.ttf", ":/fonts/ChakraPetch-SemiBold.ttf", ":/fonts/ChakraPetch-Bold.ttf"})
        QFontDatabase::addApplicationFont(QString::fromLatin1(font));

    const QStringList args = app.arguments();
    const int splashAt = args.indexOf(QStringLiteral("--splash"));
    if (splashAt >= 0 && splashAt + 1 < args.size())
        return splashMain(app, args.at(splashAt + 1));

    Backend backend;
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty(QStringLiteral("backend"), &backend);
    const bool tools = app.arguments().contains(QStringLiteral("--tools"));
    engine.rootContext()->setContextProperty(QStringLiteral("startOnTools"), tools);
    engine.load(QUrl(QStringLiteral("qrc:/qml/Main.qml")));
    if (engine.rootObjects().isEmpty())
        return 1;
    return app.exec();
}
