// The Widget Pager's page controls, opened from its corner button or by
// tapping the current page's dot. The same things are in the pager's
// right-click menu.
import QtQuick
import QtQuick.Layouts
import org.kde.plasma.components as PlasmaComponents3
import org.kde.kirigami as Kirigami

Rectangle {
    id: bar

    property Item pager
    readonly property Item page: pager.currentPageItem

    width: Math.min(row.implicitWidth + Kirigami.Units.smallSpacing * 2, pager.width)
    height: row.implicitHeight + Kirigami.Units.smallSpacing * 2
    radius: Kirigami.Units.smallSpacing * 2
    color: Qt.rgba(Kirigami.Theme.backgroundColor.r, Kirigami.Theme.backgroundColor.g, Kirigami.Theme.backgroundColor.b, 0.92)
    border.color: Qt.rgba(Kirigami.Theme.textColor.r, Kirigami.Theme.textColor.g, Kirigami.Theme.textColor.b, 0.2)
    clip: true

    component Tool: PlasmaComponents3.ToolButton {
        display: PlasmaComponents3.AbstractButton.IconOnly
        PlasmaComponents3.ToolTip.text: text
        PlasmaComponents3.ToolTip.visible: hovered
        PlasmaComponents3.ToolTip.delay: Kirigami.Units.toolTipDelay
    }

    RowLayout {
        id: row
        anchors.centerIn: parent
        spacing: 0

        Tool {
            text: "Move Page Left"
            icon.name: "go-previous"
            visible: bar.pager.pageCount > 1
            enabled: bar.pager.currentPage > 0
            onClicked: bar.pager.movePage(bar.pager.currentPage, bar.pager.currentPage - 1)
        }
        PlasmaComponents3.Label {
            Layout.leftMargin: Kirigami.Units.smallSpacing
            Layout.rightMargin: Kirigami.Units.smallSpacing
            visible: bar.pager.pageCount > 0
            textFormat: Text.PlainText
            text: (bar.pager.currentPage + 1) + " / " + bar.pager.pageCount
        }
        Tool {
            text: "Move Page Right"
            icon.name: "go-next"
            visible: bar.pager.pageCount > 1
            enabled: bar.pager.currentPage < bar.pager.pageCount - 1
            onClicked: bar.pager.movePage(bar.pager.currentPage, bar.pager.currentPage + 1)
        }
        Kirigami.Separator {
            Layout.fillHeight: true
            Layout.margins: Kirigami.Units.smallSpacing
        }
        Tool {
            text: "Add Blank Page"
            icon.name: "list-add"
            onClicked: bar.pager.addBlankPage(bar.pager.pageCount === 0 ? -1 : bar.pager.currentPage)
        }
        Tool {
            text: bar.page ? "Configure " + bar.page.title + "…" : ""
            icon.name: "configure"
            visible: bar.page !== null && !bar.page.blank && bar.page.canConfigure
            onClicked: bar.page.configure()
        }
        Tool {
            text: "Move Widget to Desktop"
            icon.name: "draw-arrow-up"
            visible: bar.page !== null && !bar.page.blank
            onClicked: bar.pager.moveToDesktop(bar.pager.currentPage)
        }
        Tool {
            text: bar.page && bar.page.blank ? "Remove Blank Page" : "Remove Widget"
            icon.name: "edit-delete-remove"
            visible: bar.page !== null
            onClicked: bar.page.remove()
        }
        Tool {
            text: "Close"
            icon.name: "dialog-close"
            onClicked: bar.pager.controlsOpen = false
        }
    }
}
