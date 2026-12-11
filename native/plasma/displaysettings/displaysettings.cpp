// DeskDroid: System Settings › Display Settings. Everything is saved in
// deskdroidrc (KSharedConfig, so XDG_CONFIG_HOME: the app's files/config):
//
//   [Display]   written by the page and by the app (DisplaySettings.kt)
//   PhoneScale=1.5        the phone screen's desktop scale; 0 = automatic
//   MonitorScale=1        a monitor's own scale (back to 1 when one connects)
//   AspectRatio=native    the phone screen's forced aspect ratio: native, or
//                         16:9 and the rest of kAspectRatios (Prefs.ASPECT_RATIOS);
//                         the desktop is a box of that shape, black around it
//   AutoScale=1.75        read only: what automatic works out to on this phone
//   OnMonitor=false       read only: the desktop is on a monitor now
//   MonitorName=...       read only: the monitor in use
//   RememberedMonitors=2  read only: monitors with a remembered scale (by EDID,
//                         app/.../MonitorScales.kt)
//   ResetScaling=<ms>     (older builds) Reset all scaling; now a request
//
// A scale picked here applies at once, the way the DD menu's Scale buttons do:
// the page asks the app with a file in $HOME/open-requests (as android-open
// and Software do), deskdroid:scale:phone:<s>, deskdroid:scale:monitor:<s> or
// deskdroid:scale:reset, or deskdroid:scale:aspect:<ratio>, and the app sets it with the DD menu's own code
// (NativeDesk.setPhoneScale, setExternalScale). The app then writes the scales
// in use to [Display], which the page watches, so a scale the DD menu sets
// while the page is open shows here too.
//
//   [Graphics]  written by the page, read by the app's GPU code
//   Backend=auto|virgl|zink|venus|turnip|software
//   Available=auto,virgl,software   read only: what this phone and build can use
//   FpsOverlay=false
//   Legacy=false          Legacy Graphics Compatibility Fall back: build 1115's
//                         graphics (virgl, DESKDROID_VIRGL_LEGACY=1, patch 0017)
//
// The app applies [Display] at once; [Graphics] reaches Linux apps opened
// after the change.
#include <KConfigGroup>
#include <KPluginFactory>
#include <KQuickConfigModule>
#include <KSharedConfig>

#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QFileSystemWatcher>
#include <QStandardPaths>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>

#include <unistd.h>

namespace
{
// Prefs.ASPECT_RATIOS, in the same order: long side to short, following the
// phone (16:9 is 16 wide sideways, 9 wide upright).
const QStringList kAspectRatios = {QStringLiteral("native"), QStringLiteral("1:1"), QStringLiteral("5:4"), QStringLiteral("4:3"),
                                   QStringLiteral("3:2"), QStringLiteral("16:10"), QStringLiteral("16:9"), QStringLiteral("18:9"),
                                   QStringLiteral("20:9"), QStringLiteral("21:9"), QStringLiteral("32:9")};
const QStringList kBackends = {QStringLiteral("auto"), QStringLiteral("virgl"), QStringLiteral("zink"), QStringLiteral("venus"), QStringLiteral("turnip"), QStringLiteral("software")};
}

