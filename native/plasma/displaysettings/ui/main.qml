// DeskDroid: System Settings › Display Settings (displaysettings.cpp saves it).
import QtQuick
import QtQuick.Controls as QQC2
import QtQuick.Layouts
import org.kde.kirigami as Kirigami
import org.kde.kcmutils as KCM

KCM.SimpleKCM {
    id: root

    function scaleText(s) { return Math.round(s * 100) + "%" }

    Kirigami.FormLayout {
        Kirigami.Separator {
            Kirigami.FormData.isSection: true
            Kirigami.FormData.label: i18nc("@title:group", "Scaling")
        }

        QQC2.ComboBox {
            id: phoneScale
            Kirigami.FormData.label: i18nc("@label:listbox", "Phone screen:")
            model: kcm.phoneScales
            textRole: "label"
            valueRole: "value"
            onActivated: kcm.phoneScale = currentValue
            function sync() { currentIndex = indexOfValue(kcm.phoneScale) }
            Component.onCompleted: sync()
            Connections { target: kcm; function onChanged() { phoneScale.sync() } }
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            visible: kcm.phoneScale === 0 && kcm.autoScale > 0
            text: i18n("Automatic is %1 on this phone, from its screen density.", root.scaleText(kcm.autoScale))
            wrapMode: Text.WordWrap
            opacity: 0.7
            font: Kirigami.Theme.smallFont
        }

        QQC2.ComboBox {
            id: monitorScale
            Kirigami.FormData.label: kcm.onMonitor && kcm.monitorName.length > 0
                ? i18nc("@label:listbox", "%1:", kcm.monitorName) : i18nc("@label:listbox", "Monitor:")
            enabled: kcm.onMonitor
            model: kcm.monitorScales
            textRole: "label"
            valueRole: "value"
            onActivated: kcm.monitorScale = currentValue
            function sync() { currentIndex = indexOfValue(kcm.monitorScale) }
            Component.onCompleted: sync()
            Connections { target: kcm; function onChanged() { monitorScale.sync() } }
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            text: kcm.onMonitor
                ? i18n("This monitor keeps the scale you pick each time it connects. A monitor you haven't set gets 100% at 1080p, 150% at 1440p and 200% at 4K.")
                : i18n("Connect a monitor to set its scale. Each monitor keeps the scale you pick; one you haven't set gets 100% at 1080p, 150% at 1440p and 200% at 4K.")
            wrapMode: Text.WordWrap
            opacity: 0.7
            font: Kirigami.Theme.smallFont
        }

        QQC2.ComboBox {
            id: aspectRatio
            Kirigami.FormData.label: i18nc("@label:listbox", "Phone aspect ratio:")
            model: kcm.aspectRatios
            textRole: "label"
            valueRole: "value"
            onActivated: kcm.aspectRatio = currentValue
            function sync() { currentIndex = indexOfValue(kcm.aspectRatio) }
            Component.onCompleted: sync()
            Connections { target: kcm; function onChanged() { aspectRatio.sync() } }
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            text: i18n("Fits the desktop to this shape on the phone's screen, with black bars around it. It turns with the phone: 16:9 is wide when the phone is sideways and tall when it's upright. A monitor always uses its whole screen.")
            wrapMode: Text.WordWrap
            opacity: 0.7
            font: Kirigami.Theme.smallFont
        }

        Kirigami.Separator {
            Kirigami.FormData.isSection: true
            Kirigami.FormData.label: i18nc("@title:group", "Graphics")
        }

        QQC2.ComboBox {
            id: backend
            Kirigami.FormData.label: i18nc("@label:listbox", "Graphics backend:")
            enabled: !kcm.legacy
            model: kcm.backends
            textRole: "label"
            valueRole: "id"
            delegate: QQC2.ItemDelegate {
                required property var modelData
                required property int index
                width: backend.width
                text: modelData.label
                enabled: modelData.available
                highlighted: backend.highlightedIndex === index
            }
            onActivated: kcm.backend = currentValue
            function sync() { currentIndex = indexOfValue(kcm.legacy ? "virgl" : kcm.backend) }
            Component.onCompleted: sync()
            Connections { target: kcm; function onChanged() { backend.sync() } }
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            text: kcm.legacy
                ? i18n("Legacy graphics is on, so Linux apps use Android GLES (virgl) as in earlier builds.")
                : i18n("How Linux apps reach the phone's GPU. Applies to apps opened after the change.")
            wrapMode: Text.WordWrap
            opacity: 0.7
            font: Kirigami.Theme.smallFont
        }

        QQC2.CheckBox {
            Kirigami.FormData.label: i18nc("@label", "Diagnostics:")
            text: i18nc("@option:check", "Show an FPS counter in Linux apps")
            checked: kcm.fpsOverlay
            onToggled: kcm.fpsOverlay = checked
        }

        QQC2.CheckBox {
            Kirigami.FormData.label: i18nc("@label", "Compatibility:")
            text: i18nc("@option:check", "Legacy Graphics Compatibility Fall back")
            checked: kcm.legacy
            onToggled: kcm.legacy = checked
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            text: i18n("Fall back to legacy Graphical system, Only set this if you are experiencing problems, and just want a working system.")
            wrapMode: Text.WordWrap
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            text: i18n("Linux apps get the graphics setup of build 1115: virgl with OpenGL 2.1, before the newer OpenGL work. Games that need newer OpenGL, like Minecraft, may not start.")
            wrapMode: Text.WordWrap
            opacity: 0.7
            font: Kirigami.Theme.smallFont
        }

        Kirigami.Separator {
            Kirigami.FormData.isSection: true
        }

        QQC2.Button {
            id: resetButton
            icon.name: "edit-reset"
            text: i18nc("@action:button", "Reset all scaling")
            onClicked: resetDialog.open()
        }
        QQC2.Label {
            Layout.maximumWidth: Kirigami.Units.gridUnit * 22
            text: i18np("Just in case: the phone goes back to Automatic, and the one remembered monitor goes back to its default.",
                        "Just in case: the phone goes back to Automatic, and all %1 remembered monitors go back to their defaults.",
                        kcm.rememberedMonitors)
            wrapMode: Text.WordWrap
            opacity: 0.7
            font: Kirigami.Theme.smallFont
        }
    }

    Kirigami.PromptDialog {
        id: resetDialog
        title: i18nc("@title:window", "Reset all scaling?")
        subtitle: i18n("Every monitor's remembered scale is forgotten, and the phone's scale goes back to Automatic.")
        standardButtons: Kirigami.Dialog.Ok | Kirigami.Dialog.Cancel
        onAccepted: kcm.resetAllScaling()
    }
}
