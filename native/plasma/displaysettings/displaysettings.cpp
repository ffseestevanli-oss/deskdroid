// DeskDroid: System Settings › Display Settings. Everything is saved in
// deskdroidrc (KSharedConfig, so XDG_CONFIG_HOME: the app's files/config):
//
//   [Display]   written by the page and by the app (DisplaySettings.kt)
//   PhoneScale=1.5        the phone screen's desktop scale; 0 = automatic
//   MonitorScale=1        a monitor's own scale (back to 1 when one connects)
//   AutoScale=1.75        read only: what automatic works out to on this phone
//   OnMonitor=false       read only: the desktop is on a monitor now
//   MonitorName=...       read only: the monitor in use
//   RememberedMonitors=2  read only: monitors with a remembered scale (by EDID,
//                         app/.../MonitorScales.kt)
//   ResetScaling=<ms>     Reset all scaling: a new value asks the app to forget
//                         every monitor's scale and the phone's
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

#include <QDateTime>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>

namespace
{
const QStringList kBackends = {QStringLiteral("auto"), QStringLiteral("virgl"), QStringLiteral("zink"), QStringLiteral("venus"), QStringLiteral("turnip"), QStringLiteral("software")};
}

class DisplaySettings : public KQuickConfigModule
{
    Q_OBJECT
    Q_PROPERTY(QVariantList phoneScales MEMBER m_phoneScales CONSTANT)
    Q_PROPERTY(QVariantList monitorScales MEMBER m_monitorScales CONSTANT)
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
    }

    double phoneScale() const { return m_now.phoneScale; }
    double monitorScale() const { return m_now.monitorScale; }
    QString backend() const { return m_now.backend; }
    bool fpsOverlay() const { return m_now.fpsOverlay; }
    bool legacy() const { return m_now.legacy; }
    void setPhoneScale(double s) { m_now.phoneScale = s; update(); }
    void setMonitorScale(double s) { m_now.monitorScale = s; update(); }
    void setBackend(const QString &b) { m_now.backend = b; update(); }
    void setFpsOverlay(bool on) { m_now.fpsOverlay = on; update(); }
    void setLegacy(bool on) { m_now.legacy = on; update(); }

    // Reset all scaling: the app forgets every monitor's scale, puts the
    // phone back to automatic and a monitor in use to its default, then
    // writes the new scales back for the page.
    Q_INVOKABLE void resetAllScaling()
    {
        KConfigGroup d = m_config->group(QStringLiteral("Display"));
        d.writeEntry("ResetScaling", QString::number(QDateTime::currentMSecsSinceEpoch()));
        m_config->sync();
        QTimer::singleShot(1000, this, [this] { load(); });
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
        // Only what changed is written, so a scale the DD menu set while the
        // page was open isn't put back.
        KConfigGroup d = m_config->group(QStringLiteral("Display"));
        KConfigGroup g = m_config->group(QStringLiteral("Graphics"));
        if (m_now.phoneScale != m_saved.phoneScale) d.writeEntry("PhoneScale", m_now.phoneScale);
        if (m_now.monitorScale != m_saved.monitorScale) d.writeEntry("MonitorScale", m_now.monitorScale);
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
        QString backend = QStringLiteral("auto");
        bool fpsOverlay = false;
        bool legacy = false;
        bool operator==(const State &o) const = default;
    };

    static QVariantMap scaleEntry(double s, const QString &label)
    {
        return {{QStringLiteral("value"), s}, {QStringLiteral("label"), label}};
    }
    static QString percent(double s)
    {
        return QString::number(qRound(s * 100)) + QStringLiteral("%");
    }

    void update()
    {
        setNeedsSave(!(m_now == m_saved));
        setRepresentsDefaults(m_now == State{});
        Q_EMIT changed();
    }

    KSharedConfigPtr m_config;
    QVariantList m_phoneScales;
    QVariantList m_monitorScales;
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
