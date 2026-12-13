// DeskDroid: Autostart, for a desktop with no plasma-session or systemd.
// A source of plasmashell (shell/deskdroid-autostart.cpp, added by
// add-to-workspace.py); ShellCorona calls deskdroidAutostart() once the
// desktop is drawn. It starts what System Settings › Autostart lists
// (kcm_autostart): the XDG autostart entries in ~/.config/autostart and the
// other config folders (Hidden, OnlyShowIn, NotShowIn, TryExec and
// X-KDE-autostart-condition checked as plasma-session does), in
// plasma-session's phase order; apps through KIO's launcher, as Kickoff
// starts them, and login scripts (X-KDE-AutostartScript entries) through
// their interpreter. Pre-startup and logout scripts are the app's
// (NativeDesk.kt).

#include "../startkde/plasma-session/autostart.h"
#include "../startkde/plasmaautostart/plasmaautostart.h"
#include <KConfigGroup>
#include <KDesktopFile>
#include <KIO/ApplicationLauncherJob>
#include <KNotificationJobUiDelegate>
#include <KService>
#include <KShell>
#include <QCoreApplication>
#include <QFile>
#include <QFileInfo>
#include <QProcess>
#include <QStandardPaths>
#include <QTimer>
#include <autostartscriptdesktopfile.h>

// A login script, as sh would if it can: through the program on its #! line
// when Android has it (/bin/sh is /system/bin/sh), else Android's shell. Run
// through the interpreter, not on its own, so a script on shared storage
// (mounted noexec) or without its executable bit still runs.
static void deskdroidRunScript(const QString &script)
{
    QString program = QStringLiteral("/system/bin/sh");
    QStringList args;
    QFile f(script);
    if (f.open(QIODevice::ReadOnly)) {
        const QByteArray first = f.readLine(256).trimmed();
        if (first.startsWith("#!")) {
            QStringList words = QString::fromLocal8Bit(first.mid(2)).split(QLatin1Char(' '), Qt::SkipEmptyParts);
            if (!words.isEmpty() && words.first() == QLatin1String("/usr/bin/env") && words.size() > 1) {
                const QString found = QStandardPaths::findExecutable(words.at(1));
                if (!found.isEmpty()) {
                    words = QStringList{found} + words.mid(2);
                }
            }
            if (!words.isEmpty() && QFileInfo(words.first()).isExecutable()) {
                program = words.takeFirst();
                args = words;
            }
        }
    }
    args << script;
    qint64 pid = 0;
    if (QProcess::startDetached(program, args, QFileInfo(script).absolutePath(), &pid)) {
        qInfo() << "DeskDroid autostart: login script" << script << "pid" << pid;
    } else {
        qWarning() << "DeskDroid autostart: couldn't run" << script << "with" << program;
    }
}

static void deskdroidStartEntry(const QString &path)
{
    const KDesktopFile file(path);
    if (AutostartScriptDesktopFile::isAutostartScript(file)) {
        // Exec is the script's path (kcm_autostart writes it quoted).
        const QString exec = file.desktopGroup().readEntry("Exec");
        const QString script = KShell::splitArgs(exec).value(0, exec);
        deskdroidRunScript(script);
        return;
    }
    qInfo() << "DeskDroid autostart:" << path;
    auto *job = new KIO::ApplicationLauncherJob(KService::Ptr(new KService(path)));
    job->setUiDelegate(new KNotificationJobUiDelegate(KJobUiDelegate::AutoErrorHandlingEnabled));
    job->start();
}

// Each phase's entries in plasma-session's order (StartAfter respected); the
// apps' phase a few seconds after the rest, as the desktop settles.
static void deskdroidAutostartPhase(AutoStart *autostart, int phase)
{
    autostart->setPhase(phase);
    for (QString path = autostart->startService(); !path.isEmpty(); path = autostart->startService()) {
        deskdroidStartEntry(path);
    }
    autostart->setPhaseDone();
    if (phase < PlasmaAutostart::Applications) {
        QTimer::singleShot(phase + 1 == PlasmaAutostart::Applications ? 2000 : 0, qApp, [autostart, phase] {
            deskdroidAutostartPhase(autostart, phase + 1);
        });
    } else {
        delete autostart;
    }
}

void deskdroidAutostart()
{
    static bool done = false;
    if (done) {
        return;
    }
    done = true;
    // A file named deskdroid-no-autostart in the config folder skips it all,
    // for when an autostarted app keeps the desktop from working.
    if (QFile::exists(QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation) + QLatin1String("/deskdroid-no-autostart"))) {
        qInfo() << "DeskDroid autostart: off (deskdroid-no-autostart)";
        return;
    }
    QTimer::singleShot(0, qApp, [] {
        deskdroidAutostartPhase(new AutoStart, PlasmaAutostart::BaseDesktop);
    });
}
