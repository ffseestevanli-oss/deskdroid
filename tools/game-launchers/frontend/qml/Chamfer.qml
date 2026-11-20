// A DD Party panel: a rectangle with its top-left and bottom-right corners
// cut off (all four with cutAll), a fill and an edge line.
import QtQuick
import QtQuick.Shapes

Item {
    id: c
    property color fill: "#cc0a1a3a"
    property color edge: "#5522c3ee"
    property real edgeWidth: 1.5
    property real cut: 14
    property bool cutAll: false
    // Optional gradient fill (top to bottom) instead of fill.
    property color fillTop: "transparent"
    property color fillBottom: "transparent"
    readonly property bool gradientFill: fillTop.a > 0 || fillBottom.a > 0

    Shape {
        anchors.fill: parent
        layer.enabled: true
        layer.samples: 4
        ShapePath {
            fillColor: c.fill
            fillGradient: LinearGradient {
                x1: 0; y1: 0; x2: 0; y2: c.height
                GradientStop { position: 0; color: c.gradientFill ? c.fillTop : c.fill }
                GradientStop { position: 1; color: c.gradientFill ? c.fillBottom : c.fill }
            }
            strokeColor: c.edgeWidth > 0 ? c.edge : "transparent"
            strokeWidth: c.edgeWidth
            joinStyle: ShapePath.MiterJoin
            startX: c.cut; startY: 0
            PathLine { x: c.width - (c.cutAll ? c.cut : 0); y: 0 }
            PathLine { x: c.width; y: c.cutAll ? c.cut : 0 }
            PathLine { x: c.width; y: c.height - c.cut }
            PathLine { x: c.width - c.cut; y: c.height }
            PathLine { x: c.cutAll ? c.cut : 0; y: c.height }
            PathLine { x: 0; y: c.height - (c.cutAll ? c.cut : 0) }
            PathLine { x: 0; y: c.cut }
            PathLine { x: c.cut; y: 0 }
        }
    }
}