class DisplaySettings : public KQuickConfigModule
{
    Q_OBJECT
    Q_PROPERTY(QVariantList phoneScales MEMBER m_phoneScales CONSTANT)
    Q_PROPERTY(QVariantList monitorScales MEMBER m_monitorScales CONSTANT)
    Q_PROPERTY(QVariantList aspectRatios MEMBER m_aspectRatios CONSTANT)
    Q_PROPERTY(QString aspectRatio READ aspectRatio WRITE setAspectRatio NOTIFY changed)
    Q_PROPERTY(QVariantList backends READ backends NOTIFY changed)
    Q_PROPERTY(double phoneScale READ phoneScale WRITE setPhoneScale NOTIFY changed)
    Q_PROPERTY(double monitorScale READ monitorScale WRITE setMonitorScale NOTIFY changed)
    Q_PROPERTY(double autoScale MEMBER m_autoScale NOTIFY changed)
    Q_PROPERTY(bool onMonitor MEMBER m_onMonitor NOTIFY changed)
    Q_PROPERTY(QString monitorName MEMBER m_monitorName NOTIFY changed)
    Q_PROPERTY(int rememberedMonitors MEMBER m_rememberedMonitors NOTIFY changed)
    Q_PROPERTY(QString backend READ backend WRITE setBackend NOTIFY changed)
    Q_PROPERTY(bool fpsOverlay READ fpsOverlay WRITE setFpsOverlay NOTIFY changed)
    Q_PROPERTY(bool legacy READ legacy WRITE setLegacy NOTIFY changed)

public:
    DisplaySettings(QObject *parent, const KPluginMetaData &data)
        : KQuickConfigModule(parent, data)
        , m_config(KSharedConfig::openConfig(QStringLiteral("deskdroidrc"), KConfig::SimpleConfig))
    {
        setButtons(Default | Apply);
        // The DD menu's steps (NativeDesk.kt SCALES and EXTERNAL_SCALES).
        m_phoneScales << scaleEntry(0, QStringLiteral("Automatic"));
        for (double s : {1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0}) {
            m_phoneScales << scaleEntry(s, percent(s));
            m_monitorScales << scaleEntry(s, percent(s));
        }
        for (const QString &r : kAspectRatios) {
            m_aspectRatios << QVariantMap{{QStringLiteral("value"), r}, {QStringLiteral("label"), aspectLabel(r)}};
        }
        // The app writes the scales in use (after the DD menu or this page
        // changes one): the page follows. KConfig and the app save with a
        // rename, which drops the file from the watcher, so it's added again.
        m_rcPath = QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation) + QStringLiteral("/deskdroidrc");
        m_watcher.addPath(QFileInfo(m_rcPath).absolutePath());
        if (QFile::exists(m_rcPath)) {
            m_watcher.addPath(m_rcPath);
        }
        auto follow = [this] {
            if (QFile::exists(m_rcPath) && !m_watcher.files().contains(m_rcPath)) {
                m_watcher.addPath(m_rcPath);
            }
            m_reread.start();
        };
        connect(&m_watcher, &QFileSystemWatcher::fileChanged, this, follow);
        connect(&m_watcher, &QFileSystemWatcher::directoryChanged, this, follow);
        m_reread.setSingleShot(true);
        m_reread.setInterval(150);
        connect(&m_reread, &QTimer::timeout, this, &DisplaySettings::followScales);
    }

    double phoneScale() const { return m_now.phoneScale; }
    double monitorScale() const { return m_now.monitorScale; }
    QString aspectRatio() const { return m_now.aspectRatio; }
    QString backend() const { return m_now.backend; }
    bool fpsOverlay() const { return m_now.fpsOverlay; }
    bool legacy() const { return m_now.legacy; }
    // Applied the moment it's picked, like the DD menu: no Apply needed.
    void setPhoneScale(double s)
    {
        if (s == m_saved.phoneScale) {
            m_now.phoneScale = s;
            update();
            return;
        }
        m_now.phoneScale = m_saved.phoneScale = s;
        request(QStringLiteral("phone:") + QString::number(s));
        update();
    }
    void setMonitorScale(double s)
    {
        if (s == m_saved.monitorScale) {
            m_now.monitorScale = s;
            update();
            return;
        }
        m_now.monitorScale = m_saved.monitorScale = s;
        request(QStringLiteral("monitor:") + QString::number(s));
        update();
    }
    // Applied the moment it's picked too, through the app.
    void setAspectRatio(const QString &r)
    {
        if (!kAspectRatios.contains(r)) {
            return;
        }
        if (r == m_saved.aspectRatio) {
            m_now.aspectRatio = r;
            update();
            return;
        }
        m_now.aspectRatio = m_saved.aspectRatio = r;
        request(QStringLiteral("aspect:") + r);
        update();
    }
    void setBackend(const QString &b) { m_now.backend = b; update(); }
    void setFpsOverlay(bool on) { m_now.fpsOverlay = on; update(); }
    void setLegacy(bool on) { m_now.legacy = on; update(); }

    // Reset all scaling: the app forgets every monitor's scale, puts the
    // phone back to automatic and a monitor in use to its default, then
    // writes the new scales back for the page.
    Q_INVOKABLE void resetAllScaling()
    {
        request(QStringLiteral("reset"));
        QTimer::singleShot(1000, this, [this] { followScales(); });
    }

    QVariantList backends() const
    {
        const QList<QPair<QString, QString>> rows = {
            {QStringLiteral("auto"), QStringLiteral("Auto (recommended)")},
            {QStringLiteral("virgl"), QStringLiteral("Android GLES (virgl)")},
            {QStringLiteral("zink"), QStringLiteral("DeskDroid HD (dd-hd: desktop OpenGL on Vulkan, PowerVR)")},
            {QStringLiteral("venus"), QStringLiteral("DeskDroid HD Venus (experimental: Vulkan for apps)")},
            {QStringLiteral("turnip"), QStringLiteral("Adreno (Turnip)")},
            {QStringLiteral("software"), QStringLiteral("Software")},
        };
        QVariantList l;
        for (const auto &r : rows) {
            const bool ok = m_available.contains(r.first);
            l << QVariantMap{{QStringLiteral("id"), r.first},
                             {QStringLiteral("label"), ok ? r.second : r.second + QStringLiteral(" (not available on this phone yet)")},
                             {QStringLiteral("available"), ok}};
        }
        return l;
    }

    void load() override
    {
        m_config->reparseConfiguration();
        const KConfigGroup d = m_config->group(QStringLiteral("Display"));
        const KConfigGroup g = m_config->group(QStringLiteral("Graphics"));
        m_now.phoneScale = d.readEntry("PhoneScale", 0.0);
        m_now.monitorScale = d.readEntry("MonitorScale", 1.0);
        m_now.aspectRatio = readAspect(d);
        m_autoScale = d.readEntry("AutoScale", 0.0);
        m_onMonitor = d.readEntry("OnMonitor", false);
        m_monitorName = d.readEntry("MonitorName", QString());
        m_rememberedMonitors = d.readEntry("RememberedMonitors", 0);
        m_available = g.readEntry("Available", QStringList{QStringLiteral("auto"), QStringLiteral("virgl"), QStringLiteral("software")});
        if (!m_available.contains(QStringLiteral("auto"))) {
            m_available << QStringLiteral("auto");
        }
        m_now.backend = g.readEntry("Backend", QStringLiteral("auto"));
        if (!kBackends.contains(m_now.backend)) {
            m_now.backend = QStringLiteral("auto");
        }
        m_now.fpsOverlay = g.readEntry("FpsOverlay", false);
        m_now.legacy = g.readEntry("Legacy", false);
        m_saved = m_now;
        update();
    }

    void save() override
    {
        // Scales go to the app as requests (Defaults, then Apply, lands
        // here); the app writes [Display] itself. Only what changed is
        // written, so a setting changed elsewhere while the page was open
        // isn't put back.
        if (m_now.phoneScale != m_saved.phoneScale) request(QStringLiteral("phone:") + QString::number(m_now.phoneScale));
        if (m_now.monitorScale != m_saved.monitorScale) request(QStringLiteral("monitor:") + QString::number(m_now.monitorScale));
        if (m_now.aspectRatio != m_saved.aspectRatio) request(QStringLiteral("aspect:") + m_now.aspectRatio);
        m_saved.phoneScale = m_now.phoneScale;
        m_saved.monitorScale = m_now.monitorScale;
        m_saved.aspectRatio = m_now.aspectRatio;
        KConfigGroup g = m_config->group(QStringLiteral("Graphics"));
        if (m_now.backend != m_saved.backend) g.writeEntry("Backend", m_now.backend);
        if (m_now.fpsOverlay != m_saved.fpsOverlay) g.writeEntry("FpsOverlay", m_now.fpsOverlay);
        if (m_now.legacy != m_saved.legacy) g.writeEntry("Legacy", m_now.legacy);
        if (m_config->sync()) {
            m_saved = m_now;
        }
        update();
    }

    void defaults() override
    {
        m_now = State{};
        update();
    }

