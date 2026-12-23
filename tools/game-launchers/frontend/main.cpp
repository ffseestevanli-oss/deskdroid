/*
 * ddgame-frontend: the launcher window of DeskDroid's game launchers (a Qt
 * Quick window on the KDE runtime, like ViPER FX). game-run.sh writes what it
 * knows about the game as JSON, starts this, and reads back what the person
 * chose; then it does that (start the game, choose its folder, open a
 * folder...) and opens the window again unless the game started.
 *
 *   ddgame-frontend <Main.qml> <info.json> <result file>
 *
 * The window's root item gets the JSON as its "info" property. When it closes
 * (Qt.exit or the window's close button), its "result" property, lines of
 * key=value, goes into <result file>. No moc: nothing here is a QObject of
 * its own, so the build needs only a compiler and Qt's headers and libraries.
 */
#include <QByteArray>
#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QFontDatabase>
#include <QGuiApplication>
#include <QIcon>
#include <QJsonDocument>
#include <QObject>
#include <QQmlApplicationEngine>
#include <QQmlEngine>
#include <QUrl>
#include <QVariant>
#include <cstdio>

int main(int argc, char **argv) {
    if (argc < 4) {
        std::fprintf(stderr, "usage: ddgame-frontend Main.qml info.json result.txt\n");
        return 2;
    }
    // Basic is the one Controls style every Qt has; the window draws its own look.
    qputenv("QT_QUICK_CONTROLS_STYLE", "Basic");
    QGuiApplication app(argc, argv);
    const QString qml = QFileInfo(QString::fromLocal8Bit(argv[1])).absoluteFilePath();
    const QString infoPath = QString::fromLocal8Bit(argv[2]);
    const QString resultPath = QString::fromLocal8Bit(argv[3]);

    QVariantMap info;
    {
        QFile f(infoPath);
        if (f.open(QIODevice::ReadOnly)) {
            QJsonParseError err{};
            const QJsonDocument doc = QJsonDocument::fromJson(f.readAll(), &err);
            if (err.error != QJsonParseError::NoError)
                std::fprintf(stderr, "ddgame-frontend: %s: %s\n", argv[2], qPrintable(err.errorString()));
            info = doc.toVariant().toMap();
        } else {
            std::fprintf(stderr, "ddgame-frontend: can't read %s\n", argv[2]);
        }
    }
    const QString name = info.value(QStringLiteral("name")).toString();
    app.setApplicationName(info.value(QStringLiteral("id"), QStringLiteral("ddgame")).toString());
    app.setApplicationDisplayName(name.isEmpty() ? QStringLiteral("Game") : name);
    // The taskbar finds the game's menu entry (and its icon) by this name.
    const QString desktopId = info.value(QStringLiteral("desktopId")).toString();
    if (!desktopId.isEmpty()) QGuiApplication::setDesktopFileName(desktopId);
    const QString icon = info.value(QStringLiteral("icon")).toString();
    if (!icon.isEmpty() && QFileInfo::exists(icon)) app.setWindowIcon(QIcon(icon));

    // DD Party's fonts, next to the QML.
    const QDir fonts(QFileInfo(qml).absolutePath() + QStringLiteral("/fonts"));
    for (const QString &f : fonts.entryList({QStringLiteral("*.ttf"), QStringLiteral("*.otf")}, QDir::Files))
        QFontDatabase::addApplicationFont(fonts.filePath(f));

    QQmlApplicationEngine engine;
    QObject::connect(&engine, &QQmlEngine::quit, &app, &QCoreApplication::quit);
    QObject::connect(&engine, &QQmlEngine::exit, &app, &QCoreApplication::exit);
    engine.setInitialProperties({{QStringLiteral("info"), info}});
    engine.load(QUrl::fromLocalFile(qml));
    if (engine.rootObjects().isEmpty()) {
        std::fprintf(stderr, "ddgame-frontend: %s didn't load\n", argv[1]);
        return 3;
    }
    QObject *root = engine.rootObjects().first();
    const int rc = app.exec();

    const QByteArray result = root->property("result").toString().toUtf8();
    QFile out(resultPath);
    if (!out.open(QIODevice::WriteOnly | QIODevice::Truncate) || out.write(result) != result.size()) {
        std::fprintf(stderr, "ddgame-frontend: can't write %s\n", argv[3]);
        return 4;
    }
    out.close();
    return rc;
}
