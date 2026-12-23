// The party shapes behind the window: confetti triangles, rings, dots,
// squiggles, pluses and chamfered bars in DD Party's rainbow colours,
// drifting slowly while the window is in front (still otherwise, to spare
// the battery). Laid out from a fixed seed, so it looks the same each time.
import QtQuick

Item {
    id: party
    property int count: 44
    property bool running: true
    property int seed: 7
    clip: true

    readonly property var tints: ["#ff3b9a", "#ffb31a", "#ffe14d", "#3ddc84", "#22c3ee", "#a35cff", "#ff7a1a", "#ffffff"]

    function rand(i, k) { // 0..1, the same for the same (i, k)
        var x = Math.sin((i + 1) * 12.9898 + (k + 1) * 78.233 + party.seed * 37.719) * 43758.5453;
        return x - Math.floor(x);
    }

    Repeater {
        model: party.count
        Item {
            id: bit
            readonly property int kind: Math.floor(party.rand(index, 1) * 6)
            readonly property real size: 16 + party.rand(index, 2) * 38
            readonly property color tint: party.tints[Math.floor(party.rand(index, 3) * party.tints.length)]
            readonly property real drift: 10 + party.rand(index, 6) * 22
            width: size; height: size
            x: party.rand(index, 4) * (party.width - size)
            y: party.rand(index, 5) * (party.height - size)
            opacity: 0.28 + party.rand(index, 7) * 0.4
            rotation: party.rand(index, 8) * 360

            transform: Translate { id: bob; y: 0 }
            SequentialAnimation {
                running: party.running
                loops: Animation.Infinite
                NumberAnimation { target: bob; property: "y"; to: -bit.drift; duration: 4000 + party.rand(index, 9) * 5000; easing.type: Easing.InOutSine }
                NumberAnimation { target: bob; property: "y"; to: 0; duration: 4000 + party.rand(index, 10) * 5000; easing.type: Easing.InOutSine }
            }
            RotationAnimation on rotation {
                running: party.running
                loops: Animation.Infinite
                from: bit.rotation; to: bit.rotation + (party.rand(index, 11) > 0.5 ? 360 : -360)
                duration: 30000 + party.rand(index, 12) * 40000
            }

            // 0: triangle
            Canvas {
                visible: bit.kind === 0
                anchors.fill: parent
                onPaint: {
                    var g = getContext("2d"); g.reset();
                    g.beginPath(); g.moveTo(width / 2, 0); g.lineTo(width, height * 0.87); g.lineTo(0, height * 0.87); g.closePath();
                    g.fillStyle = bit.tint; g.fill();
                }
            }
            // 1: ring
            Rectangle {
                visible: bit.kind === 1
                anchors.fill: parent
                radius: width / 2
                color: "transparent"
                border.color: bit.tint
                border.width: Math.max(3, bit.size / 6)
            }
            // 2: dot
            Rectangle {
                visible: bit.kind === 2
                anchors.centerIn: parent
                width: bit.size * 0.55; height: width; radius: width / 2
                color: bit.tint
            }
            // 3: squiggle
            Canvas {
                visible: bit.kind === 3
                anchors.fill: parent
                onPaint: {
                    var g = getContext("2d"); g.reset();
                    var w = width, h = height;
                    g.beginPath(); g.moveTo(2, h / 2);
                    g.quadraticCurveTo(w / 6, 0, w / 3, h / 2);
                    g.quadraticCurveTo(w / 2, h, w * 2 / 3, h / 2);
                    g.quadraticCurveTo(w * 5 / 6, 0, w - 2, h / 2);
                    g.lineWidth = Math.max(3, w / 7); g.lineCap = "round"; g.strokeStyle = bit.tint; g.stroke();
                }
            }
            // 4: plus
            Item {
                visible: bit.kind === 4
                anchors.fill: parent
                Rectangle { anchors.centerIn: parent; width: parent.width; height: Math.max(4, parent.height / 4); color: bit.tint }
                Rectangle { anchors.centerIn: parent; height: parent.height; width: Math.max(4, parent.width / 4); color: bit.tint }
            }
            // 5: chamfered confetti bar
            Chamfer {
                visible: bit.kind === 5
                anchors.centerIn: parent
                width: bit.size * 1.3; height: bit.size * 0.45
                cut: height / 2; cutAll: true
                fill: bit.tint; edgeWidth: 0
            }
        }
    }
}
