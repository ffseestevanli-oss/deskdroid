// DeskDroid: System Settings › Gestures › Taps (gesturemodule.h).
#include "gesturemodule.h"

#include <KPluginFactory>

class GestureTaps : public GestureModule
{
    Q_OBJECT
public:
    GestureTaps(QObject *parent, const KPluginMetaData &data)
        : GestureModule(parent, data,
                        QStringLiteral("Tap the phone's screen with two or three fingers at once. Move a window and Resize a window act on your next "
                                       "drag, within a few seconds."),
                        {
                            {QStringLiteral("three_finger_tap"), QStringLiteral("Three-finger tap"),
                             QStringLiteral("Put three fingers down together and lift them. The desktop doesn't get the touch, so nothing is "
                                            "clicked."),
                             QStringLiteral("touch_mode")},
                            {QStringLiteral("two_finger_tap"), QStringLiteral("Two-finger tap"),
                             QStringLiteral("Put two fingers down together and lift them. With Do nothing, Touchpad mode right-clicks as "
                                            "before."),
                             QStringLiteral("none")},
                        })
    {
    }
};

K_PLUGIN_CLASS_WITH_JSON(GestureTaps, "kcm_gesturetaps.json")

#include "taps.moc"
