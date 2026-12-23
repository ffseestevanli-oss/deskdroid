// DeskDroid: System Settings › Input & Output › Mouse & Touchpad › Touchpad:
// how the phone's screen works in Touchpad mode. A GestureModule with
// switches only (gesturemodule.h); they're in $HOME/gestures.json too.
#include "gesturemodule.h"

#include <KPluginFactory>

class DeskDroidTouchpad : public GestureModule
{
    Q_OBJECT
public:
    DeskDroidTouchpad(QObject *parent, const KPluginMetaData &data)
        : GestureModule(parent, data,
                        QStringLiteral("The phone's screen in Touchpad mode: one finger moves the pointer, a tap clicks, two fingers that land "
                                       "together scroll, and their tap right-clicks."),
                        {},
                        {
                            {QStringLiteral("enhanced_touchpad"), QStringLiteral("Enhanced Touchpad Mode"),
                             QStringLiteral("While one finger rests on the screen, use a second finger as the mouse button: tap to click, "
                                            "tap twice to double-click, hold to drag. Tap it three times to right-click, or tap twice "
                                            "and hold to hold the right button. To scroll, put both fingers down together."),
                             true},
                        })
    {
    }
};

K_PLUGIN_CLASS_WITH_JSON(DeskDroidTouchpad, "kcm_deskdroidtouchpad.json")

#include "touchpad.moc"
