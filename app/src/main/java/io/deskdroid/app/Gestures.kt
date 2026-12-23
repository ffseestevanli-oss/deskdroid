package io.deskdroid.app

import android.content.Context
import android.os.FileObserver
import org.json.JSONObject
import java.io.File

/**
 * The phone's touch gestures on the desktop: swipes in from the screen's
 * corners and edges, and a three-finger tap. Which action each one does is set in
 * System Settings › Gestures (native/plasma/gestures), which saves
 * $HOME/gestures.json (the app's files/), for example:
 *   {"bottom_left": "keyboard", "bottom_right": "dd_menu", "right": "none", "three_finger_tap": "touch_mode",
 *    "mode_indicator": true}
 * A gesture the file leaves out keeps its default. The file is watched, so a
 * change in System Settings applies to the next touch.
 */
object Gestures {
    const val FILE = "gestures.json"

    // Gestures (the file's keys).
    const val BOTTOM_LEFT = "bottom_left"   // swipe up from the bottom left corner
    const val BOTTOM_RIGHT = "bottom_right" // swipe up from the bottom right corner
    const val BOTTOM = "bottom"             // swipe up from the bottom edge (between the corners)
    const val LEFT = "left"                 // swipe in from the left edge
    const val RIGHT = "right"               // swipe in from the right edge
    const val TOP = "top"                   // swipe down from the top edge
    const val THREE_FINGER_TAP = "three_finger_tap" // three fingers tapped once, together
    const val TWO_FINGER_TAP = "two_finger_tap" // two fingers tapped once, together (Do nothing: Touchpad's right click)
    // Fingers pinched together (System Settings › Gestures › Taps & Pinches). Two fingers only on the
    // bare desktop in Direct touch, so an app's own pinch to zoom stays the app's.
    const val TWO_FINGER_PINCH = "two_finger_pinch"
    const val THREE_FINGER_PINCH = "three_finger_pinch"
    const val FOUR_FINGER_PINCH = "four_finger_pinch"
    // Three fingers together (System Settings › Gestures › Edge Swipes): swiped one way, or resting.
    const val THREE_FINGER_UP = "three_finger_up"
    const val THREE_FINGER_DOWN = "three_finger_down"
    const val THREE_FINGER_LEFT = "three_finger_left"
    const val THREE_FINGER_RIGHT = "three_finger_right"
    const val THREE_FINGER_HOLD = "three_finger_hold" // Move/Resize a window: the window under them follows the fingers
    val THREE_FINGER_GESTURES = listOf(THREE_FINGER_TAP, THREE_FINGER_UP, THREE_FINGER_DOWN, THREE_FINGER_LEFT,
        THREE_FINGER_RIGHT, THREE_FINGER_HOLD)

    // Actions (the file's values). The same list is in native/plasma/gestures/gesturemodule.h.
    const val NONE = "none"                 // nothing: the touch goes to the desktop (and Android) as usual
    const val DD_MENU = "dd_menu"           // the DD menu
    const val KEYBOARD = "keyboard"         // the phone's keyboard, up or away
    const val TOUCH_MODE = "touch_mode"     // Touchpad <-> Direct touch
    const val START_MENU = "start_menu"     // Plasma's start menu
    const val OVERVIEW = "overview"         // KWin's Overview
    const val SHOW_DESKTOP = "show_desktop" // every window out of the way (KWin's Show Desktop, sliding off screen), or back
    const val MINIMIZE_ALL = "minimize_all" // every window minimized into its taskbar entry, or back
    const val SWITCH_WINDOW = "switch_window" // the window used before (Alt+Tab)
    const val BACK = "back"                 // the phone's Back: Escape, or out of edit mode
    const val APP_DRAWER = "app_drawer"     // the phone's app drawer (PhoneAppDrawer), while the APP_DRAWER switch is on

    const val MOVE_WINDOW = "move_window"   // the next drag moves the window under it (Meta+drag)
    const val RESIZE_WINDOW = "resize_window" // the next drag resizes it from the nearest corner or edge (Meta+right-drag)

    // The focused window (KWin's shortcuts): maximize or restore, minimize, snap to a half
    // (Quick Tile; again on the same side restores it), full screen or not, close.
    const val MAXIMIZE = "maximize"
    const val MINIMIZE = "minimize" // the front window, into its taskbar entry
    const val SNAP_LEFT = "snap_left"
    const val SNAP_RIGHT = "snap_right"
    const val SNAP_TOP = "snap_top"
    const val SNAP_BOTTOM = "snap_bottom"
    const val FULLSCREEN = "fullscreen"
    const val CLOSE_WINDOW = "close_window"

