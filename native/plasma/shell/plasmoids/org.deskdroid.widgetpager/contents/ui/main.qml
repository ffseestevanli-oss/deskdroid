// Widget Pager: a stack of widgets on the desktop, one per page, that you
// swipe through sideways, like the widget stacks on a phone's home screen.
//
// It is a small containment of its own (X-Plasma-ContainmentType
// CustomEmbedded, like Plasma's Grouping widget), so the widgets in it are
// real Plasma applets, kept in its own section of the desktop's settings.
// The phone's Android widgets are plasmoids too (org.deskdroid.android.*,
// AndroidWidgets.kt), so they go in the same way.
//
// Putting a widget in:
//  - drag it from Add Widgets onto the pager (Plasma's or the Android section);
//  - or drag a widget that's already on the desktop onto it (the desktop's
//    side of that is desktopcontainment/pager-drop.py).
// Each widget becomes a page after the one showing. Blank pages show nothing,
// so swiping to one leaves just the wallpaper.
//
// The page order is the pageOrder setting: "a<applet id>" for a widget and
// "b<random>" for a blank page. Pages are positioned by hand in a Flickable,
// not made by a ListView or Repeater: those destroy their delegates, and the
// applets' items live inside them.
import QtQuick
import QtQuick.Layouts
import org.kde.plasma.plasmoid
import org.kde.plasma.core as PlasmaCore
import org.kde.plasma.components as PlasmaComponents3
import org.kde.kirigami as Kirigami
import org.kde.ksvg as KSvg
import org.kde.draganddrop as DnD

