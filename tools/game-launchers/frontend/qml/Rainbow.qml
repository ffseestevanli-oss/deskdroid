// DD Party's rainbow bar: equal segments, red to magenta.
import QtQuick

Row {
    id: r
    property int segments: 20
    property real gap: 2
    height: 4
    spacing: gap
    readonly property var colors: ["#ff3b5c", "#ff7a1a", "#ffb31a", "#ffe14d", "#b6ef3d", "#3ddc84",
        "#1fd1b5", "#22c3ee", "#3b8bff", "#6f6bff", "#a35cff", "#d24dff", "#ff4fd8", "#ff3b9a"]
    Repeater {
        model: r.segments
        Rectangle {
            width: (r.width - r.gap * (r.segments - 1)) / r.segments
            height: r.height
            color: r.colors[Math.floor(index * r.colors.length / r.segments)]
        }
    }
}