    val ACTIONS = setOf(NONE, DD_MENU, KEYBOARD, TOUCH_MODE, START_MENU, OVERVIEW, SHOW_DESKTOP, MINIMIZE_ALL, SWITCH_WINDOW, BACK, APP_DRAWER,
        MOVE_WINDOW, RESIZE_WINDOW, MAXIMIZE, MINIMIZE, SNAP_LEFT, SNAP_RIGHT, SNAP_TOP, SNAP_BOTTOM, FULLSCREEN, CLOSE_WINDOW)

    /** Before anything is set: the corner swipes DeskDroid always had, a three-finger tap switches the touch mode. */
    val DEFAULTS = mapOf(
        BOTTOM_LEFT to KEYBOARD,
        BOTTOM_RIGHT to NONE, // the DD menu is the app drawer's second page now (swipe sideways in the drawer)
        BOTTOM to APP_DRAWER, // swipe up for the app drawer, as on a phone's home screen
        LEFT to NONE,
        RIGHT to NONE,
        TOP to NONE,    // Android's own: its status bar
        THREE_FINGER_TAP to TOUCH_MODE,
        TWO_FINGER_TAP to NONE,
        THREE_FINGER_UP to MAXIMIZE,
        THREE_FINGER_DOWN to MINIMIZE, // the front window into the taskbar (Minimize all windows is the other choice)
        THREE_FINGER_LEFT to NONE,
        THREE_FINGER_RIGHT to NONE,
        THREE_FINGER_HOLD to MOVE_WINDOW,
        TWO_FINGER_PINCH to NONE,
        THREE_FINGER_PINCH to CLOSE_WINDOW, // the front window
        FOUR_FINGER_PINCH to NONE,
    )

    // On/off switches (the file's true/false values), also in System Settings › Gestures.
    const val MODE_INDICATOR = "mode_indicator" // the touch mode's icon in the system tray (org.deskdroid.touchmode reads it itself)

    // The app drawer: off, the app_drawer action does nothing (its edge is Android's again) and the DD menu has no Apps tile.
    const val APP_DRAWER_ON = "app_drawer_on"
    // The Private Space as a locked section of the app drawer, and out of Plasma's menus and search (NativeDesk.writeAndroidApps).
    // Off, the drawer leaves it out and Plasma's menus list it as before (Android Apps › Private Space).
    const val PRIVATE_SPACE = "private_space"
    // A quick swipe up from anywhere on the desktop opens the app drawer, as on a launcher's home screen (Direct touch only).
    const val DRAWER_ANYWHERE = "drawer_anywhere"
    // The desktop's programs as the app drawer's last section, under their categories (DesktopPrograms).
    const val DESKTOP_PROGRAMS = "desktop_programs"
    // Etherium's own touch gestures, read by the browser itself (native/firefox/etherium/touch), listed
    // here for the defaults: one finger swiped sideways across a page for Back and Forward, and pulled
    // down at a page's top to refresh.
    const val ETHERIUM_SWIPE_NAV = "etherium_swipe_nav"
    const val ETHERIUM_PULL_REFRESH = "etherium_pull_refresh"

    // Enhanced Touchpad Mode (System Settings › Mouse & Touchpad › Touchpad): while one finger
    // rests, another finger's tap clicks and its hold holds the left button; three of its taps
    // right-click, two taps then a hold holds the right button. Two-finger scrolling and the
    // two-finger tap need both fingers down together. Off: Touchpad mode as before.
    const val ENHANCED_TOUCHPAD = "enhanced_touchpad"

    // System Settings › Mouse & Touchpad › Mouse (native/plasma/gestures/mouse): the mouse buttons
    // swapped (the touchpad's clicks, the overlay's L and R, a real mouse's buttons), and natural
    // scrolling (the content follows the fingers; off: the other way, like a wheel).
    const val LEFT_HANDED = "left_handed"
    const val NATURAL_SCROLL = "natural_scroll"

    // The file's version: before 2, three fingers down defaulted to Show the desktop, and the
    // settings page saves every gesture, so a file without it holding show_desktop there means
    // the old default: it reads as Minimize (the front window). The page writes 2 on save.
    const val VERSION = "version"