Q_SIGNALS:
    void changed();

private:
    struct State {
        double phoneScale = 0;
        double monitorScale = 1;
        QString aspectRatio = QStringLiteral("native");
        QString backend = QStringLiteral("auto");
        bool fpsOverlay = false;
        bool legacy = false;
        bool operator==(const State &o) const = default;
    };

    static QVariantMap scaleEntry(double s, const QString &label)
    {
        return {{QStringLiteral("value"), s}, {QStringLiteral("label"), label}};
    }
    static QString aspectLabel(const QString &r)
    {
        return r == QLatin1String("native") ? QStringLiteral("Native (whole screen)") : r;
    }
    static QString readAspect(const KConfigGroup &d)
    {
        const QString r = d.readEntry("AspectRatio", QStringLiteral("native"));
        return kAspectRatios.contains(r) ? r : QStringLiteral("native");
    }
    static QString percent(double s)
    {
        return QString::number(qRound(s * 100)) + QStringLiteral("%");
    }

    // A request to the app, as android-open.sh and Software do: a file in
    // $HOME/open-requests, written then renamed (the app watches renames).
    void request(const QString &what)
    {
        const QString dir = QDir::homePath() + QStringLiteral("/open-requests");
        QDir().mkpath(dir);
        const QString name = QStringLiteral("display-%1-%2").arg(getpid()).arg(++m_counter);
        QFile tmp(dir + QStringLiteral("/.") + name);
        if (tmp.open(QIODevice::WriteOnly)) {
            tmp.write((QStringLiteral("deskdroid:scale:") + what + QLatin1Char('\n')).toUtf8());
            tmp.close();
            QFile::rename(tmp.fileName(), dir + QLatin1Char('/') + name + QStringLiteral(".req"));
        }
    }

    // The scales the app wrote last (and what it knows about the screen),
    // without touching the page's unsaved graphics choices.
    void followScales()
    {
        m_config->reparseConfiguration();
        const KConfigGroup d = m_config->group(QStringLiteral("Display"));
        m_now.phoneScale = m_saved.phoneScale = d.readEntry("PhoneScale", 0.0);
        m_now.monitorScale = m_saved.monitorScale = d.readEntry("MonitorScale", 1.0);
        m_now.aspectRatio = m_saved.aspectRatio = readAspect(d);
        m_autoScale = d.readEntry("AutoScale", 0.0);
        m_onMonitor = d.readEntry("OnMonitor", false);
        m_monitorName = d.readEntry("MonitorName", QString());
        m_rememberedMonitors = d.readEntry("RememberedMonitors", 0);
        update();
    }

    void update()
    {
        setNeedsSave(!(m_now == m_saved));
        setRepresentsDefaults(m_now == State{});
        Q_EMIT changed();
    }

    KSharedConfigPtr m_config;
    QString m_rcPath;
    QFileSystemWatcher m_watcher;
    QTimer m_reread;
    int m_counter = 0;
    QVariantList m_phoneScales;
    QVariantList m_monitorScales;
    QVariantList m_aspectRatios;
    QStringList m_available;
    double m_autoScale = 0;
    bool m_onMonitor = false;
    QString m_monitorName;
    int m_rememberedMonitors = 0;
    State m_now;
    State m_saved;
};

K_PLUGIN_CLASS_WITH_JSON(DisplaySettings, "kcm_displaysettings.json")

#include "displaysettings.moc"
