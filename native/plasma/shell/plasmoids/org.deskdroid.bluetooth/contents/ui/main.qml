// The phone's Bluetooth in the system tray: on or off, its paired devices,
// which are connected (keyboards, mice, headphones, controllers...) and their
// battery. A switch turns it on (Android asks first) and off (Android 12 and
// older; on 13 and newer Android allows that only in its own settings, which
// the switch opens). Pairing and connecting are in Android's Bluetooth
// settings, for the same reason. DeskDroid writes the state to
// files/status.json and handles the requests (TrayControls.kt).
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

    readonly property var bt: status.valid && status.data.bluetooth ? status.data.bluetooth : null
    readonly property bool present: bt !== null && bt.present !== false
    // A switch flipped here shows at once, before status.json catches up.
    property int pendingOn: -1
    readonly property bool on: pendingOn >= 0 ? pendingOn === 1 : (bt ? bt.enabled === true : false)
    readonly property bool permission: bt ? bt.permission !== false : true
    readonly property var devices: bt && bt.devices ? bt.devices : []
    readonly property var connected: devices.filter(function (d) { return d.connected; })

    readonly property string iconName: !on ? "network-bluetooth-inactive"
        : connected.length > 0 ? "network-bluetooth-activated" : "network-bluetooth"
    readonly property string stateText: !present ? "No Bluetooth"
        : !on ? "Off"
        : connected.length === 1 ? "Connected to " + connected[0].name
        : connected.length > 1 ? connected.length + " devices connected"
        : "On, nothing connected"

    function send(what) {
        runner.runCommand("android-open deskdroid:bt:" + what);
        status.soon();
    }
    function setOn(v) {
        if (v === on) return;
        pendingOn = v ? 1 : 0;
        pendingReset.restart();
        send(v ? "on" : "off");
    }
    // Android may ask first, or the switch opened its settings: back to what's true.
    Timer { id: pendingReset; interval: 4000; onTriggered: root.pendingOn = -1 }

    Plasmoid.icon: iconName
    Plasmoid.status: !status.valid || present ? PlasmaCore.Types.ActiveStatus : PlasmaCore.Types.HiddenStatus
    toolTipMainText: "Bluetooth"
    toolTipSubText: stateText
    preferredRepresentation: compactRepresentation

    compactRepresentation: MouseArea {
        id: compact
        hoverEnabled: true
        acceptedButtons: Qt.LeftButton | Qt.MiddleButton
        onClicked: (mouse) => {
            if (mouse.button === Qt.MiddleButton) root.setOn(!root.on);
            else root.expanded = !root.expanded;
        }
        Kirigami.Icon {
            anchors.fill: parent
            source: root.iconName
            fallback: "network-bluetooth"
            active: compact.containsMouse
        }
    }

    function batteryIcon(p) {
        return "battery-" + String(Math.round(p / 10) * 10).padStart(3, "0");
    }

    fullRepresentation: ColumnLayout {
        spacing: Kirigami.Units.largeSpacing
        Layout.minimumWidth: Kirigami.Units.gridUnit * 16
        Layout.preferredWidth: Kirigami.Units.gridUnit * 20
        Layout.minimumHeight: implicitHeight
        Layout.preferredHeight: implicitHeight
        Layout.maximumHeight: Kirigami.Units.gridUnit * 28

        RowLayout {
            spacing: Kirigami.Units.largeSpacing
            Layout.margins: Kirigami.Units.largeSpacing
            Kirigami.Icon {
                source: root.iconName
                fallback: "network-bluetooth"
                Layout.preferredWidth: Kirigami.Units.iconSizes.large
                Layout.preferredHeight: Kirigami.Units.iconSizes.large
            }
            ColumnLayout {
                spacing: 0
                Layout.fillWidth: true
                Kirigami.Heading { level: 2; text: "Bluetooth" }
                PlasmaComponents3.Label {
                    text: root.stateText
                    opacity: 0.75
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                }
            }
            PlasmaComponents3.Switch {
                visible: root.present
                checked: root.on
                onToggled: root.setOn(checked)
                PlasmaComponents3.ToolTip {
                    text: root.on
                        ? (root.bt && root.bt.canTurnOff ? "Turn Bluetooth off" : "Turn Bluetooth off (in the phone's Bluetooth settings)")
                        : "Turn Bluetooth on (the phone asks first)"
                }
            }
        }

        // Android 12+: the device list needs "Nearby devices".
        ColumnLayout {
            visible: root.present && root.on && !root.permission
            spacing: Kirigami.Units.smallSpacing
            Layout.leftMargin: Kirigami.Units.largeSpacing
            Layout.rightMargin: Kirigami.Units.largeSpacing
            PlasmaComponents3.Label {
                text: "Allow DeskDroid to see your Bluetooth devices (Android calls it Nearby devices)."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            PlasmaComponents3.Button {
                text: "Allow…"
                icon.name: "dialog-ok"
                onClicked: root.send("permission")
            }
        }

        PlasmaComponents3.Label {
            visible: root.on && root.permission && root.devices.length === 0
            text: "No paired devices."
            opacity: 0.75
            Layout.leftMargin: Kirigami.Units.largeSpacing
        }

        PlasmaComponents3.ScrollView {
            visible: root.on && root.permission && root.devices.length > 0
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.preferredHeight: Math.min(deviceList.contentHeight, Kirigami.Units.gridUnit * 16)
            ListView {
                id: deviceList
                model: root.devices
                clip: true
                delegate: PlasmaComponents3.ItemDelegate {
                    width: ListView.view.width
                    onClicked: { root.send("settings"); root.expanded = false }
                    contentItem: RowLayout {
                        spacing: Kirigami.Units.largeSpacing
                        Kirigami.Icon {
                            source: modelData.icon
                            fallback: "network-bluetooth"
                            Layout.preferredWidth: Kirigami.Units.iconSizes.medium
                            Layout.preferredHeight: Kirigami.Units.iconSizes.medium
                        }
                        ColumnLayout {
                            spacing: 0
                            Layout.fillWidth: true
                            PlasmaComponents3.Label {
                                text: modelData.name
                                font.bold: modelData.connected
                                elide: Text.ElideRight
                                Layout.fillWidth: true
                            }
                            PlasmaComponents3.Label {
                                text: modelData.connected ? "Connected" : "Paired, not connected"
                                opacity: 0.75
                                font: Kirigami.Theme.smallFont
                            }
                        }
                        Kirigami.Icon {
                            visible: modelData.connected && modelData.battery >= 0
                            source: visible ? root.batteryIcon(modelData.battery) : ""
                            Layout.preferredWidth: Kirigami.Units.iconSizes.small
                            Layout.preferredHeight: Kirigami.Units.iconSizes.small
                        }
                        PlasmaComponents3.Label {
                            visible: modelData.connected && modelData.battery >= 0
                            text: modelData.battery + "%"
                        }
                    }
                    PlasmaComponents3.ToolTip { text: "Connect, disconnect or forget it in the phone's Bluetooth settings" }
                }
            }
        }

        RowLayout {
            visible: root.present
            Layout.margins: Kirigami.Units.largeSpacing
            Layout.alignment: Qt.AlignRight
            PlasmaComponents3.Button {
                text: "Pair a Device…"
                icon.name: "list-add"
                enabled: root.on
                onClicked: { root.send("pair"); root.expanded = false }
            }
            PlasmaComponents3.Button {
                text: "Bluetooth Settings…"
                icon.name: "configure"
                onClicked: { root.send("settings"); root.expanded = false }
            }
        }
    }
}
