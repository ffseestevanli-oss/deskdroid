// The desktop's volume in the system tray. The desktop's sound plays through
// the phone's media stream, so this is the phone's media volume: a slider and
// mute in the popup, the scroll wheel over the icon changes it and a middle
// click mutes, like Plasma's own Volume item. It shows where the sound plays
// (phone speaker, headphones, Bluetooth, USB, HDMI) and opens Android's
// volume panel, where the output can be switched. DeskDroid writes the state
// to files/status.json and applies changes (TrayControls.kt).
import QtQuick
import QtQuick.Layouts
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents3
import org.kde.plasma.private.kicker as Kicker
import org.kde.kirigami as Kirigami

PlasmoidItem {
    id: root

    Status { id: status }
    Kicker.ProcessRunner { id: runner }

    readonly property var vol: status.valid && status.data.volume ? status.data.volume : null
    readonly property int max: vol && vol.max > 0 ? vol.max : 15
    readonly property int min: vol && vol.min > 0 ? vol.min : 0
    // A change made here shows at once, before status.json catches up.
    property int pending: -1
    property int pendingMute: -1
    readonly property int level: pending >= 0 ? pending : (vol ? vol.level : 0)
    readonly property bool muted: pendingMute >= 0 ? pendingMute === 1 : (vol ? vol.muted : false)
    readonly property int percent: Math.round(level * 100 / max)

    readonly property string iconName: !vol ? "audio-volume-high"
        : (muted || level === 0) ? "audio-volume-muted"
        : percent <= 33 ? "audio-volume-low"
        : percent <= 66 ? "audio-volume-medium"
        : "audio-volume-high"

    function send(what) {
        runner.runCommand("android-open deskdroid:volume:" + what);
        status.soon();
    }
    function setLevel(v) {
        v = Math.max(min, Math.min(max, Math.round(v)));
        pending = v;
        if (v > 0) pendingMute = 0;
        pendingReset.restart();
        sendTimer.restart();
    }
    function toggleMute() {
        pendingMute = muted ? 0 : 1;
        pendingReset.restart();
        send("mute");
    }
    // At most one request every 120 ms while the slider moves.
    Timer { id: sendTimer; interval: 120; onTriggered: if (root.pending >= 0) root.send("set:" + root.pending) }
    Timer { id: pendingReset; interval: 3000; onTriggered: { root.pending = -1; root.pendingMute = -1 } }

    Plasmoid.icon: iconName
    toolTipMainText: "Volume"
    toolTipSubText: !vol ? "" : (muted ? "Muted" : percent + "%") + "\nPlaying on: " + vol.output
    preferredRepresentation: compactRepresentation

    compactRepresentation: MouseArea {
        id: compact
        hoverEnabled: true
        acceptedButtons: Qt.LeftButton | Qt.MiddleButton
        property int wheelDelta: 0
        onClicked: (mouse) => {
            if (mouse.button === Qt.MiddleButton) root.toggleMute();
            else root.expanded = !root.expanded;
        }
        onWheel: (wheel) => {
            var d = wheel.angleDelta.y !== 0 ? wheel.angleDelta.y : -wheel.angleDelta.x;
            wheelDelta += d;
            var steps = Math.trunc(wheelDelta / 120);
            if (steps !== 0) {
                wheelDelta -= steps * 120;
                root.setLevel(root.level + steps);
            }
        }
        Kirigami.Icon {
            anchors.fill: parent
            source: root.iconName
            active: compact.containsMouse
        }
    }

    fullRepresentation: ColumnLayout {
        spacing: Kirigami.Units.largeSpacing
        Layout.minimumWidth: Kirigami.Units.gridUnit * 16
        Layout.preferredWidth: Kirigami.Units.gridUnit * 20
        Layout.minimumHeight: implicitHeight
        Layout.preferredHeight: implicitHeight

        RowLayout {
            spacing: Kirigami.Units.smallSpacing
            Layout.margins: Kirigami.Units.largeSpacing
            Layout.fillWidth: true
            PlasmaComponents3.ToolButton {
                icon.name: root.iconName
                checkable: true
                checked: root.muted
                onClicked: root.toggleMute()
                PlasmaComponents3.ToolTip { text: root.muted ? "Unmute" : "Mute" }
            }
            ColumnLayout {
                spacing: 0
                Layout.fillWidth: true
                PlasmaComponents3.Label { text: "Media volume"; Layout.fillWidth: true }
                PlasmaComponents3.Slider {
                    id: slider
                    Layout.fillWidth: true
                    from: root.min
                    to: root.max
                    stepSize: 1
                    value: root.level
                    enabled: root.vol !== null
                    opacity: root.muted ? 0.5 : 1
                    onMoved: root.setLevel(value)
                }
            }
            PlasmaComponents3.Label {
                text: root.muted ? "Muted" : root.percent + "%"
                horizontalAlignment: Text.AlignRight
                Layout.minimumWidth: Kirigami.Units.gridUnit * 3
            }
        }

        RowLayout {
            visible: root.vol !== null
            spacing: Kirigami.Units.largeSpacing
            Layout.leftMargin: Kirigami.Units.largeSpacing
            Layout.rightMargin: Kirigami.Units.largeSpacing
            Kirigami.Icon {
                source: root.vol ? root.vol.outputIcon : "audio-speakers"
                fallback: "audio-speakers"
                Layout.preferredWidth: Kirigami.Units.iconSizes.medium
                Layout.preferredHeight: Kirigami.Units.iconSizes.medium
            }
            ColumnLayout {
                spacing: 0
                Layout.fillWidth: true
                PlasmaComponents3.Label { text: "Playing on"; opacity: 0.75 }
                PlasmaComponents3.Label {
                    text: root.vol ? root.vol.output : ""
                    elide: Text.ElideRight
                    Layout.fillWidth: true
                }
            }
        }

        RowLayout {
            Layout.margins: Kirigami.Units.largeSpacing
            Layout.alignment: Qt.AlignRight
            PlasmaComponents3.Button {
                text: "Output and Other Volumes…"
                icon.name: "audio-card"
                onClicked: { root.send("panel"); root.expanded = false }
            }
            PlasmaComponents3.Button {
                text: "Sound Settings…"
                icon.name: "configure"
                onClicked: { root.send("settings"); root.expanded = false }
            }
        }
    }
}
