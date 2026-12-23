// One page of the Widget Pager: a widget (a Plasma applet, Android widgets
// included) filling the page, or a blank page that shows only the wallpaper.
import QtQuick
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents3
import org.kde.kirigami as Kirigami
import org.kde.ksvg as KSvg

Item {
    id: page

    property string key                 // "a<applet id>" or "b<random>" (blank)
    property Item pager                 // main.qml's root
    property var applet: null           // Plasma::Applet
    property Item appletItem: null      // its PlasmoidItem
    property int pageIndex: 0
    readonly property bool blank: key.charAt(0) === "b"
    readonly property string title: applet ? applet.title : ""
    readonly property bool canConfigure: applet !== null && applet.hasConfigurationInterface

    x: pageIndex * width
    width: pager ? pager.width : 0
    height: parent ? parent.height : 0
    // Only the pages in view are shown, which also stops hidden Android
    // widgets from fetching frames.
    visible: pager ? Math.abs(pageIndex - pager.position) < 0.999 : false

    function hold(a, item) {
        applet = a;
        appletItem = item;
        if (!item) {
            // Not made yet (the applet is still loading): once it is.
            Qt.callLater(function () {
                if (page.applet === a && !page.appletItem) {
                    var i = page.pager.itemFor(a);
                    if (i) page.hold(a, i);
                }
            });
            return;
        }
        item.anchors.fill = undefined;
        item.parent = holder;
        item.anchors.fill = holder;
        item.visible = true;
    }

    // Lets go of the applet's item before the page goes, so it isn't
    // destroyed with the page (it may be moving to the desktop).
    function release() {
        if (appletItem && appletItem.parent === holder) {
            appletItem.anchors.fill = undefined;
            appletItem.parent = null;
        }
        appletItem = null;
    }

    function configure() {
        var a = applet ? applet.internalAction("configure") : null;
        if (a) a.trigger();
    }

    // A widget is removed the usual way (with Plasma's Undo notification);
    // removeApplet() then takes its page away.
    function remove() {
        if (blank) {
            pager.removeBlankPage(pageIndex);
            return;
        }
        var a = applet ? applet.internalAction("remove") : null;
        if (a) a.trigger();
    }

    // The background the widget asks for, as on the desktop. Android widgets
    // and blank pages draw none.
    readonly property int hints: applet ? applet.effectiveBackgroundHints : 0
    readonly property bool framed: !blank && appletItem !== null
        && (hints & (PlasmaCore.Types.StandardBackground | PlasmaCore.Types.TranslucentBackground)) !== 0

    KSvg.FrameSvgItem {
        id: frame
        anchors.fill: parent
        visible: page.framed
        imagePath: (page.hints & PlasmaCore.Types.TranslucentBackground) ? "widgets/translucentbackground" : "widgets/background"
    }

    Item {
        id: holder
        anchors.fill: parent
        anchors.leftMargin: page.framed ? frame.margins.left : 0
        anchors.topMargin: page.framed ? frame.margins.top : 0
        anchors.rightMargin: page.framed ? frame.margins.right : 0
        anchors.bottomMargin: page.framed ? frame.margins.bottom : 0
    }

    // A blank page: the wheel turns pages here (on a widget it's the widget's).
    WheelHandler {
        enabled: page.blank
        acceptedDevices: PointerDevice.Mouse | PointerDevice.TouchPad
        onWheel: event => page.pager.wheelStep(event.angleDelta.y !== 0 ? event.angleDelta.y : event.angleDelta.x)
    }

    // In edit mode a blank page says what it is.
    PlasmaComponents3.Label {
        anchors.centerIn: parent
        visible: page.blank && page.pager && (page.pager.editing || page.pager.controlsOpen)
        textFormat: Text.PlainText
        text: "Blank page"
        opacity: 0.8
    }
}