    val SWITCH_DEFAULTS = mapOf(
        MODE_INDICATOR to true,
        ENHANCED_TOUCHPAD to true,
        LEFT_HANDED to false,
        NATURAL_SCROLL to true,
        APP_DRAWER_ON to true,
        DRAWER_ANYWHERE to true,
        PRIVATE_SPACE to true,
        DESKTOP_PROGRAMS to true,
        ETHERIUM_SWIPE_NAV to true,
        ETHERIUM_PULL_REFRESH to true,
    )

    // Numbers (the file's numbers), also in System Settings › Gestures (gesturemodule.h's NumberInfo).
    const val BOTTOM_GRACE = "bottom_grace" // dp: how far up from the very bottom a bottom-edge swipe may start

    // System Settings › Mouse & Touchpad › Mouse, in percent of the old fixed speeds, and ms.
    const val POINTER_SPEED = "pointer_speed" // the touchpad (the screen in Touchpad mode, the overlay)
    const val MOUSE_SPEED = "mouse_speed"     // a real mouse while captured
    const val SCROLL_SPEED = "scroll_speed"   // two-finger scrolling and the overlay's scroll strip
    const val DOUBLE_CLICK = "double_click_ms" // how soon a second tap makes a double click (or a drag)

    /** Default, lowest and highest. */
    val NUMBERS = mapOf(BOTTOM_GRACE to Triple(32, 8, 120), POINTER_SPEED to Triple(100, 20, 400),
        MOUSE_SPEED to Triple(100, 20, 400), SCROLL_SPEED to Triple(100, 20, 400), DOUBLE_CLICK to Triple(300, 150, 800))
    @Volatile private var numbers: Map<String, Int> = NUMBERS.mapValues { it.value.first }

    /** A number from the file, or its default. */
    fun number(id: String): Int = numbers[id] ?: NUMBERS[id]?.first ?: 0

    /** The Private Space is in the app drawer only, not in Plasma's menus. */
    fun privateSpaceInDrawer() = switch(APP_DRAWER_ON) && switch(PRIVATE_SPACE)
    @Volatile private var switches: Map<String, Boolean> = SWITCH_DEFAULTS

    /** An on/off switch from the file, or its default. */
    fun switch(id: String): Boolean = switches[id] ?: SWITCH_DEFAULTS[id] ?: false

    @Volatile private var actions: Map<String, String> = DEFAULTS
    private var watcher: FileObserver? = null
    /** Called on the watcher's thread after the file changed. */
    @Volatile var changed: (() -> Unit)? = null

    fun action(gesture: String): String {
        val a = actions[gesture] ?: NONE
        // With the app drawer off, its gesture is no gesture: the touch goes on to the desktop (and Android).
        return if (a == APP_DRAWER && !switch(APP_DRAWER_ON)) NONE else a
    }

    /** Reads the file and keeps watching it (once per process). */
    @Synchronized fun start(c: Context) {
        val app = c.applicationContext
        load(app)
        if (watcher != null) return
        // System Settings saves with a rename (QSaveFile): MOVED_TO.
        watcher = object : FileObserver(app.filesDir, CLOSE_WRITE or MOVED_TO or DELETE) {
            override fun onEvent(event: Int, path: String?) {
                if (path != FILE) return
                load(app)
                changed?.invoke()
            }
        }.also { it.startWatching() }
    }

    fun load(c: Context) {
        val f = File(c.filesDir, FILE)
        val m = HashMap(DEFAULTS)
        val sw = HashMap(SWITCH_DEFAULTS)
        val num = HashMap(NUMBERS.mapValues { it.value.first })
        try {
            if (f.exists()) {
                val o = JSONObject(f.readText())
                for (g in DEFAULTS.keys) {
                    val a = o.optString(g, "")
                    if (a in ACTIONS) m[g] = a
                }
                if (o.optInt(VERSION, 1) < 2 && m[THREE_FINGER_DOWN] == SHOW_DESKTOP) m[THREE_FINGER_DOWN] = MINIMIZE
                for (k in SWITCH_DEFAULTS.keys) if (o.opt(k) is Boolean) sw[k] = o.getBoolean(k)
                for ((k, d) in NUMBERS) (o.opt(k) as? Number)?.let { num[k] = it.toInt().coerceIn(d.second, d.third) }
            }
        } catch (e: Exception) {
            AppLog.i("Gestures: couldn't read $FILE: $e")
        }
        if (m != actions) AppLog.i("Gestures: " + m.entries.sortedBy { it.key }.joinToString { "${it.key}=${it.value}" })
        actions = m
        switches = sw
        numbers = num
    }
}
