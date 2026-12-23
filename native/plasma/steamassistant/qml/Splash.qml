// The splash deskdroid-steam shows while Steam starts (steam-assistant
// --splash FILE): Steam's icon, what is happening (the last line of FILE,
// set by main.cpp) and how long it has taken. Under FEX-Emu Steam needs a
// minute or more before its first window; this window closes when it shows.
import QtQuick
import QtQuick.Window
import "."

Window {
    id: root
    property string status: "Starting Steam"
    property int seconds: 0
    title: "Starting Steam"
    width: 420
    height: 300
    minimumWidth: 320
    minimumHeight: 260
    flags: Qt.Window | Qt.FramelessWindowHint
    color: Party.bg
    visible: true

    Rectangle {
        anchors.fill: parent
        color: "transparent"
        border.color: Party.border
        border.width: 1
    }
    // The 4 px rainbow line at the top, as on the assistant's screens.
    Rectangle {
        anchors.top: parent.top
        width: parent.width
        height: 4
        gradient: Gradient {
            orientation: Gradient.Horizontal
            GradientStop { position: 0.0; color: Party.red }
            GradientStop { position: 0.17; color: Party.orange }
            GradientStop { position: 0.33; color: Party.yellow }
            GradientStop { position: 0.5; color: Party.green }
            GradientStop { position: 0.67; color: Party.cyan }
            GradientStop { position: 0.83; color: Party.purple }
            GradientStop { position: 1.0; color: Party.pink }
        }
    }

    Column {
        anchors.centerIn: parent
        width: parent.width - 48
        spacing: 14

        Image {
            id: logo
            anchors.horizontalCenter: parent.horizontalCenter
            source: splashIcon
            sourceSize.width: 96
            sourceSize.height: 96
            width: 96
            height: 96
            fillMode: Image.PreserveAspectFit
            smooth: true
            // A slow breath, so the window never looks frozen.
            SequentialAnimation on opacity {
                loops: Animation.Infinite
                NumberAnimation { from: 1; to: 0.55; duration: 900; easing.type: Easing.InOutSine }
                NumberAnimation { from: 0.55; to: 1; duration: 900; easing.type: Easing.InOutSine }
            }
        }
        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            text: "STEAM"
            color: Party.text
            font.family: Party.heading
            font.weight: Font.Black
            font.pixelSize: 26
        }
        RainbowBar {
            width: parent.width
            implicitHeight: 18
            indeterminate: true
        }
        Text {
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.WordWrap
            text: root.status
            color: Party.textSoft
            font.family: Party.body
            font.pixelSize: 15
        }
        Text {
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.WordWrap
            text: root.seconds < 3 ? "" : root.seconds + " s" + (root.seconds > 20 ? "  ·  Steam runs through FEX-Emu, its first window takes a minute or two" : "")
            color: Party.dim
            font.family: Party.body
            font.pixelSize: 12
        }
    }
}
