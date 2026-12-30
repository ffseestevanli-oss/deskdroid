// The phone's connection in the system tray: Wi-Fi or mobile signal, wired,
// or offline. DeskDroid writes it to files/status.json (PhoneStatus.kt,
// TrayControls.kt). The popup lists nearby Wi-Fi networks and joins one with
// a password typed here (Android asks once to save it). Turning Wi-Fi on or
// off is Android's own Wi-Fi panel, since Android 10 doesn't let apps do it.
import QtQuick
import QtQuick.Layouts
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents3
import org.kde.plasma.extras as PlasmaExtras
import org.kde.plasma.private.kicker as Kicker
import org.kde.kirigami as Kirigami

PlasmoidItem {
    id: root

    Status { id: status }
    Kicker.ProcessRunner { id: runner }

    readonly property var net: status.valid && status.data.network ? status.data.network : null
    readonly property string type: net ? net.type : "none"
    readonly property int level: net ? net.level : -1
    readonly property bool online: net ? net.internet : false
    readonly property bool airplane: net ? net.airplane : false
    readonly property var wifi: status.valid && status.data.wifi ? status.data.wifi : null
    readonly property bool wifiOn: wifi ? wifi.enabled === true : false
    readonly property string ssid: wifi && wifi.ssid ? wifi.ssid : ""
    readonly property var networks: wifi && wifi.networks ? wifi.networks : []
    // The network whose password row is open.
    property string chosen: ""

    function send(what) {
        runner.runCommand("android-open deskdroid:" + what);
        status.soon();
    }
    // Names and passwords go as hex UTF-8, so no character can break the request.
    function hex(s) {
        var out = "";
        for (var i = 0; i < s.length; i++) {
            var c = s.codePointAt(i);
            if (c > 0xffff) i++;
            var b = c < 0x80 ? [c]
                : c < 0x800 ? [0xc0 | (c >> 6), 0x80 | (c & 63)]
                : c < 0x10000 ? [0xe0 | (c >> 12), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63)]
                : [0xf0 | (c >> 18), 0x80 | ((c >> 12) & 63), 0x80 | ((c >> 6) & 63), 0x80 | (c & 63)];
            for (var j = 0; j < b.length; j++) out += (b[j] < 16 ? "0" : "") + b[j].toString(16);
        }
        return out;
    }
    function join(name, password) {
        send("wifi:connect:" + hex(name) + ":" + hex(password || ""));
        chosen = "";
        expanded = false;
    }
    function wifiIcon(level) {
        return level < 0 ? "network-wireless-connected-100"
            : ["network-wireless-connected-00", "network-wireless-connected-25", "network-wireless-connected-50",
               "network-wireless-connected-75", "network-wireless-connected-100"][Math.max(0, Math.min(4, level))];
    }
    function securityText(s) {
        return s === "open" ? "Open" : s === "sae" ? "WPA3" : s === "psk" ? "WPA2" : s === "wep" ? "WEP"
            : s === "eap" ? "Enterprise" : s === "owe" ? "Enhanced Open" : "";
    }
    onExpandedChanged: if (expanded) { chosen = ""; send("wifi:scan"); }

    readonly property string iconName: {
        if (!net) return "network-offline"
        if (type === "none") return airplane ? "network-flightmode-on" : "network-offline"
        if (type === "wifi") return wifiIcon(level)
        if (type === "mobile") return "network-mobile-" + (level < 0 ? 100 : [0, 20, 40, 80, 100][level])
        if (type === "vpn") return "network-vpn"
        return "network-wired"
    }
    readonly property string title: {
        if (!net) return "Network"
        switch (type) {
        case "wifi": return ssid || "Wi-Fi"
        case "mobile": return "Mobile data"
        case "ethernet": return "Wired (Ethernet or USB)"
        case "bluetooth": return "Bluetooth tethering"
        case "vpn": return "VPN"
        case "none": return airplane ? "Airplane mode" : "Not connected"
        default: return "Connected"
        }
    }
    readonly property string signalText: level < 0 ? "" : ["No signal", "Weak signal", "Fair signal", "Good signal", "Excellent signal"][level]
    readonly property string stateText: !net || type === "none" ? "No connection"
        : (online ? "Connected to the internet" : "Connected, no internet") + (signalText ? " · " + signalText : "")

    function speed(kbps) {
        return kbps >= 1000 ? (kbps / 1000).toFixed(kbps >= 10000 ? 0 : 1) + " Mbit/s" : kbps + " kbit/s"
    }

    Plasmoid.icon: iconName
    toolTipMainText: title
    toolTipSubText: stateText
    preferredRepresentation: compactRepresentation

    compactRepresentation: MouseArea {
        hoverEnabled: true
        onClicked: root.expanded = !root.expanded
        Kirigami.Icon {
            anchors.fill: parent
            source: root.iconName
            active: parent.containsMouse
        }
    }

    fullRepresentation: ColumnLayout {
        spacing: Kirigami.Units.largeSpacing
        Layout.minimumWidth: Kirigami.Units.gridUnit * 16
        Layout.preferredWidth: Kirigami.Units.gridUnit * 18
        Layout.minimumHeight: implicitHeight
        Layout.preferredHeight: implicitHeight
        Layout.maximumHeight: Kirigami.Units.gridUnit * 32

        RowLayout {
            spacing: Kirigami.Units.largeSpacing
            Layout.margins: Kirigami.Units.largeSpacing
            Kirigami.Icon {
                source: root.iconName
                Layout.preferredWidth: Kirigami.Units.iconSizes.large
                Layout.preferredHeight: Kirigami.Units.iconSizes.large
            }
            ColumnLayout {
                spacing: 0
                Layout.fillWidth: true
                Kirigami.Heading { level: 2; text: root.title }
                PlasmaComponents3.Label {
                    text: root.stateText
                    opacity: 0.75
                    wrapMode: Text.WordWrap
                    Layout.fillWidth: true
                }
            }
        }
        GridLayout {
            visible: root.net !== null && root.type !== "none"
            columns: 2
            columnSpacing: Kirigami.Units.largeSpacing
            Layout.leftMargin: Kirigami.Units.largeSpacing
            Layout.rightMargin: Kirigami.Units.largeSpacing
            PlasmaComponents3.Label { text: "Download:"; opacity: 0.75; visible: root.net && root.net.downKbps > 0 }
            PlasmaComponents3.Label { text: root.net ? root.speed(root.net.downKbps) : ""; visible: root.net && root.net.downKbps > 0 }
            PlasmaComponents3.Label { text: "Upload:"; opacity: 0.75; visible: root.net && root.net.upKbps > 0 }
            PlasmaComponents3.Label { text: root.net ? root.speed(root.net.upKbps) : ""; visible: root.net && root.net.upKbps > 0 }
            PlasmaComponents3.Label { text: "Metered:"; opacity: 0.75 }
            PlasmaComponents3.Label { text: root.net && root.net.metered ? "Yes" : "No" }
            PlasmaComponents3.Label { text: "VPN:"; opacity: 0.75; visible: root.net && root.net.vpn && root.type !== "vpn" }
            PlasmaComponents3.Label { text: "On"; visible: root.net && root.net.vpn && root.type !== "vpn" }
        }
        Kirigami.Separator { Layout.fillWidth: true; visible: root.wifi !== null && root.wifi.present !== false }

        RowLayout {
            visible: root.wifi !== null && root.wifi.present !== false
            spacing: Kirigami.Units.largeSpacing
            Layout.leftMargin: Kirigami.Units.largeSpacing
            Layout.rightMargin: Kirigami.Units.largeSpacing
            Kirigami.Heading { level: 3; text: "Wi-Fi"; Layout.fillWidth: true }
            PlasmaComponents3.ToolButton {
                visible: root.wifiOn && root.wifi.permission === true
                icon.name: "view-refresh"
                onClicked: root.send("wifi:scan")
                PlasmaComponents3.ToolTip { text: "Look for networks again" }
            }
            PlasmaComponents3.Switch {
                checked: root.wifiOn
                // Android 10+ lets only its own Wi-Fi panel turn Wi-Fi on or off.
                onToggled: { checked = Qt.binding(function () { return root.wifiOn; }); root.send("wifi:panel"); }
                PlasmaComponents3.ToolTip { text: (root.wifiOn ? "Turn Wi-Fi off" : "Turn Wi-Fi on") + " (in the phone's Wi-Fi panel)" }
            }
        }

        // Android ties the list of networks to the location permission and Location being on.
        ColumnLayout {
            visible: root.wifiOn && (root.wifi.permission !== true || root.wifi.locationOn === false)
            spacing: Kirigami.Units.smallSpacing
            Layout.leftMargin: Kirigami.Units.largeSpacing
            Layout.rightMargin: Kirigami.Units.largeSpacing
            PlasmaComponents3.Label {
                text: root.wifi && root.wifi.permission !== true
                    ? "To list nearby networks, Android needs DeskDroid to have the location permission. DeskDroid doesn't use your location."
                    : "To list nearby networks, Android needs Location to be on."
                wrapMode: Text.WordWrap
                Layout.fillWidth: true
            }
            PlasmaComponents3.Button {
                text: root.wifi && root.wifi.permission !== true ? "Allow…" : "Turn On Location…"
                icon.name: "dialog-ok"
                onClicked: {
                    if (root.wifi.permission !== true) root.send("wifi:permission");
                    else { root.send("settings:location"); root.expanded = false; }
                }
            }
        }

        PlasmaComponents3.Label {
            visible: root.wifiOn && root.wifi.permission === true && root.wifi.locationOn !== false && root.networks.length === 0
            text: "Looking for networks…"
            opacity: 0.75
            Layout.leftMargin: Kirigami.Units.largeSpacing
        }

        PlasmaComponents3.ScrollView {
            visible: root.wifiOn && root.networks.length > 0
            Layout.fillWidth: true
            Layout.fillHeight: true
            Layout.preferredHeight: Math.min(networkList.contentHeight, Kirigami.Units.gridUnit * 14)
            ListView {
                id: networkList
                model: root.networks
                clip: true
                delegate: PlasmaComponents3.ItemDelegate {
                    id: row
                    width: ListView.view.width
                    readonly property bool open: root.chosen === modelData.ssid
                    readonly property bool needsPassword: modelData.security === "psk" || modelData.security === "sae" || modelData.security === "wep"
                    onClicked: {
                        if (modelData.connected) return;
                        if (modelData.security === "eap") { root.send("wifi:settings"); root.expanded = false; return; }
                        if (!needsPassword) { root.join(modelData.ssid, ""); return; }
                        root.chosen = open ? "" : modelData.ssid;
                    }
                    contentItem: ColumnLayout {
                        spacing: Kirigami.Units.smallSpacing
                        RowLayout {
                            spacing: Kirigami.Units.largeSpacing
                            Kirigami.Icon {
                                source: root.wifiIcon(modelData.level)
                                Layout.preferredWidth: Kirigami.Units.iconSizes.medium
                                Layout.preferredHeight: Kirigami.Units.iconSizes.medium
                            }
                            ColumnLayout {
                                spacing: 0
                                Layout.fillWidth: true
                                PlasmaComponents3.Label {
                                    text: modelData.ssid
                                    font.bold: modelData.connected
                                    elide: Text.ElideRight
                                    Layout.fillWidth: true
                                }
                                PlasmaComponents3.Label {
                                    text: (modelData.connected ? "Connected · " : "") + root.securityText(modelData.security) + " · " + modelData.band
                                    opacity: 0.75
                                    font: Kirigami.Theme.smallFont
                                }
                            }
                            Kirigami.Icon {
                                visible: modelData.security !== "open" && modelData.security !== "owe"
                                source: "object-locked"
                                Layout.preferredWidth: Kirigami.Units.iconSizes.small
                                Layout.preferredHeight: Kirigami.Units.iconSizes.small
                            }
                        }
                        // The password, typed on the desktop.
                        RowLayout {
                            visible: row.open
                            spacing: Kirigami.Units.smallSpacing
                            PlasmaExtras.PasswordField {
                                id: password
                                Layout.fillWidth: true
                                placeholderText: "Password"
                                onVisibleChanged: if (visible) { text = ""; forceActiveFocus(); }
                                onAccepted: if (text.length > 0) root.join(modelData.ssid, text)
                            }
                            PlasmaComponents3.Button {
                                text: "Connect"
                                enabled: password.text.length >= (modelData.security === "wep" ? 5 : 8)
                                onClicked: root.join(modelData.ssid, password.text)
                            }
                        }
                        PlasmaComponents3.Label {
                            visible: row.open
                            text: "<a href=\"#\">Saved on the phone already? Connect in the Wi-Fi panel</a>"
                            font: Kirigami.Theme.smallFont
                            onLinkActivated: { root.send("wifi:panel"); root.expanded = false; }
                        }
                    }
                }
            }
        }

        RowLayout {
            Layout.margins: Kirigami.Units.largeSpacing
            Layout.alignment: Qt.AlignRight
            PlasmaComponents3.Button {
                text: "Wi-Fi Settings…"
                icon.name: "network-wireless"
                onClicked: { root.send("wifi:settings"); root.expanded = false }
            }
            PlasmaComponents3.Button {
                text: "Phone's Network Settings…"
                icon.name: "configure"
                onClicked: { root.send("settings:network"); root.expanded = false }
            }
        }
    }
}