ContainmentItem {
    id: root

    readonly property string pluginId: "org.deskdroid.widgetpager"

    // The pager has no frame of its own: each widget page draws the
    // background its widget asks for, and a blank page draws nothing.
    Plasmoid.backgroundHints: PlasmaCore.Types.NoBackground

    Layout.minimumWidth: Kirigami.Units.gridUnit * 6
    Layout.minimumHeight: Kirigami.Units.gridUnit * 4
    Layout.preferredWidth: Kirigami.Units.gridUnit * 20
    Layout.preferredHeight: Kirigami.Units.gridUnit * 11

    // Set by the desktop while one of its widgets is dragged over the pager.
    property bool dropHighlight: false

    // The pages, in order: Page items (Page.qml).
    property var pages: []
    readonly property int pageCount: pages.length
    property int currentPage: 0
    readonly property Item currentPageItem: pages.length > 0 ? pages[Math.max(0, Math.min(currentPage, pages.length - 1))] : null
    readonly property bool currentIsBlank: currentPageItem ? currentPageItem.blank : false

    // Where the next widget added goes in the order (-1: after the current page).
    property int insertAt: -1
    // The page saved last time, until the widgets have loaded or the user turns a page.
    property int wantedPage: -1
    property bool snapping: false

    readonly property bool editing: (Plasmoid.containment && Plasmoid.containment.corona && Plasmoid.containment.corona.editMode) || false

    readonly property real position: flick.width > 0 ? flick.contentX / flick.width : 0
    readonly property bool moving: flick.moving || slide.running

    property Component pageComponent: Qt.createComponent("Page.qml")

    // ---- pages -------------------------------------------------------------

    function keyOf(applet) { return "a" + applet.id; }
    function newBlankKey() { return "b" + Date.now().toString(36) + Math.floor(Math.random() * 0xffff).toString(36); }

    function pageIndexOfApplet(applet) {
        for (var i = 0; i < pages.length; i++) if (pages[i].applet === applet) return i;
        return -1;
    }

    function makePage(key, applet) {
        if (pageComponent.status === Component.Error) {
            console.warn("Widget Pager: Page.qml:", pageComponent.errorString());
            return null;
        }
        var page = pageComponent.createObject(strip, { key: key, pager: root });
        if (applet) page.hold(applet, root.itemFor(applet));
        return page;
    }

    // Lays the pages out in this order and saves it.
    function setPages(list) {
        for (var i = 0; i < list.length; i++) list[i].pageIndex = i;
        pages = list;
        var keys = list.map(function (p) { return p.key; });
        // Not while loading: widgets still to come would drop out of the saved order.
        if (wantedPage < 0 && JSON.stringify(keys) !== JSON.stringify(Array.from(Plasmoid.configuration.pageOrder || []))) {
            Plasmoid.configuration.pageOrder = keys;
        }
        var at = wantedPage >= 0 ? wantedPage : currentPage;
        snapTo(Math.max(0, Math.min(at, list.length - 1)), false);
    }

    // A widget arrived: dropped on the pager, moved in from the desktop, or
    // loaded at start (then its place is already in pageOrder).
    function addApplet(applet) {
        if (pageIndexOfApplet(applet) >= 0) return;
        var key = keyOf(applet);
        var page = makePage(key, applet);
        if (!page) return;
        var list = pages.slice();
        var order = Array.from(Plasmoid.configuration.pageOrder || []);
        var saved = order.indexOf(key);
        var at;
        if (saved >= 0) {
            // Restored: before the first page that comes after it in the saved order.
            at = list.length;
            for (var i = 0; i < list.length; i++) {
                var j = order.indexOf(list[i].key);
                if (j > saved) { at = i; break; }
            }
        } else {
            wantedPage = -1;
            at = insertAt >= 0 ? Math.min(insertAt, list.length) : Math.min(currentPage + 1, list.length);
            if (list.length === 0) at = 0;
        }
        insertAt = -1;
        list.splice(at, 0, page);
        setPages(list);
        if (saved < 0) goTo(at, true);
        else if (wantedPage >= 0 && order.every(function (k) { return list.some(function (pg) { return pg.key === k; }); })) loaded();
    }

    // Everything saved is back: the page shown and the order are saved again from now on.
    function loaded() {
        wantedPage = -1;
        setPages(pages.slice());
    }

    function removeApplet(applet) {
        var i = pageIndexOfApplet(applet);
        if (i < 0) return;
        wantedPage = -1;
        var page = pages[i];
        page.release();
        var list = pages.slice();
        list.splice(i, 1);
        page.destroy();
        setPages(list);
    }

    function addBlankPage(after) {
        var at = (after === undefined ? currentPage : after) + 1;
        var list = pages.slice();
        at = Math.max(0, Math.min(at, list.length));
        var page = makePage(newBlankKey(), null);
        if (!page) return;
        wantedPage = -1;
        list.splice(at, 0, page);
        setPages(list);
        goTo(at, true);
    }

    function removeBlankPage(index) {
        var page = pages[index];
        if (!page || !page.blank) return;
        wantedPage = -1;
        var list = pages.slice();
        list.splice(index, 1);
        page.destroy();
        setPages(list);
    }

    function movePage(from, to) {
        if (from < 0 || from >= pages.length || to < 0 || to >= pages.length || from === to) return;
        wantedPage = -1;
        var list = pages.slice();
        var p = list.splice(from, 1)[0];
        list.splice(to, 0, p);
        setPages(list);
        goTo(to, true);
    }

    // The page's widget goes back onto the desktop, next to the pager.
    function moveToDesktop(index) {
        var page = pages[index];
        var host = Plasmoid.containment;
        if (!page || page.blank || !host) return;
        var applet = page.applet;
        var hostItem = hostContainmentItem();
        var w = Math.round(root.width), h = Math.round(root.height);
        var pos = hostItem ? root.mapToItem(hostItem, root.width + Kirigami.Units.gridUnit, 0) : Qt.point(-1, -1);
        if (hostItem && pos.x + w > hostItem.width) pos = root.mapToItem(hostItem, -w - Kirigami.Units.gridUnit, 0);
        page.release();
        host.addApplet(applet, Qt.rect(Math.round(pos.x), Math.round(pos.y), w, h));
    }

    // The desktop's ContainmentItem (the pager's applet container's parents).
    function hostContainmentItem() {
        for (var p = root.parent; p; p = p.parent) {
            if (p.plasmoid && p.plasmoid !== Plasmoid && p.plasmoid.isContainment) return p;
        }
        return null;
    }

    // Called by the desktop (pager-drop.py) when one of its widgets is
    // dropped on the pager: the widget moves in, as a page after this one.
    function adopt(applet, appletItem) {
        if (!applet || applet === Plasmoid || applet.pluginName === pluginId) return;
        if (applet.immutable || Plasmoid.immutable) return;
        insertAt = currentPage + (pages.length > 0 ? 1 : 0);
        if (appletItem) appletItem.parent = null;
        Plasmoid.addApplet(applet, Qt.rect(0, 0, -1, -1));
    }

    Containment.onAppletAdded: (applet, geometry) => root.addApplet(applet)
    Containment.onAppletRemoved: applet => root.removeApplet(applet)

    Component.onCompleted: {
        // The saved blank pages and the widgets already loaded, in the saved
        // order; widgets that load later find their places in addApplet().
        var order = Array.from(Plasmoid.configuration.pageOrder || []);
        wantedPage = Math.max(0, Plasmoid.configuration.currentPage);
        var list = [];
        for (var i = 0; i < order.length; i++) {
            if (order[i].charAt(0) === "b") {
                var page = makePage(order[i], null);
                if (page) list.push(page);
            }
        }
        var applets = Plasmoid.applets;
        for (var k = 0; k < applets.length; k++) {
            var p = makePage(keyOf(applets[k]), applets[k]);
            if (p) list.push(p);
        }
        var rank = function (key) { var r = order.indexOf(key); return r < 0 ? order.length : r; };
        list.sort(function (a, b) { return rank(a.key) - rank(b.key); });
        setPages(list);
        // Every saved widget is in: the saved page is final.
        if (order.every(function (key) { return list.some(function (pg) { return pg.key === key; }); })) loaded();
    }

    // ---- moving between pages ---------------------------------------------

    function goTo(index, animated) {
        if (pages.length === 0) { currentPage = 0; return; }
        if (Plasmoid.configuration.wrapAround) index = (index % pages.length + pages.length) % pages.length;
        index = Math.max(0, Math.min(index, pages.length - 1));
        snapTo(index, animated);
    }

    function snapTo(index, animated) {
        // cancelFlick() ends the movement, whose handler mustn't snap again.
        snapping = true;
        flick.cancelFlick();
        slide.stop();
        snapping = false;
        if (animated) wantedPage = -1;
        currentPage = index;
        if (wantedPage < 0 && Plasmoid.configuration.currentPage !== index) Plasmoid.configuration.currentPage = index;
        var x = index * flick.width;
        if (animated && flick.width > 0 && Math.abs(flick.contentX - x) > 0.5) {
            slide.to = x;
            slide.start();
        } else {
            flick.contentX = x;
        }
        indicator.poke();
    }

    function next() { goTo(currentPage + 1, true) }
    function previous() { goTo(currentPage - 1, true) }

    // Mouse wheels and touchpads: one page per notch (or per swipe's worth).
    property real wheelSum: 0
    function wheelStep(delta) {
        wheelSum += delta;
        if (Math.abs(wheelSum) >= 120) {
            if (wheelSum < 0) next(); else previous();
            wheelSum = 0;
        }
        wheelReset.restart();
    }
    Timer { id: wheelReset; interval: 400; onTriggered: root.wheelSum = 0 }

    Timer {
        interval: Math.max(3, Plasmoid.configuration.autoAdvance) * 1000
        running: Plasmoid.configuration.autoAdvance > 0 && root.pageCount > 1 && !root.editing
            && !hover.hovered && !flick.moving && !root.dropHighlight
        repeat: true
        onTriggered: {
            if (root.currentPage >= root.pageCount - 1) root.snapTo(0, true);
            else root.next();
        }
    }

    // ---- the strip of pages -----------------------------------------------

    HoverHandler { id: hover }

    Flickable {
        id: flick
        anchors.fill: parent
        clip: true
        contentWidth: Math.max(1, root.pageCount) * width
        contentHeight: height
        flickableDirection: Flickable.HorizontalFlick
        boundsBehavior: Flickable.DragOverBounds
        interactive: root.pageCount > 1
        pressDelay: 0

        property int dragFrom: 0
        onDragStarted: dragFrom = root.currentPage
        onDragEnded: {
            var moved = contentX / width - dragFrom;
            var v = horizontalVelocity;
            var target = dragFrom;
            if (moved > 0.15 || (v > Kirigami.Units.gridUnit * 10 && moved > 0)) target = dragFrom + 1;
            else if (moved < -0.15 || (v < -Kirigami.Units.gridUnit * 10 && moved < 0)) target = dragFrom - 1;
            // After the release: the Flickable starts its own flick first.
            Qt.callLater(() => root.goTo(Math.max(0, Math.min(target, root.pageCount - 1)), true));
        }
        onMovementEnded: if (!slide.running && !root.snapping && !dragging) root.snapTo(Math.max(0, Math.min(Math.round(contentX / Math.max(1, width)), root.pageCount - 1)), true)
        onWidthChanged: if (!slide.running) contentX = root.currentPage * width

        NumberAnimation {
            id: slide
            target: flick
            property: "contentX"
            duration: Kirigami.Units.longDuration
            easing.type: Easing.OutCubic
        }

        Item {
            id: strip
            width: flick.contentWidth
            height: flick.height
        }
    }

    // ---- empty, drop and edit states ---------------------------------------

    // Nothing in it yet.
    ColumnLayout {
        anchors.centerIn: parent
        width: Math.min(parent.width - Kirigami.Units.largeSpacing * 2, Kirigami.Units.gridUnit * 16)
        visible: root.pageCount === 0
        spacing: Kirigami.Units.smallSpacing

        Kirigami.Icon {
            Layout.alignment: Qt.AlignHCenter
            Layout.preferredWidth: Kirigami.Units.iconSizes.large
            Layout.preferredHeight: Kirigami.Units.iconSizes.large
            visible: root.height > Kirigami.Units.gridUnit * 7
            source: "view-pages-overview"
        }
        PlasmaComponents3.Label {
            Layout.fillWidth: true
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.Wrap
            textFormat: Text.PlainText
            text: "Drag widgets here. Each one gets its own page."
        }
        PlasmaComponents3.Button {
            Layout.alignment: Qt.AlignHCenter
            visible: root.height > Kirigami.Units.gridUnit * 6
            icon.name: "list-add"
            text: "Add Blank Page"
            onClicked: root.addBlankPage(-1)
        }
    }

    // An empty pager, or one that's only blank pages, still shows its outline
    // while the mouse is over it or the desktop is being edited, so it can be found.
    KSvg.FrameSvgItem {
        anchors.fill: parent
        imagePath: "widgets/viewitem"
        prefix: "hover"
        opacity: (root.pageCount === 0 || (root.currentIsBlank && (hover.hovered || root.editing))) && !root.dropHighlight ? 0.6 : 0
        visible: opacity > 0
        Behavior on opacity { NumberAnimation { duration: Kirigami.Units.shortDuration } }
    }

    // Something's being dragged over: it will become a page.
    Rectangle {
        anchors.fill: parent
        visible: root.dropHighlight || dropArea.hovering
        radius: Kirigami.Units.smallSpacing
        color: Qt.rgba(Kirigami.Theme.highlightColor.r, Kirigami.Theme.highlightColor.g, Kirigami.Theme.highlightColor.b, 0.25)
        border.color: Kirigami.Theme.highlightColor
        border.width: 2

        PlasmaComponents3.Label {
            anchors.centerIn: parent
            width: parent.width - Kirigami.Units.largeSpacing * 2
            horizontalAlignment: Text.AlignHCenter
            wrapMode: Text.Wrap
            textFormat: Text.PlainText
            text: "Add as a page"
            font.bold: true
        }
    }

    DnD.DropArea {
        id: dropArea
        anchors.fill: parent
        preventStealing: true
        property bool hovering: false

        function wanted(event) {
            var f = event.mimeData.formats;
            if (f.indexOf("text/x-plasmoidservicename") >= 0) {
                // No pager inside a pager.
                var name = "";
                try {
                    var data = event.mimeData.getDataAsByteArray("text/x-plasmoidservicename");
                    name = typeof data === "string" ? data : String.fromCharCode.apply(null, new Uint8Array(data));
                } catch (e) {}
                return name.split("\n").indexOf(root.pluginId) < 0;
            }
            return f.indexOf("text/x-plasmoidinstanceid") >= 0;
        }

        onDragEnter: event => {
            if (Plasmoid.immutable || !wanted(event)) { event.ignore(); return; }
            hovering = true;
        }
        onDragLeave: hovering = false
        onDrop: event => {
            hovering = false;
            if (Plasmoid.immutable || !wanted(event)) { event.ignore(); return; }
            root.insertAt = root.currentPage + (root.pageCount > 0 ? 1 : 0);
            root.processMimeData(event.mimeData, event.x, event.y);
            event.accept(event.proposedAction);
        }
    }

    // Page controls: the corner button (shown while the mouse is over the
    // pager) or a tap on the current page's dot opens them. Not in the
    // desktop's edit mode: there Plasma disables a widget's insides while the
    // mouse is over it (so it can be moved), which greyed these out. The
    // right-click menu has the same things.
    property bool controlsOpen: false
    onEditingChanged: if (editing) controlsOpen = false
    Timer {
        interval: 8000
        running: root.controlsOpen && !hover.hovered
        onTriggered: root.controlsOpen = false
    }

    PlasmaComponents3.ToolButton {
        anchors.top: parent.top
        anchors.right: parent.right
        anchors.margins: Kirigami.Units.smallSpacing
        visible: !root.editing && !Plasmoid.immutable && !root.controlsOpen && hover.hovered && root.pageCount > 0
        display: PlasmaComponents3.AbstractButton.IconOnly
        icon.name: "view-more-horizontal-symbolic"
        text: "Page Controls"
        PlasmaComponents3.ToolTip.text: text
        PlasmaComponents3.ToolTip.visible: hovered
        PlasmaComponents3.ToolTip.delay: Kirigami.Units.toolTipDelay
        onClicked: root.controlsOpen = true
    }

    PageToolbar {
        anchors.top: parent.top
        anchors.horizontalCenter: parent.horizontalCenter
        anchors.topMargin: Kirigami.Units.smallSpacing
        pager: root
        visible: root.controlsOpen && !root.editing && !Plasmoid.immutable
    }

    // The page dots.
    PageIndicator {
        id: indicator
        anchors.bottom: parent.bottom
        anchors.horizontalCenter: parent.horizontalCenter
        anchors.bottomMargin: Kirigami.Units.smallSpacing
        pager: root
    }

    // ---- the pager's right-click menu (shown with the desktop's own) --------

    Plasmoid.contextualActions: [
        PlasmaCore.Action {
            text: "Previous Page"
            icon.name: "go-previous"
            visible: root.pageCount > 1
            enabled: root.currentPage > 0 || Plasmoid.configuration.wrapAround
            onTriggered: root.previous()
        },
        PlasmaCore.Action {
            text: "Next Page"
            icon.name: "go-next"
            visible: root.pageCount > 1
            enabled: root.currentPage < root.pageCount - 1 || Plasmoid.configuration.wrapAround
            onTriggered: root.next()
        },
        PlasmaCore.Action {
            isSeparator: true
        },
        PlasmaCore.Action {
            text: "Add Blank Page"
            icon.name: "list-add"
            visible: !Plasmoid.immutable
            onTriggered: root.addBlankPage(root.pageCount === 0 ? -1 : root.currentPage)
        },
        PlasmaCore.Action {
            text: root.currentPageItem && !root.currentIsBlank ? "Configure " + root.currentPageItem.title + "…" : "Configure Widget…"
            icon.name: "configure"
            visible: root.currentPageItem !== null && !root.currentIsBlank && root.currentPageItem.canConfigure
            onTriggered: root.currentPageItem.configure()
        },
        PlasmaCore.Action {
            text: "Move Page Left"
            icon.name: "go-previous-skip"
            visible: !Plasmoid.immutable && root.pageCount > 1
            enabled: root.currentPage > 0
            onTriggered: root.movePage(root.currentPage, root.currentPage - 1)
        },
        PlasmaCore.Action {
            text: "Move Page Right"
            icon.name: "go-next-skip"
            visible: !Plasmoid.immutable && root.pageCount > 1
            enabled: root.currentPage < root.pageCount - 1
            onTriggered: root.movePage(root.currentPage, root.currentPage + 1)
        },
        PlasmaCore.Action {
            text: "Move Widget to Desktop"
            icon.name: "draw-arrow-up"
            visible: !Plasmoid.immutable && root.currentPageItem !== null && !root.currentIsBlank
            onTriggered: root.moveToDesktop(root.currentPage)
        },
        PlasmaCore.Action {
            text: root.currentIsBlank ? "Remove Blank Page" : "Remove This Page's Widget"
            icon.name: "edit-delete-remove"
            visible: !Plasmoid.immutable && root.currentPageItem !== null
            onTriggered: root.currentPageItem.remove()
        }
    ]
}
