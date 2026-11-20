// DeskDroid's game launcher window (ddgame-frontend, runtime-wine). Blue, in
// DD Party's shapes: chamfered panels, rainbow bars, confetti drifting behind.
// game-run.sh fills "info" (see frontend/README in tools/game-launchers) and
// acts on "result" once the window closes:
//   action=play|set-folder|winecfg|log|open|setup-mods|close
//   path=<folder>            (open, set-folder)
//   set:KEY=value            (settings the person changed)
import QtQuick
import QtQuick.Window
import QtQuick.Controls.Basic
import QtQuick.Layouts
import QtQuick.Shapes
import Qt.labs.folderlistmodel

Window {
    id: win
    property var info: ({})
    property string result: ""
    property bool done: false
    property string page: info.pick ? "folder" : "play"
    // Settings as the person leaves them: key -> value (strings; toggles "1"/"0").
    property var changed: ({})

    width: 1100; height: 680
    minimumWidth: 820; minimumHeight: 540
    visible: true
    title: (info.name || "Game") + " Launcher"
    color: "#0a2a66"

    readonly property string head: "Orbitron"
    readonly property string body: "Chakra Petch"
    readonly property color ink: "#eaf4ff"
    readonly property color dim: "#9fc3f0"
    readonly property color accent: "#ff3b9a"
    readonly property color cyan: "#22c3ee"
    readonly property color ok: "#3ddc84"
    readonly property color warn: "#ffb31a"
    readonly property color panel: "#b3081d44"

    function val(key, fallback) { return changed[key] !== undefined ? changed[key] : fallback; }
    function setVal(key, v) { var c = Object.assign({}, changed); c[key] = String(v); changed = c; }

    // "Starts TS3W.exe · 4 GB · 1280 x 720 · 30 FPS": what Play will do.
    function playNote() {
        var parts = [];
        if (info.exeShown) parts.push("Starts " + info.exeShown);
        (info.toggles || []).forEach(function (t) {
            if (t.short && val(t.key, t.value ? "1" : "0") === "1") parts.push(t.short);
        });
        (info.settings || []).forEach(function (st) {
            var v = val(st.key, st.value);
            (st.choices || []).forEach(function (c) { if (c.value === v && c.short) parts.push(c.short); });
        });
        return parts.join("  ·  ");
    }

    function finish(action, path) {
        var lines = ["action=" + action];
        if (path) lines.push("path=" + path);
        for (var k in changed) lines.push("set:" + k + "=" + changed[k]);
        result = lines.join("\n") + "\n";
        done = true;
        Qt.exit(0);
    }
    onClosing: if (!done) { finish("close"); }

    // --- the background: deep blue to bright, with the party on top ---------
    Rectangle {
        anchors.fill: parent
        gradient: Gradient {
            GradientStop { position: 0.0; color: "#06183f" }
            GradientStop { position: 0.55; color: "#0b3c8c" }
            GradientStop { position: 1.0; color: "#1767c9" }
        }
    }
    // A soft light behind the play panel.
    Shape {
        anchors.fill: parent
        ShapePath {
            strokeColor: "transparent"
            fillGradient: RadialGradient {
                centerX: win.width * 0.72; centerY: win.height * 0.78; centerRadius: win.width * 0.6
                focalX: centerX; focalY: centerY
                GradientStop { position: 0.0; color: "#5540c8ff" }
                GradientStop { position: 1.0; color: "#0040c8ff" }
            }
            startX: 0; startY: 0
            PathLine { x: win.width; y: 0 }
            PathLine { x: win.width; y: win.height }
            PathLine { x: 0; y: win.height }
            PathLine { x: 0; y: 0 }
        }
    }
    Party {
        anchors.fill: parent
        running: win.active && win.visibility !== Window.Minimized
    }

    // --- header --------------------------------------------------------------
    Item {
        id: header
        anchors { left: parent.left; right: parent.right; top: parent.top }
        height: 92
        Image {
            id: gameIcon
            source: info.icon ? "file://" + info.icon : ""
            visible: status === Image.Ready
            width: 56; height: 56
            sourceSize: Qt.size(112, 112)
            anchors { left: parent.left; leftMargin: 28; verticalCenter: parent.verticalCenter }
        }
        Column {
            anchors { left: gameIcon.visible ? gameIcon.right : parent.left; leftMargin: gameIcon.visible ? 16 : 28; verticalCenter: parent.verticalCenter }
            spacing: 2
            Text {
                text: (info.name || "Game").toUpperCase()
                font.family: win.head; font.pixelSize: 30; font.weight: Font.Bold
                color: win.ink
                style: Text.Raised; styleColor: "#33000000"
            }
            Text {
                text: info.tagline || "on DeskDroid"
                font.family: win.body; font.pixelSize: 15
                color: win.dim
            }
        }
        Row {
            anchors { right: parent.right; rightMargin: 28; verticalCenter: parent.verticalCenter }
            spacing: 10
            Chip { text: info.runtime ? "Wine " + info.runtime : ""; visible: text !== "" }
            Chip { text: info.graphicsShort || ""; visible: text !== ""; tint: info.graphicsOk ? win.ok : win.warn }
        }
        Rainbow {
            anchors { left: parent.left; right: parent.right; bottom: parent.bottom; leftMargin: 28; rightMargin: 28 }
            height: 4
        }
    }

    // --- tabs ------------------------------------------------------------------
    Column {
        id: tabs
        anchors { left: parent.left; top: header.bottom; leftMargin: 28; topMargin: 22 }
        width: 200
        spacing: 8
        Tab { key: "play"; text: "Play" }
        Tab { key: "packs"; text: info.packsLabel || "Packs"; visible: info.packsLabel !== undefined }
        Tab { key: "mods"; text: info.docsLabel || "Saves and mods"; visible: info.docs !== undefined }
        Tab { key: "graphics"; text: "Settings" }
        Tab { key: "help"; text: "Help" }
    }

    // --- the page --------------------------------------------------------------
    Chamfer {
        id: pagePanel
        anchors { left: tabs.right; leftMargin: 20; top: header.bottom; topMargin: 22; right: parent.right; rightMargin: 28; bottom: playBar.top; bottomMargin: 18 }
        fill: win.panel
        edge: "#6622c3ee"
        cut: 22

        Flickable {
            id: flick
            anchors { fill: parent; margins: 26 }
            contentHeight: pages.height
            clip: true
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar { policy: flick.contentHeight > flick.height ? ScrollBar.AsNeeded : ScrollBar.AlwaysOff }

            Column {
                id: pages
                width: flick.width - 12
                spacing: 16

                // ---- Play
                Column {
                    visible: win.page === "play"
                    width: parent.width
                    spacing: 14
                    Heading { text: info.found ? "Ready to play" : "Where is the game?" }
                    Para {
                        visible: !info.found
                        text: "Copy " + (info.name || "the game") + "'s folder to your phone (for example into Games), then press Choose folder. The game files are yours: DeskDroid doesn't come with them."
                    }
                    Status { label: "Game folder"; value: info.found ? (info.gameDirShown || info.gameDir) : "not chosen yet"; good: !!info.found }
                    Status { label: "Graphics"; value: info.graphics || "unknown"; good: !!info.graphicsOk; note: info.graphicsNote || "" }
                    Status { visible: info.packs !== undefined; label: info.packsLabel || "Packs"; value: (info.packs || []).length === 0 ? "none found" : (info.packs.length + " found: " + info.packs.map(function (p) { return p.name; }).join(", ")); good: true }
                    Status { visible: !!info.firstStart; label: "First start"; value: "Wine sets itself up for this game first. That takes a few minutes; later starts are quick."; good: true }
                    Status { visible: info.lastRun === "crashed"; label: "Last time"; value: "The game stopped with an error. Help has its log."; good: false }
                    Row {
                        spacing: 10
                        Action { visible: !!info.found; text: "Change folder"; onClicked: win.page = "folder" }
                        Action { visible: !!info.found && !!info.gameDir; text: "Open game folder"; onClicked: win.finish("open", info.gameDir) }
                    }
                }

                // ---- Packs
                Column {
                    visible: win.page === "packs"
                    width: parent.width
                    spacing: 14
                    Heading { text: info.packsLabel || "Packs" }
                    Para { text: info.packsHint || "" ; visible: text !== "" }
                    Repeater {
                        model: info.packs || []
                        Status { label: "✓"; value: modelData.name; good: true; labelWidth: 30 }
                    }
                    Para { visible: (info.packs || []).length === 0; text: "None found next to the game yet."; color: win.dim }
                }

                // ---- Saves and mods
                Column {
                    visible: win.page === "mods"
                    width: parent.width
                    spacing: 14
                    Heading { text: info.docsLabel || "Saves and mods" }
                    Para { text: info.docsHint || "" ; visible: text !== "" }
                    Status { label: "Folder"; value: info.docs || "made on the first start"; good: !!info.docsExists }
                    Status { visible: !!info.modsSupported; label: "Mods"; value: info.modsReady ? "set up (Mods\\Packages)" : "not set up yet"; good: !!info.modsReady }
                    Row {
                        spacing: 10
                        Action { text: "Open saves folder"; enabled: !!info.docsExists; onClicked: win.finish("open", info.docs) }
                        Action { visible: !!info.modsSupported && !info.modsReady; text: "Set up mods"; enabled: !!info.docs; onClicked: win.finish("setup-mods") }
                        Action { visible: !!info.modsSupported && !!info.modsReady; text: "Open Mods folder"; onClicked: win.finish("open", info.mods) }
                    }
                    Para { visible: !info.docsExists; text: info.docs ? "The game makes this folder on its first start." : "Start the game once and this folder appears."; color: win.dim }
                }

                // ---- Settings
                Column {
                    visible: win.page === "graphics"
                    width: parent.width
                    spacing: 18
                    Heading { text: "Settings" }
                    Repeater {
                        model: info.settings || []
                        Column {
                            id: setting
                            property string settingKey: modelData.key
                            property string settingValue: modelData.value
                            property string settingNote: modelData.note || ""
                            width: pages.width
                            spacing: 8
                            Text { text: modelData.label; font.family: win.body; font.pixelSize: 17; font.weight: Font.DemiBold; color: win.ink }
                            Flow {
                                width: parent.width
                                spacing: 8
                                Repeater {
                                    model: modelData.choices
                                    Pick {
                                        text: modelData.label
                                        checked: win.val(setting.settingKey, setting.settingValue) === modelData.value
                                        onClicked: win.setVal(setting.settingKey, modelData.value)
                                    }
                                }
                            }
                            Para { text: setting.settingNote; visible: text !== ""; color: win.dim; font.pixelSize: 14 }
                        }
                    }
                    Repeater {
                        model: info.toggles || []
                        Row {
                            spacing: 12
                            width: pages.width
                            Toggle {
                                id: tg
                                on: win.val(modelData.key, modelData.value ? "1" : "0") === "1"
                                onClicked: win.setVal(modelData.key, on ? "0" : "1")
                            }
                            Column {
                                width: parent.width - tg.width - 12
                                spacing: 2
                                Text { text: modelData.label; font.family: win.body; font.pixelSize: 17; font.weight: Font.DemiBold; color: win.ink }
                                Para { text: modelData.note || ""; visible: text !== ""; color: win.dim; font.pixelSize: 14; width: parent.width }
                            }
                        }
                    }
                    Para { text: "Settings are saved when you press Play or close this window."; color: win.dim; font.pixelSize: 14 }
                }

                // ---- Help
                Column {
                    visible: win.page === "help"
                    width: parent.width
                    spacing: 14
                    Heading { text: "Help" }
                    Para { text: (info.name || "The game") + " runs with " + (info.wine || "Wine") + " in DeskDroid's x86 system (FEX-Emu). " + (info.graphicsNote || "") }
                    Row {
                        spacing: 10
                        Action { text: "Show the log"; onClicked: win.finish("log") }
                        Action { text: "Wine settings"; onClicked: win.finish("winecfg") }
                    }
                    Para { text: "If the game won't start, send the log from the crash window, or the one Show the log opens."; color: win.dim }
                }
            }
        }
    }

    // --- choosing the game's folder (instead of Wine's folder picker) ---------
    Chamfer {
        id: picker
        visible: win.page === "folder"
        anchors.fill: pagePanel
        fill: "#f2081d44"
        edge: "#8822c3ee"
        cut: 22
        property string dir: info.pickStart || "/"
        FolderListModel {
            id: folders
            folder: "file://" + picker.dir
            showFiles: false
            showDotAndDotDot: false
            showHidden: false
            sortCaseSensitive: false
        }
        Column {
            id: pickHead
            anchors { left: parent.left; right: parent.right; top: parent.top; margins: 26 }
            spacing: 10
            Heading { text: "Where is " + (info.name || "the game") + "?" }
            Para {
                width: parent.width
                text: info.pickError ? info.pickError : "Open the folder you copied " + (info.name || "the game") + " into, then press Use this folder. The game files are yours: DeskDroid doesn't come with them."
                color: info.pickError ? win.warn : win.ink
            }
            Flow {
                width: parent.width
                spacing: 8
                Repeater {
                    model: info.roots || []
                    Pick { text: modelData.label; checked: picker.dir === modelData.path; onClicked: picker.dir = modelData.path }
                }
            }
            Row {
                spacing: 10
                width: parent.width
                Action {
                    id: upBtn
                    text: "Up"
                    enabled: picker.dir !== "/"
                    onClicked: { var d = picker.dir.replace(/\/[^\/]*$/, ""); picker.dir = d === "" ? "/" : d; }
                }
                Text {
                    width: parent.width - upBtn.width - 10
                    anchors.verticalCenter: upBtn.verticalCenter
                    text: picker.dir
                    font.family: win.body; font.pixelSize: 15; color: win.dim
                    elide: Text.ElideLeft
                }
            }
        }
        ListView {
            id: list
            anchors { left: parent.left; right: parent.right; top: pickHead.bottom; bottom: pickFoot.top; margins: 26; topMargin: 12; bottomMargin: 12 }
            clip: true
            model: folders
            spacing: 4
            ScrollBar.vertical: ScrollBar { }
            delegate: Item {
                width: list.width - 12; height: 40
                Rectangle {
                    anchors.fill: parent
                    color: rowArea.containsMouse ? "#3322c3ee" : "#14ffffff"
                }
                Rectangle { width: 4; height: parent.height; color: win.cyan; opacity: 0.8 }
                Text {
                    anchors { left: parent.left; leftMargin: 16; verticalCenter: parent.verticalCenter; right: parent.right; rightMargin: 12 }
                    text: fileName
                    font.family: win.body; font.pixelSize: 16; color: win.ink
                    elide: Text.ElideRight
                }
                MouseArea { id: rowArea; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor
                    onClicked: picker.dir = (picker.dir === "/" ? "" : picker.dir) + "/" + fileName }
            }
            Text {
                visible: list.count === 0
                text: "No folders here."
                font.family: win.body; font.pixelSize: 15; color: win.dim
            }
        }
        Row {
            id: pickFoot
            anchors { right: parent.right; bottom: parent.bottom; margins: 26 }
            spacing: 10
            Action { text: "Cancel"; visible: !!info.found; onClicked: win.page = "play" }
            Action { text: "Use this folder"; onClicked: win.finish("set-folder", picker.dir) }
        }
    }

    // --- the play bar ----------------------------------------------------------
    Item {
        id: playBar
        anchors { left: tabs.right; leftMargin: 20; right: parent.right; rightMargin: 28; bottom: parent.bottom; bottomMargin: 24 }
        height: 84
        Text {
            anchors { left: parent.left; verticalCenter: parent.verticalCenter; right: play.left; rightMargin: 20 }
            text: info.found ? win.playNote() : "Choose the game's folder to play."
            font.family: win.body; font.pixelSize: 15
            color: win.dim
            elide: Text.ElideMiddle
        }
        Item {
            id: play
            anchors { right: parent.right; verticalCenter: parent.verticalCenter }
            width: 300; height: 84
            property bool hot: playArea.containsMouse
            scale: playArea.pressed ? 0.97 : 1
            Behavior on scale { NumberAnimation { duration: 90 } }
            // Glow
            Chamfer {
                anchors { fill: parent; margins: -6 }
                cut: 30; edgeWidth: 0
                fill: play.hot ? "#88ff3b9a" : "#44ff3b9a"
                Behavior on fill { ColorAnimation { duration: 150 } }
            }
            Chamfer {
                anchors.fill: parent
                cut: 26
                fillTop: play.hot ? "#ff5aae" : "#ff3b9a"
                fillBottom: play.hot ? "#e0177a" : "#c8106a"
                edge: "#ffd1e8"; edgeWidth: 2
            }
            Rainbow {
                anchors { left: parent.left; right: parent.right; bottom: parent.bottom; leftMargin: 30; rightMargin: 34; bottomMargin: 12 }
                height: 4; segments: 14
            }
            Text {
                anchors.centerIn: parent
                anchors.verticalCenterOffset: -4
                text: info.found ? "PLAY" : "CHOOSE FOLDER"
                font.family: win.head; font.weight: Font.Black
                font.pixelSize: info.found ? 36 : 22
                font.letterSpacing: info.found ? 6 : 2
                color: "white"
                style: Text.Raised; styleColor: "#55000000"
            }
            MouseArea {
                id: playArea
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: Qt.PointingHandCursor
                onClicked: { if (info.found) win.finish("play"); else win.page = "folder"; }
            }
        }
    }

    // --- small parts -------------------------------------------------------------
    component Tab: Item {
        id: t
        property string key
        property string text
        readonly property bool current: win.page === key
        width: tabs.width; height: visible ? 50 : 0
        Chamfer {
            anchors.fill: parent
            cut: 12
            fill: t.current ? "#e6ffffff" : (ta.containsMouse ? "#4d0a1a3a" : "#33081d44")
            edge: t.current ? "#ffffff" : "#4422c3ee"
        }
        Rectangle {
            visible: t.current
            width: 5; height: parent.height - 20
            anchors { left: parent.left; leftMargin: 10; verticalCenter: parent.verticalCenter }
            color: win.accent
        }
        Text {
            anchors { left: parent.left; leftMargin: 26; verticalCenter: parent.verticalCenter; right: parent.right; rightMargin: 12 }
            text: t.text
            font.family: win.head; font.pixelSize: 15; font.weight: Font.Bold; font.letterSpacing: 1
            color: t.current ? "#0a2a66" : win.ink
            elide: Text.ElideRight
        }
        MouseArea { id: ta; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: win.page = t.key }
    }

    component Heading: Text {
        font.family: win.head; font.pixelSize: 22; font.weight: Font.Bold
        color: win.ink
    }
    component Para: Text {
        width: pages.width
        wrapMode: Text.Wrap
        font.family: win.body; font.pixelSize: 16
        color: win.ink
        lineHeight: 1.15
    }
    component Status: Item {
        id: s
        property string label
        property string value
        property string note: ""
        property bool good: true
        property real labelWidth: 180
        width: pages.width
        height: Math.max(sl.implicitHeight, sv.implicitHeight + (sn.visible ? sn.implicitHeight + 2 : 0)) + 4
        Rectangle { width: 10; height: 10; radius: 5; y: 6; color: s.good ? win.ok : win.warn }
        Text { id: sl; x: 20; width: s.labelWidth - 20; text: s.label; font.family: win.body; font.pixelSize: 16; font.weight: Font.DemiBold; color: win.dim; elide: Text.ElideRight }
        Text { id: sv; x: s.labelWidth; width: s.width - s.labelWidth; text: s.value; font.family: win.body; font.pixelSize: 16; color: win.ink; wrapMode: Text.Wrap }
        Text { id: sn; x: s.labelWidth; anchors.top: sv.bottom; anchors.topMargin: 2; width: s.width - s.labelWidth; text: s.note; visible: s.note !== ""; font.family: win.body; font.pixelSize: 14; color: win.dim; wrapMode: Text.Wrap }
    }
    component Action: Item {
        id: a
        property string text
        signal clicked
        width: at.implicitWidth + 36; height: 42
        opacity: enabled ? 1 : 0.45
        Chamfer {
            anchors.fill: parent
            cut: 10
            fill: aa.pressed ? "#5522c3ee" : (aa.containsMouse ? "#3322c3ee" : "#1a22c3ee")
            edge: win.cyan
        }
        Text { id: at; anchors.centerIn: parent; text: a.text; font.family: win.body; font.pixelSize: 15; font.weight: Font.DemiBold; color: win.ink }
        MouseArea { id: aa; anchors.fill: parent; hoverEnabled: true; enabled: a.enabled; cursorShape: Qt.PointingHandCursor; onClicked: a.clicked() }
    }
    component Pick: Item {
        id: p
        property string text
        property bool checked
        signal clicked
        width: pt.implicitWidth + 32; height: 38
        Chamfer {
            anchors.fill: parent
            cut: 9
            fill: p.checked ? win.accent : (pa.containsMouse ? "#3322c3ee" : "#14ffffff")
            edge: p.checked ? "#ffd1e8" : "#5522c3ee"
        }
        Text { id: pt; anchors.centerIn: parent; text: p.text; font.family: win.body; font.pixelSize: 15; font.weight: p.checked ? Font.Bold : Font.Normal; color: "white" }
        MouseArea { id: pa; anchors.fill: parent; hoverEnabled: true; cursorShape: Qt.PointingHandCursor; onClicked: p.clicked() }
    }
    component Toggle: Item {
        id: tg
        property bool on
        signal clicked
        width: 58; height: 30
        Chamfer { anchors.fill: parent; cut: 8; fill: tg.on ? win.ok : "#33ffffff"; edge: tg.on ? "#c8ffe0" : "#5522c3ee" }
        Chamfer {
            width: 24; height: 22; y: 4
            x: tg.on ? parent.width - width - 4 : 4
            Behavior on x { NumberAnimation { duration: 120 } }
            cut: 6; fill: "white"; edgeWidth: 0
        }
        MouseArea { anchors.fill: parent; cursorShape: Qt.PointingHandCursor; onClicked: tg.clicked() }
    }
    component Chip: Item {
        id: ch
        property string text
        property color tint: win.cyan
        width: ct.implicitWidth + 26; height: 30
        Chamfer { anchors.fill: parent; cut: 8; fill: "#40081d44"; edge: ch.tint }
        Text { id: ct; anchors.centerIn: parent; text: ch.text; font.family: win.body; font.pixelSize: 13; font.weight: Font.DemiBold; color: win.ink }
    }
}
