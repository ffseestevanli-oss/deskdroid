// DeskDroid: About This Phone (aboutphone.cpp reads the details), and the
// user manual: a card that opens it in a window of its own (manualWindow).
import QtQuick
import QtQuick.Controls as QQC2
import QtQuick.Layouts
import QtQuick.Window
import org.kde.kirigami as Kirigami
import org.kde.kcmutils as KCM

KCM.SimpleKCM {
    id: root

    // One manual window: the button brings it back if it's open already.
    property Window manualWindow: null
    function openManual() {
        if (!manualWindow)
            manualWindow = manualComponent.createObject(null);
        manualWindow.show();
        manualWindow.raise();
        manualWindow.requestActivate();
    }
    Component.onDestruction: if (manualWindow) manualWindow.destroy()

    ColumnLayout {
        spacing: Kirigami.Units.largeSpacing

        RowLayout {
            Layout.alignment: Qt.AlignHCenter
            Layout.topMargin: Kirigami.Units.largeSpacing
            spacing: Kirigami.Units.largeSpacing
            Kirigami.Icon {
                source: "smartphone"
                implicitWidth: Kirigami.Units.iconSizes.huge
                implicitHeight: implicitWidth
            }
            ColumnLayout {
                spacing: 0
                Kirigami.Heading {
                    text: kcm.title
                    level: 1
                }
                QQC2.Label {
                    text: kcm.subtitle
                    opacity: 0.7
                    visible: text.length > 0
                }
            }
        }

        // The user manual.
        Kirigami.AbstractCard {
            Layout.alignment: Qt.AlignHCenter
            Layout.fillWidth: true
            Layout.maximumWidth: Kirigami.Units.gridUnit * 30
            Layout.topMargin: Kirigami.Units.largeSpacing
            contentItem: RowLayout {
                spacing: Kirigami.Units.largeSpacing
                Kirigami.Icon {
                    source: "help-contents"
                    Layout.alignment: Qt.AlignTop
                    implicitWidth: Kirigami.Units.iconSizes.large
                    implicitHeight: implicitWidth
                }
                ColumnLayout {
                    Layout.fillWidth: true
                    spacing: Kirigami.Units.smallSpacing
                    Kirigami.Heading {
                        text: i18nc("@title", "User manual")
                        level: 3
                    }
                    QQC2.Label {
                        Layout.fillWidth: true
                        text: i18n("Complete instructions for DeskDroid can be found in the user manual: setup, gestures, the app drawer and DD Menu, monitors, power profiles, Agora, game controls and troubleshooting.")
                        wrapMode: Text.Wrap
                    }
                    QQC2.Button {
                        Layout.topMargin: Kirigami.Units.smallSpacing
                        icon.name: "help-contents"
                        text: i18nc("@action:button", "Open the user manual")
                        onClicked: root.openManual()
                    }
                }
            }
        }

        Repeater {
            model: kcm.sections
            delegate: Kirigami.FormLayout {
                required property var modelData
                Layout.fillWidth: true

                Kirigami.Separator {
                    Kirigami.FormData.isSection: true
                    Kirigami.FormData.label: modelData.title
                }
                Repeater {
                    model: modelData.rows
                    delegate: QQC2.Label {
                        required property var modelData
                        Kirigami.FormData.label: modelData[0] + ":"
                        text: modelData[1]
                        textFormat: Text.PlainText
                        wrapMode: Text.Wrap
                        Layout.maximumWidth: Kirigami.Units.gridUnit * 24
                    }
                }
            }
        }

        QQC2.Button {
            Layout.alignment: Qt.AlignHCenter
            Layout.topMargin: Kirigami.Units.largeSpacing
            icon.name: "edit-copy"
            text: i18nc("@action:button", "Copy to Clipboard")
            onClicked: {
                var t = kcm.title + "\n";
                for (var i = 0; i < kcm.sections.length; i++) {
                    var s = kcm.sections[i];
                    t += "\n" + s.title + "\n";
                    for (var j = 0; j < s.rows.length; j++) t += s.rows[j][0] + ": " + s.rows[j][1] + "\n";
                }
                clip.text = t;
                clip.selectAll();
                clip.copy();
            }
        }
        TextEdit { id: clip; visible: false }
    }

    Component {
        id: manualComponent

        Kirigami.ApplicationWindow {
            id: win
            title: i18nc("@title:window", "DeskDroid User Manual")
            width: Math.min(Kirigami.Units.gridUnit * 56, Screen.desktopAvailableWidth * 0.92)
            height: Math.min(Kirigami.Units.gridUnit * 40, Screen.desktopAvailableHeight * 0.9)
            minimumWidth: Kirigami.Units.gridUnit * 18
            minimumHeight: Kirigami.Units.gridUnit * 16
            pageStack.globalToolBar.style: Kirigami.ApplicationHeaderStyle.None

            readonly property var chapters: kcm.manual
            property int current: 0
            // Narrow (the phone's screen): a chapter list in the header instead of the sidebar.
            readonly property bool narrow: width < Kirigami.Units.gridUnit * 34

            function show_(i) {
                current = Math.max(0, Math.min(chapters.length - 1, i));
                scroller.contentItem.contentY = 0;
            }
            // Links: a chapter's name ("#monitors-and-peripherals") or the web.
            function follow(link) {
                if (link.startsWith("#")) {
                    const want = link.slice(1);
                    for (let i = 0; i < chapters.length; i++)
                        if (chapters[i].title.toLowerCase().replace(/[^a-z0-9]+/g, "-") === want) return show_(i);
                } else Qt.openUrlExternally(link);
            }

            pageStack.initialPage: Kirigami.Page {
                padding: 0
                titleDelegate: Item {}
                header: QQC2.ToolBar {
                    contentItem: RowLayout {
                        spacing: Kirigami.Units.smallSpacing
                        QQC2.ToolButton {
                            icon.name: "go-previous"
                            enabled: win.current > 0
                            onClicked: win.show_(win.current - 1)
                            QQC2.ToolTip.text: i18nc("@action:button", "Previous chapter")
                            QQC2.ToolTip.visible: hovered
                            display: QQC2.AbstractButton.IconOnly
                            text: QQC2.ToolTip.text
                        }
                        QQC2.ToolButton {
                            icon.name: "go-next"
                            enabled: win.current < win.chapters.length - 1
                            onClicked: win.show_(win.current + 1)
                            QQC2.ToolTip.text: i18nc("@action:button", "Next chapter")
                            QQC2.ToolTip.visible: hovered
                            display: QQC2.AbstractButton.IconOnly
                            text: QQC2.ToolTip.text
                        }
                        QQC2.ComboBox {
                            visible: win.narrow
                            Layout.fillWidth: true
                            model: win.chapters.map(c => c.title)
                            currentIndex: win.current
                            onActivated: i => win.show_(i)
                        }
                        Kirigami.Heading {
                            visible: !win.narrow
                            Layout.fillWidth: true
                            level: 2
                            text: win.chapters.length ? win.chapters[win.current].title : ""
                            elide: Text.ElideRight
                        }
                        QQC2.ToolButton {
                            icon.name: "internet-services"
                            text: win.narrow ? "" : i18nc("@action:button", "Open on the website")
                            display: win.narrow ? QQC2.AbstractButton.IconOnly : QQC2.AbstractButton.TextBesideIcon
                            onClicked: Qt.openUrlExternally(kcm.manualUrl)
                            QQC2.ToolTip.text: i18nc("@info:tooltip", "The newest manual, with pictures, on the DeskDroid website")
                            QQC2.ToolTip.visible: hovered
                        }
                    }
                }

                RowLayout {
                    anchors.fill: parent
                    spacing: 0

                    // Chapters.
                    QQC2.ScrollView {
                        visible: !win.narrow
                        Layout.fillHeight: true
                        Layout.preferredWidth: Kirigami.Units.gridUnit * 13
                        ListView {
                            model: win.chapters
                            currentIndex: win.current
                            delegate: QQC2.ItemDelegate {
                                required property var modelData
                                required property int index
                                width: ListView.view.width
                                highlighted: index === win.current
                                text: (index > 0 ? index + ".  " : "") + modelData.title
                                onClicked: win.show_(index)
                            }
                        }
                    }
                    Kirigami.Separator {
                        visible: !win.narrow
                        Layout.fillHeight: true
                    }

                    // The chapter.
                    QQC2.ScrollView {
                        id: scroller
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        contentWidth: availableWidth
                        QQC2.Label {
                            width: scroller.availableWidth
                            padding: Kirigami.Units.gridUnit
                            text: win.chapters.length ? win.chapters[win.current].text
                                : i18n("The manual isn't in this build. Open it on the website instead.")
                            textFormat: Text.MarkdownText
                            wrapMode: Text.Wrap
                            onLinkActivated: link => win.follow(link)
                            HoverHandler {
                                cursorShape: parent.hoveredLink ? Qt.PointingHandCursor : Qt.ArrowCursor
                            }
                        }
                    }
                }
            }
        }
    }
}
