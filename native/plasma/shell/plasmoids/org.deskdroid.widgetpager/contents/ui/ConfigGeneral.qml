import QtQuick
import QtQuick.Controls as QQC2
import org.kde.kirigami as Kirigami
import org.kde.kcmutils as KCM

KCM.SimpleKCM {
    property alias cfg_showIndicator: showIndicator.checked
    property alias cfg_fadeOnBlank: fadeOnBlank.checked
    property alias cfg_wrapAround: wrapAround.checked
    property alias cfg_autoAdvance: autoAdvance.value

    Kirigami.FormLayout {
        QQC2.CheckBox {
            id: showIndicator
            Kirigami.FormData.label: "Page dots:"
            text: "Show"
        }
        QQC2.CheckBox {
            id: fadeOnBlank
            enabled: showIndicator.checked
            text: "Hide them on blank pages"
        }
        QQC2.CheckBox {
            id: wrapAround
            Kirigami.FormData.label: "Swiping:"
            text: "Go round from the last page to the first"
        }
        QQC2.SpinBox {
            id: autoAdvance
            Kirigami.FormData.label: "Turn pages by itself every:"
            from: 0
            to: 600
            stepSize: 5
            textFromValue: (value, locale) => value === 0 ? "Off" : value + " s"
            valueFromText: (text, locale) => parseInt(text) || 0
        }
    }
}
