// A DD Party panel: a rectangle with its top-left and bottom-right corners
// cut off (all four with cutAll), a fill and an edge line. Drawn with Canvas,
// which every Qt Quick renderer draws (Shapes came out empty on a phone with
// the software renderer).
import QtQuick

Canvas {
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

    renderStrategy: Canvas.Cooperative
    onFillChanged: requestPaint()
    onEdgeChanged: requestPaint()
    onEdgeWidthChanged: requestPaint()
    onCutChanged: requestPaint()
    onFillTopChanged: requestPaint()
    onFillBottomChanged: requestPaint()
    onWidthChanged: requestPaint()
    onHeightChanged: requestPaint()

    onPaint: {
        var g = getContext("2d");
        g.reset();
        var w = width, h = height, k = Math.min(cut, w / 2, h / 2), a = cutAll ? k : 0;
        var e = edgeWidth > 0 ? edgeWidth / 2 : 0;
        g.beginPath();
        g.moveTo(k + e, e);
        g.lineTo(w - a - e, e);
        g.lineTo(w - e, a + e);
        g.lineTo(w - e, h - k - e);
        g.lineTo(w - k - e, h - e);
        g.lineTo(a + e, h - e);
        g.lineTo(e, h - a - e);
        g.lineTo(e, k + e);
        g.closePath();
        if (gradientFill) {
            var gr = g.createLinearGradient(0, 0, 0, h);
            gr.addColorStop(0, fillTop);
            gr.addColorStop(1, fillBottom);
            g.fillStyle = gr;
        } else {
            g.fillStyle = fill;
        }
        g.fill();
        if (edgeWidth > 0) {
            g.lineWidth = edgeWidth;
            g.lineJoin = "miter";
            g.strokeStyle = edge;
            g.stroke();
        }
    }
}
