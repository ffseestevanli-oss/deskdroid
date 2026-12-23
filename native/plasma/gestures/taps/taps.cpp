// DeskDroid: System Settings › Gestures › Taps (gesturemodule.h).
#include "gesturemodule.h"

#include <KPluginFactory>

class GestureTaps : public GestureModule
{
    Q_OBJECT
public:
    GestureTaps(QObject *parent, const KPluginMetaData &data)
        : GestureModule(parent, data,
                        QStringLiteral("Tap the phone's screen with two or three fingers at once, or pinch two, three or four fingers "
                                       "together. Move a window and Resize a window act on your next drag, within a few seconds. While "
                                       "the game controls are up, they get every touch instead."),
                        {
                            {QStringLiteral("three_finger_tap"), QStringLiteral("Three-finger tap"),
                             QStringLiteral("Put three fingers down together and lift them. The desktop doesn't get the touch, so nothing is "
                                            "clicked."),
                             QStringLiteral("touch_mode")},
                            {QStringLiteral("two_finger_tap"), QStringLiteral("Two-finger tap"),
                             QStringLiteral("Put two fingers down together and lift them. With Do nothing, Touchpad mode right-clicks as "
                                            "before."),
                             QStringLiteral("none")},
                            // Pinches (Gestures.kt's *_FINGER_PINCH): fingers closing in on their middle.
                            {QStringLiteral("three_finger_pinch"), QStringLiteral("Three-finger pinch"),
                             QStringLiteral("Put three fingers down spread out and pinch them together. Close the window closes the "
                                            "window in front, as its close button would."),
                             QStringLiteral("close_window")},
                            {QStringLiteral("four_finger_pinch"), QStringLiteral("Four-finger pinch"),
                             QStringLiteral("Put four fingers down together, spread out, and pinch them together."),
                             QStringLiteral("none")},
                            {QStringLiteral("two_finger_pinch"), QStringLiteral("Two-finger pinch"),
                             QStringLiteral("Pinch two fingers together on the bare desktop, in Direct touch. On a window or a panel the "
                                            "pinch stays the app's (to zoom), and in Touchpad mode it's ignored."),
                             QStringLiteral("none")},
                        })
    {
    }
};

K_PLUGIN_CLASS_WITH_JSON(GestureTaps, "kcm_gesturetaps.json")

#include "taps.moc"
