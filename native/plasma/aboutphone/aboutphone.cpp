// DeskDroid: About This Phone. DeskDroid writes $HOME/phone-info.json at each
// desktop start (NativeDesk.writePhoneInfo):
//   {"title": "...", "subtitle": "...", "sections": [{"title": "...", "rows": [["label", "value"], ...]}]}
// It also carries DeskDroid's user manual (docs/manual/deskdroid-manual.md,
// compiled in as :/deskdroid/manual.md), which the page opens in a window:
// the same Markdown as the website's manual.html (tools/build-manual.py).
#include <KPluginFactory>
#include <KQuickConfigModule>

#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QRegularExpression>
#include <QVariantList>
#include <QVariantMap>

class AboutPhone : public KQuickConfigModule
{
    Q_OBJECT
    Q_PROPERTY(QString title MEMBER m_title CONSTANT)
    Q_PROPERTY(QString subtitle MEMBER m_subtitle CONSTANT)
    Q_PROPERTY(QVariantList sections MEMBER m_sections CONSTANT)
    // The manual's chapters, [{"title": "...", "text": "Markdown"}], the
    // first being the part before the first chapter ("Welcome"). Read when
    // the window first asks for it.
    Q_PROPERTY(QVariantList manual READ manual CONSTANT)
    Q_PROPERTY(QString manualUrl READ manualUrl CONSTANT)

public:
    AboutPhone(QObject *parent, const KPluginMetaData &data)
        : KQuickConfigModule(parent, data)
    {
        setButtons(NoAdditionalButton);
        QFile f(QDir::homePath() + QStringLiteral("/phone-info.json"));
        if (!f.open(QIODevice::ReadOnly)) {
            m_title = QStringLiteral("This phone");
            m_subtitle = QStringLiteral("Restart the desktop to read the phone's details.");
            return;
        }
        const QJsonObject o = QJsonDocument::fromJson(f.readAll()).object();
        m_title = o.value(QStringLiteral("title")).toString();
        m_subtitle = o.value(QStringLiteral("subtitle")).toString();
        m_sections = o.value(QStringLiteral("sections")).toArray().toVariantList();
    }

    QString manualUrl() const
    {
        return QStringLiteral("https://ffseestevanli-oss.github.io/deskdroid/manual.html");
    }

    QVariantList manual()
    {
        if (!m_manual.isEmpty()) {
            return m_manual;
        }
        QFile f(QStringLiteral(":/deskdroid/manual.md"));
        if (!f.open(QIODevice::ReadOnly)) {
            return m_manual;
        }
        // Images are the website's (img/...): left out here. The "# Title"
        // line is the window's own title.
        static const QRegularExpression image(QStringLiteral("!\\[[^\\]]*\\]\\([^)]*\\)\\n?"));
        QString title = QStringLiteral("Welcome");
        QStringList text;
        auto flush = [&] {
            const QString body = text.join(QLatin1Char('\n')).remove(image).trimmed();
            if (!body.isEmpty()) {
                m_manual << QVariantMap{{QStringLiteral("title"), title}, {QStringLiteral("text"), body}};
            }
            text.clear();
        };
        const QStringList lines = QString::fromUtf8(f.readAll()).split(QLatin1Char('\n'));
        for (const QString &line : lines) {
            if (line.startsWith(QLatin1String("# "))) {
                continue;
            }
            if (line.startsWith(QLatin1String("## "))) {
                flush();
                title = line.mid(3).trimmed();
                continue;
            }
            text << line;
        }
        flush();
        return m_manual;
    }

private:
    QVariantList m_manual;
    QString m_title;
    QString m_subtitle;
    QVariantList m_sections;
};

K_PLUGIN_CLASS_WITH_JSON(AboutPhone, "kcm_aboutphone.json")

#include "aboutphone.moc"
