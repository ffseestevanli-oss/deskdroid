// DeskDroid: System Settings › Input & Output › Mouse & Touchpad › Mouse:
// the pointer's speed for the touchpad (the phone's screen in Touchpad mode
// and the touchpad overlay) and for a real mouse, scrolling's speed and
// direction (two fingers and the overlay's scroll strip), the double-click
// time, and the buttons swapped for a left hand. A GestureModule with
// switches and numbers (gesturemodule.h), in $HOME/gestures.json like the
// other pages; the app (Gestures.kt, NativeDesk.kt's Touchpad) applies them
// to the next touch. The ids and defaults match Gestures.kt.
#include "gesturemodule.h"

#include <KPluginFactory>

class DeskDroidMouse : public GestureModule
{
    Q_OBJECT
public:
    DeskDroidMouse(QObject *parent, const KPluginMetaData &data)
        : GestureModule(parent, data,
                        QStringLiteral("How the pointer moves and the buttons work: on the phone's screen in Touchpad mode, on the "
                                       "touchpad overlay and its scroll strip, and with a mouse connected to the phone."),
                        {},
                        {
                            {QStringLiteral("left_handed"), QStringLiteral("Left-handed (swap the left and right buttons)"),
                             QStringLiteral("For the touchpad's taps, the overlay's L and R buttons and a connected mouse."), false},
                            {QStringLiteral("natural_scroll"), QStringLiteral("Natural scrolling"),
                             QStringLiteral("The page follows your fingers, as on a phone. Off: it moves the other way, like a mouse wheel."), true},
                        },
                        {
                            {QStringLiteral("pointer_speed"), QStringLiteral("Touchpad pointer speed"),
                             QStringLiteral("How far the pointer moves for a finger's move on the touchpad. 100% is the speed before this setting."),
                             20, 400, 100, QStringLiteral("%")},
                            {QStringLiteral("mouse_speed"), QStringLiteral("Mouse pointer speed"),
                             QStringLiteral("A mouse connected to the phone, while the desktop has it captured."), 20, 400, 100, QStringLiteral("%")},
                            {QStringLiteral("scroll_speed"), QStringLiteral("Scrolling speed"),
                             QStringLiteral("Two fingers on the touchpad and the overlay's scroll strip."), 20, 400, 100, QStringLiteral("%")},
                            {QStringLiteral("double_click_ms"), QStringLiteral("Double-click time"),
                             QStringLiteral("How soon a second tap must follow the first to double-click, or to start a drag."), 150, 800, 300,
                             QStringLiteral(" ms")},
                        })
    {
        m_switchesTitle = QStringLiteral("Buttons and scrolling:");
    }
};

K_PLUGIN_CLASS_WITH_JSON(DeskDroidMouse, "kcm_deskdroidmouse.json")

#include "mouse.moc"
