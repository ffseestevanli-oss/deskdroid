// The Widget Pager's page dots. A hollow dot is a blank page. On a blank
// page they fade out after a moment, so only the wallpaper shows.
import QtQuick
import org.kde.plasma.plasmoid
import org.kde.kirigami as Kirigami

Item {
    id: indicator

    property Item pager

    readonly property int dot: Math.round(Kirigami.Units.smallSpacing * 1.5)
    readonly property int gap: Kirigami.Units.smallSpacing
    width: dots.width + gap * 2
    height: dot + gap * 2

    property bool awake: true
    function poke() {
        awake = true;
        sleep.restart();
    }
    Timer {
        id: sleep
        interval: 2500
        onTriggered: indicator.awake = false
    }

    readonly property bool shown: Plasmoid.configuration.showIndicator && pager.pageCount > 1
        && (!pager.currentIsBlank || !Plasmoid.configuration.fadeOnBlank
            || awake || pager.moving || pager.editing || pager.controlsOpen || here.hovered)
    opacity: shown ? 1 : 0
    visible: opacity > 0
    Behavior on opacity { NumberAnimation { duration: Kirigami.Units.longDuration } }

    HoverHandler { id: here }
    WheelHandler {
        acceptedDevices: PointerDevice.Mouse | PointerDevice.TouchPad
        onWheel: event => indicator.pager.wheelStep(event.angleDelta.y !== 0 ? event.angleDelta.y : event.angleDelta.x)
    }

    // A dark pill keeps the dots readable on any wallpaper or widget.
    Rectangle {
        anchors.fill: parent
        radius: height / 2
        color: Qt.rgba(0, 0, 0, 0.28)
    }

    Row {
        id: dots
        anchors.centerIn: parent
        spacing: indicator.gap

        Repeater {
            model: indicator.pager.pageCount

            Rectangle {
                id: d
                required property int index
                readonly property bool current: index === indicator.pager.currentPage
                readonly property bool blankPage: indicator.pager.pages[index] ? indicator.pager.pages[index].blank : false
                width: indicator.dot
                height: indicator.dot
                radius: width / 2
                color: blankPage ? "transparent" : "white"
                border.color: "white"
                border.width: blankPage ? Math.max(1, Math.round(indicator.dot / 4)) : 0
                opacity: current ? 1 : 0.45
                scale: current ? 1.25 : 1
                Behavior on scale { NumberAnimation { duration: Kirigami.Units.shortDuration } }

                // A bigger target than the dot itself, for fingers.
                TapHandler {
                    margin: indicator.gap
                    // The current page's dot opens the page controls (for fingers).
                    onTapped: {
                        if (d.current && !Plasmoid.immutable && !indicator.pager.editing) indicator.pager.controlsOpen = !indicator.pager.controlsOpen;
                        else indicator.pager.goTo(d.index, true);
                    }
                }
            }
        }
    }
}
