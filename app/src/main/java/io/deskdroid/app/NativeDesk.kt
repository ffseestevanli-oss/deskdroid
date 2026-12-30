package io.deskdroid.app

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import io.deskdroid.app.ui.dp
import io.deskdroid.app.ui.spacer
import io.deskdroid.app.ui.tile
import android.widget.TextView
import java.io.File
import kotlin.math.abs

/** The menu's desktop scales; 0 is automatic (from the screen's density). */
private val SCALES = listOf(0f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
/** A monitor's scales (its own, apart from the phone's): remembered per monitor (MonitorScales). */
private val EXTERNAL_SCALES = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
/** KWin's log lines that say whether the desktop composites on the GPU, and why not (GPU report). */
private val KWIN_GRAPHICS_LINES = listOf(
    "nativedesk: EGL ", "nativedesk: compositing on the GPU", "nativedesk: no EGL_KHR", "nativedesk: the GL driver lacks",
    "nativedesk: KWin's test shader", "nativedesk: egl", "Creating the OpenGL rendering failed", "extension is unsupported",
    "Failed to compile", "Failed to link", "Driver does not recommend")
private const val EDGE_DP = 56f // how far up from the bottom a corner swipe may start
private const val SIDE_DP = 20f // how far in from an edge an edge swipe may start (Gestures)
// Android's kept bars: a light tint over the blurred wallpaper, so it shows
// through; a stronger one before the first snapshot. Snapshot every 5 s.
private const val BAR_TINT = 0x330C0C16
private const val BAR_TINT_SOLID = 0x800C0C16.toInt()
private const val BAR_REFRESH_MS = 5000L
private const val DRAWER_FLICK_MS = 250L // a swipe up from anywhere opens the app drawer if it's this quick (Direct touch)
private const val STATUS_ZONE = "status_bar" // a pull down from the top edge with no gesture: Android's status bar (held back from the desktop)
private const val SWIPE_MS = 500L // a swipe in from an edge or corner is clear by then, or it isn't one
private const val THREE_DOWN_MS = 250L // a three-finger tap's third finger lands this soon after the first
private const val THREE_TAP_MS = 500L // and all three are up again this soon
private const val THREE_HOLD_MS = 450L // three fingers resting this long: the three-finger hold (grab a window)
private const val THUMBS_MS = 500L // two thumbs landing this close together in the bottom corners: maybe the game controls' swipe
private const val THUMBS_DP = 40f // both moving up this far: the game controls come up
private const val THREE_SWIPE_DP = 48f // three fingers moving this far together: a three-finger swipe
private const val PINCH_RATIO = 0.55f // fingers closing to this share of their first spread: a pinch
private const val PINCH_MIN_DP = 40f // and they started at least this far from their middle
private const val FOUR_DOWN_MS = 500L // a four-finger pinch's fourth finger lands this soon after the first
private const val TWO_DOWN_MS = 150L // a two-finger tap's (or scroll's) second finger lands this soon after the first
private const val TWO_TAP_MS = 400L // and both are up again this soon
private const val WINDOW_DRAG_MS = 6000L // a Move/Resize window gesture waits this long for its drag
private const val TAP_SLOP_DP = 16f // a tap moves less

/**
 * Native desktop test: the first step towards running Plasma as Android code
 * (no proot, no Linux libc, no GPU forwarding). native/nativedesk/compositor.c
 * draws windows into this activity's surface with the phone's own GPU driver;
 * the windows belong to separate app processes (testclient.c) that render into
 * shared GPU buffers. The overlay shows frame rates, which is what this test
 * is for. Nothing here touches the Linux desktop or its files.
 */
object NativeDesk {
    /**
     * Debug Mode's DD menu tiles (DD Home › Settings › Debug Mode), for the
     * phone's DD menu and the touchpad screen's: Save log (as in Settings), and
     * whole copies of Steam's logs, and of dd-hd's plus pasted paths (DebugLogs).
     */
    fun debugTiles(a: Activity, ui: io.deskdroid.app.ui.Ui, close: () -> Unit): List<android.view.View> {
        val P = io.deskdroid.app.ui.Party
        return listOf(
            ui.tile("Save log", P.PINK) { close(); LogExport.saveAndToast(a) },
            ui.tile("Steam logs", P.CYAN) { close(); DebugLogs.gatherSteam(a) },
            ui.tile("More logs", P.ORANGE) { close(); DebugLogs.askAndGatherMore(a) },
        )
    }

    init {
        // The compositor's socket name (protocol.h) for this edition, before it listens.
        android.system.Os.setenv("DESKDROID_NDESK_SOCKET", Edition.ndeskSocket, true)
        System.loadLibrary("nativedesk")
    }

    @JvmStatic external fun nativeStart(surface: Surface): Boolean
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativePointerRaw(x: Float, y: Float, buttons: Int)
    /**
     * The game controls' mouse (GameOverlay): moved by dx, dy screen pixels
     * with these buttons held (bit 1 left, 2 right, 4 middle). KWin gets it
     * as relative motion, which games that lock the pointer (first-person
     * mouse look) see; nativePointer's absolute positions never turned them.
     */
    @JvmStatic external fun nativeRelative(dx: Float, dy: Float, buttons: Int)
    @JvmStatic external fun nativeKey(keycode: Int, unicode: Int, down: Boolean)
    /** Text from the phone's keyboard for the focused field (protocol.h's TEXT), in UTF-8. */
    @JvmStatic external fun nativeText(kind: Int, utf8: ByteArray, cursor: Int)
    private var pointerButtons = 0

    /**
     * Lets go of everything the desktop may think is held: mouse buttons and
     * fingers. For a switch between Touchpad and Direct touch (or of the
     * mouse's capture): a press sent by one way of input, whose release would
     * have come from it too, left the desktop with the left button down for
     * good, so a selection box drew with the button up and stopped with it held.
     */
    @JvmStatic fun releaseAll() {
        if (pointerButtons != 0) {
            pointerButtons = 0
            nativePointerRaw(cursorX.coerceAtLeast(0f), cursorY.coerceAtLeast(0f), 0)
        }
        nativeTouch(TOUCH_CANCEL, 0, 0f, 0f)
    }

    /** The pointer (screen pixels) and the buttons held (bit 1 left, 2 right, 4 middle). */
    @JvmStatic fun nativePointer(x: Float, y: Float, buttons: Int) {
        // A click may move a text field's cursor: the phone keyboard's word ends first.
        if (buttons != 0 && pointerButtons == 0) DeskInput.interrupted()
        pointerButtons = buttons
        nativePointerRaw(x, y, buttons)
    }
    @JvmStatic external fun nativeScroll(dx: Float, dy: Float, wheel: Boolean)
    /** Direct touch: one finger's change (TOUCH_*, protocol.h's NDESK_TOUCH_*), in screen pixels. */
    @JvmStatic external fun nativeTouch(kind: Int, id: Int, x: Float, y: Float)
    const val TOUCH_DOWN = 1
    const val TOUCH_MOTION = 2
    const val TOUCH_UP = 3
    const val TOUCH_CANCEL = 4
    const val TOUCH_FRAME = 5

    /**
     * The name KDE shows for the user (start menus, the logout screen):
     * Android's name for this user when one is set, otherwise "DeskDroid".
     * Bionic's account for the app is "u0_a123", which nobody chose; KUser
     * reads this from DESKDROID_USER_NAME instead (patches/kcoreaddons).
     * Android's default name ("Owner", in the phone's language) counts as unset.
     */
    fun userName(c: android.content.Context): String {
        val name = try {
            c.getSystemService(android.os.UserManager::class.java)?.userName?.trim().orEmpty()
        } catch (e: Exception) { "" } // before Android 12 it takes a permission apps can't have
        val owner = android.content.res.Resources.getSystem().let { r ->
            r.getIdentifier("owner_name", "string", "android").takeIf { it != 0 }?.let { runCatching { r.getString(it) }.getOrNull() }
        }
        return if (name.isEmpty() || name.equals("Owner", true) || name.equals(owner, true)) "DeskDroid" else name
    }
    @JvmStatic external fun nativeStats(): String
    @JvmStatic external fun nativeResized()
    @JvmStatic external fun nativeDetach()
    @JvmStatic external fun nativeSetScale(scale: Float)
    /**
     * Screen pixels for KWin to keep out of: [left] and [right], the cutout and
     * rounded corners (panels dodge them sideways); [top], [bottom], [barLeft]
     * and [barRight], Android's bars kept over the desktop (panels and windows
     * stay clear of them, the wallpaper shows through them).
     */
    @JvmStatic external fun nativeSetSafeArea(left: Float, top: Float, right: Float, bottom: Float, barLeft: Float, barRight: Float)
    /** Screen pixels the phone's keyboard covers at the desktop's bottom (0: down); KWin fits the active window above it in portrait. */
    @JvmStatic external fun nativeSetKeyboard(height: Float)
    /** Android's clipboard has new text: desktop apps can paste it (SharedClipboard). */
    @JvmStatic external fun nativeClipboardChanged()
    /** The phone's apps in Plasma's menu are watched once per process (watchAndroidApps). */
    @Volatile var appsWatched = false
    private val appsLock = Any()
    private var appsRunning = false
    private var appsAgain = false

    /**
     * Runs a listing of the phone's apps for the menu, one at a time: asked
     * again while one runs, it runs once more afterwards instead of alongside.
     */
    fun refreshAndroidApps(list: () -> Unit) {
        synchronized(appsLock) {
            if (appsRunning) { appsAgain = true; return }
            appsRunning = true
        }
        Thread {
            while (true) {
                synchronized(appsLock) { appsAgain = false }
                runCatching(list).onFailure { AppLog.i("Native desktop: listing Android apps failed: $it") }
                synchronized(appsLock) {
                    if (!appsAgain) { appsRunning = false; return@Thread }
                }
            }
        }.start()
    }

    // Keys from a real keyboard that the desktop has been told are down (main thread).
    private val keysDown = mutableSetOf<Int>()
    private val MODIFIERS = mapOf(
        KeyEvent.KEYCODE_SHIFT_LEFT to KeyEvent.META_SHIFT_ON, KeyEvent.KEYCODE_SHIFT_RIGHT to KeyEvent.META_SHIFT_ON,
        KeyEvent.KEYCODE_CTRL_LEFT to KeyEvent.META_CTRL_ON, KeyEvent.KEYCODE_CTRL_RIGHT to KeyEvent.META_CTRL_ON,
        KeyEvent.KEYCODE_ALT_LEFT to KeyEvent.META_ALT_ON, KeyEvent.KEYCODE_ALT_RIGHT to KeyEvent.META_ALT_ON,
        KeyEvent.KEYCODE_META_LEFT to KeyEvent.META_META_ON, KeyEvent.KEYCODE_META_RIGHT to KeyEvent.META_META_ON)

    /**
     * A real keyboard's key, from whichever DeskDroid window (or the desktop
     * helper) got it. Each key goes down once and up once: Android's
     * auto-repeat isn't passed on (KWin and the apps repeat keys themselves),
     * and a modifier Android says is no longer held is let go of, in case its
     * release went to another window.
     */
    fun physicalKey(keyCode: Int, e: KeyEvent, down: Boolean) {
        for ((code, mask) in MODIFIERS) if (code != keyCode && code in keysDown && e.metaState and mask == 0) {
            keysDown -= code; nativeKey(code, 0, false)
        }
        if (down) {
            if (keyCode in keysDown) return // auto-repeat
            keysDown += keyCode
            nativeKey(keyCode, e.unicodeChar, true)
        } else {
            keysDown -= keyCode
            nativeKey(keyCode, e.unicodeChar, false)
        }
    }

    /** A DeskDroid window lost the keyboard: every key it had down goes up. */
    fun releaseKeys() {
        if (keysDown.isEmpty()) return
        keysDown.forEach { nativeKey(it, 0, false) }
        keysDown.clear()
    }

    /** A desktop action (protocol.h's NDESK_ACTION_*). */
    @JvmStatic external fun nativeAction(action: Int)
    /** NDESK_ACTION_SHOW_DESKTOP: every window minimized, or back again (Home). */
    const val ACTION_SHOW_DESKTOP = 1
    /** NDESK_ACTION_BACK: leaves Plasma's edit mode, else Escape (Back). */
    const val ACTION_BACK = 4
    /** NDESK_ACTION_SLEEP / WAKE: KWin suspends every window (as if minimized, in place) while asleep (SleepMode). */
    const val ACTION_SLEEP = 16
    const val ACTION_WAKE = 17
    /** NDESK_ACTION_MINIMIZE_ALL: every window minimized into the taskbar, or back again (a gesture). */
    const val ACTION_MINIMIZE_ALL = 18
    /** NDESK_ACTION_LAUNCHER: Plasma's start menu (a gesture, System Settings › Gestures). */
    const val ACTION_LAUNCHER = 5
    /** NDESK_ACTION_OVERVIEW: KWin's Overview (a gesture). */
    const val ACTION_OVERVIEW = 6
    /** NDESK_ACTION_LEAVE_EDIT: Plasma's edit mode off, if it's on (the app drawer opening). */
    const val ACTION_LEAVE_EDIT = 7
    /** NDESK_ACTION_WINDOW_*: the focused window, through KWin's own shortcuts (gestures); minimize takes the front window. */
    const val ACTION_WINDOW_MAXIMIZE = 8
    const val ACTION_WINDOW_MINIMIZE = 9
    const val ACTION_WINDOW_TILE_LEFT = 10
    const val ACTION_WINDOW_TILE_RIGHT = 11
    const val ACTION_WINDOW_TILE_TOP = 12
    const val ACTION_WINDOW_TILE_BOTTOM = 13
    const val ACTION_WINDOW_FULLSCREEN = 14
    const val ACTION_WINDOW_CLOSE = 15
    /** The phone asleep (SleepMode): the compositor hands out a frame a second, not twenty. */
    @JvmStatic external fun nativeSetSleeping(sleeping: Boolean)
    /** The power profile's frame cap (PowerProfile): at most fps frames a second, 0 for the screen's rate. */
    @JvmStatic external fun nativeSetFrameCap(fps: Int)
    /** Which cores a desktop thread may run on (bit n: core n); 0 or the errno (PowerProfile). */
    @JvmStatic external fun nativeSetAffinity(tid: Int, mask: Long): Int
    /** The cores a thread may run on now, or -1. */
    @JvmStatic external fun nativeGetAffinity(tid: Int): Long

    /** Plasma's usual size on a phone (about twice the panel's pixels), or the menu's choice. */
    fun desktopScale(c: android.content.Context): Float =
        if (onMonitor) Prefs.externalScale(c).takeIf { it > 0f } ?: 1f
        else Prefs.nativeScale(c).takeIf { it > 0f } ?: autoPhoneScale(c)

    /** The phone's automatic scale, from the screen's density. */
    fun autoPhoneScale(c: android.content.Context): Float =
        (c.resources.displayMetrics.density / 1.75f * 4).toInt().coerceIn(4, 12) / 4f

    /** The monitor's next scale (the Scale button on the phone's touchpad screen), applied now. */
    fun nextExternalScale(c: android.content.Context): Float {
        val i = (EXTERNAL_SCALES.indexOf(Prefs.externalScale(c)) + 1) % EXTERNAL_SCALES.size
        return setExternalScale(c, EXTERNAL_SCALES[i])
    }

    /**
     * The monitor's scale, applied now: the DD menu's Scale buttons and
     * System Settings › Display Settings both come here.
     */
    fun setExternalScale(c: android.content.Context, s: Float): Float {
        Prefs.setExternalScale(c, s)
        if (onMonitor) MonitorScales.remember(c, s) // this monitor keeps it
        if (running && onMonitor) nativeSetScale(desktopScale(c))
        AppLog.i("Native desktop: monitor scale ${scaleText(s)}")
        DisplaySettings.publish(c)
        return s
    }

    /**
     * The DD menu's Scale [-] and [+]: one step down (dir -1) or up (+1) from
     * the scale in use, applied now. The phone's automatic scale counts as
     * the value it works out to, so - and + go either way from it; Auto
     * itself comes back with a tap on the value. False at either end.
     */
    fun stepScale(c: android.content.Context, dir: Int): Boolean {
        val steps = if (onMonitor) EXTERNAL_SCALES else SCALES.filter { it > 0f }
        val now = desktopScale(c)
        val next = (if (dir > 0) steps.firstOrNull { it > now + 0.001f } else steps.lastOrNull { it < now - 0.001f })
            ?: return false
        if (onMonitor) { setExternalScale(c, next); return true }
        setPhoneScale(c, next)
        return true
    }

    /** The phone's scale back to automatic (from the screen's density), applied now. */
    fun autoScale(c: android.content.Context) {
        if (onMonitor) return
        setPhoneScale(c, 0f)
    }

    /**
     * The phone screen's scale (0: automatic), applied now when the desktop is
     * on the phone: the DD menu's Scale buttons and System Settings › Display
     * Settings both come here, so the two always do the same thing. On a
     * monitor it's kept for when the desktop comes back to the phone.
     */
    fun setPhoneScale(c: android.content.Context, s: Float) {
        Prefs.setNativeScale(c, s)
        if (running && !onMonitor) nativeSetScale(desktopScale(c))
        AppLog.i("Native desktop: scale " + if (s == 0f) "automatic (${scaleText(autoPhoneScale(c))})" else scaleText(s))
        DisplaySettings.publish(c)
    }

    /**
     * The phone screen's forced aspect ratio ("native" or one of
     * Prefs.ASPECT_RATIOS), applied now: the DD menu and System Settings ›
     * Display Settings both come here. The phone's window puts the desktop in
     * a box of that shape (NativeDeskActivity.fitBox) and KWin gets the box's
     * size, as after a rotation. Kept while the desktop is on a monitor, which
     * always uses its whole screen.
     */
    fun setAspectRatio(c: android.content.Context, r: String): Boolean {
        if (r !in Prefs.ASPECT_RATIOS || r == Prefs.aspectRatio(c)) return false
        Prefs.setAspectRatio(c, r)
        AppLog.i("Native desktop: aspect ratio ${Prefs.aspectLabel(r)}")
        (activity?.get() as? NativeDeskActivity)?.let { a -> a.runOnUiThread { a.aspectChanged() } }
        DisplaySettings.publish(c)
        return true
    }

    fun scaleText(s: Float) = "%.2f".format(java.util.Locale.ROOT, s).trimEnd('0').trimEnd('.') + "×"

    /** From the compositor: the focused desktop text field's text around the cursor (UTF-8; UTF-16 indices). */
    @JvmStatic @androidx.annotation.Keep
    fun onSurrounding(utf8: ByteArray, cursor: Int, anchor: Int) {
        val text = String(utf8, Charsets.UTF_8)
        Handler(Looper.getMainLooper()).post { DeskInput.onSurrounding(text, cursor, anchor) }
    }

    /** From the compositor: a pipe for the shared clipboard (protocol.h's CLIP), which Java now owns. */
    @JvmStatic @androidx.annotation.Keep
    fun onClipboard(kind: Int, fd: Int) = SharedClipboard.fromDesktop(kind, fd)

    /**
     * What the last finger to land touched, from KWin (protocol.h's TOUCHED):
     * 1 a window or panel, 0 the bare desktop, -1 not heard yet (reset as
     * each touch starts). The app drawer's swipe up from anywhere needs 0.
     */
    @Volatile var touched = -1

    // The desktop's commands (bin/) and environment, as plasmashell has them,
    // so the app can start a desktop program itself (launchDesktopApp).
    @Volatile var desktopBin: java.io.File? = null
    @Volatile var desktopEnv: (MutableMap<String, String>.() -> Unit)? = null

    /**
     * Starts a desktop program (bin/<name>) as Plasma's menu would, with the
     * desktop's environment: Agora from the DD menu. False if the desktop
     * isn't up or the program isn't there.
     */
    fun launchDesktopApp(name: String): Boolean {
        val exe = desktopBin?.let { java.io.File(it, name) }?.takeIf { it.exists() } ?: return false
        val env = desktopEnv ?: return false
        return try {
            val p = ProcessBuilder(exe.path).redirectErrorStream(true).also { it.environment().apply(env) }.start()
            Thread {
                p.inputStream.bufferedReader().forEachLine { AppLog.i("[$name] $it") }
                AppLog.i("[$name] exited (${p.waitFor()})")
            }.apply { isDaemon = true }.start()
            AppLog.i("Native desktop: started $name")
            true
        } catch (e: Exception) {
            AppLog.i("Native desktop: couldn't start $name: $e")
            false
        }
    }

    /** Agora, the desktop's Software app (native/plasma/software), from the DD menu. */
    fun openAgora(c: android.content.Context) {
        if (!launchDesktopApp("software"))
            android.widget.Toast.makeText(c, "Agora isn't available until the desktop is running", android.widget.Toast.LENGTH_SHORT).show()
    }
    @JvmStatic @androidx.annotation.Keep
    fun onTouched(onWindow: Int) { touched = onWindow }

    /** From the compositor: desktop media players playing (2), paused (1) or gone (0), for the phone's media buttons. */
    @JvmStatic @androidx.annotation.Keep
    fun onDesktopMedia(state: Int) = DesktopMedia.desktopState(state)

    /** From the compositor: a text field in the desktop took (or lost) the keyboard focus. */
    @JvmStatic @androidx.annotation.Keep
    fun onIme(show: Boolean, purpose: Int, hints: Int) {
        Handler(Looper.getMainLooper()).post {
            // Swipe typing, corrections and suggestions where the field allows
            // them. A field that only blinks off and on (apps do, while typing)
            // changes nothing: the keyboard follows the settled state.
            DeskInput.onField(show, purpose, hints) { active ->
                // Manual keyboard (the default): a text field doesn't open it, only the menu does.
                val c = touchpad?.get() ?: activity?.get()
                if (active && c != null && !Prefs.autoKeyboard(c)) return@onField
                // On a monitor the keyboard belongs to the phone's touchpad screen.
                touchpad?.get()?.softKeyboard(active) ?: (activity?.get() as? NativeDeskActivity)?.softKeyboard(active)
            }
        }
    }

    // The desktop outlives its window: Home or switching apps takes the
    // activity's surface away, but the compositor, KWin, Plasma and the apps
    // keep running under NativeDeskService until the user stops the desktop.
    val apps = mutableListOf<Process>()
    // Plays the sound server's output (startSound) while the desktop runs.
    @Volatile var sound: AudioBridge? = null
    /** The GPU server for Linux programs and the watch on Display Settings' choice (startGpu). */
    @Volatile var gpuServer: Process? = null
    @Volatile var gpuWatcher: android.os.FileObserver? = null
    /** The GL layer's server couldn't start its renderer this session: stay on virgl until the desktop restarts. */
    @Volatile var gpuLayerFailed = false
    /** Venus's dma-buf server couldn't share memory with an app (export_blob -22): use the AHardwareBuffer one until the desktop restarts. */
    @Volatile var venusAhb = false
    @Volatile var running = false
    @Volatile var activity: java.lang.ref.WeakReference<Activity>? = null
    // The window the compositor draws into now (the phone's or a monitor's), and its size.
    @Volatile var owner: java.lang.ref.WeakReference<Activity>? = null
    @Volatile var surfaceW = 0f
    @Volatile var surfaceH = 0f
    // The desktop's pointer, as the touchpads and captured mice last moved it (-1: not yet).
    @Volatile var cursorX = -1f
    @Volatile var cursorY = -1f
    // The phone's touchpad screen while the desktop is on a monitor.
    @Volatile var touchpad: java.lang.ref.WeakReference<PhoneTouchpadActivity>? = null
    // The overlay's last lines, kept across activity instances.
    val qtLines = ArrayDeque<String>()
    @Volatile var qtStatus = "Qt demo: not in this build"
    // KWin said it takes apps' GPU buffers (deskdroid_ahb_v1): Qt apps draw on the GPU.
    @Volatile var kwinTakesGpuBuffers = false
    /** What KWin said about the GPU this session (GPU report): its renderer, or why it fell back to the CPU. */
    @Volatile var kwinGraphics = ""

    // The desktop is on a monitor. Android's apps then belong to the phone's
    // screen (its app drawer, PhoneTouchpadActivity): they leave Plasma's
    // menus, since opening one on the monitor hands it to Android's own
    // desktop mode, and come back when the monitor is unplugged.
    @Volatile var onMonitor = false
    // Lists the phone's apps for Plasma's menu again (set by watchAndroidApps).
    @Volatile var appsRefresher: Runnable? = null
    /** The Private Space is in the app drawer, not Plasma's menus (Gestures.privateSpaceInDrawer), as the menu was last written. */
    @Volatile var privateInDrawer = true

    fun setOnMonitor(c: android.content.Context, on: Boolean) {
        if (onMonitor == on) return
        onMonitor = on
        AppLog.i("Native desktop: " + if (on) "on a monitor, Android apps leave Plasma's menus" else "back on the phone, Android apps are in Plasma's menus again")
        // A monitor gets its own scale: the one picked for it before (by its EDID), else
        // the default for its resolution (MonitorScales); the phone's comes back with the phone.
        if (on) Prefs.setExternalScale(c, MonitorScales.scaleFor(c, MonitorScales.current(c)))
        DisplaySettings.publish(c)
        if (!running) return
        nativeSetScale(desktopScale(c))
        runCatching { writeMenu(c) }.onFailure { AppLog.i("Native desktop: couldn't write the menu: $it") }
        appsRefresher?.run()
    }

    /**
     * Plasma's application menu (KDE's app database lists only the apps a menu
     * file takes in): KDE's categories (Development, Games, Graphics, Internet,
     * Office, System, Utilities..., from plasma-workspace, shipped in
     * share/deskdroid/menus with their names and icons in share/desktop-directories),
     * then the phone's apps in Android Apps, sorted into subfolders by kind, and
     * Private Space and Work Apps, which are left out while the desktop is on a
     * monitor. Kickoff, Application Menu (Kicker) and Start 7 Plus all read this one menu. Written through a new file
     * so KDE sees the change and rebuilds its database.
     */
    fun writeMenu(c: android.content.Context) {
        val config = File(c.filesDir, "config")
        val data = File(c.filesDir, "kwin")
        val dirs = File(c.filesDir, ".local/share/desktop-directories").apply { mkdirs() }
        fun directory(file: String, name: String, icon: String) =
            File(dirs, file).writeText("[Desktop Entry]\nType=Directory\nName=$name\nIcon=$icon\n")
        directory("deskdroid-android.directory", "Android Apps", "smartphone")
        directory("deskdroid-android-private.directory", "Private Space", "security-high")
        directory("deskdroid-android-work.directory", "Work Apps", "folder-documents")
        val kinds = androidKinds.joinToString("") { k ->
            directory("deskdroid-android-${k.id.lowercase()}.directory", k.name, k.icon)
            "    <Menu>\n      <Name>${k.id}</Name>\n      <Directory>deskdroid-android-${k.id.lowercase()}.directory</Directory>\n" +
                "      <Include><And><Category>X-DeskDroid-Android</Category><Category>X-DeskDroid-Kind-${k.id}</Category></And></Include>\n" +
                "    </Menu>\n"
        }
        val android = if (onMonitor) "" else
            "  <Menu>\n    <Name>Android Apps</Name>\n    <Directory>deskdroid-android.directory</Directory>\n" +
            "    <Include><And><Category>X-DeskDroid-Android</Category><Not>" +
            androidKinds.joinToString("") { "<Category>X-DeskDroid-Kind-${it.id}</Category>" } + "</Not></And></Include>\n" +
            kinds + "  </Menu>\n" +
            "  <Menu>\n    <Name>Private Space</Name>\n    <Directory>deskdroid-android-private.directory</Directory>\n" +
            "    <Include><Category>X-DeskDroid-Android-Private</Category></Include>\n  </Menu>\n" +
            "  <Menu>\n    <Name>Work Apps</Name>\n    <Directory>deskdroid-android-work.directory</Directory>\n" +
            "    <Include><Category>X-DeskDroid-Android-Work</Category></Include>\n  </Menu>\n"
        val kde = File(data, "share/deskdroid/menus/plasma-applications.menu")
        val menu = kde.takeIf { it.exists() }?.readText()?.takeIf { "<DefaultMergeDirs/>" in it }
            ?.replace("<DefaultMergeDirs/>", "<!-- DeskDroid: the phone's apps -->\n$android  <DefaultMergeDirs/>")
            // A build without KDE's menu: every app in one list, as before.
            ?: ("<!DOCTYPE Menu PUBLIC \"-//freedesktop//DTD Menu 1.0//EN\"\n" +
                "  \"http://www.freedesktop.org/standards/menu-spec/1.0/menu.dtd\">\n" +
                "<Menu>\n  <Name>Applications</Name>\n  <DefaultAppDirs/>\n  <DefaultDirectoryDirs/>\n" +
                "  <Include><And><All/><Not><Category>X-DeskDroid-Android</Category></Not>" +
                "<Not><Category>X-DeskDroid-Android-Private</Category></Not><Not><Category>X-DeskDroid-Android-Work</Category></Not></And></Include>\n" +
                android + "</Menu>\n")
        val dir = File(config, "menus").apply { mkdirs() }
        val tmp = File(dir, ".applications.menu.tmp")
        tmp.writeText(menu)
        tmp.renameTo(File(dir, "applications.menu"))
    }

    /** An Android app kind, a subfolder of Android Apps (from the app's own category). */
    class AndroidKind(val id: String, val name: String, val icon: String)

    val androidKinds = listOf(
        AndroidKind("Games", "Games", "applications-games"),
        AndroidKind("Audio", "Music & Audio", "applications-multimedia"),
        AndroidKind("Video", "Video", "applications-multimedia"),
        AndroidKind("Images", "Photos & Images", "applications-graphics"),
        AndroidKind("Social", "Social", "applications-internet"),
        AndroidKind("News", "News", "applications-internet"),
        AndroidKind("Maps", "Maps & Travel", "applications-internet"),
        AndroidKind("Productivity", "Productivity", "applications-office"),
        AndroidKind("Accessibility", "Accessibility", "preferences-desktop-accessibility"),
    )


    /** Opening an Android app while the desktop is on a monitor: on the phone's screen. */
    fun phoneScreenOptions(): android.os.Bundle? = if (!onMonitor) null else
        android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY).toBundle()

    // Open with Android app: bin/android-open (android-open.sh) leaves each file
    // as a request in files/open-requests; this opens it in Android's chooser.
    private var openWatcher: android.os.FileObserver? = null

    fun watchOpenRequests(c: android.content.Context) {
        if (openWatcher != null) return
        writeSessionState(c)
        val dir = File(c.filesDir, "open-requests").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // left from an earlier session
        @Suppress("DEPRECATION")
        openWatcher = object : android.os.FileObserver(dir.path, MOVED_TO) {
            override fun onEvent(event: Int, name: String?) {
                if (name == null || !name.endsWith(".req")) return
                val req = File(dir, name)
                val path = try { req.readText().trim() } catch (e: Exception) { "" }
                req.delete()
                // The Session screen (KDE's logout screen, patched in
                // add-to-workspace.py): End Session, Restart Desktop, Lock Private Profile.
                if (name == "end-session.req") {
                    AppLog.i("Native desktop: End Session from the Session screen")
                    Handler(Looper.getMainLooper()).post {
                        // As the home app the desktop can't end (Android opens it again): it restarts.
                        if (isHomeApp(c)) restart(c, "End Session as the home app") else stop(c, "End Session")
                    }
                    return
                }
                if (name == "restart-desktop.req") {
                    AppLog.i("Native desktop: Restart Desktop from the Session screen")
                    Handler(Looper.getMainLooper()).post { restart(c, "Restart Desktop") }
                    return
                }
                if (name == "lock-private.req") {
                    Handler(Looper.getMainLooper()).post { lockPrivateProfile(activity?.get() ?: c) }
                    return
                }
                // The desktop's Software app asking the app store (SoftwareBridge.kt).
                if (SoftwareBridge.handle(c, path)) return
                // Software (the app store) in Plasma's menu, when the desktop's
                // own Software app isn't in this build: the phone's.
                if (path == "deskdroid:messages") {
                    Handler(Looper.getMainLooper()).post {
                        val a = activity?.get() ?: c
                        a.startActivity(android.content.Intent(a, io.deskdroid.app.messages.MessagesActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    return
                }
                if (path == "deskdroid:store") {
                    Handler(Looper.getMainLooper()).post {
                        val a = activity?.get() ?: c
                        a.startActivity(android.content.Intent(a, StoreActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                    return
                }
                // Steam (experimental) and other x86 programs: FEX and its x86 system,
                // downloaded the first time (X86.kt; deskdroid-steam asks for it).
                if (path == "deskdroid:x86-install") {
                    X86.installAsync(c)
                    return
                }
                // dd-log in the desktop's terminal (deskdroid-shrc): Save log, as in
                // Settings; it waits for ~/deskdroid-log.txt.
                // dd-power in the desktop's terminal: a 5 s power measurement into
                // ~/deskdroid-power.txt (PowerLog), which it waits for.
                if (path == "deskdroid:power-report") {
                    PowerLog.report(c)
                    return
                }
                if (path == "deskdroid:save-log") {
                    AppLog.i("Save log from the desktop's terminal (dd-log)")
                    LogExport.saveAndToast(c)
                    return
                }
                // The keyboard button on the panel: show or hide the phone's keyboard.
                if (path == "deskdroid:keyboard") {
                    Handler(Looper.getMainLooper()).post {
                        touchpad?.get()?.toggleKeyboard() ?: (activity?.get() as? NativeDeskActivity)?.toggleSoftKeyboard()
                    }
                    return
                }
                // The system tray's Wi-Fi, Bluetooth and Volume items (TrayControls.kt).
                if (TrayControls.handle(c, path)) return
                // The system tray's Battery and Network items: the phone's own settings.
                if (path.startsWith("deskdroid:settings:")) {
                    Handler(Looper.getMainLooper()).post { openPhoneSettings(c, path.removePrefix("deskdroid:settings:")) }
                    return
                }
                // The system tray's touch mode item: Touchpad <-> Direct touch.
                if (path == "deskdroid:touchmode:toggle") {
                    Handler(Looper.getMainLooper()).post {
                        Prefs.setTouchMode(c, if (Prefs.touchMode(c) == "direct") "touchpad" else "direct")
                        (activity?.get() as? NativeDeskActivity)?.inputModeChanged()
                    }
                    return
                }
                // System Settings › Display Settings: phone, monitor, reset (DisplaySettings.kt).
                if (path.startsWith("deskdroid:scale:")) {
                    Handler(Looper.getMainLooper()).post { DisplaySettings.request(c, path.removePrefix("deskdroid:scale:")) }
                    return
                }
                // The Battery item's power profiles (PowerProfile.kt).
                if (path.startsWith("deskdroid:power:")) {
                    PowerProfile.set(c, path.removePrefix("deskdroid:power:"))
                    return
                }
                // An Android widget on the desktop (AndroidWidgets.kt).
                if (path.startsWith("deskdroid:widget:")) {
                    AndroidWidgets.handle(c, path)
                    return
                }
                // An Android app from Plasma's menu (writeAndroidApps).
                if (path.startsWith("android-app:")) {
                    Handler(Looper.getMainLooper()).post { launchAndroidApp(c, path.removePrefix("android-app:")) }
                    return
                }
                if (path.isNotEmpty()) Handler(Looper.getMainLooper()).post { openWithAndroid(c, path) }
            }
        }.also { it.startWatching() }
    }

    private fun launchAndroidApp(c: android.content.Context, target: String) {
        // An app in another profile (Private Space, Work): <package>@<profile serial>.
        if ('@' in target) {
            val pkg = target.substringBefore('@')
            val users = c.getSystemService(android.os.UserManager::class.java)
            val user = target.substringAfter('@').toLongOrNull()?.let { users.getUserForSerialNumber(it) }
            val launcher = c.getSystemService(android.content.pm.LauncherApps::class.java)
            try {
                if (user == null) throw Exception("profile is gone")
                // Locked (Private Space) or paused (Work): Android asks to unlock it first.
                if (users.isQuietModeEnabled(user)) {
                    users.requestQuietModeEnabled(false, user)
                    AppLog.i("Native desktop: asked to unlock profile for $pkg")
                    return
                }
                val activity = launcher.getActivityList(pkg, user).firstOrNull() ?: throw Exception("no app to open")
                launcher.startMainActivity(activity.componentName, user, null, phoneScreenOptions())
                AppLog.i("Native desktop: opened $target")
            } catch (e: Exception) {
                AppLog.i("Native desktop: couldn't open $target: $e")
            }
            return
        }
        val pkg = target
        val intent = c.packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent == null) {
            AppLog.i("Native desktop: $pkg has no app to open")
            return
        }
        try {
            // On a monitor, from the phone's own context: an activity on the
            // monitor would pull the app over there.
            if (onMonitor) c.startActivity(intent, phoneScreenOptions()) else (activity?.get() ?: c).startActivity(intent)
            AppLog.i("Native desktop: opened $pkg" + if (onMonitor) " on the phone's screen" else "")
        } catch (e: Exception) {
            AppLog.i("Native desktop: couldn't open $pkg: $e")
        }
    }

    /** A page of Android's Settings (battery, network), on the phone's screen when the desktop is on a monitor. */
    fun openPhoneSettings(c: android.content.Context, page: String) {
        val action = when (page) {
            "wifi-panel" -> android.provider.Settings.Panel.ACTION_WIFI
            "volume-panel" -> android.provider.Settings.Panel.ACTION_VOLUME
            "sound" -> android.provider.Settings.ACTION_SOUND_SETTINGS
            "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
            "bluetooth-pair" -> "android.settings.BLUETOOTH_PAIRING_SETTINGS"
            "location" -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "battery" -> android.content.Intent.ACTION_POWER_USAGE_SUMMARY
            "network" -> if (android.os.Build.VERSION.SDK_INT >= 29) android.provider.Settings.Panel.ACTION_INTERNET_CONNECTIVITY
                         else android.provider.Settings.ACTION_WIRELESS_SETTINGS
            "wifi" -> android.provider.Settings.ACTION_WIFI_SETTINGS
            else -> android.provider.Settings.ACTION_SETTINGS
        }
        val fallback = if (page == "bluetooth-pair") android.provider.Settings.ACTION_BLUETOOTH_SETTINGS else android.provider.Settings.ACTION_SETTINGS
        for (a in listOf(action, fallback).distinct()) {
            val intent = android.content.Intent(a).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                if (onMonitor) c.startActivity(intent, phoneScreenOptions()) else (activity?.get() ?: c).startActivity(intent)
                AppLog.i("Native desktop: opened the phone's $page settings")
                return
            } catch (e: Exception) {
                AppLog.i("Native desktop: couldn't open $a: $e")
            }
        }
    }

    private fun openWithAndroid(c: android.content.Context, path: String) {
        // A web link (no browser on the desktop): the phone's browser.
        if (path.startsWith("http://") || path.startsWith("https://")) {
            try {
                val view = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(path))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                if (onMonitor) c.startActivity(view, phoneScreenOptions()) else (activity?.get() ?: c).startActivity(view)
                AppLog.i("Native desktop: opening a link with the phone's browser")
            } catch (e: Exception) {
                AppLog.i("Native desktop: couldn't open a link with the phone's browser: $e")
            }
            return
        }
        val file = File(if (path.startsWith("file://")) android.net.Uri.parse(path).path ?: path else path)
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(c, "${c.packageName}.files", file)
            val ext = file.name.substringAfterLast('.', "").lowercase()
            val type = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
                .setDataAndType(uri, type)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val chooser = android.content.Intent.createChooser(view, file.name)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            // On a monitor, the chooser and the app opened on the phone's screen.
            if (onMonitor) c.startActivity(chooser, phoneScreenOptions()) else (activity?.get() ?: c).startActivity(chooser)
            AppLog.i("Native desktop: opening ${file.path} ($type) with an Android app")
        } catch (e: Exception) {
            AppLog.i("Native desktop: couldn't open ${file.path} with an Android app: $e")
        }
    }

    /** DeskDroid is the phone's home app (launcher mode): the desktop restarts, it doesn't end. */
    fun isHomeApp(c: android.content.Context): Boolean = runCatching { Checks.isHomeApp(c) }.getOrDefault(false)

    /**
     * The phone's Private Space while it's unlocked (its apps can run, and
     * keep memory), or null. Android shows it only to the home app (Android 15+).
     */
    fun openPrivateProfile(c: android.content.Context): android.os.UserHandle? {
        if (Build.VERSION.SDK_INT < 35) return null
        val launcher = c.getSystemService(android.content.pm.LauncherApps::class.java)
        val users = c.getSystemService(android.os.UserManager::class.java)
        val me = android.os.Process.myUserHandle()
        return runCatching {
            launcher.profiles.firstOrNull { u ->
                u != me && launcher.getLauncherUserInfo(u)?.userType == android.os.UserManager.USER_TYPE_PROFILE_PRIVATE &&
                    !users.isQuietModeEnabled(u)
            }
        }.getOrNull()
    }

    /**
     * What the Session screen offers, in files/deskdroid/session for KDE's
     * logout screen (add-to-workspace.py): home=1 hides End Session (the home
     * app can only restart), private=1 shows Lock Private Profile. Written at
     * the start and whenever the apps or profiles change.
     */
    fun writeSessionState(c: android.content.Context) {
        runCatching {
            Tuning.writeIfChanged(File(c.filesDir, "deskdroid/session"),
                "home=${if (isHomeApp(c)) 1 else 0}\nprivate=${if (openPrivateProfile(c) != null) 1 else 0}\n")
        }.onFailure { AppLog.i("Native desktop: couldn't write the session state: $it") }
    }

    /** Lock Private Profile: Android stops the Private Space's apps and locks it. */
    fun lockPrivateProfile(c: android.content.Context) {
        val user = openPrivateProfile(c) ?: run { AppLog.i("Native desktop: no unlocked Private Space to lock"); return }
        try {
            c.getSystemService(android.os.UserManager::class.java).requestQuietModeEnabled(true, user)
            AppLog.i("Native desktop: locked the Private Space")
        } catch (e: Exception) {
            // Only the home app (in front) may; otherwise Android's own Private Space settings.
            AppLog.i("Native desktop: couldn't lock the Private Space: $e")
            android.widget.Toast.makeText(c, "Lock Private Space from Android's settings", android.widget.Toast.LENGTH_LONG).show()
            runCatching {
                val i = android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                if (onMonitor) c.startActivity(i, phoneScreenOptions()) else c.startActivity(i)
            }
        }
        writeSessionState(c)
    }

    /**
     * Restart Desktop: the desktop ends (its apps, KWin, Plasma) and starts
     * again in a new window, on the monitor if it was on one.
     */
    fun restart(c: android.content.Context, why: String) {
        val app = c.applicationContext
        val display = if (onMonitor) MonitorGuard.monitor(app)?.displayId ?: android.view.Display.DEFAULT_DISPLAY
                      else android.view.Display.DEFAULT_DISPLAY
        stop(c, why)
        Handler(Looper.getMainLooper()).postDelayed({
            if (!running) runCatching { NativeSession.start(app, display) }
                .onFailure { AppLog.i("Native desktop: couldn't start again after $why: $it") }
        }, 800)
    }

    /** Ends the desktop: its processes, the compositor, the service and the window. */
    fun stop(c: android.content.Context, why: String) {
        // System Settings › Autostart's logout scripts, while the desktop is still up.
        if (running) Autostart.logoutScripts(File(c.filesDir, "config"), desktopEnv)
        // Apps the CPU cap paused can't act on being told to quit: they go again first.
        PowerProfile.stop()
        PowerLog.stop()
        synchronized(apps) {
            apps.forEach { it.destroy() }
            apps.clear()
        }
        sound?.stop()
        sound = null
        gpuWatcher?.stopWatching()
        gpuWatcher = null
        gpuServer = null
        gpuLayerFailed = false
        venusAhb = false
        openWatcher?.stopWatching()
        openWatcher = null
        AndroidWidgets.stop()
        MonitorOverlay.stopping()
        SleepMode.stop()
        if (running) nativeStop()
        running = false
        PhoneStatus.stop(c)
        SharedClipboard.stop()
        DesktopMedia.stop()
        c.stopService(android.content.Intent(c, NativeDeskService::class.java))
        activity?.get()?.finish()
        AppLog.i("Native desktop stopped ($why)")
    }
}

open class NativeDeskActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var surfaceView: SurfaceView
    private lateinit var stats: TextView
    private val apps get() = NativeDesk.apps
    private val main = Handler(Looper.getMainLooper())
    private var started = false
    private var lastInsets: WindowInsets? = null

    /** Screen pixels at the left and right edges to keep panels out of. */
    fun sendSafeArea() {
        val insets = lastInsets
        val e = FloatArray(4) // left, top, right, bottom
        // A monitor has no cutouts to dodge: off while the desktop is on one,
        // and back (if it was on) once it's on the phone again.
        if (insets != null && Prefs.dodgeCutouts(this) && !NativeDesk.onMonitor) {
            // Panels dodge sideways only, by the same amount on both sides so
            // they stay centred: the deeper of the cutouts and the full
            // radius of the screen's rounded corners.
            var side = 0f
            insets.displayCutout?.let { side = maxOf(it.safeInsetLeft, it.safeInsetRight).toFloat() }
            if (Build.VERSION.SDK_INT >= 31) {
                for (p in listOf(android.view.RoundedCorner.POSITION_TOP_LEFT, android.view.RoundedCorner.POSITION_TOP_RIGHT,
                        android.view.RoundedCorner.POSITION_BOTTOM_LEFT, android.view.RoundedCorner.POSITION_BOTTOM_RIGHT))
                    side = maxOf(side, insets.getRoundedCorner(p)?.radius?.toFloat() ?: 0f)
            }
            e[0] = side; e[2] = side
        }
        val bars = keptBars()
        // In a forced aspect ratio's box, only what reaches into the box.
        val g = gap
        NativeDesk.nativeSetSafeArea((e[0] - g.left).coerceAtLeast(0f), (bars.top - g.top).coerceAtLeast(0).toFloat(),
            (e[2] - g.right).coerceAtLeast(0f), (bars.bottom - g.bottom).coerceAtLeast(0).toFloat(),
            (bars.left - g.left).coerceAtLeast(0).toFloat(), (bars.right - g.right).coerceAtLeast(0).toFloat())
    }

    /**
     * Where Android's bars sit over the desktop while "Show Android bars" keeps
     * them: the status bar's height at the top (upright only: in landscape it
     * hides, see systemBars) and the navigation bar's at its edge. Their full
     * size whether they're showing this moment or not, so the DD menu
     * bringing the status bar for a while doesn't move the desktop's windows.
     */
    private fun keptBars(): android.graphics.Rect {
        val r = android.graphics.Rect()
        val insets = lastInsets
        if (Build.VERSION.SDK_INT < 30 || insets == null || !keepBars() || NativeDesk.onMonitor) return r
        val nav = insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
        r.set(nav.left, nav.top, nav.right, nav.bottom)
        if (!landscape()) r.top = maxOf(r.top, insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top)
        return r
    }

    private fun landscape() =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    /**
     * How much of the desktop the phone's keyboard covers: KWin fits the
     * active window above it while it's up (portrait), and puts it back after.
     * Not on a monitor: the keyboard is on the phone, not over the desktop.
     */
    private fun sendKeyboard() {
        var h = 0f
        val insets = lastInsets
        if (Build.VERSION.SDK_INT >= 30 && insets != null && !external && !NativeDesk.onMonitor &&
                insets.isVisible(WindowInsets.Type.ime()) && ::surfaceView.isInitialized) {
            // The desktop may end above the screen's bottom (a forced aspect ratio's box).
            val below = gap.bottom
            h = (insets.getInsets(WindowInsets.Type.ime()).bottom - below).coerceAtLeast(0).toFloat()
        }
        NativeDesk.nativeSetKeyboard(h)
        // The touchpad overlay covers the whole window: the keyboard's own height, Android's bar included.
        padOverlay.keyboard = if (h > 0f && Build.VERSION.SDK_INT >= 30) (insets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0).toFloat() else 0f
    }

    /** On a monitor (display out): the phone becomes its touchpad and keyboard. */
    private val external get() = (display?.displayId ?: android.view.Display.DEFAULT_DISPLAY) != android.view.Display.DEFAULT_DISPLAY
    // The Qt demo's last output lines, shown in the overlay so its errors are visible.
    private val qtLines get() = NativeDesk.qtLines

    /**
     * The overlay keeps only what matters at a glance (errors, crashes, exits);
     * every line of output goes to DeskDroid's log (Settings, Save log).
     */
    private fun overlay(line: String, always: Boolean = false) {
        val l = line.lowercase()
        if (!always && !(l.contains("critical:") || l.contains("fatal:") || l.contains("crash") ||
                l.contains("exited") || l.contains("couldn't") || l.contains("error"))) return
        synchronized(qtLines) {
            qtLines.addLast(line.take(160))
            while (qtLines.size > 12) qtLines.removeFirst()
        }
    }
    private var qtStatus: String
        get() = NativeDesk.qtStatus
        set(v) { NativeDesk.qtStatus = v }

    // The screen stays clear: the compositor's numbers go to DeskDroid's log
    // (Settings, Save log) once a minute, with the status and recent problems.
    private val tick = object : Runnable {
        override fun run() {
            if (started) AppLog.i("Native desktop: " + NativeDesk.nativeStats().replace("\n", " | ") + " | $qtStatus")
            main.postDelayed(this, 60_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.attach(this)
        NativeDesk.activity = java.lang.ref.WeakReference(this)
        surfaceView = KeyboardSurface(this).apply {
            holder.addCallback(this@NativeDeskActivity)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        stats = TextView(this).apply {
            setTextColor(Color.WHITE)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(24, 24, 24, 24)
            visibility = android.view.View.GONE // only for a failed start
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK) // around a forced aspect ratio's box
            addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
            addView(stats, FrameLayout.LayoutParams(-2, -2))
            buildBarGlass().forEach { addView(it) }
            addView(padOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(gameOverlay, FrameLayout.LayoutParams(-1, -1))
            addView(buildAppDrawer(), FrameLayout.LayoutParams(-1, -1))
            addView(buildMenu(), FrameLayout.LayoutParams(-1, -1))
        })
        applyKeepAwake()
        // Android's bars are see-through over the desktop (Android 15 and later
        // draw them that way anyway): no colour, and no scrim behind the
        // navigation bar's buttons. What shows through is barGlass.
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        // Samsung DeX: the Meta key opens the desktop's menu, not DeX's.
        if (external) MonitorGuard.dexMetaKeys(this, true)
        // Dodge display cutouts: tell KWin which screen edges the camera cutout
        // and rounded corners hide, again whenever they move (rotation).
        window.decorView.setOnApplyWindowInsetsListener { v, insets ->
            lastInsets = insets
            sendSafeArea()
            sendKeyboard()
            padMenu()
            padAppDrawer()
            fitSurface()
            unwantedBars(insets)
            v.onApplyWindowInsets(insets)
        }
        systemBars(false) // full screen, unless the menu's Android bars are on
        // System Settings › Gestures: read now and again whenever it's saved.
        Gestures.start(this)
        NativeDesk.privateInDrawer = Gestures.privateSpaceInDrawer()
        Prefs.writeTouchMode(this) // the system tray's touch mode item
        Gestures.changed = onGesturesChanged
        window.decorView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
            claimSideEdges()
            // A new window size (a rotation): the aspect ratio's box again, after this layout.
            if (r - l != or_ - ol || b - t != ob - ot) main.post { fitSurface() }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // Ask for the panel's top refresh rate (120 Hz on the Pixel 10 Pro).
        if (Build.VERSION.SDK_INT >= 30) {
            val hz = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 60f
            holder.surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
        if (NativeDesk.running) {
            // Home on the phone while the desktop is on a monitor: the
            // desktop stays there, the phone goes back to its touchpad screen.
            if (monitorHasDesktop()) {
                AppLog.i("Native desktop: Home while on a monitor, back to the touchpad")
                backToTouchpad()
                return
            }
            // On a monitor with the desktop drawn above Android's taskbar
            // (MonitorOverlay): this window only takes the input.
            if (external && MonitorOverlay.active) {
                started = true; stats.visibility = android.view.View.GONE; tookSurface(); main.post(tick)
                return
            }
            // Back from the background: the desktop kept running, show it again.
            started = NativeDesk.nativeStart(holder.surface)
            if (started && !external) MonitorOverlay.replaced()
            AppLog.i(if (started) "Native desktop: back on screen" + (if (external) " (monitor)" else "") else "Native desktop: couldn't show it again")
            if (started) { stats.visibility = android.view.View.GONE; tookSurface(); main.post(tick) }
            return
        }
        firstStart(holder, 0)
    }

    /**
     * The compositor's first start. Right after an update the old process can
     * still hold the compositor's socket for a moment, so a failed start is
     * tried again for a few seconds before the error shows.
     */
    private fun firstStart(holder: SurfaceHolder, attempt: Int) {
        if (!holder.surface.isValid || NativeDesk.running) return
        started = NativeDesk.nativeStart(holder.surface)
        if (!started) {
            if (attempt < 15) {
                if (attempt == 0) AppLog.i("Native desktop test couldn't start yet, trying again (see logcat: nativedesk)")
                main.postDelayed({ firstStart(holder, attempt + 1) }, 400)
                return
            }
            AppLog.i("Native desktop test couldn't start (see logcat: nativedesk)")
            stats.visibility = android.view.View.VISIBLE
            stats.text = "The native compositor couldn't start on this GPU."
            return
        }
        stats.visibility = android.view.View.GONE
        tookSurface()
        NativeDesk.running = true
        PhoneStatus.start(applicationContext)
        SleepMode.start(applicationContext)
        PowerProfile.start(applicationContext)
        PowerLog.start(applicationContext)
        SharedClipboard.start(applicationContext)
        DesktopMedia.start(applicationContext)
        startForegroundService(android.content.Intent(this, NativeDeskService::class.java))
        AppLog.i("Native desktop test started" + if (attempt > 0) " (try ${attempt + 1})" else "")
        if (File(applicationInfo.nativeLibraryDir, "libkwin_wayland.so").exists()) {
            // Stage 3: KWin is the desktop, fullscreen on the compositor.
            startKWin()
        } else {
            startApp("Light app", "640x420", 16)
            startApp("Heavy app", "900x600", 1024)
            startQtApp()
        }
        main.post(tick)
    }

    /** This window shows the desktop now; on a monitor, the phone becomes its touchpad. */
    private fun tookSurface() {
        NativeDesk.owner = java.lang.ref.WeakReference(this)
        main.post { refreshPadOverlay() }
        SleepMode.soundCycles(applicationContext) // on screen again: what players ask for
        // A new screen size: the pointer starts again in the middle.
        NativeDesk.cursorX = -1f; NativeDesk.cursorY = -1f
        if (!(external && MonitorOverlay.active))
            surfaceView.holder.surfaceFrame.let { NativeDesk.surfaceW = it.width().toFloat(); NativeDesk.surfaceH = it.height().toFloat() }
        NativeDesk.setOnMonitor(applicationContext, external)
        sendSafeArea() // cutouts dodged on the phone only
        // Above Android's taskbar, with the desktop helper on (MonitorOverlay).
        if (external) display?.displayId?.let { PowerMenuService.showOverlay(it) }
        if (external) {
            AppLog.i("Native desktop: on a monitor (display ${display?.displayId}); the phone is its touchpad")
            val opts = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY)
            startActivity(android.content.Intent(this, PhoneTouchpadActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK), opts.toBundle())
        }
    }

    // The phone turned: the compositor passes the new size on to KWin.
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (external && MonitorOverlay.active) return // the overlay has the picture, and its own size
        if (started && NativeDesk.owner?.get() === this) { NativeDesk.surfaceW = width.toFloat(); NativeDesk.surfaceH = height.toFloat() }
        if (started) {
            AppLog.i("Native desktop test: screen ${width}x$height")
            NativeDesk.nativeResized()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Home, app switching or the screen turning off: stop drawing, keep running.
        main.removeCallbacks(tick)
        // Only the window the compositor draws into lets go of it: the phone's
        // window going away while a monitor shows the desktop changes nothing.
        // On a monitor with the overlay drawing, this surface was never in use.
        if (started && NativeDesk.owner?.get() === this && !(external && MonitorOverlay.active)) {
            NativeDesk.nativeDetach()
            NativeDesk.owner = null
            SleepMode.soundCycles(applicationContext) // off screen: bigger sound cycles
        }
        started = false
    }

    /** The monitor's overlay went away: the desktop draws into this window again, if it can. */
    fun reattachSurface() {
        val h = surfaceView.holder
        if (!NativeDesk.running || !h.surface.isValid) return
        if (NativeDesk.nativeStart(h.surface)) {
            started = true
            h.surfaceFrame.let { NativeDesk.surfaceW = it.width().toFloat(); NativeDesk.surfaceH = it.height().toFloat() }
            NativeDesk.nativeResized()
            AppLog.i("Native desktop: drawing into the monitor's window again")
        }
    }

    /** Test apps are separate processes, like real apps would be. */
    private fun startApp(title: String, size: String, load: Int) {
        val exe = File(applicationInfo.nativeLibraryDir, "libnativedesk_client.so")
        try {
            val p = ProcessBuilder(exe.path, "--title", title, "--size", size, "--load", load.toString())
                .redirectErrorStream(true).start()
            apps += p
            Thread {
                p.inputStream.bufferedReader().outputLines { AppLog.i("[nativedesk] $it") }
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            AppLog.i("Native desktop test: couldn't start $title: $e")
        }
    }

    /**
     * Stage 2: an ordinary Qt app (native/nativedesk/qt) on the same compositor,
     * through DeskDroid's own Qt platform plugin, run by QtHost in its own
     * app_process (Qt for Android needs a Java VM). Only in builds made with Qt.
     */
    /**
     * With [kwinRuntime] (KWin's XDG_RUNTIME_DIR), the demo is instead an
     * ordinary Wayland client of KWin, through Qt's own Wayland plugin, and
     * its output shares the overlay with KWin's.
     */
    private fun startQtApp(kwinRuntime: File? = null) {
        val libs = applicationInfo.nativeLibraryDir
        val exe = File(libs, "libnativedesk_qt.so")
        if (!exe.exists()) return
        val platform = if (kwinRuntime != null) "wayland" else "deskdroid"
        if (kwinRuntime == null) qtStatus = "Qt demo: starting"
        try {
            val p = ProcessBuilder(
                "/system/bin/app_process", "-Xnoimage-dex2oat", "/",
                QtHost::class.java.name, libs, exe.name, "-platform", platform
            ).redirectErrorStream(true).also { pb ->
                pb.environment().apply {
                    remove("LD_PRELOAD")
                    put("CLASSPATH", applicationInfo.sourceDir)
                    put("LD_LIBRARY_PATH", libs)
                    put("QT_QPA_PLATFORM", platform)
                    put("QT_QPA_FONTDIR", "/system/fonts")
                    put("HOME", filesDir.path)
                    put("DESKDROID_FILES", filesDir.path) // flatpak.sh, sound.sh, fex-run.sh: this app's folder
                    put("DESKDROID_NDESK_SOCKET", Edition.ndeskSocket) // the compositor KWin connects to (protocol.h)
                    put("DESKDROID_USER_NAME", NativeDesk.userName(this@NativeDeskActivity))
                    put("TMPDIR", cacheDir.path)
                    put("XDG_RUNTIME_DIR", (kwinRuntime ?: cacheDir).path)
                    if (kwinRuntime != null) {
                        put("WAYLAND_DISPLAY", "wayland-0")
                        put("QT_PLUGIN_PATH", pluginPath(libs, File(filesDir, "kwin"))) // Qt's Wayland plugins, flat in the library folder
                        put("QT_WAYLAND_DISABLE_WINDOWDECORATION", "1") // KWin draws the borders (Breeze, soon)
                        if (appsOnGpu()) put("QT_WAYLAND_CLIENT_BUFFER_INTEGRATION", "deskdroid-ahb") else put("QT_QUICK_BACKEND", "software")
                        put("QT_DISABLE_SHADER_DISK_CACHE", "1") // see startPlasmaShell
                        // KWin's keymaps and fonts setup: a Wayland client compiles the keymap
                        // KWin sends, and Qt crashes when xkbcommon finds no layouts.
                        val data = File(filesDir, "kwin")
                        put("XKB_CONFIG_ROOT", File(data, "share/X11/xkb").path)
                        put("FONTCONFIG_FILE", File(data, "fonts.conf").path)
                        put("XDG_DATA_DIRS", dataDirs(data))
                        put("XDG_CONFIG_HOME", File(filesDir, "config").path)
                        put("XDG_CONFIG_DIRS", kdeDefaultsDirs(File(filesDir, "config")))
                        put("XCURSOR_PATH", cursorPath(data))
                        sessionBus?.let { put("DBUS_SESSION_BUS_ADDRESS", it) }
                    }
                }
            }.start()
            apps += p
            if (kwinRuntime == null) qtStatus = "Qt demo: running"
            Thread {
                p.inputStream.bufferedReader().outputLines {
                    AppLog.i("[nativedesk-qt] $it")
                    overlay(if (kwinRuntime != null) "demo: $it" else it)
                }
                val code = p.waitFor()
                val exit = "exited with code $code" + if (code > 128) " (signal ${code - 128})" else ""
                if (kwinRuntime != null) synchronized(qtLines) { qtLines.addLast("demo: $exit") }
                else qtStatus = "Qt demo: $exit"
                AppLog.i("[nativedesk-qt] exited ($code)")
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            qtStatus = "Qt demo: couldn't start: $e"
            AppLog.i("Native desktop test: couldn't start the Qt demo: $e")
        }
    }

    /**
     * Stage 3: KWin (built by native/plasma) with DeskDroid's nativedesk
     * backend, which shows its desktop fullscreen on the compositor. Runs in
     * QtHost like the Qt demo; its data (keyboard layouts...) ships zipped as
     * libkwin_data.so and is unpacked once per app version.
     */
    private fun startKWin() {
        val libs = applicationInfo.nativeLibraryDir
        val data = File(filesDir, "kwin")
        qtStatus = "KWin: starting"
        try {
            unpackKWinData(File(libs, "libkwin_data.so"), data)
            Etherium.applySettings(applicationContext) // Startpage, privacy (Etherium.kt)
            linkPlugins(libs, data)
            // KWin remembers each screen's scale; the app sets it at every start.
            File(filesDir, "config/kwinoutputconfig.json").delete()
            val runtime = File(cacheDir, "runtime").apply { mkdirs(); setReadable(true, true); setWritable(true, true); setExecutable(true, true) }
            val fonts = File(data, "fonts.conf").apply { writeText(fontsConf(data)) }
            val config = File(filesDir, "config").apply { mkdirs() }
            // Breeze cursors (shipped in KWin's data) unless the user picked others.
            File(config, "kcminputrc").takeUnless { it.exists() }
                ?.writeText("[Mouse]\ncursorTheme=breeze_cursors\ncursorSize=24\n")
            applyDarkDefault(config, data)
            // Party or Sober, as picked on the welcome screen (Flavor.kt); the
            // defaults again in the look it switched to.
            if (applyFlavor(config, data)) applyDarkDefault(config, data)
            applyFontDefaults(config)
            applySplashDefaults(config, data)
            // KDE's app database (ksycoca) lists only the apps a menu file takes in;
            // with none, Plasma finds no apps. KDE's own menu, with its categories,
            // plus the Android folders, and a fresh database each start so it
            // matches this build's apps.
            NativeDesk.writeMenu(this)
            File(filesDir, ".cache").listFiles { f -> f.name.startsWith("ksycoca6") }?.forEach { it.delete() }
            // Open with Android app: KDE offers it for every file (all files derive
            // from application/octet-stream), so files without a KDE app open in
            // Android's app chooser.
            File(filesDir, ".local/share/applications").apply { mkdirs() }
                .resolve("org.deskdroid.android-open.desktop").writeText(
                    "[Desktop Entry]\nType=Application\nName=Android app\nGenericName=Open with an Android app\n" +
                    "Icon=smartphone\nExec=android-open %F\nMimeType=application/octet-stream;\nNoDisplay=true\n" +
                    "InitialPreference=1\n")
            // Links when Etherium isn't installed: the phone's browser.
            File(filesDir, ".local/share/applications/org.deskdroid.android-browser.desktop").writeText(
                "[Desktop Entry]\nType=Application\nName=Phone's browser\nGenericName=Web Browser\n" +
                "Icon=smartphone\nExec=android-open %u\nMimeType=x-scheme-handler/http;x-scheme-handler/https;\nNoDisplay=true\n")
            // Termux's Firefox patches put /tmp under files/usr.
            File(filesDir, "usr/tmp").mkdirs()
            // Agora (Software), the app store: the desktop's own app (native/plasma/software,
            // its menu entry from the APK) when the build has it, else the phone's.
            File(filesDir, ".local/share/applications/org.deskdroid.store.desktop").apply {
                if (File(applicationInfo.nativeLibraryDir, "libdd_software.so").exists()) delete()
                else writeText(
                    "[Desktop Entry]\nType=Application\nName=Agora\nGenericName=Software\n" +
                    "Icon=plasmadiscover\nExec=android-open deskdroid:store\nCategories=System;\n")
            }
            // Set as Desktop Wallpaper in right-click menus (KDE's own entry needs
            // more than DeskDroid has: it's switched off). KDE only reads service
            // menus that are executable.
            File(filesDir, ".local/share/kio/servicemenus").apply { mkdirs() }
                .resolve("deskdroid-wallpaper.desktop").apply {
                    writeText("[Desktop Entry]\nType=Service\nMimeType=image/jpeg;image/png;image/webp;image/gif;image/bmp;\n" +
                        "Actions=setWallpaper\nX-KDE-Priority=TopLevel\n\n" +
                        "[Desktop Action setWallpaper]\nName=Set as Desktop Wallpaper\nIcon=viewimage\nExec=set-wallpaper %f\n")
                    setExecutable(true)
                }
            File(filesDir, "config/kservicemenurc").apply {
                val text = if (exists()) readText() else ""
                if ("wallpaperfileitemaction" !in text) writeText(
                    if ("[Show]\n" in text) text.replaceFirst("[Show]\n", "[Show]\nwallpaperfileitemaction=false\n")
                    else text + "\n[Show]\nwallpaperfileitemaction=false\n")
            }
            // Etherium's windows on the taskbar with its own icon: the browser
            // gives its windows the Wayland app_id firefox-default (or firefox),
            // which the task manager maps to Etherium's menu entry here.
            File(filesDir, "config/taskmanagerrulesrc").apply {
                val text = if (exists()) readText() else ""
                if ("firefox-default=org.deskdroid.firefox" !in text) writeText(
                    if ("[Mapping]\n" in text) text.replaceFirst("[Mapping]\n",
                        "[Mapping]\nfirefox-default=org.deskdroid.firefox\nfirefox=org.deskdroid.firefox\n")
                    else text + "\n[Mapping]\nfirefox-default=org.deskdroid.firefox\nfirefox=org.deskdroid.firefox\n")
            }
            // Messages (messages/ddmsgd): its service runs with the desktop, so the desktop's
            // window and the phone's share one set of chats; the menu entry opens it.
            io.deskdroid.app.messages.MessagesDaemon.startInBackground(applicationContext)
            File(filesDir, ".local/share/applications/org.deskdroid.messages.desktop").writeText(
                "[Desktop Entry]\nType=Application\nName=Messages\nGenericName=Text messages\n" +
                "Comment=Your phone's texts (RCS through Google Messages, or SMS only)\n" +
                "Icon=dialog-messages\nExec=android-open deskdroid:messages\nCategories=Network;Chat;\nKeywords=SMS;RCS;text;\n")
            // The panel's keyboard button (an Icon widget on this file).
            File(filesDir, ".local/share/applications/org.deskdroid.keyboard.desktop").writeText(
                "[Desktop Entry]\nType=Application\nName=Keyboard\nGenericName=Show or hide the phone's keyboard\n" +
                "Icon=input-keyboard-virtual\nExec=android-open deskdroid:keyboard\nNoDisplay=true\n")
            PhoneInfo.write(applicationContext) // System Settings › About This Phone
            writeAndroidSettingsEntry(applicationContext)
            NativeDesk.watchOpenRequests(applicationContext)
            DisplaySettings.start(applicationContext) // System Settings › Display Settings
            NativeDesk.refreshAndroidApps { writeAndroidApps(applicationContext); AndroidWidgets.writeCatalog(applicationContext) } // before plasmashell reads the menu (KWin starts first)
            watchAndroidApps()
            val bus = startSessionBus(libs, data, runtime)
            if (bus != null) DesktopMedia.watch(File(runtime, "bus")) // what's playing, for Bluetooth and the lock screen
            startSound(libs, runtime)
            startGpu(libs, runtime)
            val scale = NativeDesk.desktopScale(this).toDouble()
            // X11 apps (Flathub's VLC) as desktop windows: KWin's Xwayland
            // support, with flatpak-cli's Xwayland (native/flatpak/xwayland.sh).
            // Started when the first X11 app connects. A file named kwin-no-x11
            // in the app's files folder turns it off.
            val xwayland = File(libs, "libdd_xwayland.so").takeIf {
                it.exists() && File(libs, "libdd_flatpakcli.so").exists() && !File(filesDir, "kwin-no-x11").exists()
            }
            val noKdeTheme = File(filesDir, "kwin-no-kde-theme")
            val kdeTheme = !noKdeTheme.exists() && !File(filesDir, "android-style").exists()
            val kwinStarted = android.os.SystemClock.elapsedRealtime()
            val p = ProcessBuilder(
                listOf("/system/bin/app_process", "-Xnoimage-dex2oat", "/",
                    QtHost::class.java.name, libs, "libkwin_wayland.so",
                    "--nativedesk", "--scale", scale.toString(), "--socket", "wayland-0") +
                    (if (xwayland != null) listOf("--xwayland") else emptyList())
            ).redirectErrorStream(true).also { pb ->
                pb.environment().apply {
                    remove("LD_PRELOAD")
                    put("CLASSPATH", applicationInfo.sourceDir)
                    put("LD_LIBRARY_PATH", libs)
                    ddmask(this, libs)
                    put("HOME", filesDir.path)
                    put("DESKDROID_FILES", filesDir.path) // flatpak.sh, sound.sh, fex-run.sh: this app's folder
                    put("DESKDROID_NDESK_SOCKET", Edition.ndeskSocket) // the compositor KWin connects to (protocol.h)
                    put("DESKDROID_USER_NAME", NativeDesk.userName(this@NativeDeskActivity))
                    put("TMPDIR", cacheDir.path)
                    put("XDG_RUNTIME_DIR", runtime.path)
                    put("PULSE_SERVER", "unix:" + File(runtime, "pulse/native").path) // Linux programs: the sound server (startSound)
                    put("XDG_DATA_DIRS", dataDirs(data))
                    put("XDG_CONFIG_HOME", config.path)
                    put("XDG_CONFIG_DIRS", kdeDefaultsDirs(config))
                    put("XKB_CONFIG_ROOT", File(data, "share/X11/xkb").path)
                    put("QT_PLUGIN_PATH", pluginPath(libs, data)) // Qt's plugins flat, KDE's by namespace
                    put("QML_IMPORT_PATH", File(data, "qml").path) // Aurorae's window borders are QML
                    put("XCURSOR_PATH", cursorPath(data))
                    if (bus != null) put("DBUS_SESSION_BUS_ADDRESS", bus)
                    put("FONTCONFIG_FILE", fonts.path)
                    put("QT_QPA_FONTDIR", "/system/fonts")
                    // KWin composites on the phone's GPU (OpenGL ES through Android's EGL). Plasma 6.8
                    // has no CPU fallback. Its Vulkan support wants a DRM render node, which apps can't
                    // open: off (render-device-android.py).
                    put("KWIN_DISABLE_VULKAN", "1")
                    // KWin's own Qt Quick windows (OSDs, effects) would draw with GL through
                    // a DRM device, which there isn't here: Qt's software renderer for those.
                    put("QT_QUICK_BACKEND", "software")
                    put("KDE_DEBUG", "1")
                    put("QT_LOGGING_RULES", "js=true;kde.plasma.activitiesstats=false;qt.sql.qsqldatabase=false") // no KCrash handler: our own prints where a crash happened
                    put("KWIN_FORCE_OWN_QPA", "1") // KWin only takes its own Qt platform plugin when the program is named kwin_wayland; ours is app_process
                    // KDE's colours, fonts and icons in KWin, as in a Plasma session
                    // (where KWin takes the "kde" platform theme): window borders
                    // (Aurorae, Kirigami) then follow the colour scheme and its
                    // accent colour (DD Party's title bar tint). plasma-integration
                    // leaves its Wayland-client part out of KWin by itself. A file
                    // named kwin-no-kde-theme (or android-style) in the app's files
                    // folder turns it off; a KWin that crashes as it starts makes it.
                    if (kdeTheme) {
                        put("QT_QPA_PLATFORMTHEME", "kde")
                        put("QT_QUICK_CONTROLS_STYLE", "org.kde.desktop")
                    }
                    xwayland?.let { put("KWIN_XWAYLAND", it.path) }
                    ddmaskHostEnv(this)
                }
            }.start()
            apps += p
            NativeDesk.kwinTakesGpuBuffers = false
            NativeDesk.kwinGraphics = ""
            qtStatus = "KWin: running"
            Thread {
                var demoStarted = false
                p.inputStream.bufferedReader().outputLines {
                    AppLog.i("[kwin] $it")
                    if (it.contains("deskdroid_ahb: apps can hand KWin GPU buffers")) NativeDesk.kwinTakesGpuBuffers = true
                    // The GPU or the CPU, and why: kept for the GPU report.
                    if (KWIN_GRAPHICS_LINES.any { k -> it.contains(k) })
                        NativeDesk.kwinGraphics = (NativeDesk.kwinGraphics + "\n" + it.trim()).trim().takeLast(2000)
                    // KWin is ready for clients: a first window inside it.
                    if (!demoStarted && it.contains("Accepting client connections")) {
                        demoStarted = true
                        // plasmashell when the build has it, else the Qt demo.
                        val shell = File(libs, "libplasmashell.so").exists()
                        // Even if the window left the screen meanwhile (it did in build 225,
                        // and Plasma never came): the desktop keeps running in the background.
                        main.postDelayed({ if (NativeDesk.running) { if (shell) startPlasmaShell(runtime) else startQtApp(runtime) } }, 1500)
                    }
                    overlay("kwin: $it")
                }
                val code = p.waitFor()
                qtStatus = "KWin: exited with code $code" + if (code > 128) " (signal ${code - 128})" else ""
                AppLog.i("[kwin] exited ($code)")
                if (code == 137) AppLog.i("[kwin] killed: " + AppLog.memoryReport(this))
                // Crashed (not stopped or killed) right after starting with KDE's
                // platform theme: the next start goes without it.
                if (kdeTheme && code > 128 && code != 137 && code != 143 &&
                    android.os.SystemClock.elapsedRealtime() - kwinStarted < 30_000) {
                    noKdeTheme.writeText("KWin crashed at its start (exit code $code). Delete this file to try KDE's theme in KWin again.\n")
                    AppLog.i("[kwin] crashed at start: KDE's theme in KWin is off from the next start (kwin-no-kde-theme)")
                }
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            qtStatus = "KWin: couldn't start: $e"
            AppLog.i("Native desktop test: couldn't start KWin: $e")
        }
    }

    /**
     * Stage 4: plasmashell (Plasma's desktop and panels), a Wayland client of
     * KWin, run by QtHost like KWin. Its shell for now is DeskDroid's own
     * (native/plasma/shell); its QML modules and packages come in KWin's data.
     */
    private fun startPlasmaShell(runtime: File) {
        val libs = applicationInfo.nativeLibraryDir
        val data = File(filesDir, "kwin")
        val config = File(filesDir, "config").apply { mkdirs() }
        // Qt Quick on the GPU when KWin takes GPU buffers (a file named app-cpu in the
        // app's files folder forces the CPU, to compare); else Qt's software renderer
        // through Wayland shm. KDE reads its choice of renderer from kdeglobals.
        val gpu = appsOnGpu()
        // Shader binaries build 247 cached: loading them back draws garbage.
        File(filesDir, ".cache").walkTopDown().maxDepth(2).filter { it.isDirectory && it.name.startsWith("qtshadercache") }
            .toList().forEach { it.deleteRecursively() }
        File(config, "kdeglobals").let { g ->
            val t = if (g.exists()) g.readText() else ""
            val section = "[QtQuickRendererSettings]\nSceneGraphBackend=" + (if (gpu) "rhi" else "software") + "\n"
            val old = Regex("\\[QtQuickRendererSettings]\nSceneGraphBackend=[a-z]*\n")
            g.writeText(if (old.containsMatchIn(t)) t.replace(old, Regex.escapeReplacement(section)) else t + "\n" + section)
        }
        // DD Party's icons (Breeze Dark's, white symbolic ones, where it has none)
        // to match the dark colors, unless an icon theme is set (System Settings ›
        // Icons, or a Global Theme in kdedefaults). Earlier builds wrote the light
        // theme here: that is changed once, so choosing Breeze later sticks.
        File(config, "kdeglobals").let { g ->
            val t = g.readText()
            val migrated = File(config, "deskdroid-icons-migrated")
            val own = if (flavorSober(data)) SOBER_ICONS else PARTY_ICONS
            val icons = if (File(data, "share/icons/$own/index.theme").exists()) own else "breeze-dark"
            if (!t.contains("[Icons]") && !kdeDefaults(config, "kdeglobals").contains("[Icons]")) g.appendText("\n[Icons]\nTheme=$icons\n")
            else if (!migrated.exists() && t.contains("[Icons]\nTheme=breeze\n")) g.writeText(t.replace("[Icons]\nTheme=breeze\n", "[Icons]\nTheme=breeze-dark\n"))
            migrated.writeText("")
        }
        // No screen locker here: Lock stays out of the menus.
        File(config, "kdeglobals").takeUnless { it.readText().contains("[KDE Action Restrictions]") }
            ?.appendText("\n[KDE Action Restrictions]\naction/lock_screen=false\n")
        writeUserDirs(config)
        Storage.testMoves(this)
        writeTerminalSetup(config)
        copyWallpaper()
        // While DeskDroid's default layout changes from build to build, start from it
        // again when it's newer than the saved one (layout.js runs only without one).
        val layoutVersion = "11"
        val stamp = File(config, "deskdroid-layout-version")
        if (stamp.takeIf { it.exists() }?.readText() != layoutVersion) {
            File(config, "plasma-org.deskdroid.desktop-appletsrc").delete()
            File(config, "plasmashellrc").delete()
            stamp.writeText(layoutVersion)
        }
        // Discover is gone from the APK: a panel that still pins it pins Agora instead.
        for (name in listOf("plasma-org.deskdroid.desktop-appletsrc", "plasma-org.kde.plasma.desktop-appletsrc"))
            File(config, name).takeIf { it.exists() }?.let { f ->
                val t = f.readText()
                val n = t.replace("org.kde.discover.desktop", "org.deskdroid.software.desktop")
                if (n != t) { f.writeText(n); AppLog.i("Native desktop test: $name pins Agora instead of Discover") }
            }
        X86.prepare(this) // steam:// links (no menu entry), and the x86 system's /etc
        val bin = linkApps(libs, data)
        // `steam` in a terminal: Steam through FEX-Emu (deskdroid-steam).
        try {
            File(bin, "steam").apply {
                writeText("#!/system/bin/sh\n# Written by DeskDroid at each start: Steam through FEX-Emu.\n" +
                    "exec ${File(X86.dir(this@NativeDeskActivity), "bin/deskdroid-steam").path} \"\$@\"\n")
                setExecutable(true, false)
            }
        } catch (e: Exception) { AppLog.i("Native desktop test: couldn't add the steam command: $e") }
        // The desktop's environment, which the splash screen shares.
        val shellEnv: MutableMap<String, String>.() -> Unit = {
            remove("LD_PRELOAD")
            put("CLASSPATH", applicationInfo.sourceDir)
            put("LD_LIBRARY_PATH", libs)
            ddmask(this, libs)
            put("HOME", filesDir.path)
            put("DESKDROID_FILES", filesDir.path) // flatpak.sh, sound.sh, fex-run.sh: this app's folder
            put("DESKDROID_NDESK_SOCKET", Edition.ndeskSocket) // the compositor KWin connects to (protocol.h)
            put("DESKDROID_USER_NAME", NativeDesk.userName(this@NativeDeskActivity))
            put("LANG", java.util.Locale.getDefault().let { "${it.language}_${it.country}.UTF-8" }) // the phone's language, for dates, times and text
            put("TMPDIR", cacheDir.path)
            put("XDG_RUNTIME_DIR", runtime.path)
            put("PULSE_SERVER", "unix:" + File(runtime, "pulse/native").path) // Linux programs: the sound server (startSound)
            put("XDG_DATA_DIRS", dataDirs(data))
            put("XDG_CONFIG_HOME", config.path)
            put("XDG_CONFIG_DIRS", kdeDefaultsDirs(config))
            put("XKB_CONFIG_ROOT", File(data, "share/X11/xkb").path)
            put("XCURSOR_PATH", cursorPath(data))
            put("FONTCONFIG_FILE", File(data, "fonts.conf").path)
            put("QT_QPA_FONTDIR", "/system/fonts")
            put("QT_QPA_PLATFORM", "wayland")
            put("WAYLAND_DISPLAY", "wayland-0")
            put("QT_PLUGIN_PATH", pluginPath(libs, data))
            put("QML_IMPORT_PATH", File(data, "qml").path)
            // DeskDroid's battery, CPU and RAM widgets read files/status.json.
            put("QML_XHR_ALLOW_FILE_READ", "1")
            // KDE's look instead of Android's (Qt picks Material there: white
            // windows, big controls): Plasma's platform theme (colors, fonts,
            // icons, file dialogs) and KDE's Qt Quick Controls style. A file
            // named android-style in the app's files folder turns it off.
            if (!File(filesDir, "android-style").exists()) {
                put("QT_QPA_PLATFORMTHEME", "kde")
                put("QT_QUICK_CONTROLS_STYLE", "org.kde.desktop")
            }
            if (gpu) put("QT_WAYLAND_CLIENT_BUFFER_INTEGRATION", "deskdroid-ahb") else put("QT_QUICK_BACKEND", "software")
            // No compiled-shader cache: the PowerVR driver takes cached program
            // binaries back and draws garbage with them (build 247's second start).
            put("QT_DISABLE_SHADER_DISK_CACHE", "1")
            put("KDE_DEBUG", "1")
            put("QT_LOGGING_RULES", "js=true;kf.service.*=false;kde.plasma.activitiesstats=false;qt.sql.qsqldatabase=false;org.kde.plasma.kicker=false") // a flood of lines keeps the app busy
            // GTK programs: Wayland, and settings kept in memory (no dconf here).
            put("GDK_BACKEND", "wayland")
            put("GSETTINGS_BACKEND", "memory")
            // GIO opens files and folders (Etherium's downloads, GIMP) through
            // its gio-launch-desktop helper, which isn't where GLib was built.
            put("GIO_LAUNCH_DESKTOP", File(libs, "libdd_gio-launch-desktop.so").path)
            // Apps the desktop starts (bin/dolphin...) inherit all this.
            put("PATH", "${bin.path}:${System.getenv("PATH") ?: "/system/bin"}")
            put("DESKDROID_BIN", bin.path) // help in the terminal lists these apps
            put("SHELL", "/system/bin/sh") // terminals (Konsole, Kate's, Dolphin's) start Android's shell
            sessionBus?.let { put("DBUS_SESSION_BUS_ADDRESS", it) }
            ddmaskHostEnv(this)
        }
        // System Settings › Autostart's pre-startup scripts (Autostart.kt): what
        // they set reaches plasmashell and the apps started from the desktop.
        val fromScripts = Autostart.envScripts(config, HashMap(System.getenv()).apply(shellEnv))
        val desktopEnv: MutableMap<String, String>.() -> Unit =
            if (fromScripts.isEmpty()) shellEnv else ({ shellEnv(); putAll(fromScripts) })
        NativeDesk.desktopBin = bin
        NativeDesk.desktopEnv = desktopEnv
        // Plasma's splash screen (System Settings › Splash Screen), up until
        // plasmashell says the desktop is ready.
        if (File(libs, "libdd_ksplashqml.so").exists() && splashEnabled(config)) startSplash(libs, shellEnv)
        try {
            val p = ProcessBuilder(
                "/system/bin/app_process", "-Xnoimage-dex2oat", "/",
                QtHost::class.java.name, libs, "libplasmashell.so",
                "--no-respawn", "-p", "org.deskdroid.desktop"
            ).redirectErrorStream(true).also { pb -> pb.environment().apply(desktopEnv) }.start()
            apps += p
            Thread {
                p.inputStream.bufferedReader().outputLines {
                    AppLog.i("[plasmashell] $it")
                    overlay("shell: $it")
                }
                val code = p.waitFor()
                val exit = "exited with code $code" + if (code > 128) " (signal ${code - 128})" else ""
                overlay("shell: $exit", always = true)
                overlay("Full log: Save log in the DD menu or Settings, or dd-log in the terminal", always = true)
                val dir = File(data, "plugins/kf6/packagestructure")
                AppLog.i("[plasmashell] ${dir.path}: ${dir.list()?.joinToString() ?: "missing"}")
                AppLog.i("[plasmashell] exited ($code)")
                if (code == 137) AppLog.i("[plasmashell] killed: " + AppLog.memoryReport(this))
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            synchronized(qtLines) { qtLines.addLast("shell: couldn't start: $e") }
            AppLog.i("Native desktop test: couldn't start plasmashell: $e")
        }
    }

    /** ksplashqml (bin/ksplashqml) as a Wayland client of KWin, with the desktop's environment. */
    private fun startSplash(libs: String, env: MutableMap<String, String>.() -> Unit) {
        try {
            val p = ProcessBuilder(
                "/system/bin/app_process", "-Xnoimage-dex2oat", "/",
                QtHost::class.java.name, libs, "libdd_ksplashqml.so"
            ).redirectErrorStream(true).also { pb -> pb.environment().apply(env) }.start()
            apps += p
            Thread {
                p.inputStream.bufferedReader().outputLines { AppLog.i("[ksplash] $it") }
                AppLog.i("[ksplash] exited (${p.waitFor()})")
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            AppLog.i("Native desktop test: couldn't start the splash screen: $e")
        }
    }

    private var sessionBus: String? = null

    /** Where Qt (flat, Android style) and KDE (by namespace, Linux style) find plugins. */
    private fun appsOnGpu() = NativeDesk.kwinTakesGpuBuffers && !File(filesDir, "app-cpu").exists()

    /**
     * Where KWin, the desktop and the Cursors page find cursor themes: the
     * user's own (installed with Get New Cursors, in ~/.icons or
     * ~/.local/share/icons) before the shipped ones (Breeze's).
     */
    private fun cursorPath(data: File) =
        listOf(File(filesDir, ".icons"), File(filesDir, ".local/share/icons"), File(data, "share/icons")).joinToString(":") { it.path }

    private fun pluginPath(libs: String, data: File) = "${File(data, "plugins").path}:$libs"

    /**
     * KDE finds plugins as <plugin path>/<namespace>/<name>.so and takes the
     * plugin's ID from that name; the APK can only carry them flat in the
     * library folder (libplugins_<namespace>_<name>.so). So the plugins
     * folder gets links with the real layout, from the list the build ships.
     */
    /**
     * The apps in this build (apps.txt): each command bin/<app> is a link to
     * libdd_qtapp.so, which starts lib<app> in an app_process through QtHost.
     * The link lives in app storage, the program in the APK's library folder,
     * where Android lets the app run programs.
     */
    /**
     * ddmask (native/ddmask): preloaded into KWin and plasmashell, and so into
     * every program they start, it starts programs from the app's own files
     * (store apps, their plug-ins and helpers) through Android's linker, which
     * Android allows where exec isn't. A file named ddmask-off in the app's
     * files folder turns it off.
     */
    /**
     * The desktop's Android-side (bionic) Qt and KDE settings, copied into
     * DDMASK_HOST_<name>: ddmask leaves them out when a desktop program starts a
     * Linux (glibc, musl) program, whose own Qt would try the APK's plugins and
     * a style it doesn't have, and gives them back to Android programs those
     * start. Called once the rest of the environment is set.
     */
    private fun ddmaskHostEnv(env: MutableMap<String, String>) {
        if (env["LD_PRELOAD"]?.contains("libddmask.so") != true) return
        for (name in listOf("QT_PLUGIN_PATH", "QML_IMPORT_PATH", "QML2_IMPORT_PATH", "QT_QPA_PLATFORMTHEME",
                "QT_QUICK_CONTROLS_STYLE", "QT_STYLE_OVERRIDE", "QT_WAYLAND_CLIENT_BUFFER_INTEGRATION",
                "KWIN_FORCE_OWN_QPA", "KDEDIRS", "QTWEBENGINEPROCESS_PATH"))
            env[name]?.let { env["DDMASK_HOST_$name"] = it }
        // And the desktop's look for every Linux program, where it doesn't
        // set its own (DDMASK_LINUX_<name>, filled in by ddmask): KDE's
        // platform theme (kdeglobals: DD Party's colours, icons, fonts), a KDE
        // desktop for Qt and KDE's own checks, and the GTK theme NativeDesk
        // picked for gtk-3.0/settings.ini (GTK on Wayland doesn't read it).
        env["DDMASK_LINUX_QT_QPA_PLATFORMTHEME"] = "kde"
        env["DDMASK_LINUX_XDG_CURRENT_DESKTOP"] = "KDE"
        env["XDG_CONFIG_HOME"]?.let { File(it, "gtk-3.0/settings.ini") }?.takeIf { it.exists() }?.let { ini ->
            Regex("(?m)^gtk-theme-name *= *(.+)$").find(ini.readText())?.groupValues?.get(1)?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { env["DDMASK_LINUX_GTK_THEME"] = it }
        }
    }

    private fun ddmask(env: MutableMap<String, String>, libs: String) {
        var lib = File(libs, "libddmask.so")
        if (lib.exists() && !File(filesDir, "ddmask-off").exists()) {
            // The ddmask module (native/ddmask/module.sh): ddmask's libraries and
            // launch scripts as a package Software installs, so fixes reach the
            // phone without a new APK. Everything checks for it where it would be
            // (DDMASK_MODULE, with api-1 when it fits this APK) and otherwise uses
            // the APK's own copies; DDMASK_LIBS is the APK's folder, for the
            // loaders, which Android only runs from there.
            // A module older than this APK is passed over (DdmaskModule).
            env["DDMASK_LIBS"] = libs
            val module = DdmaskModule.dir(filesDir)
            if (module == null && DdmaskModule.stale(filesDir))
                AppLog.i("ddmask: the APK's (${BuildConfig.VERSION_NAME}); the installed module (${DdmaskModule.version(filesDir)}) is older")
            module?.let { env["DDMASK_MODULE"] = it.path }
            val modLib = module?.let { File(it, "lib/libddmask.so") }
            if (modLib != null && modLib.exists()) {
                if (preloads(modLib)) {
                    lib = modLib
                    env["DDMASK_MODULE_BIONIC"] = "1"
                    AppLog.i("ddmask: the module's (${DdmaskModule.version(filesDir)})")
                } else AppLog.i("ddmask: Android's linker won't preload the module's libddmask.so; the APK's for Android programs")
            }
            env["LD_PRELOAD"] = lib.path
            // Its journal: each program it starts another way, each one that
            // can't start and why, each system call Android blocks. In Settings'
            // saved log.
            env["DDMASK_JOURNAL"] = File(filesDir, "ddmask.log").path
            try { glibcRuntime(libs) } catch (e: Exception) { AppLog.i("Native desktop test: glibc runtime: $e") }
            X86.env(this, env) // x86 programs through FEX, once it's installed
        }
    }

    /** Whether Android's linker preloads [lib] into a system program (as into the desktop's apps). */
    private fun preloads(lib: File): Boolean = try {
        val p = ProcessBuilder("/system/bin/sh", "-c", "exit 0").redirectErrorStream(true)
            .also { it.environment()["LD_PRELOAD"] = lib.path }.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor() == 0 && !out.contains("linker", ignoreCase = true) && !out.contains("CANNOT", ignoreCase = true)
    } catch (e: Exception) { false }

    /**
     * glibc and musl (native/glibc, native/musl), for the ordinary Linux
     * programs ddmask starts. glibc's libraries ship zipped as libdd_glibc.so
     * and are unpacked into files/glibc, the folder it was built for, once per
     * app version; musl is all in its loader (libdd_ld-musl.so), and files/musl
     * holds the libraries musl programs bring. Each one's /etc is written here:
     * the app's user, and DNS from Android's current network.
     */
    /**
     * KDE's data folders: the build's, then the menu entries and icons of the
     * Flathub apps the flatpak command installed (native/flatpak).
     */
    private fun dataDirs(data: File) =
        File(data, "share").path + ":" + File(filesDir, "flatpak/exports/share").path

    private fun glibcRuntime(libs: String) {
        val zip = File(libs, "libdd_glibc.so")
        if (zip.exists()) unpackKWinData(zip, File(filesDir, "glibc"))
        // The flatpak command's programs and libraries (native/flatpak), which
        // run on this glibc; the flatpak command itself is bin/flatpak.
        File(libs, "libdd_flatpakcli.so").takeIf { it.exists() }?.let { unpackKWinData(it, File(filesDir, "flatpak-cli")) }
        // The sound server (native/sound): Debian's PipeWire on this glibc.
        File(libs, "libdd_soundsrv.so").takeIf { it.exists() }?.let { unpackKWinData(it, File(filesDir, "sound")) }
        val uid = android.os.Process.myUid()
        val home = File(filesDir, "home").apply { mkdirs() }
        val gecos = NativeDesk.userName(this).replace(Regex("[:,\n]"), " ") // the full name Linux programs see
        val dns = try {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            cm.getLinkProperties(cm.activeNetwork)?.dnsServers?.mapNotNull { it.hostAddress?.substringBefore('%') }.orEmpty()
        } catch (e: Exception) { emptyList() }
        for ((name, loader) in listOf("glibc" to "libdd_ld-glibc.so", "musl" to "libdd_ld-musl.so")) {
            if (!File(libs, loader).exists()) continue
            val root = File(filesDir, name)
            val etc = File(root, "etc").apply { mkdirs() }
            File(etc, "passwd").writeText("root:x:0:0:root:/:/system/bin/sh\n" +
                "deskdroid:x:$uid:$uid:$gecos:${home.path}:/system/bin/sh\n")
            File(etc, "group").writeText("root:x:0:\ndeskdroid:x:$uid:\n")
            File(etc, "resolv.conf").writeText((dns.ifEmpty { listOf("8.8.8.8", "1.1.1.1") }).joinToString("") { "nameserver $it\n" })
            File(etc, "hosts").takeIf { !it.exists() }?.writeText("127.0.0.1 localhost\n::1 localhost\n")
            File(root, "lib").mkdirs()
            File(root, "tmp").mkdirs()
            File(root, "var/tmp").mkdirs()
        }
    }

    private fun linkApps(libs: String, data: File): File {
        val bin = File(data, "bin").apply { mkdirs() }
        bin.listFiles()?.forEach { it.delete() }
        val apps = File(data, "apps.txt").takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }.orEmpty()
        // Apps that came from the app store and are now in the APK (Konsole):
        // the store's copy goes, so the APK's runs (qtapp.sh prefers the store's).
        val fromStore = Store.installed(this)
        for (app in apps) if (app in fromStore) {
            AppLog.i("Native desktop test: $app is in the APK now, removing the app store's copy")
            Store.uninstall(this, app)
        }
        for (app in apps) {
            try {
                android.system.Os.symlink(File(libs, "libdd_qtapp.so").path, File(bin, app).path)
            } catch (e: Exception) {
                AppLog.i("Native desktop test: couldn't link $app: $e")
            }
        }
        // GTK programs (gtktest.c...): the program itself, no QtHost.
        File(data, "gtkapps.txt").takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }?.forEach { app ->
            try { android.system.Os.symlink(File(libs, "libdd_$app.so").path, File(bin, app).path) }
            catch (e: Exception) { AppLog.i("Native desktop test: couldn't link $app: $e") }
        }
        // Apps from the app store (Store.kt).
        Store.installed(this).forEach { Store.linkCommand(this, it) }
        for (tool in listOf("android-open", "set-wallpaper", "dbus-send", "flatpak")) File(libs, "libdd_$tool.so").takeIf { it.exists() }?.let {
            try { android.system.Os.symlink(it.path, File(bin, tool).path) }
            catch (e: Exception) { AppLog.i("Native desktop test: couldn't link $tool: $e") }
        }
        AppLog.i("Native desktop test: apps: ${apps.joinToString().ifEmpty { "none" }}")
        return bin
    }

    /**
     * The phone's apps in Plasma's menu (Android Apps, and search): a desktop
     * file and an icon for each, run through bin/android-open as
     * android-app:<package>[@<profile>]. Apps in other profiles get their own
     * folder: Private Space (Android 15+, listed only while DeskDroid is the
     * home app) and Work. Icons are drawn again only for updated apps.
     */

    /** The menu follows apps installed or removed, and Private Space locking or unlocking. */
    private fun watchAndroidApps() {
        // Once per process, not per window: every desktop window used to add its
        // own watchers, and their listings ran all at once, so many that Android's
        // binder gave up halfway (BadParcelable, DeadSystem) and apps left the menu.
        if (NativeDesk.appsWatched) return
        NativeDesk.appsWatched = true
        val app = applicationContext
        val again = Runnable { NativeDesk.refreshAndroidApps { writeAndroidApps(app); AndroidWidgets.writeCatalog(app) } }
        NativeDesk.appsRefresher = again
        val ui = android.os.Handler(Looper.getMainLooper())
        val later: () -> Unit = { ui.removeCallbacks(again); ui.postDelayed(again, 1500) }
        app.getSystemService(android.content.pm.LauncherApps::class.java).registerCallback(object : android.content.pm.LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String?, user: android.os.UserHandle?) = later()
            override fun onPackageAdded(packageName: String?, user: android.os.UserHandle?) = later()
            override fun onPackageChanged(packageName: String?, user: android.os.UserHandle?) = later()
            override fun onPackagesAvailable(packageNames: Array<out String>?, user: android.os.UserHandle?, replacing: Boolean) = later()
            override fun onPackagesUnavailable(packageNames: Array<out String>?, user: android.os.UserHandle?, replacing: Boolean) = later()
        }, android.os.Handler(Looper.getMainLooper()))
        if (Build.VERSION.SDK_INT >= 31) {
            val filter = android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_PROFILE_AVAILABLE)
                addAction(android.content.Intent.ACTION_PROFILE_UNAVAILABLE)
                addAction(android.content.Intent.ACTION_PROFILE_ADDED)
                addAction(android.content.Intent.ACTION_PROFILE_REMOVED)
            }
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context, i: android.content.Intent) = later()
            }
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, android.content.Context.RECEIVER_EXPORTED)
            else app.registerReceiver(receiver, filter)
        }
    }

    private fun androidKind(info: android.content.pm.ApplicationInfo): NativeDesk.AndroidKind? {
        @Suppress("DEPRECATION")
        val game = (info.flags and android.content.pm.ApplicationInfo.FLAG_IS_GAME) != 0
        val id = when (info.category) {
            android.content.pm.ApplicationInfo.CATEGORY_GAME -> "Games"
            android.content.pm.ApplicationInfo.CATEGORY_AUDIO -> "Audio"
            android.content.pm.ApplicationInfo.CATEGORY_VIDEO -> "Video"
            android.content.pm.ApplicationInfo.CATEGORY_IMAGE -> "Images"
            android.content.pm.ApplicationInfo.CATEGORY_SOCIAL -> "Social"
            android.content.pm.ApplicationInfo.CATEGORY_NEWS -> "News"
            android.content.pm.ApplicationInfo.CATEGORY_MAPS -> "Maps"
            android.content.pm.ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Productivity"
            8 /* CATEGORY_ACCESSIBILITY, Android 12 */ -> "Accessibility"
            else -> if (game) "Games" else null
        }
        return NativeDesk.androidKinds.firstOrNull { it.id == id }
    }

    /**
     * System Settings › System › Android Settings, last in the list: an external
     * module (System Settings starts its Exec when the entry is picked), with the
     * phone's own Settings icon. android-open deskdroid:settings:all opens
     * Android's Settings (openPhoneSettings).
     */
    private fun writeAndroidSettingsEntry(c: android.content.Context) {
        try {
            val dir = File(c.filesDir, ".local/share/plasma/systemsettings/externalmodules").apply { mkdirs() }
            var icon = "configure"
            try {
                val info = c.packageManager.resolveActivity(android.content.Intent(android.provider.Settings.ACTION_SETTINGS), 0)
                if (info != null) {
                    val file = File(c.filesDir, ".local/share/deskdroid-android-icons").apply { mkdirs() }.resolve("android-settings.png")
                    val px = 128
                    val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
                    info.loadIcon(c.packageManager).apply { setBounds(0, 0, px, px) }.draw(android.graphics.Canvas(bmp))
                    file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    bmp.recycle()
                    icon = file.path
                }
            } catch (e: Exception) {
                AppLog.i("Native desktop: no icon for Android Settings: $e")
            }
            File(dir, "org.deskdroid.android-settings.desktop").writeText(
                "[Desktop Entry]\nType=Application\nName=Android Settings\nComment=The phone's own settings\n" +
                "Icon=$icon\nExec=android-open deskdroid:settings:all\n" +
                "X-KDE-System-Settings-Parent-Category=system-administration\nX-KDE-Weight=1000\n" +
                "X-KDE-Keywords=android,phone,settings,wifi,bluetooth,battery,apps,display\n")
        } catch (e: Exception) {
            AppLog.i("Native desktop: couldn't add Android Settings to System Settings: $e")
        }
    }

    private fun writeAndroidApps(c: android.content.Context) {
        val dir = File(c.filesDir, ".local/share/applications").apply { mkdirs() }
        val icons = File(c.filesDir, ".local/share/deskdroid-android-icons").apply { mkdirs() }
        val launcher = c.getSystemService(android.content.pm.LauncherApps::class.java)
        val users = c.getSystemService(android.os.UserManager::class.java)
        val me = android.os.Process.myUserHandle()
        val keep = mutableSetOf<String>()
        // A listing that fails (Android's app service restarting: DeadSystemException)
        // must not empty the menu: then nothing is taken out this time.
        var failed = false
        for (user in runCatching { launcher.profiles }.getOrElse { failed = true; emptyList() }) {
            val serial = users.getSerialNumberForUser(user)
            val private = user != me && Build.VERSION.SDK_INT >= 35 &&
                runCatching { launcher.getLauncherUserInfo(user)?.userType == android.os.UserManager.USER_TYPE_PROFILE_PRIVATE }.getOrDefault(false)
            // The Private Space lives in the app drawer's locked section instead (Gestures.PRIVATE_SPACE).
            if (private && Gestures.privateSpaceInDrawer()) {
                AppLog.i("Native desktop: profile $serial (private): in the app drawer, not the menu")
                continue
            }
            val (category, suffix) = when {
                user == me -> "X-DeskDroid-Android" to ""
                private -> "X-DeskDroid-Android-Private" to "@$serial"
                else -> "X-DeskDroid-Android-Work" to "@$serial"
            }
            val apps = try { launcher.getActivityList(null, user) } catch (e: Exception) {
                AppLog.i("Native desktop: couldn't list profile $serial: $e"); failed = true; emptyList()
            }.distinctBy { it.componentName.packageName }
            for (info in apps) {
                val pkg = info.componentName.packageName
                val id = pkg + suffix
                val name = "android-$id.desktop"
                keep += name
                try {
                    val icon = File(icons, "$id.png")
                    if (!icon.exists() || icon.lastModified() < info.firstInstallTime ||
                        icon.lastModified() < runCatching { c.packageManager.getPackageInfo(pkg, 0).lastUpdateTime }.getOrDefault(0L)) {
                        val d = info.getBadgedIcon(0) // the profile's badge (briefcase, lock) on its apps
                        val px = 128
                        val bmp = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
                        d.setBounds(0, 0, px, px)
                        d.draw(android.graphics.Canvas(bmp))
                        icon.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        bmp.recycle()
                    }
                    val label = info.label.toString().replace("\n", " ")
                    // The app's kind (Games, Social...) for the Android Apps folder's subfolders.
                    val kind = androidKind(info.applicationInfo)?.let { "X-DeskDroid-Kind-${it.id};" } ?: ""
                    // Hidden from search too while the desktop is on a monitor (NativeDesk.onMonitor).
                    // Written through a new file, so KDE notices the change.
                    val tmp = File(dir, ".$name.tmp")
                    tmp.writeText("[Desktop Entry]\nType=Application\nName=$label\nComment=Android app\n" +
                        "Icon=${icon.path}\nExec=android-open android-app:$id\nCategories=$category;$kind\n" +
                        if (NativeDesk.onMonitor) "NoDisplay=true\n" else "")
                    tmp.renameTo(File(dir, name))
                } catch (e: Exception) {
                    AppLog.i("Native desktop: couldn't list $id: $e")
                }
            }
            AppLog.i("Native desktop: profile $serial${if (private) " (private)" else ""}: ${apps.size} apps")
        }
        // Apps uninstalled since the last start (and a locked Private Space's).
        if (!failed) dir.listFiles { f -> f.name.startsWith("android-") && f.name !in keep }?.forEach { it.delete() }
        AppLog.i("Native desktop: ${keep.size} Android apps in the menu")
        NativeDesk.writeSessionState(c)
    }

    /**
     * Fontconfig for every program: Android's fonts, plus the generic names
     * (monospace, sans-serif, serif) and the monospace fonts programs ask for
     * by name (Hack, KDE's default) mapped onto them. Without these, a request for a monospace
     * font got the first font in /system/fonts, a proportional one, and
     * Konsole spread every character over the widest one's cell.
     * ~/.local/share/fonts takes fonts the user adds.
     */
    private fun fontsConf(data: File): String {
        val mono = monospaceFont()
        fun alias(families: List<String>, prefer: List<String>) = families.joinToString("") { f ->
            "  <alias binding=\"same\"><family>$f</family><prefer>" +
                prefer.joinToString("") { "<family>$it</family>" } + "</prefer></alias>\n"
        }
        return "<?xml version=\"1.0\"?>\n<!DOCTYPE fontconfig SYSTEM \"urn:fontconfig:fonts.dtd\">\n<fontconfig>\n" +
            "  <dir>/system/fonts</dir>\n  <dir>${File(filesDir, ".local/share/fonts").path}</dir>\n" +
            // The desktop's own fonts (DD Party's Orbitron, for window titles).
            "  <dir>${File(data, "share/fonts").path}</dir>\n" +
            "  <cachedir>${File(cacheDir, "fontconfig").path}</cachedir>\n" +
            alias(listOf("monospace", "Monospace", "Hack", "DejaVu Sans Mono", "Noto Sans Mono", "Liberation Mono", "Courier", "Courier New"),
                listOf(mono, "Droid Sans Mono", "Cutive Mono")) +
            // KDE's default font is Noto Sans, which Android doesn't have
            // (only its per-script Noto Sans fonts): asked for it, fontconfig
            // picked one of those, whose own digits drew thinner than the
            // letters around them (which fell back to Roboto). Desktop fonts
            // apps ask for by name go to Roboto too. KWin has no KDE platform
            // theme, so its window titles ask for Qt's own default, "Sans Serif"
            // (which fontconfig doesn't match to "sans-serif"): Roboto as well.
            alias(listOf("sans-serif", "sans", "Sans", "Sans Serif", "Noto Sans", "Noto Sans UI", "DejaVu Sans", "Liberation Sans",
                    "Cantarell", "Arial", "Helvetica", "Segoe UI", "Ubuntu", "Open Sans"),
                listOf("Roboto", "Google Sans")) +
            alias(listOf("serif", "Serif"),
                listOf("Noto Serif", "Droid Serif")) +
            "</fontconfig>\n"
    }

    /** The phone's monospace font: Droid Sans Mono on every Android so far. */
    private fun monospaceFont() = listOf("DroidSansMono.ttf" to "Droid Sans Mono", "CutiveMono.ttf" to "Cutive Mono")
        .firstOrNull { File("/system/fonts", it.first).exists() }?.second ?: "Droid Sans Mono"

    /**
     * Konsole: a DeskDroid profile (the default unless the user picked another)
     * that starts Android's shell with DeskDroid's setup (assets/linux/deskdroid-shrc:
     * the welcome, a short prompt and help) and the phone's monospace font.
     * Konsole's built-in profile has no command and warned "Could not find ''".
     * The profile is written once, so changes made in Konsole stay.
     */
    private fun writeTerminalSetup(config: File) {
        try {
            val rc = File(filesDir, "deskdroid/shrc")
            rc.parentFile?.mkdirs()
            Tuning.writeIfChanged(rc, assets.open("linux/deskdroid-shrc").use { it.readBytes() })
            val font = "${monospaceFont()},10,-1,5,400,0,0,0,0,0,0,0,0,0,0,1"
            File(filesDir, ".local/share/konsole").apply { mkdirs() }.resolve("DeskDroid.profile")
                .takeUnless { it.exists() }
                ?.writeText("[General]\nName=DeskDroid\nParent=FALLBACK/\nCommand=/system/bin/sh\n" +
                    "Environment=TERM=xterm-256color,COLORTERM=truecolor,SHELL=/system/bin/sh,ENV=${rc.path}\n" +
                    "\n[Appearance]\nFont=$font\n")
            // DD Party Glass's terminal colours (see-through), unless the profile has its own.
            val konsoleScheme = (if (flavorSober(File(filesDir, "kwin"))) listOf(SOBER_DECO) else listOf("DDPartyGlass", "DDParty"))
                .firstOrNull { File(filesDir, "kwin/share/konsole/$it.colorscheme").exists() }
            File(filesDir, ".local/share/konsole/DeskDroid.profile").takeIf { p ->
                konsoleScheme != null &&
                    p.exists() && !p.readText().contains("ColorScheme=") && p.readText().contains("[Appearance]\n")
            }?.let { p -> p.writeText(p.readText().replaceFirst("[Appearance]\n", "[Appearance]\nColorScheme=$konsoleScheme\n")) }
            File(config, "konsolerc").let { f ->
                if (!f.exists() || !f.readText().contains("DefaultProfile=")) f.appendText("\n[Desktop Entry]\nDefaultProfile=DeskDroid.profile\n")
            }
            // KDE's fixed-width font (Kate, Dolphin's terminal...) unless one is set.
            File(config, "kdeglobals").let { g ->
                if (!g.exists() || !Regex("(?m)^fixed=").containsMatchIn(g.readText())) g.appendText("\n[General]\nfixed=$font\n")
            }
        } catch (e: Exception) {
            AppLog.i("Native desktop test: couldn't write the terminal setup: $e")
        }
    }

    /**
     * DeskDroid's own look, DD Party Glass (theme/dd-party), by default, once: its
     * colors in kdeglobals (as Plasma's colour settings write them, for KWin's
     * borders and the apps), its Plasma style and its global theme. Breeze
     * Dark when the data has no DD Party. A colour scheme or theme set later
     * is kept. Builds before DD Party set Breeze Dark this way: that default
     * changes to DD Party once, so choosing Breeze Dark again sticks.
     */
    private fun applyDarkDefault(config: File, data: File) {
        val globals = File(config, "kdeglobals")
        val party = File(data, "share/color-schemes/DDParty.colors")
        val dark = File(data, "share/color-schemes/BreezeDark.colors")
        val scheme = if (party.exists()) party else dark
        val schemeName = if (party.exists()) "DDParty" else "BreezeDark"
        val partyTheme = "\n[KDE]\nLookAndFeelPackage=$PARTY_LNF\n"
        val defaults = kdeDefaults(config, "kdeglobals")
        if (scheme.exists() && !(globals.exists() && globals.readText().contains("ColorScheme=")) && !defaults.contains("ColorScheme=")) {
            globals.appendText("\n" + scheme.readText() + "\n[General]\nColorScheme=$schemeName\n" + if (party.exists()) partyTheme else "")
            AppLog.i("Native desktop test: $schemeName colors set")
        } else if (!scheme.exists()) AppLog.i("Native desktop test: no $schemeName.colors in the data")
        val switched = File(config, "deskdroid-ddparty-default")
        if (party.exists() && !switched.exists()) {
            // KConfig takes the last of repeated groups and keys, so the scheme
            // appended after Breeze Dark's wins.
            val text = if (globals.exists()) globals.readText() else ""
            val current = Regex("(?m)^ColorScheme=(.*)$").findAll(text).map { it.groupValues[1] }.lastOrNull { it != "Breeze Dark" }
            if (current == "BreezeDark" && !defaults.contains("ColorScheme=")) {
                globals.appendText("\n" + party.readText() + "\n[General]\nColorScheme=DDParty\n" + partyTheme)
                AppLog.i("Native desktop test: Breeze Dark default changed to DD Party")
            }
            File(config, "plasmarc").takeIf { it.exists() && !kdeDefaults(config, "plasmarc").contains("[Theme]") }?.let { f ->
                val t = f.readText()
                if (t.contains("[Theme]\nname=breeze-dark\n")) f.writeText(t.replace("[Theme]\nname=breeze-dark\n", "[Theme]\nname=$PARTY_STYLE\n"))
            }
            if (globals.exists() && !defaults.contains("[Icons]")) {
                val t = globals.readText()
                if (t.contains("[Icons]\nTheme=breeze-dark\n")) globals.writeText(t.replace("[Icons]\nTheme=breeze-dark\n", "[Icons]\nTheme=$PARTY_ICONS\n"))
            }
            switched.writeText("")
        }
        // DD Party Glass replaced the flat DD Party as the default (the flat one
        // was a download in Software, and is discontinued since DD Party 1.5): a desktop on the flat one moves to
        // Glass once, as it isn't in the APK any more. Installing the flat one
        // and picking it in Global Theme afterwards sticks.
        val glassed = File(config, "deskdroid-ddparty-glass")
        if (File(data, "share/plasma/desktoptheme/$PARTY_STYLE/metadata.json").exists() && !glassed.exists()) {
            val moves = listOf(
                Regex("(?m)^name=dd-party$") to "name=$PARTY_STYLE",
                Regex("(?m)^LookAndFeelPackage=org\\.deskdroid\\.ddparty$") to "LookAndFeelPackage=$PARTY_LNF",
                Regex("(?m)^theme=__aurorae__svg__DDParty$") to "theme=__aurorae__svg__$PARTY_DECO",
                // The flat one's wallpaper, picked on the desktop: Glass's.
                Regex("wallpapers/DDParty(?=/|$)", RegexOption.MULTILINE) to "wallpapers/DDPartyGlass",
            )
            for (name in listOf("plasmarc", "kdeglobals", "kwinrc", "kdedefaults/plasmarc", "kdedefaults/kdeglobals", "kdedefaults/kwinrc",
                    "plasma-org.kde.plasma.desktop-appletsrc"))
                File(config, name).takeIf { it.exists() }?.let { f ->
                    val t = f.readText()
                    val n = moves.fold(t) { acc, (re, to) -> re.replace(acc, to) }
                    if (n != t) { f.writeText(n); AppLog.i("Native desktop test: $name moved to DD Party Glass") }
                }
            glassed.writeText("")
        }
        // Earlier builds pinned every app to Breeze Dark here ([UiSettings] in
        // kdeglobals, which every app's settings fall through to), from before
        // Plasma's platform theme: apps then ignored System Settings' colours
        // and Global Theme. The platform theme follows kdeglobals itself.
        if (globals.exists()) {
            val pinned = "\n[UiSettings]\nColorScheme=Breeze Dark\n"
            val text = globals.readText()
            if (text.contains(pinned)) globals.writeText(text.replace(pinned, "\n"))
        }
        val style = if (File(data, "share/plasma/desktoptheme/$PARTY_STYLE/metadata.json").exists()) PARTY_STYLE else "breeze-dark"
        File(config, "plasmarc").takeUnless { it.exists() && it.readText().contains("[Theme]") || kdeDefaults(config, "plasmarc").contains("[Theme]") }
            ?.appendText("\n[Theme]\nname=$style\n")
        // Kate and KWrite in DD Party's colours (their own pick follows the
        // palette, which gives Breeze Dark): a system default in files/deskdroid-xdg,
        // so a theme chosen in the editor's settings wins.
        val xdg = File(config.parentFile, "deskdroid-xdg").apply { mkdirs() }
        val katerc = File(xdg, "katerc")
        // (Sober: Kate's own Breeze Dark.)
        val currentScheme = Regex("(?m)^ColorScheme=(.*)$").findAll(if (globals.exists()) globals.readText() else "")
            .map { it.groupValues[1] }.lastOrNull { it != "Breeze Dark" }
            ?: Regex("(?m)^ColorScheme=(.*)$").find(defaults)?.groupValues?.get(1)
        if (currentScheme != SOBER_SCHEME && File(data, "share/org.kde.syntax-highlighting/themes/dd-party.theme").exists())
            Tuning.writeIfChanged(katerc, "[KTextEditor Renderer]\nAuto Color Theme Selection=false\nColor Theme=DD Party\n")
        else katerc.delete()
        // DD Party Glass's window borders (Aurorae, theme/dd-party), see-through
        // with KWin's blur behind them, when this build has Aurorae; else KWin's
        // default, Breeze. A system default too, so a border picked in System
        // Settings (or a Global Theme) wins.
        val kwinrc = File(xdg, "kwinrc")
        // Sober's (SoberGlass) with its colours.
        val deco = when (currentScheme) { "DDParty" -> PARTY_DECO; SOBER_SCHEME -> SOBER_DECO; else -> null }
        val aurorae = File(applicationInfo.nativeLibraryDir, "libplugins_org.kde.kdecoration3_org.kde.kwin.aurorae.so").exists() &&
            deco != null && File(data, "share/aurorae/themes/$deco/metadata.desktop").exists()
        if (aurorae)
            Tuning.writeIfChanged(kwinrc, "[org.kde.kdecoration2]\nlibrary=org.kde.kwin.aurorae\ntheme=__aurorae__svg__$deco\n" +
                "\n[Plugins]\nblurEnabled=true\ncontrastEnabled=true\n\n[Effect-blur]\nBlurStrength=4\n")
        else kwinrc.delete()
        // GTK programs (Floorp): Breeze for GTK (breeze-gtk), light or dark as
        // Plasma's colour scheme is, at every start. A settings.ini without
        // DeskDroid's first line is the user's own and is kept.
        val gtk = File(config, "gtk-3.0/settings.ini")
        if (!gtk.exists() || gtk.readLines().firstOrNull() == GTK_MARK) {
            val scheme = (Regex("(?m)^ColorScheme=(.*)$").find(if (globals.exists()) globals.readText() else "")
                ?: Regex("(?m)^ColorScheme=(.*)$").find(defaults))?.groupValues?.get(1).orEmpty()
            val light = scheme.contains("Light", ignoreCase = true) || scheme == "Breeze"
            // DD Party's own GTK theme (Breeze for GTK in its colours, build-deps.sh)
            // and icons with its colour scheme.
            val party = scheme == "DDParty" && File(data, "share/themes/DD-Party/gtk-3.0/gtk.css").exists()
            // Sober: Breeze for GTK, dark, with Sober's icons.
            val sober = scheme == SOBER_SCHEME && File(data, "share/icons/$SOBER_ICONS/index.theme").exists()
            gtk.parentFile?.mkdirs()
            gtk.writeText("$GTK_MARK\n[Settings]\ngtk-theme-name=${if (party) "DD-Party" else if (light) "Breeze" else "Breeze-Dark"}\n" +
                "gtk-icon-theme-name=${if (party) PARTY_ICONS else if (sober) SOBER_ICONS else if (light) "breeze" else "breeze-dark"}\n" +
                "gtk-application-prefer-dark-theme=${!light}\ngtk-cursor-theme-name=breeze_cursors\n")
        }
    }
    /**
     * Plasma's Global Theme (and System Settings' Quick Settings) writes its
     * choices as defaults in config/kdedefaults and takes the user's own
     * values out, as on Linux, where startplasma puts that folder in
     * XDG_CONFIG_DIRS. Without it there the theme never applied.
     */
    private fun kdeDefaultsDirs(config: File) =
        File(config, "kdedefaults").path + ":" + File(config.parentFile, "deskdroid-xdg").path + ":/etc/xdg"

    /**
     * KDE's fonts (apps, menus, toolbars, window titles) are Roboto, as
     * system defaults in files/deskdroid-xdg (after kdedefaults in
     * XDG_CONFIG_DIRS, so System Settings' Fonts page still wins). KDE's own
     * default, Noto Sans, isn't on Android: Qt took a per-script Android
     * font for it, which drew spaces and digits itself (wide, thin) and
     * left the letters to Roboto, so numbers in window titles and the
     * desktop widgets looked lighter than the words around them. A Noto
     * Sans already saved in kdeglobals (the Fonts page applied before) is
     * Roboto too.
     */
    private fun applyFontDefaults(config: File) {
        fun font(size: Int) = "Roboto,$size,-1,5,400,0,0,0,0,0,0,0,0,0,0,1"
        val xdg = File(config.parentFile, "deskdroid-xdg").apply { mkdirs() }
        Tuning.writeIfChanged(File(xdg, "kdeglobals"), ("[General]\nfont=${font(10)}\nmenuFont=${font(10)}\n" +
            "toolBarFont=${font(10)}\nsmallestReadableFont=${font(8)}\n\n[WM]\nactiveFont=${font(10)}\n").toByteArray())
        for (f in listOf(File(config, "kdeglobals"), File(config, "kdedefaults/kdeglobals"))) {
            if (!f.exists()) continue
            val text = f.readText()
            val fixed = text.replace(Regex("(?m)^((?:font|menuFont|toolBarFont|smallestReadableFont|activeFont)=)Noto Sans,"), "$1Roboto,")
            if (fixed != text) f.writeText(fixed)
        }
    }
    /**
     * Plasma's splash screen while the desktop starts (startSplash), DD Party
     * Glass's by default: a system default in files/deskdroid-xdg, so the
     * Splash Screen page and Global Theme (kdedefaults) still win.
     */
    private fun applySplashDefaults(config: File, data: File) {
        val xdg = File(config.parentFile, "deskdroid-xdg").apply { mkdirs() }
        val theme = if (File(data, "share/plasma/look-and-feel/$PARTY_LNF/contents/splash/Splash.qml").exists()) PARTY_LNF else "org.kde.breeze.desktop"
        Tuning.writeIfChanged(File(xdg, "ksplashrc"), "[KSplash]\nEngine=KSplashQML\nTheme=$theme\n".toByteArray())
    }

    /** ksplashrc as KDE reads it: the user's file, then kdedefaults, then DeskDroid's default. */
    private fun splashEnabled(config: File): Boolean {
        val files = listOf(File(config, "ksplashrc"), File(config, "kdedefaults/ksplashrc"), File(config.parentFile, "deskdroid-xdg/ksplashrc"))
        for (f in files) {
            if (!f.exists()) continue
            val engine = Regex("(?m)^Engine=(.*)$").find(f.readText())?.groupValues?.get(1)?.trim() ?: continue
            return engine == "KSplashQML"
        }
        return true
    }

    private fun kdeDefaults(config: File, name: String) =
        File(config, "kdedefaults/$name").let { if (it.exists()) it.readText() else "" }
    private val GTK_MARK = "# Written by DeskDroid to match Plasma's colors; delete this line to keep your own."
    // DD Party's parts (theme/dd-party), shipped in the desktop's data.
    private val PARTY_LNF = "org.deskdroid.ddparty.glass"
    private val PARTY_STYLE = "dd-party-glass"
    private val PARTY_DECO = "DDPartyGlass"
    private val PARTY_ICONS = "DD-Party"
    // DeskDroid Sober's (theme/dd-party/gen/sober.sh), beside them.
    private val SOBER_LNF = "org.deskdroid.sober.glass"
    private val SOBER_STYLE = "sober-glass"
    private val SOBER_DECO = "SoberGlass"
    private val SOBER_SCHEME = "SoberGlass"
    private val SOBER_ICONS = "DD-Sober"

    /** Sober is picked (Flavor.kt) and this build's desktop data has it. */
    private fun flavorSober(data: File) =
        io.deskdroid.app.Flavor.get(this) == io.deskdroid.app.Flavor.SOBER && File(data, "share/color-schemes/$SOBER_SCHEME.colors").exists()

    /**
     * Moves the desktop to the look picked in the app (Flavor.kt), Party or
     * Sober, when it isn't in it yet: config/deskdroid-flavor names the one it
     * is in (none: Party, as every desktop before 1167 was). Each of Party's
     * pieces where it's set (colour scheme, global theme, Plasma style, window
     * borders, icons, the default wallpaper, Konsole's colours) becomes
     * Sober's, or back. Pieces the user picked from elsewhere (Breeze, another
     * wallpaper) are kept. True when it changed something.
     */
    private fun applyFlavor(config: File, data: File): Boolean {
        val marker = File(config, "deskdroid-flavor")
        val have = marker.takeIf { it.exists() }?.readText()?.trim()?.ifEmpty { null } ?: io.deskdroid.app.Flavor.PARTY
        val want = if (flavorSober(data)) io.deskdroid.app.Flavor.SOBER else io.deskdroid.app.Flavor.PARTY
        if (have == want) return false
        val toSober = want == io.deskdroid.app.Flavor.SOBER
        // Wallpaper paths end in kwin/share/wallpapers/<name>/ (layout.js), whichever
        // path to the app's files the desktop wrote them with (/data/data or /data/user/0).
        val wallpapers = "/kwin/share/wallpapers"
        val moves = if (toSober) listOf(
            Regex("(?m)^LookAndFeelPackage=${Regex.escape(PARTY_LNF)}$") to "LookAndFeelPackage=$SOBER_LNF",
            Regex("(?m)^name=${Regex.escape(PARTY_STYLE)}$") to "name=$SOBER_STYLE",
            Regex("(?m)^theme=__aurorae__svg__$PARTY_DECO$") to "theme=__aurorae__svg__$SOBER_DECO",
            Regex("(?m)^Theme=$PARTY_ICONS$") to "Theme=$SOBER_ICONS",
            Regex("(?m)^ColorScheme=DDPartyGlass$") to "ColorScheme=$SOBER_DECO",
            // DeskDroid's default wallpaper, or Party's: Sober's.
            Regex(Regex.escape("$wallpapers/") + "(DeskDroid|DDPartyGlass)(?=/|$)", RegexOption.MULTILINE) to "$wallpapers/SoberGlass",
        ) else listOf(
            Regex("(?m)^LookAndFeelPackage=${Regex.escape(SOBER_LNF)}$") to "LookAndFeelPackage=$PARTY_LNF",
            Regex("(?m)^name=${Regex.escape(SOBER_STYLE)}$") to "name=$PARTY_STYLE",
            Regex("(?m)^theme=__aurorae__svg__$SOBER_DECO$") to "theme=__aurorae__svg__$PARTY_DECO",
            Regex("(?m)^Theme=$SOBER_ICONS$") to "Theme=$PARTY_ICONS",
            Regex("(?m)^ColorScheme=$SOBER_DECO$") to "ColorScheme=DDPartyGlass",
            Regex(Regex.escape("$wallpapers/") + "SoberGlass(?=/|$)", RegexOption.MULTILINE) to "$wallpapers/DeskDroid",
        )
        val files = listOf("plasmarc", "kdeglobals", "kwinrc", "kdedefaults/plasmarc", "kdedefaults/kdeglobals", "kdedefaults/kwinrc",
            "plasma-org.deskdroid.desktop-appletsrc").map { File(config, it) } +
            (File(filesDir, ".local/share/konsole").listFiles { f -> f.name.endsWith(".profile") }?.toList() ?: emptyList())
        for (f in files.filter { it.exists() }) {
            val t = f.readText()
            val n = moves.fold(t) { acc, (re, to) -> re.replace(acc, to) }
            if (n != t) f.writeText(n)
        }
        // The colour scheme itself: its colours appended, as Plasma's colour
        // settings write them (KConfig takes the last of repeated groups and keys).
        val (fromScheme, toScheme) = if (toSober) "DDParty" to SOBER_SCHEME else SOBER_SCHEME to "DDParty"
        val colors = File(data, "share/color-schemes/$toScheme.colors")
        for (f in listOf(File(config, "kdeglobals"), File(config, "kdedefaults/kdeglobals")).filter { it.exists() }) {
            val last = Regex("(?m)^ColorScheme=(.*)$").findAll(f.readText()).map { it.groupValues[1] }.lastOrNull { it != "Breeze Dark" }
            if (last == fromScheme && colors.exists()) f.appendText("\n" + colors.readText() + "\n[General]\nColorScheme=$toScheme\n")
        }
        marker.writeText(want)
        AppLog.i("Native desktop test: the desktop's look moved to ${if (toSober) "DeskDroid Sober" else "DD Party"}")
        return true
    }

    /**
     * The home folder stays in app storage (KDE's config, caches and sockets need a real
     * Linux filesystem); Documents, Downloads, Pictures, Music and Videos are the phone's
     * own folders when All files access is granted, through KDE's standard user-dirs file.
     * Written at every start, so it follows the permission.
     */
    /**
     * The phone's wallpaper on the desktop: Android lets an app with All files
     * access read the current (still) wallpaper, and DeskDroid's wallpaper
     * shows files/wallpaper.jpg over its gradient. Without access, or with a
     * live wallpaper, the file is removed and the gradient shows.
     */
    private fun phoneWallpaperInPlasma() =
        File(filesDir, ".local/share/wallpapers/Phone wallpaper.jpg").also { it.parentFile?.mkdirs() }

    private fun copyWallpaper() {
        val out = File(filesDir, "wallpaper.jpg")
        try {
            val d = if (Storage.granted(this)) android.app.WallpaperManager.getInstance(this).drawable else null
            if (d == null) {
                out.delete()
                phoneWallpaperInPlasma().delete()
                AppLog.i("Native desktop test: no phone wallpaper to copy, using the gradient")
                return
            }
            val w = d.intrinsicWidth.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            val h = d.intrinsicHeight.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, w, h)
            d.draw(android.graphics.Canvas(bmp))
            val tmp = File(filesDir, "wallpaper.jpg.new")
            tmp.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, it) }
            bmp.recycle()
            tmp.renameTo(out)
            // Also among Plasma's wallpapers, for the Image wallpaper's settings page.
            out.copyTo(phoneWallpaperInPlasma(), overwrite = true)
            AppLog.i("Native desktop test: phone wallpaper copied (${w}x$h)")
        } catch (e: Exception) {
            out.delete()
            AppLog.i("Native desktop test: couldn't copy the phone wallpaper: $e")
        }
    }

    private fun writeUserDirs(config: File) {
        val home = filesDir.path
        fun phone(type: String) = if (Storage.granted(this))
            android.os.Environment.getExternalStoragePublicDirectory(type).path else "$home/${type}"
        val dirs = linkedMapOf(
            "DESKTOP" to "$home/Desktop",
            "DOCUMENTS" to phone(android.os.Environment.DIRECTORY_DOCUMENTS),
            "DOWNLOAD" to phone(android.os.Environment.DIRECTORY_DOWNLOADS),
            "MUSIC" to phone(android.os.Environment.DIRECTORY_MUSIC),
            "PICTURES" to phone(android.os.Environment.DIRECTORY_PICTURES),
            "VIDEOS" to phone(android.os.Environment.DIRECTORY_MOVIES),
            "TEMPLATES" to "$home/Templates",
            "PUBLICSHARE" to "$home/Public",
        )
        // The desktop shows the phone's Desktop folder when DeskDroid has All files
        // access: files/Desktop (where the desktop and user-dirs point) links to it.
        // Not in DeskDroid Debug, so its desktop icons don't land on mainline's.
        val desktop = File(home, "Desktop")
        if (Storage.granted(this) && !Edition.debug) {
            val phoneDesktop = File(android.os.Environment.getExternalStorageDirectory(), "Desktop").apply { mkdirs() }
            try {
                val link = java.nio.file.Files.isSymbolicLink(desktop.toPath())
                if (!link && desktop.isDirectory && desktop.list().isNullOrEmpty()) desktop.delete()
                if (!link && desktop.exists()) {
                    AppLog.i("Native desktop test: files/Desktop has files, so the desktop keeps showing it")
                } else if (!link) {
                    android.system.Os.symlink(phoneDesktop.path, desktop.path)
                }
            } catch (e: Exception) {
                AppLog.i("Native desktop test: couldn't link the phone's Desktop folder: $e")
            }
        } else if (java.nio.file.Files.isSymbolicLink(desktop.toPath())) {
            desktop.delete() // no access to the phone's folder any more
        }
        dirs.values.forEach { File(it).mkdirs() }
        File(config, "user-dirs.dirs").writeText(dirs.entries.joinToString("") { (k, v) -> "XDG_${k}_DIR=\"$v\"\n" })
        AppLog.i("Native desktop test: user folders ${if (Storage.granted(this)) "on the phone's storage" else "in app storage (no All files access)"}")
    }

    private fun linkPlugins(libs: String, data: File) {
        linkFlatLibraries(libs, File(data, "plugins.txt"), File(data, "plugins"), clear = true)
        // QML plugins, next to their qmldir files (unpacked from the data).
        linkFlatLibraries(libs, File(data, "qml.txt"), File(data, "qml"), clear = false)
        // Firefox used to come in the APK, linked here; it's in the app store now.
        File(data, "firefox").takeIf { it.exists() }?.deleteRecursively()
    }

    private fun linkFlatLibraries(libs: String, listFile: File, root: File, clear: Boolean) {
        val list = listFile.takeIf { it.exists() } ?: return
        if (clear) root.deleteRecursively()
        var linked = 0
        var failed = 0
        list.forEachLine { line ->
            val (flat, rel) = line.split('\t').takeIf { it.size == 2 } ?: return@forEachLine
            // Names from the build's own list; still, nothing outside the folder.
            if (rel.startsWith("/") || rel.split('/').any { it == ".." }) return@forEachLine
            val link = File(root, rel)
            link.parentFile?.mkdirs()
            link.delete()
            try {
                android.system.Os.symlink(File(libs, flat).path, link.path)
                linked++
            } catch (e: Exception) {
                failed++
                AppLog.i("Native desktop test: couldn't link $rel: $e")
            }
        }
        AppLog.i("Native desktop test: ${listFile.name}: $linked linked, $failed failed, into ${root.path}")
        if (failed > 0) overlay("couldn't link $failed of ${linked + failed} from ${listFile.name} (see the log)", always = true)
    }

    /**
     * The D-Bus session bus KDE software talks over: DeskDroid's own
     * dbus-daemon, listening in KWin's runtime folder. Returns its address,
     * or null (KWin runs without one) if it didn't start.
     */
    /**
     * The sound server for Linux programs (native/sound): Debian's PipeWire and
     * WirePlumber, unmodified, on DeskDroid's glibc, listening where libpulse
     * looks ($XDG_RUNTIME_DIR/pulse/native, also PULSE_SERVER) and where PipeWire
     * programs such as EasyEffects look ($XDG_RUNTIME_DIR/pipewire-0). It writes
     * into a FIFO that AudioBridge plays through an AudioTrack, like any app's sound.
     * The desktop's own (bionic) programs keep playing through Android directly.
     */
    private fun startSound(libs: String, runtime: File) {
        val script = File(libs, "libdd_sound.so")
        if (!script.exists() || !File(libs, "libdd_ld-glibc.so").exists()) return
        try {
            // Unpacked here too: this runs before KWin's environment (glibcRuntime)
            // on the first start of a new build. Once per app version. glibc
            // first: the server runs on it, and glibcRuntime would otherwise
            // replace files/glibc under it (build 1094: "libc.so.6: cannot open").
            File(libs, "libdd_glibc.so").takeIf { it.exists() }?.let { unpackKWinData(it, File(filesDir, "glibc")) }
            File(libs, "libdd_soundsrv.so").takeIf { it.exists() }?.let { unpackKWinData(it, File(filesDir, "sound")) }
            if (!File(filesDir, "sound/usr/bin/pipewire").exists()) { AppLog.i("[sound] not unpacked; no sound server"); return }
            NativeDesk.sound?.stop()
            NativeDesk.sound = AudioBridge(File(runtime, "pulse/android.pipe")).also { it.start() }
            val p = ProcessBuilder("/system/bin/sh", script.path, runtime.path).redirectErrorStream(true).also { pb ->
                pb.environment().apply {
                    remove("LD_PRELOAD")
                    put("DESKDROID_FILES", filesDir.path)
                    put("HOME", File(filesDir, "home").apply { mkdirs() }.path)
                }
            }.start()
            apps += p
            Thread {
                p.inputStream.bufferedReader().outputLines { AppLog.i("[sound] $it") }
                AppLog.i("[sound] exited (${p.waitFor()})")
            }.apply { isDaemon = true }.start()
        } catch (e: Exception) {
            AppLog.i("Native desktop test: couldn't start the sound server: $e")
        }
    }

    /**
     * The GPU for Linux programs (Flathub apps): the GPU server (virglrenderer's
     * vtest server, native/virgl, VenusServer.kt) on $XDG_RUNTIME_DIR/virgl.sock;
     * apps use Mesa's virpipe driver from their runtime (native/flatpak/adpk-run.sh).
     * What the server draws with is GpuBackend's choice (Display Settings): the
     * phone's GLES (virgl), or DeskDroid HD, dd-hd (Zink on the phone's Vulkan
     * driver). Without a server they draw with llvmpipe. Saving Display Settings
     * restarts the server; apps opened afterwards use the new backend.
     */
    private fun startGpu(libs: String, runtime: File) {
        GpuBackend.prepare(applicationContext)
        startGpuServer(runtime)
        NativeDesk.gpuWatcher?.stopWatching()
        NativeDesk.gpuWatcher = GpuBackend.watch(applicationContext) {
            AppLog.i("[gpu] Display Settings changed the graphics backend: restarting the GPU server")
            startGpuServer(runtime)
        }
    }

    @Synchronized
    private fun startGpuServer(runtime: File) {
        NativeDesk.gpuServer?.let { old -> old.destroy(); synchronized(apps) { apps -= old } }
        NativeDesk.gpuServer = null
        val virglSocket = File(runtime, "virgl.sock").apply { delete() }
        val venusSocket = File(runtime, "venus.sock").apply { delete() }
        // (Venus, Vulkan to Android's Vulkan driver, couldn't share buffers on the
        // Pixel 10 Pro: export_blob -22, Kdenlive stuck at its splash screen. The
        // GL layer keeps Vulkan inside the server, so nothing is shared. Display
        // Settings offers Venus again as DeskDroid HD's experimental backend.)
        var choice = GpuBackend.choose(applicationContext)
        if (choice.backend == "zink" && NativeDesk.gpuLayerFailed) {
            AppLog.i("[gpu] dd-hd failed earlier in this session: using Android's GLES until the desktop restarts")
            choice = GpuBackend.Choice("virgl", choice.legacy, choice.fps, choice.asked)
        }
        GpuBackend.writeClientEnv(runtime, choice)
        if (choice.backend == "software") { AppLog.i("[virgl] GPU for Linux apps is off: they draw in software"); return }
        AppLog.i("[gpu] backend ${choice.backend} (asked ${choice.asked}${if (choice.legacy) ", Legacy" else ""}): ${GpuBackend.describe(choice.backend)}")
        try {
            var socket = if (choice.backend == "venus") venusSocket else virglSocket
            var p = startServerFor(choice, socket, runtime)
            if (p == null && (choice.backend == "zink" || choice.backend == "venus")) {
                AppLog.i("[gpu] dd-hd's ${choice.backend} server didn't start: falling back to Android's GLES")
                socket = virglSocket
                choice = GpuBackend.Choice("virgl", choice.legacy, choice.fps, choice.asked)
                GpuBackend.writeClientEnv(runtime, choice)
                p = startServerFor(choice, socket, runtime)
            }
            if (p == null) { AppLog.i("[virgl] no GPU server: Linux programs draw in software"); return }
            NativeDesk.gpuServer = p
            apps += p
            AppLog.i("[virgl] Linux programs' ${if (choice.backend == "venus") "Vulkan and OpenGL go" else "OpenGL goes"} to ${GpuBackend.describe(choice.backend)} (server on ${socket.path})")
        } catch (e: Exception) {
            AppLog.i("[virgl] couldn't start the GPU server: $e")
        }
    }

    private fun startServerFor(choice: GpuBackend.Choice, socket: File, runtime: File): Process? =
        VenusServer.startServer(this, Paths(this), socket, venus = choice.backend == "venus",
            memory = if (choice.backend == "venus") GpuBackend.venusMemory(applicationContext, NativeDesk.venusAhb) else null,
            extraEnv = GpuBackend.serverEnv(applicationContext, choice),
            label = if (choice.backend == "zink") "DeskDroid HD (dd-hd): Zink on the phone's Vulkan" else "Android's GLES") { proc ->
            Thread {
                proc.inputStream.bufferedReader().outputLines { line ->
                    AppLog.i("[virgl] $line")
                    // The server only sets up its renderer when the first app connects,
                    // so a GL layer that can't draw shows up here: that app is lost, the
                    // next ones get Android's GLES.
                    // Venus on a driver that can't export dma-bufs (PowerVR): the app
                    // that hit it is lost; the next ones get the AHardwareBuffer server.
                    if (choice.backend == "venus" && "export_blob which failed" in line && !NativeDesk.venusAhb &&
                        GpuBackend.venusMemory(applicationContext, false) == "dmabuf" && GpuBackend.hasVenusAhb(applicationContext)) {
                        NativeDesk.venusAhb = true
                        AppLog.i("[gpu] Venus couldn't share GPU memory as dma-buf: restarting it with AHardwareBuffer memory")
                        Thread { startGpuServer(runtime) }.start()
                    }
                    if (choice.backend == "zink" && "failed to initialise renderer" in line && !NativeDesk.gpuLayerFailed) {
                        NativeDesk.gpuLayerFailed = true
                        AppLog.i("[gpu] dd-hd couldn't set up OpenGL: switching Linux apps to Android's GLES")
                        Thread { startGpuServer(runtime) }.start()
                    }
                }
                AppLog.i("[virgl] exited (${proc.waitFor()})")
            }.apply { isDaemon = true }.start()
        }

    private fun startSessionBus(libs: String, data: File, runtime: File): String? {
        val exe = File(libs, "libdd_dbus-daemon.so")
        if (!exe.exists()) return null
        val socket = File(runtime, "bus").apply { delete() }
        val machineId = File(data, "machine-id").apply {
            if (!exists()) writeText(java.util.UUID.randomUUID().toString().replace("-", "") + "\n")
        }
        val conf = File(data, "session.conf").apply {
            writeText("""
                <busconfig>
                  <type>session</type>
                  <listen>unix:path=${socket.path}</listen>
                  <auth>EXTERNAL</auth>
                  <policy context="default">
                    <allow send_destination="*" eavesdrop="true"/>
                    <allow eavesdrop="true"/>
                    <allow own="*"/>
                  </policy>
                </busconfig>
            """.trimIndent() + "\n")
        }
        return try {
            val p = ProcessBuilder(exe.path, "--config-file=${conf.path}", "--nofork", "--nopidfile")
                .redirectErrorStream(true).also { pb ->
                    pb.environment().apply {
                        remove("LD_PRELOAD")
                        put("LD_LIBRARY_PATH", libs)
                        put("DBUS_MACHINE_ID_FILE", machineId.path)
                    }
                }.start()
            apps += p
            Thread {
                p.inputStream.bufferedReader().outputLines {
                    AppLog.i("[dbus] $it")
                    overlay("dbus: $it")
                }
                val code = p.waitFor()
                synchronized(qtLines) { qtLines.addLast("dbus: exited with code $code") }
            }.apply { isDaemon = true }.start()
            // KWin connects at startup: wait for the socket, briefly.
            for (i in 0 until 40) { if (socket.exists() || !p.isAlive) break; Thread.sleep(50) }
            if (socket.exists()) "unix:path=${socket.path}".also { sessionBus = it } else null
        } catch (e: Exception) {
            AppLog.i("Native desktop test: couldn't start the session bus: $e")
            null
        }
    }

    private fun unpackKWinData(zip: File, dest: File) {
        val stamp = File(dest, ".version")
        val version = packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
        if (stamp.exists() && stamp.readText() == version) return
        dest.deleteRecursively()
        java.util.zip.ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val out = File(dest, e.name)
                if (!out.canonicalPath.startsWith(dest.canonicalPath + File.separator)) continue
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                }
            }
        }
        stamp.writeText(version)
    }


    private val touchpad = Touchpad()
    private val touchScreen by lazy { NativeTouch(surfaceView) }
    private val windowDrag = WindowDrag()

    // The touch mode a gesture started in: it keeps it to the last finger, so
    // a switch mid-gesture (the tray item, a gesture) can't leave a press or
    // a finger down that the other mode never lets go of.
    private var gestureMode = ""
    private var lastGestureMode = ""

    /** Touchpad <-> Direct touch (or the mouse's capture) changed: nothing stays held. */
    fun inputModeChanged() {
        touchScreen.release()
        touchpad.release()
        windowDrag.release()
        NativeDesk.releaseAll()
        padOverlay.held = 0; padOverlay.scrolling = false; padButtonFingers.clear()
        refreshPadOverlay()
    }

    // ---- The touchpad overlay (TouchpadOverlay.kt): in Touchpad mode, a pad
    // across the bottom of the screen (landscape: on the right, its buttons on
    // the left); a touch elsewhere does nothing but the phone's gestures. Off in Direct touch, on a monitor (the phone is all touchpad
    // there), under the game controls, and with DD menu › Touchpad overlay › Hide.
    private val padOverlay by lazy { TouchpadOverlay(this) }
    // Fingers that landed on the overlay's L or R (pointer id -> 1 left, 2 right): each holds its button until it lifts.
    private val padButtonFingers = HashMap<Int, Int>()

    fun refreshPadOverlay() {
        val show = started && !external && Prefs.touchpadOverlay(this) && Prefs.touchMode(this) != "direct" && !gameOverlay.active
        val v = if (show) android.view.View.VISIBLE else android.view.View.GONE
        padOverlay.mods = Prefs.touchpadMods(this)
        padOverlay.alpha = Prefs.touchpadOpacity(this) / 100f
        if (!padOverlay.mods) releaseMods()
        if (padOverlay.visibility == v) return
        padOverlay.visibility = v
        if (!show) { releasePadButton(); releaseMods() }
        AppLog.i("Touchpad overlay: ${if (show) "shown" else "hidden"}")
    }

    private fun modKey(part: Int) = when (part) {
        TouchpadOverlay.CTRL -> KeyEvent.KEYCODE_CTRL_LEFT
        TouchpadOverlay.ALT -> KeyEvent.KEYCODE_ALT_LEFT
        TouchpadOverlay.SHIFT -> KeyEvent.KEYCODE_SHIFT_LEFT
        else -> KeyEvent.KEYCODE_META_LEFT
    }

    /** A modifier key above the pad tapped: down until it's tapped again (or the overlay goes, or the screen). */
    private fun toggleMod(part: Int) {
        val on = part !in padOverlay.latched
        if (on) padOverlay.latched += part else padOverlay.latched -= part
        NativeDesk.nativeKey(modKey(part), 0, on)
        padOverlay.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
        padOverlay.invalidate()
    }

    private fun releaseMods() {
        for (part in padOverlay.latched) NativeDesk.nativeKey(modKey(part), 0, false)
        if (padOverlay.latched.isNotEmpty()) { padOverlay.latched.clear(); padOverlay.invalidate() }
    }

    private fun releasePadButton() {
        padButtonFingers.clear()
        padOverlay.held = 0
        touchpad.overlayButtons(0)
    }

    private fun padButtonsChanged() {
        val held = padButtonFingers.values.fold(0) { m, b -> m or b }
        padOverlay.held = held
        touchpad.overlayButtons(held)
    }

    /** Where a touch landing at (rawX, rawY) belongs, with the overlay up: the pad, its buttons, or the desktop directly. */
    private fun padRoute(e: MotionEvent, mode: String): String {
        if (padOverlay.visibility != android.view.View.VISIBLE) return mode
        val at = IntArray(2); padOverlay.getLocationOnScreen(at)
        val part = padOverlay.at(e.rawX - at[0], e.rawY - at[1])
        return when (part) {
            TouchpadOverlay.PAD, TouchpadOverlay.LEFT, TouchpadOverlay.RIGHT -> "padtouch"
            TouchpadOverlay.SCROLL -> "padscroll"
            TouchpadOverlay.CTRL, TouchpadOverlay.ALT, TouchpadOverlay.SHIFT, TouchpadOverlay.SUPER -> { toggleMod(part); "offpad" }
            // Off the pad: nothing for the desktop (Steven, build 1150). The
            // phone's gestures there (edges, three fingers...) are taken
            // before this, in dispatchTouchEvent, and still work.
            else -> "offpad"
        }
    }

    private var stripY = 0f

    /** A touch that started on the scroll strip: up and down scroll, as long as the first finger stays. */
    private fun padScroll(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchpad.wheel = Prefs.scrollWheel(this)
                touchpad.stripStart(); stripY = e.getY(0); padOverlay.scrolling = true
            }
            MotionEvent.ACTION_MOVE -> { val y = e.getY(0); touchpad.strip(y - stripY); stripY = y }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> padOverlay.scrolling = false
        }
    }

    /**
     * A touch that started on the overlay's pad or its L or R. Each finger
     * belongs to where it landed: one landing on L or R (first, second or
     * third) holds that button until it lifts, even while fingers rest or move
     * on the pad; one that lands on the pad is the touchpad's, and sliding onto
     * a button later presses nothing. The touchpad sees only its own fingers
     * (padOnly), and drags with the held buttons (Touchpad.overlayButtons).
     */
    private fun padTouch(e: MotionEvent) {
        val act = e.actionMasked
        if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN) {
            if (act == MotionEvent.ACTION_DOWN) releasePadButton()
            val i = e.actionIndex
            val at = IntArray(2); padOverlay.getLocationOnScreen(at)
            val part = padOverlay.at(e.getRawX(i) - at[0], e.getRawY(i) - at[1])
            if (part == TouchpadOverlay.LEFT || part == TouchpadOverlay.RIGHT) {
                padButtonFingers[e.getPointerId(i)] = if (part == TouchpadOverlay.LEFT) 1 else 2
                padButtonsChanged()
                padOverlay.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                return
            }
        }
        if (act == MotionEvent.ACTION_POINTER_UP && padButtonFingers.remove(e.getPointerId(e.actionIndex)) != null) {
            padButtonsChanged(); return
        }
        padOnly(e)?.let { touchpad.onTouch(it, surfaceView.width.toFloat(), surfaceView.height.toFloat()); it.recycle() }
        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) releasePadButton()
    }

    /** The touch without the fingers holding L or R, as the touchpad would have seen it alone (null: no pad finger in it). */
    private fun padOnly(e: MotionEvent): MotionEvent? {
        val act = e.actionMasked
        val keep = (0 until e.pointerCount).filter { e.getPointerId(it) !in padButtonFingers }
        if (keep.isEmpty()) return null
        if (keep.size == e.pointerCount) return MotionEvent.obtain(e)
        val props = Array(keep.size) { MotionEvent.PointerProperties().also { p -> e.getPointerProperties(keep[it], p) } }
        val coords = Array(keep.size) { MotionEvent.PointerCoords().also { c -> e.getPointerCoords(keep[it], c) } }
        val action = when (act) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                val idx = keep.indexOf(e.actionIndex)
                if (idx < 0) return null
                val first = keep.size == 1
                if (act == MotionEvent.ACTION_POINTER_DOWN) (if (first) MotionEvent.ACTION_DOWN else act or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
                else (if (first) MotionEvent.ACTION_UP else act or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT))
            }
            else -> act
        }
        return MotionEvent.obtain(e.downTime, e.eventTime, action, keep.size, props, coords, e.metaState, e.buttonState,
            e.xPrecision, e.yPrecision, e.deviceId, e.edgeFlags, e.source, e.flags)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!started) return false
        toSurface(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN || gestureMode.isEmpty()) {
            gestureMode = Prefs.touchMode(this)
            if (lastGestureMode.isNotEmpty() && lastGestureMode != gestureMode) inputModeChanged()
            lastGestureMode = gestureMode
            if (e.actionMasked == MotionEvent.ACTION_DOWN && gestureMode != "direct") gestureMode = padRoute(e, gestureMode)
            // A finger on the black around a forced aspect ratio's box touches nothing.
            if (e.actionMasked == MotionEvent.ACTION_DOWN && gestureMode == "direct" && !e.isFromSource(InputDevice.SOURCE_MOUSE) && offBox(e))
                gestureMode = "offpad"
        }
        val mode = gestureMode
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) gestureMode = ""
        when {
            e.isFromSource(InputDevice.SOURCE_MOUSE) -> mouse(e)
            mode == "padtouch" -> {
                touchpad.wheel = Prefs.scrollWheel(this)
                touchpad.enhanced = Gestures.switch(Gestures.ENHANCED_TOUCHPAD)
                padTouch(e)
            }
            mode == "padscroll" -> padScroll(e)
            mode == "offpad" -> {}
            // A Move/Resize window gesture's drag (direct touch: where the finger is).
            mode == "direct" && windowDrag.onTouch(e) -> {}
            // Direct touch: the fingers themselves, to KDE (NativeTouch).
            mode == "direct" -> touchScreen.onTouch(e)
            else -> {
                touchpad.wheel = Prefs.scrollWheel(this)
                touchpad.enhanced = Gestures.switch(Gestures.ENHANCED_TOUCHPAD)
                touchpad.onTouch(e, surfaceView.width.toFloat(), surfaceView.height.toFloat())
            }
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (!started) return false
        if (appDrawerOpen) return super.onGenericMotionEvent(e) // the mouse is the app drawer's
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            // A real wheel: its clicks, in 120ths (fractions from a smooth wheel).
            NativeDesk.nativeScroll(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120f,
                -e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120f, true)
            return true
        }
        toSurface(e)
        mouse(e)
        return true
    }

    /** A real mouse: absolute position, its own buttons (bit 1 left, 2 right, 4 middle). */
    private fun mouse(e: MotionEvent) {
        // Kept on the desktop's box (a forced aspect ratio leaves black around it).
        if (offBox(e) && surfaceView.width > 0 && surfaceView.height > 0)
            e.setLocation(e.x.coerceIn(0f, surfaceView.width - 1f), e.y.coerceIn(0f, surfaceView.height - 1f))
        touchpad.moveTo(e.x, e.y)
        NativeDesk.nativePointer(e.x, e.y, Touchpad.hand(e.buttonState))
        // On a monitor, Android's cursor over the desktop while another window
        // (the phone's touchpad, a phone app) has the focus: the desktop takes
        // the focus, and with it the mouse, before the cursor reaches an edge
        // where Android's taskbar would slide in (MonitorGuard).
        if (external && !hasWindowFocus()) MonitorGuard.toFront(this)
        if (external && e.buttonState != 0) MonitorGuard.fullscreen(this)
        captureMouse()
    }

    /** The mouse is captured: always on a monitor (MonitorGuard), else as the menu says. */
    private fun wantCapture() = external || Prefs.mouseCapture(this)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Keys held when the keyboard moves elsewhere would otherwise stay down in the desktop.
        if (!hasFocus) { NativeDesk.releaseKeys(); gameOverlay.releaseAll(); releasePadButton() }
        // Latched modifiers stay latched while a dialog has the focus, but not once DeskDroid leaves the screen.
        // Android shows its clipboard to focused windows only: a copy made in another app meanwhile.
        if (hasFocus && NativeDesk.running) SharedClipboard.focused()
        // The monitor's window took the focus: the mouse is the desktop's
        // straight away, before Android's cursor can wander to an edge.
        if (hasFocus && external && started) { captureMouse(); MonitorGuard.fullscreen(this) }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onMultiWindowModeChanged(inMultiWindow: Boolean) {
        super.onMultiWindowModeChanged(inMultiWindow)
        // Android's desktop mode made the monitor's desktop a window with a caption bar.
        if (inMultiWindow && external) {
            AppLog.i("Native desktop: Android put the monitor's desktop in a window, asking for full screen")
            MonitorGuard.fullscreen(this)
        }
    }

    // Mouse capture: Android hands the mouse's movement to the desktop (no
    // Android cursor on top of KWin's, right click isn't Back, the pointer
    // can't leave the desktop). The DD menu lets it go while it's open.
    private var captureListening = false

    private fun captureMouse() {
        if (!wantCapture() || !hasWindowFocus() || surfaceView.hasPointerCapture() ||
            menu.visibility == android.view.View.VISIBLE || appDrawerOpen) return
        if (!captureListening) {
            surfaceView.setOnCapturedPointerListener { _, e -> capturedMouse(e); true }
            captureListening = true
        }
        surfaceView.requestPointerCapture()
    }

    private fun releaseMouse() {
        if (surfaceView.hasPointerCapture()) surfaceView.releasePointerCapture()
    }

    private fun capturedMouse(e: MotionEvent) {
        if (!started) return
        if (e.actionMasked == MotionEvent.ACTION_SCROLL) {
            NativeDesk.nativeScroll(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120f,
                -e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120f, true)
            return
        }
        if (!wantCapture()) { releaseMouse(); return }
        if (external && e.buttonState != 0) MonitorGuard.fullscreen(this)
        touchpad.captured(e, surfaceView.width.toFloat(), surfaceView.height.toFloat())
    }

    override fun onKeyDown(keyCode: Int, e: KeyEvent): Boolean {
        // Back closes the DD menu, or else is the desktop's Escape: it leaves
        // Plasma's edit mode, closes a popup or the start menu, cancels a
        // dialog. Home (while DeskDroid is the home app) shows the desktop
        // instead, see onNewIntent. The menu opens with a swipe up from the
        // bottom right corner.
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.repeatCount == 0) {
                if (menu.visibility == android.view.View.VISIBLE) showMenu(false)
                else if (appDrawerOpen) appDrawer?.close()
                else if (started) NativeDesk.nativeAction(NativeDesk.ACTION_BACK)
            }
            return true
        }
        // Volume keys set the phone's volume, which is the desktop's sound too
        // (there's no KDE mixer yet): Android's own volume slider shows.
        if (VolumeKeys.onKeyDown(this, keyCode, e)) return true
        // The app drawer's: typing goes to its search box, the desktop gets nothing.
        if (appDrawerOpen) return appDrawer?.typed(keyCode, e) == true || super.onKeyDown(keyCode, e)
        if (started) {
            if (!KeyEvent.isModifierKey(keyCode)) DeskInput.interrupted(click = false) // a real keyboard's key
            NativeDesk.physicalKey(keyCode, e, true)
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true // handled in onKeyDown
        if (VolumeKeys.isVolumeKey(keyCode)) return true
        if (appDrawerOpen) return super.onKeyUp(keyCode, e)
        if (started) NativeDesk.physicalKey(keyCode, e, false)
        return true
    }

    // ---- The app drawer (PhoneAppDrawer): the phone's apps, like a phone's
    // home screen, with Work and the Private Space at the bottom. A swipe up
    // from the bottom edge (System Settings › Gestures) or the DD menu's Apps
    // opens it; a pull down, Back or Home puts it away. Android's bars show
    // while it's up, and the desktop behind it gets no touches, keys or mouse.

    private var appDrawer: PhoneAppDrawer? = null
    private val appDrawerOpen get() = appDrawer?.isOpen == true

    private fun buildAppDrawer(): android.view.View {
        val d = PhoneAppDrawer(this, onDesktop = true, desktop = surfaceView) { appDrawerClosed() }
        appDrawer = d
        // The desktop steps back under the drawer as it comes up (blurred and
        // darkened by the drawer's veil, and a little smaller), and forward
        // again as it goes down.
        d.onProgress = { p ->
            val scale = 1f - 0.06f * p
            surfaceView.scaleX = scale
            surfaceView.scaleY = scale
        }
        d.view.visibility = android.view.View.GONE
        d.view.elevation = dp(12f)
        return d.view
    }

    /**
     * The app drawer, on the apps ([page] 0) or the DD menu (1). With the app
     * drawer switched off (Edge Swipes), the DD menu still opens, alone.
     */
    private fun showAppDrawer(follow: Boolean = false, page: Int = 0) {
        val d = appDrawer ?: return
        val drawerOn = Gestures.switch(Gestures.APP_DRAWER_ON)
        if (appDrawerOpen) { if (drawerOn && d.page != page) { if (page == 1) fillMenu(); d.showPage(page) }; return }
        if (!drawerOn && page == 0) return
        fillMenu() // the DD menu page, fresh, ready to swipe to
        if (started) NativeDesk.nativeAction(NativeDesk.ACTION_LEAVE_EDIT) // the drawer over the desktop ends its edit mode
        if (menu.visibility == android.view.View.VISIBLE) showMenu(false)
        softKeyboard(false)
        releaseMouse() // the mouse can reach the drawer
        NativeDesk.releaseKeys()
        systemBars(true)
        padAppDrawer()
        d.view.visibility = android.view.View.VISIBLE
        d.show(follow, page, onlyMenu = !drawerOn)
    }

    // The app drawer coming up under the finger (hold 4): from the bottom
    // edge's swipe, or (Direct touch, Gestures.DRAWER_ANYWHERE) a quick swipe
    // up from anywhere on the desktop, as on a launcher's home screen.
    private var drawerVelocity: android.view.VelocityTracker? = null

    /**
     * A one-finger touch in Direct touch, already the desktop's, that is a
     * quick swipe up: the desktop's touch is cancelled (no drag, no click)
     * and the drawer follows the finger. Slower moves stay the desktop's
     * (dragging a window, scrolling slowly, a selection).
     */
    private fun drawerSwipeAnywhere(e: MotionEvent): Boolean {
        if (e.actionMasked != MotionEvent.ACTION_MOVE || e.pointerCount != 1 || !started ||
            menu.visibility == android.view.View.VISIBLE || appDrawerOpen ||
            !Gestures.switch(Gestures.DRAWER_ANYWHERE) || !Gestures.switch(Gestures.APP_DRAWER_ON) ||
            Prefs.touchMode(this) != "direct") return false
        // Only on the bare desktop: on a window or a panel the swipe is the app's
        // (a page scrolling). There, the bottom edge's swipe still opens the drawer.
        if (NativeDesk.touched != 0) return false
        val up = downY - e.rawY
        if (e.eventTime - e.downTime > DRAWER_FLICK_MS || up < dp(56f) || abs(e.rawX - downX) > up * 0.5f) return false
        val cancel = MotionEvent.obtain(e)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
        startDrawerFollow(e)
        return true
    }

    private fun startDrawerFollow(e: MotionEvent) {
        hold = 4
        drawerVelocity?.recycle()
        drawerVelocity = android.view.VelocityTracker.obtain().also { it.addMovement(e) }
        AppLog.i("Gestures: app_drawer (follows the finger)")
        showAppDrawer(follow = true)
        appDrawer?.follow(downY - e.rawY)
    }

    /** hold 4: the drawer follows the finger until it lifts. */
    private fun drawerFollow(e: MotionEvent): Boolean {
        val d = appDrawer
        val v = drawerVelocity
        val end = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        if (d == null || !d.isOpen) {
            if (end) { hold = 0; v?.recycle(); drawerVelocity = null }
            return true
        }
        v?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> d.follow(downY - e.rawY)
            MotionEvent.ACTION_UP -> {
                v?.computeCurrentVelocity(1000)
                d.release(v?.yVelocity ?: 0f)
            }
            MotionEvent.ACTION_CANCEL -> d.release(Float.MAX_VALUE)
        }
        if (end) { hold = 0; v?.recycle(); drawerVelocity = null }
        return true
    }

    /** The drawer is put away (PhoneAppDrawer.close): the desktop is full screen and has the mouse again. */
    private fun appDrawerClosed() {
        appDrawer?.view?.visibility = android.view.View.GONE
        surfaceView.scaleX = 1f; surfaceView.scaleY = 1f
        if (menu.visibility != android.view.View.VISIBLE) systemBars(false)
        surfaceView.requestFocus()
        captureMouse()
    }

    /** The drawer between Android's bars and clear of the cutout and the phone's keyboard. */
    private fun padAppDrawer() {
        val d = appDrawer ?: return
        val i = if (Build.VERSION.SDK_INT >= 30)
            lastInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()) else null
        val ime = if (Build.VERSION.SDK_INT >= 30) lastInsets?.getInsets(WindowInsets.Type.ime())?.bottom ?: 0 else 0
        d.setInsets(i?.left ?: 0, i?.top ?: 0, i?.right ?: 0, maxOf(i?.bottom ?: 0, ime))
    }

    // ---- The DD menu: a full-screen sheet of frosted glass that slides up
    // from the bottom. Swipe up from the bottom right corner opens it; Back,
    // or a swipe down while its list is at the top, closes it. Swipe up from
    // the bottom left corner brings the keyboard.

    private lateinit var menu: FrameLayout
    private lateinit var panel: io.deskdroid.app.ui.SwipeSheet
    /** The sheet's frosted-glass background: the desktop behind it, blurred. */
    private lateinit var glass: io.deskdroid.app.ui.FrostedGlass

    private fun buildMenu(): android.view.View {
        menu = FrameLayout(this).apply {
            setBackgroundColor(0x40000000) // dims the desktop as the sheet is swiped away
            visibility = android.view.View.GONE
        }
        panel = io.deskdroid.app.ui.SwipeSheet(this).apply {
            orientation = LinearLayout.VERTICAL
            // See-through, so no elevation: its shadow would show through the glass.
            isClickable = true // touches don't fall through to the desktop
            onDismiss = { showMenu(false) }
        }
        // The glass runs under Android's bars too; the contents stay clear of them (padPanel).
        glass = io.deskdroid.app.ui.FrostedGlass(panel, surfaceView, edge = false)
        // The DD menu is the app drawer's second page: a swipe sideways from
        // the apps turns to it (and back). The drawer's veil is the blurred
        // desktop behind it, so the page itself is only a see-through tint,
        // and the drawer does the pulling down.
        val drawer = appDrawer
        if (drawer != null) {
            panel.background = android.graphics.drawable.ColorDrawable(PhoneAppDrawer.PAGE_TINT)
            panel.pullEnabled = false
            drawer.setMenuPage(panel)
        } else {
            panel.background = glass
            menu.addView(panel, FrameLayout.LayoutParams(-1, -1))
        }
        return menu
    }

    /**
     * The sheet's contents, made again each time it opens (the dock and the
     * layout follow changes and rotation). The title, the dock and the action
     * buttons stay put; the settings between them scroll, under small
     * category headings.
     */
    /** The DD menu's landscape tab (Input, Display, Keyboard, Power), kept while the desktop runs. */
    private var menuTab = 0

    /**
     * Landscape on a phone (wide and short): the DD menu's two panes. Tall
     * screens, and wide ones with height to spare, keep the one column.
     */
    private fun landscapeMenu(): Boolean {
        val c = resources.configuration
        return c.screenWidthDp >= 600 && c.screenWidthDp > c.screenHeightDp && c.screenHeightDp < 600
    }

    /**
     * The sheet's contents, made again each time it opens (the dock and the
     * layout follow changes and rotation). The title, the dock and the action
     * buttons stay put; the settings between them scroll, under small
     * category headings. In landscape (landscapeMenu) a rail on the left
     * holds the title, the shortcut tiles, the log tiles and the session
     * buttons, and the settings sit on the right, one line each, under
     * Input / Display / Keyboard / Power tabs: in one tall column the parts
     * that stay put took the whole height, and the settings had no room.
     */
    private fun fillMenu() {
        val ui = io.deskdroid.app.ui.Ui(this)
        val wide = resources.configuration.screenWidthDp >= 600
        val land = landscapeMenu()
        val P = io.deskdroid.app.ui.Party
        panel.removeAllViews()
        padPanel()

        // A grab handle, like a bottom sheet: a swipe down from it (or from
        // anywhere, with the list at the top) puts the sheet away.
        panel.addView(android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(2f); setColor(0xFF4A4A66.toInt())
            }
        }, LinearLayout.LayoutParams(dp(48), dp(4)).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = dp(if (land) 4 else 8) })
        val title = ui.row {
            addView(ui.text("DESKDROID", 15f).apply { typeface = P.orbitron(context); letterSpacing = 0.08f })
            spacer()
            addView(ui.outlineButton("✕", P.TEXT) { showMenu(false) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        }
        if (!land) panel.addView(title, LinearLayout.LayoutParams(-1, -2))
        // The dock: pinned at the bottom of the app drawer's apps page, or here
        // in the DD menu while the app drawer is switched off (in landscape, in the rail).
        val drawer = appDrawer
        var dock: android.view.View? = null
        if (drawer != null && Gestures.switch(Gestures.APP_DRAWER_ON)) drawer.setDock(dockRow(ui))
        else {
            drawer?.setDock(null)
            dock = dockRow(ui)
            if (!land) panel.addView(dock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(6) })
        }

        fun heading(title: String) = ui.text("— ${title.uppercase()} —", 11f, P.MUTED, 700).apply {
            gravity = android.view.Gravity.CENTER
            letterSpacing = 0.12f
        }
        fun section(title: String, vararg views: android.view.View) = ui.column(6) {
            addView(heading(title), LinearLayout.LayoutParams(-1, -2))
            views.forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
        }
        // A choice's words: in landscape the row's label says what it's about,
        // so the buttons can be short.
        fun say(long: String, short: String) = if (land) short else long
        fun seg(labels: List<String>, selected: Int, onPick: (Int) -> Unit) =
            io.deskdroid.app.ui.Segmented(ui, labels, selected, onPick).view

        // [-] Scale 2.0 [+]: a step down or up (on a monitor, the monitor's
        // own scale). Applied now: KWin lays the desktop out again, and the
        // glass takes a new picture of it. A tap on the value goes back to Auto.
        val scaleTile = scaleStepper(ui)
        // [‹] 16:9 [›]: the phone screen's forced aspect ratio, a step through
        // Prefs.ASPECT_RATIOS; a tap on the value goes back to Native.
        val aspectTile = aspectStepper(ui)
        // Each setting: its landscape tab (0 Input, 1 Display, 2 Keyboard,
        // 3 Power), its section heading in the one column, its row label in
        // landscape, and its control. In the one column's order.
        class Item(val tab: Int, val section: String, val label: String, val view: android.view.View)
        val items = listOf(
            Item(0, "Touchscreen mode", "Touchscreen mode",
                seg(Prefs.TOUCH_MODE_LABELS, maxOf(0, Prefs.TOUCH_MODES.indexOf(Prefs.touchMode(this)))) { i ->
                    Prefs.setTouchMode(this, Prefs.TOUCH_MODES[i])
                    inputModeChanged()
                }),
            Item(0, "Touchpad overlay", "Touchpad overlay",
                seg(listOf("Show", "Hide"), if (Prefs.touchpadOverlay(this)) 0 else 1) { i ->
                    Prefs.setTouchpadOverlay(this, i == 0)
                    refreshPadOverlay()
                }),
            // Ctrl, Alt, Shift and Super above the pad, each tapped on and off.
            Item(0, "Touchpad overlay", "Modifier keys",
                seg(listOf(say("Ctrl Alt Shift Super keys", "Show"), say("No modifier keys", "Hide")),
                    if (Prefs.touchpadMods(this)) 0 else 1) { i ->
                    Prefs.setTouchpadMods(this, i == 0)
                    refreshPadOverlay()
                }),
            // How see-through the whole overlay is (Steven, build 1157).
            Item(0, "Touchpad overlay", "Opacity",
                seg(Prefs.TOUCHPAD_OPACITIES.map { "$it%" },
                    maxOf(0, Prefs.TOUCHPAD_OPACITIES.indexOf(Prefs.touchpadOpacity(this)))) { i ->
                    Prefs.setTouchpadOpacity(this, Prefs.TOUCHPAD_OPACITIES[i])
                    refreshPadOverlay()
                }),
            Item(0, "Scroll behavior", "Scroll behavior",
                seg(listOf("Wheel", "Touchpad"), if (Prefs.scrollWheel(this)) 0 else 1) { i ->
                    Prefs.setScrollWheel(this, i == 0)
                }),
            Item(0, "Mouse", "Mouse",
                seg(listOf("Captured", "Free"), if (Prefs.mouseCapture(this)) 0 else 1) { i ->
                    Prefs.setMouseCapture(this, i == 0)
                    inputModeChanged()
                }),
            Item(1, "Panel display behavior", "Panel",
                seg(listOf("Full screen", "Dodge cutouts"), if (Prefs.dodgeCutouts(this)) 1 else 0) { i ->
                    Prefs.setDodgeCutouts(this, i == 1)
                    sendSafeArea()
                }),
            // Android's status and navigation bars: hidden (swipe from an
            // edge to see them), or always there with the desktop between them.
            Item(1, "Panel display behavior", "Android bars",
                seg(listOf(say("Hide Android bars", "Hide"), say("Show Android bars", "Show")),
                    if (Prefs.systemBars(this)) 1 else 0) { i ->
                    Prefs.setSystemBars(this, i == 1)
                    fitSurface()
                }),
            Item(2, "Keyboard spawning", "Keyboard spawning",
                seg(listOf("Manual", "Automatic"), if (Prefs.autoKeyboard(this)) 1 else 0) { i ->
                    Prefs.setAutoKeyboard(this, i == 1)
                }),
            // In desktop text fields: the phone keyboard's swipe typing,
            // autocorrect and suggestions, or plain keys as before.
            Item(2, "Phone keyboard typing", "Phone keyboard typing",
                seg(listOf("Plain keys", "Swipe & autocorrect"), if (Prefs.smartTyping(this)) 1 else 0) { i ->
                    Prefs.setSmartTyping(this, i == 1)
                    DeskInput.prefChanged(surfaceView)
                }),
            Item(1, "Display options", "Screen",
                seg(listOf(say("Screen may sleep", "May sleep"), "Keep awake"), if (Prefs.keepAwake(this)) 1 else 0) { i ->
                    Prefs.setKeepAwake(this, i == 1)
                    applyKeepAwake()
                }),
            // Screen off: the desktop winds down (SleepMode), music and downloads go on.
            Item(1, "Display options", "Screen off",
                seg(listOf(say("Full power when off", "Full power"), say("Save power when off", "Save power")),
                    if (Prefs.sleepSaver(this)) 1 else 0) { i ->
                    Prefs.setSleepSaver(this, i == 1)
                    SleepMode.prefChanged()
                }),
            Item(1, "Display options", "Scale", scaleTile),
            Item(1, "Display options", "Aspect ratio", aspectTile),
            // Power Save, Balanced, Performance: the desktop's CPU and frame rate (PowerProfile).
            Item(3, "Power profile", "Power profile",
                seg(listOf("Power Save", "Balanced", "Performance"),
                    PowerProfile.NAMES.indexOf(Prefs.powerProfile(this)).coerceAtLeast(0)) { i ->
                    PowerProfile.set(this, PowerProfile.NAMES[i])
                }),
            Item(3, "Power profile", "Battery Saver",
                seg(listOf(say("Ignore Battery Saver", "Ignore"), say("Power Save with Battery Saver", "Follow")),
                    if (Prefs.followBatterySaver(this)) 1 else 0) { i ->
                    Prefs.setFollowBatterySaver(this, i == 1)
                    PowerProfile.prefChanged()
                }),
        )

        val actions = listOfNotNull(
            ui.tile("Apps", P.PURPLE) { showAppDrawer(page = 0) }.takeIf { Gestures.switch(Gestures.APP_DRAWER_ON) },
            ui.tile("Keyboard", P.CYAN) { showMenu(false); toggleKeyboard() },
            ui.tile("Game controls", P.PINK) { showMenu(false); if (started) { gameOverlay.show(); refreshPadOverlay() } },
            // Agora, the desktop's own Software app (the phone-side store had fallen behind it).
            ui.tile(say("Agora (Software)", "Agora"), P.GREEN) { showMenu(false); NativeDesk.openAgora(this@NativeDeskActivity) },
        )
        // Debug Mode (DD Home › Settings): the log tiles.
        val debug = if (Prefs.debugMode(this)) NativeDesk.debugTiles(this, ui) { showMenu(false) } else emptyList()

        // Session: Restart Desktop, End Session (not as the home app, which
        // can only restart), and Lock Private Profile while the Private Space
        // is open (its apps keep memory), as on the desktop's Session screen.
        fun sessionButton(label: String, color: Int, onTap: () -> Unit) = ui.text(label, 12f, color).apply {
            typeface = P.orbitron(context)
            letterSpacing = 0.08f
            gravity = android.view.Gravity.CENTER
            minHeight = dp(if (land) 40 else 44)
            setPadding(dp(6), 0, dp(6), 0)
            background = io.deskdroid.app.ui.ChamferDrawable(dp(12f), stroke = color, strokeWidth = dp(1.5f))
            setOnClickListener { onTap() }
        }
        val session = buildList {
            add(sessionButton("RESTART DESKTOP", P.YELLOW) { confirmSession(restart = true) })
            if (!NativeDesk.isHomeApp(this@NativeDeskActivity))
                add(sessionButton("END SESSION", 0xFFFF6B82.toInt()) { confirmSession(restart = false) })
            if (NativeDesk.openPrivateProfile(this@NativeDeskActivity) != null)
                add(sessionButton("🔒 LOCK PRIVATE PROFILE", P.CYAN) {
                    showMenu(false)
                    NativeDesk.lockPrivateProfile(this@NativeDeskActivity)
                })
        }

        if (land) {
            fillMenuLandscape(ui, title, dock, items.map { Triple(it.tab, it.label, it.view) }, actions, debug, session)
            return
        }

        val sections = items.groupBy { it.section }.map { (name, its) -> section(name, *its.map { it.view }.toTypedArray()) }
        val settings = ui.column(14) {
            setPadding(0, dp(4), 0, dp(8))
            // Two sections side by side on a wide screen.
            sections.chunked(if (wide) 2 else 1).forEach { pair ->
                addView(ui.row(10) { pair.forEach { addView(ui.weight(it)) } }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        panel.addView(android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false // no scroll bar, as on the app drawer's page
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = android.view.View.OVER_SCROLL_NEVER // at the top, a pull down closes the sheet instead
            addView(settings, FrameLayout.LayoutParams(-1, -2))
            panel.scroller = this
        }, LinearLayout.LayoutParams(-1, 0, 1f))

        panel.addView(ui.row(6) { actions.forEach { addView(ui.weight(it)) } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        if (debug.isNotEmpty())
            panel.addView(ui.row(6) { debug.forEach { addView(ui.weight(it)) } },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        panel.addView(ui.row(6) { session.forEach { addView(ui.weight(it)) } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    /**
     * The landscape DD menu (fillMenu): the rail on the left (title, dock,
     * shortcut and log tiles that scroll if they must, session buttons at
     * the bottom), and on the right the tabs over the chosen tab's settings
     * ([items]: tab, row label, control), which scroll.
     */
    private fun fillMenuLandscape(
        ui: io.deskdroid.app.ui.Ui, title: android.view.View, dock: android.view.View?,
        items: List<Triple<Int, String, android.view.View>>,
        actions: List<TextView>, debug: List<android.view.View>, session: List<TextView>,
    ) {
        val P = io.deskdroid.app.ui.Party
        fun railHeading(s: String) = ui.text(s, 10f, P.DIM, 700).apply {
            typeface = P.orbitron(context, 700)
            letterSpacing = 0.12f
        }
        val tiles = ui.column(6) {
            actions.chunked(2).forEach { pair ->
                addView(ui.row(6) {
                    pair.forEach { it.minHeight = dp(46); addView(ui.weight(it)) }
                    if (pair.size == 1) spacer()
                }, LinearLayout.LayoutParams(-1, -2))
            }
            if (debug.isNotEmpty()) {
                addView(railHeading("DEBUG LOGS"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
                addView(ui.row(6) {
                    debug.forEach { v ->
                        (v as? TextView)?.apply { minHeight = dp(38); textSize = 12f }
                        addView(ui.weight(v))
                    }
                }, LinearLayout.LayoutParams(-1, -2))
            }
        }
        val rail = ui.column(8) {
            addView(title, LinearLayout.LayoutParams(-1, -2))
            if (dock != null) addView(dock, LinearLayout.LayoutParams(-1, -2))
            addView(android.widget.ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(16))
                overScrollMode = android.view.View.OVER_SCROLL_NEVER
                addView(tiles, FrameLayout.LayoutParams(-1, -2))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            session.forEach { addView(it, LinearLayout.LayoutParams(-1, -2)) }
        }

        // The settings of one tab, one line each: the label, then the control.
        val content = ui.column()
        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false // no scroll bar, as on the app drawer's page
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(24))
            overScrollMode = android.view.View.OVER_SCROLL_NEVER // at the top, a pull down closes the sheet instead
            addView(content, FrameLayout.LayoutParams(-1, -2))
            panel.scroller = this
        }
        val tabs = listOf("INPUT", "DISPLAY", "KEYBOARD", "POWER").map { name ->
            ui.text(name, 11f, P.DIM, 700).apply {
                typeface = P.orbitron(context, 700)
                letterSpacing = 0.12f
                gravity = android.view.Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(6), 0, dp(6), 0)
                isClickable = true
            }
        }
        fun showTab(t: Int) {
            menuTab = t
            tabs.forEachIndexed { i, v ->
                val on = i == t
                v.setTextColor(if (on) P.TEXT else P.DIM)
                v.background = if (on) io.deskdroid.app.ui.ChamferDrawable(0f, cutTopLeft = false, cutBottomRight = false,
                    accent = P.PINK, accentEdge = android.view.Gravity.BOTTOM, accentWidth = dp(2f)) else null
            }
            content.removeAllViews()
            items.filter { it.first == t }.forEach { (_, label, control) ->
                (control.parent as? android.view.ViewGroup)?.removeView(control)
                content.addView(ui.row(16) {
                    setPadding(0, dp(6), 0, dp(6))
                    addView(ui.ellipsize(ui.text(label, 14f, P.TEXT, 600)), LinearLayout.LayoutParams(dp(150), -2))
                    addView(control, LinearLayout.LayoutParams(0, -2, 1f))
                }, LinearLayout.LayoutParams(-1, -2))
                content.addView(android.view.View(this).apply { setBackgroundColor(P.EMPTY) }, LinearLayout.LayoutParams(-1, dp(1)))
            }
            scroll.scrollTo(0, 0)
        }
        tabs.forEachIndexed { i, v -> v.setOnClickListener { showTab(i) } }
        val pane = ui.column {
            addView(ui.row(14) { tabs.forEach { addView(it, LinearLayout.LayoutParams(-2, -2)) } }, LinearLayout.LayoutParams(-1, -2))
            addView(android.view.View(context).apply { setBackgroundColor(P.EMPTY) }, LinearLayout.LayoutParams(-1, dp(1)))
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        showTab(menuTab.coerceIn(0, tabs.size - 1))

        panel.addView(ui.row {
            gravity = android.view.Gravity.TOP
            addView(rail, LinearLayout.LayoutParams(dp(236), -1))
            addView(android.view.View(context).apply { setBackgroundColor(P.EMPTY) },
                LinearLayout.LayoutParams(dp(1), -1).apply { marginStart = dp(16); marginEnd = dp(16) })
            addView(pane, LinearLayout.LayoutParams(0, -1, 1f))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    /**
     * The sheet's contents keep clear of Android's bars (shown while it's
     * open) and, on a wide screen, stay a readable width in the middle.
     */
    private fun padPanel() {
        val i = if (Build.VERSION.SDK_INT >= 30)
            lastInsets?.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()) else null
        val w = resources.displayMetrics.widthPixels
        // A readable width in the middle; the landscape menu's two panes take more.
        val side = maxOf(dp(16), (w - dp(if (landscapeMenu()) 1000 else 760)) / 2)
        // In the app drawer, room at the bottom for its pager.
        val pager = if (appDrawer != null && Gestures.switch(Gestures.APP_DRAWER_ON)) dp(PhoneAppDrawer.INDICATOR_DP) else 0
        panel.setPadding(side + (i?.left ?: 0), dp(10) + (i?.top ?: 0), side + (i?.right ?: 0), dp(14) + (i?.bottom ?: 0) + pager)
    }

    /**
     * The phone screen's aspect ratio: ‹ and › step through Prefs.ASPECT_RATIOS
     * (Native first), a tap on the value goes back to Native. Applied now
     * (NativeDesk.setAspectRatio). On a monitor it's kept for the phone.
     */
    private fun aspectStepper(ui: io.deskdroid.app.ui.Ui): android.view.View {
        val P = io.deskdroid.app.ui.Party
        val all = Prefs.ASPECT_RATIOS
        lateinit var prev: android.widget.TextView
        lateinit var next: android.widget.TextView
        lateinit var value: android.widget.TextView
        fun refresh() {
            val now = Prefs.aspectRatio(this)
            val i = all.indexOf(now)
            value.text = Prefs.aspectLabel(now) + if (NativeDesk.onMonitor) " (phone screen)" else ""
            prev.alpha = if (i > 0) 1f else 0.35f
            next.alpha = if (i < all.size - 1) 1f else 0.35f
        }
        fun step(dir: Int) {
            val i = all.indexOf(Prefs.aspectRatio(this)) + dir
            if (i in all.indices && NativeDesk.setAspectRatio(this, all[i])) refresh()
        }
        prev = ui.outlineButton("‹", P.YELLOW, P.YELLOW) { step(-1) }
        next = ui.outlineButton("›", P.YELLOW, P.YELLOW) { step(+1) }
        value = ui.text("", 14f, P.TEXT, 700).apply {
            gravity = android.view.Gravity.CENTER
            minHeight = dp(44)
            setOnClickListener { if (NativeDesk.setAspectRatio(context, "native")) refresh() }
        }
        listOf(prev, next).forEach { it.textSize = 20f }
        refresh()
        return ui.row(8) {
            addView(prev, LinearLayout.LayoutParams(dp(56), dp(44)))
            addView(value, LinearLayout.LayoutParams(0, -2, 1f))
            addView(next, LinearLayout.LayoutParams(dp(56), dp(44)))
        }
    }

    private fun scaleStepper(ui: io.deskdroid.app.ui.Ui): android.view.View {
        val P = io.deskdroid.app.ui.Party
        lateinit var minus: android.widget.TextView
        lateinit var plus: android.widget.TextView
        lateinit var value: android.widget.TextView
        fun refresh() {
            value.text = scaleLabel()
            val now = NativeDesk.desktopScale(this)
            val steps = if (NativeDesk.onMonitor) listOf(1f, 3f) else SCALES.filter { it > 0f }
            minus.alpha = if (now > steps.first() + 0.001f) 1f else 0.35f
            plus.alpha = if (now < steps.last() - 0.001f) 1f else 0.35f
        }
        fun changed() { refresh(); main.postDelayed({ if (menu.visibility == android.view.View.VISIBLE) glass.capture() }, 500) }
        minus = ui.outlineButton("−", P.YELLOW, P.YELLOW) { if (NativeDesk.stepScale(this, -1)) changed() }
        plus = ui.outlineButton("+", P.YELLOW, P.YELLOW) { if (NativeDesk.stepScale(this, +1)) changed() }
        value = ui.text("", 14f, P.TEXT, 700).apply {
            gravity = android.view.Gravity.CENTER
            minHeight = dp(44)
            setOnClickListener { if (!NativeDesk.onMonitor && Prefs.nativeScale(context) != 0f) { NativeDesk.autoScale(context); changed() } }
        }
        listOf(minus, plus).forEach { it.textSize = 20f }
        refresh()
        return ui.row(8) {
            addView(minus, LinearLayout.LayoutParams(dp(56), dp(44)))
            addView(value, LinearLayout.LayoutParams(0, -2, 1f))
            addView(plus, LinearLayout.LayoutParams(dp(56), dp(44)))
        }
    }

    /** Up to 10 phone apps: tap opens one, long press takes it off, + adds one. */
    private fun dockRow(ui: io.deskdroid.app.ui.Ui): android.view.View {
        val launcher = getSystemService(android.content.pm.LauncherApps::class.java)
        val me = android.os.Process.myUserHandle()
        val apps = Prefs.dockApps(this).mapNotNull { name ->
            val cn = android.content.ComponentName.unflattenFromString(name) ?: return@mapNotNull null
            try { launcher.resolveActivity(android.content.Intent().setComponent(cn).addCategory(android.content.Intent.CATEGORY_LAUNCHER), me) }
            catch (e: Exception) { null } // uninstalled: left out
        }
        val row = ui.row(4) {
            for (a in apps) addView(dockItem(ui, a.getBadgedIcon(0), a.label.toString(), {
                showMenu(false)
                try { launcher.startMainActivity(a.componentName, me, null, null) }
                catch (e: Exception) { AppLog.i("Native desktop: couldn't open ${a.componentName}: $e") }
            }) {
                Prefs.setDockApps(this@NativeDeskActivity, Prefs.dockApps(this@NativeDeskActivity) - a.componentName.flattenToString())
                android.widget.Toast.makeText(this@NativeDeskActivity, "${a.label} is off the dock", android.widget.Toast.LENGTH_SHORT).show()
                fillMenu()
            })
            if (apps.size < 10) addView(dockItem(ui, null, "Add app", { pickDockApp() }, null))
        }
        return android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true // a short dock sits in the middle
            row.gravity = android.view.Gravity.CENTER
            addView(row, FrameLayout.LayoutParams(-2, -2))
        }
    }

    private fun dockItem(ui: io.deskdroid.app.ui.Ui, icon: android.graphics.drawable.Drawable?, label: String,
                         onTap: () -> Unit, onLongPress: (() -> Unit)?) = ui.column(2) {
        gravity = android.view.Gravity.CENTER_HORIZONTAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        addView(if (icon != null) android.widget.ImageView(context).apply { setImageDrawable(icon) }
                else ui.text("+", 26f, io.deskdroid.app.ui.Party.CYAN, 700).apply {
                    gravity = android.view.Gravity.CENTER
                    background = io.deskdroid.app.ui.ChamferDrawable(dp(10f), stroke = io.deskdroid.app.ui.Party.BORDER, strokeWidth = dp(1.5f))
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
        addView(ui.ellipsize(ui.text(label, 11f, io.deskdroid.app.ui.Party.TEXT).apply { gravity = android.view.Gravity.CENTER }),
            LinearLayout.LayoutParams(dp(64), -2))
        setOnClickListener { onTap() }
        if (onLongPress != null) setOnLongClickListener { onLongPress(); true }
    }

    private fun pickDockApp() {
        val launcher = getSystemService(android.content.pm.LauncherApps::class.java)
        val have = Prefs.dockApps(this).toSet()
        val all = launcher.getActivityList(null, android.os.Process.myUserHandle())
            .filter { it.componentName.packageName != packageName && it.componentName.flattenToString() !in have }
            .sortedBy { it.label.toString().lowercase() }
        android.app.AlertDialog.Builder(this)
            .setTitle("Add to the dock")
            .setItems(all.map { it.label }.toTypedArray()) { _, i ->
                Prefs.setDockApps(this, Prefs.dockApps(this) + all[i].componentName.flattenToString())
                fillMenu()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Touch gestures (in every touch mode; System Settings › Gestures
    // sets what each does, Gestures.kt): swipes in from the bottom corners
    // (keyboard and DD menu unless changed), the bottom, left, right and top
    // edges, and a three-finger tap (Touchpad <-> Direct touch unless changed).
    // A touch that starts where a swipe could begin is held back until it's
    // clearly that swipe or clearly not; if not, it goes to the desktop as it
    // happened. Only gestures with an action hold anything back. Android's
    // navigation bar comes up for a swipe from the bottom it doesn't get: one
    // that a gesture revealed is put away again (the menu shows its own).
    // A third finger landing soon after the first takes the touch from the
    // desktop (it gets a cancel, so no click); if all three lift soon without
    // moving, that's the three-finger tap, and otherwise nothing.
    // Two fingers landing together, when the two-finger tap has an action: held
    // back until they lift (the tap: the desktop gets a cancel) or move or stay
    // (not a tap: the desktop gets the touch as it happened, a scroll or pinch).
    // ---- Game controls (GameControls.kt): an on-screen gamepad over the
    // desktop. Two thumbs swiped up together from the bottom corners bring it
    // up (as if pushing two thumbsticks), three fingers swiped down put it
    // away (GameOverlay sees those itself, so that gesture's own action, such
    // as minimizing the window, doesn't happen meanwhile).
    private val gameOverlay by lazy {
        GameOverlay(this, object : GameOverlay.Actions {
            override fun keyboard() = toggleKeyboard()
            override fun hidden() { refreshPadOverlay() }
            override fun deskOrigin(): Pair<Float, Float> {
                val at = IntArray(2); surfaceView.getLocationInWindow(at)
                return Pair(at[0].toFloat(), at[1].toFloat())
            }
        })
    }
    // 0 nothing, 1 a thumb landed in a bottom corner, 2 and the other in the
    // other corner (the touch is ours), 3 done: the rest of the touch ignored.
    private var thumbs = 0
    private var thumbsAt = 0L
    private val thumbStart = HashMap<Int, android.graphics.PointF>()

    /** Which bottom corner (-1 left, 1 right) pointer i landed in, else 0. */
    private fun thumbCorner(e: MotionEvent, i: Int): Int {
        val v = window.decorView
        if (e.getY(i) < v.height * 0.72f) return 0
        return if (e.getX(i) < v.width * 0.3f) -1 else if (e.getX(i) > v.width * 0.7f) 1 else 0
    }

    /** The two-thumb swipe up: true while it has the touch. */
    private fun twoThumbs(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                thumbs = 0
                thumbStart.clear()
                if (!started || gameOverlay.active || menu.visibility == android.view.View.VISIBLE || appDrawerOpen ||
                    thumbCorner(e, 0) == 0) return false
                thumbs = 1
                thumbsAt = e.eventTime
                thumbStart[e.getPointerId(0)] = android.graphics.PointF(e.getX(0), e.getY(0))
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (thumbs == 1) {
                val i = e.actionIndex
                val first = thumbStart.values.first()
                val firstCorner = if (first.x < window.decorView.width / 2) -1 else 1
                if (e.pointerCount != 2 || e.eventTime - thumbsAt > THUMBS_MS || thumbCorner(e, i) != -firstCorner) { thumbs = 0; return false }
                thumbs = 2
                thumbStart[e.getPointerId(i)] = android.graphics.PointF(e.getX(i), e.getY(i))
                // The touch is the gesture's now: whatever started with the first thumb stops.
                main.removeCallbacks(releaseHeld)
                main.removeCallbacks(threeHold)
                held.forEach { it.recycle() }; held.clear()
                hideCornerBars()
                val cancel = MotionEvent.obtain(e)
                cancel.action = MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                hold = -1
                return true
            }
        }
        if (thumbs < 2) {
            if (e.pointerCount > 2) thumbs = 0
            return false
        }
        val end = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        if (thumbs == 2 && e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount == 2) {
            var up = 0
            for (i in 0 until 2) {
                val p = thumbStart[e.getPointerId(i)] ?: continue
                val dy = p.y - e.getY(i)
                if (dy > dp(THUMBS_DP) && dy > abs(e.getX(i) - p.x)) up++
            }
            if (up == 2) {
                thumbs = 3
                gameOverlay.show()
                refreshPadOverlay()
                surfaceView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
        }
        if (end) { thumbs = 0; hold = 0 }
        return true
    }

    private var hold = 0 // 0 passing through, 1 maybe an edge swipe, 2 maybe a two-finger tap, 3 three fingers down, 4 the app drawer following the finger, -1 gesture done (rest of the touch ignored)
    private var holdZone = ""
    private var downX = 0f
    private var downY = 0f
    private val held = ArrayList<MotionEvent>()
    // Two or three fingers: where each was when the last landed (by pointer id), and whether that's still a tap.
    private val threeAt = HashMap<Int, android.graphics.PointF>()
    private var threeTap = false
    // Three-finger swipes and hold: whether the fingers have moved (no hold then),
    // and a window grabbed by the hold (the mouse button it holds with Meta, 0 none).
    private var threeMoved = false
    private var grabButton = 0
    private var grabX = 0f      // the pointer while grabbing, on the desktop
    private var grabY = 0f
    private var grabLastX = 0f  // the fingers' middle at the last event, in the window
    private var grabLastY = 0f
    private val threeHold = Runnable { threeFingerHold() }
    private var fourFingers = false // a fourth finger joined the three: maybe the four-finger pinch
    // Two fingers already the desktop's: where they were as the second landed (by pointer id), for the two-finger pinch.
    private val pinchAt = HashMap<Int, android.graphics.PointF>()
    // A finger that rests where a gesture could start, without moving: once
    // it's clearly not a gesture, the desktop gets it (a press and hold).
    private val releaseHeld = Runnable {
        if (hold != 1 && hold != 2) return@Runnable
        if (hold == 1) hideCornerBars()
        hold = 0
        replayHeld()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.isFromSource(InputDevice.SOURCE_MOUSE)) return super.dispatchTouchEvent(e)
        if (twoThumbs(e)) return true
        // The game controls take every touch while they're up (the DD menu and the app drawer aside).
        if (gameOverlay.active) {
            if (menu.visibility != android.view.View.VISIBLE && !appDrawerOpen) return gameOverlay.handle(e)
            if (e.actionMasked == MotionEvent.ACTION_DOWN) gameOverlay.releaseAll()
        }
        val act = e.actionMasked
        if (act == MotionEvent.ACTION_DOWN) {
            refreshPadOverlay()
            NativeDesk.touched = -1 // KWin says what this finger lands on (onTouched)
            main.removeCallbacks(releaseHeld)
            main.removeCallbacks(threeHold)
            held.forEach { it.recycle() }; held.clear()
            if (grabButton != 0) { // a grab whose fingers never lifted (a lost UP): let go
                NativeDesk.nativePointer(grabX, grabY, 0)
                NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, false)
                grabButton = 0
            }
            hold = 0
            downX = e.rawX; downY = e.rawY
            if (started && menu.visibility != android.view.View.VISIBLE && !appDrawerOpen)
                gestureZone(e)?.let { holdZone = it; hold = 1; main.postDelayed(releaseHeld, SWIPE_MS) }
            if (hold == 0) return super.dispatchTouchEvent(e)
            held.add(MotionEvent.obtain(e))
            return true
        }
        val end = act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL
        if (act == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2) seedPinch(e)
        when (hold) {
            0 -> {
                if (drawerSwipeAnywhere(e)) return true
                if (twoFingerPinch(e)) return true
                if (act == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 3 && !appDrawerOpen && startThreeFingers(e)) return true
                if (act == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2 && !appDrawerOpen && startTwoFingers(e)) return true
                return super.dispatchTouchEvent(e)
            }
            2 -> {
                if (act == MotionEvent.ACTION_POINTER_DOWN) {
                    // A third finger: not a two-finger tap, maybe a three-finger one.
                    hold = 0
                    replayHeld()
                    if (e.pointerCount == 3 && startThreeFingers(e)) return true
                    return super.dispatchTouchEvent(e)
                }
                if (act == MotionEvent.ACTION_CANCEL || e.eventTime - e.downTime > TWO_TAP_MS || fingersMoved(e)) return replayWith(e)
                if (act == MotionEvent.ACTION_UP) {
                    // The tap: the desktop's first finger is cancelled, the rest it never saw.
                    main.removeCallbacks(releaseHeld)
                    held.forEach { it.recycle() }; held.clear()
                    val cancel = MotionEvent.obtain(e)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    hold = 0
                    runGesture(Gestures.action(Gestures.TWO_FINGER_TAP))
                    return true
                }
                held.add(MotionEvent.obtain(e))
                return true
            }
            -1 -> { if (end) hold = 0; return true }
            4 -> return drawerFollow(e)
            3 -> {
                if (grabButton != 0) { grabMove(e); return true }
                if (act == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 4 && !fourFingers && !threeMoved &&
                    e.eventTime - e.downTime < FOUR_DOWN_MS && Gestures.action(Gestures.FOUR_FINGER_PINCH) != Gestures.NONE) {
                    // A fourth finger: maybe the four-finger pinch (no three-finger swipe, hold or tap now).
                    fourFingers = true
                    threeTap = false
                    main.removeCallbacks(threeHold)
                    threeAt.clear()
                    for (i in 0 until e.pointerCount) threeAt[e.getPointerId(i)] = android.graphics.PointF(e.getX(i), e.getY(i))
                    return true
                }
                if (fourFingers) {
                    if (act == MotionEvent.ACTION_MOVE && e.pointerCount == 4 && pinched(e, threeAt)) {
                        gestureDone()
                        runGesture(Gestures.action(Gestures.FOUR_FINGER_PINCH))
                    } else if (end) hold = 0
                    return true
                }
                if (act == MotionEvent.ACTION_MOVE && e.pointerCount == 3 && pinched(e, threeAt) &&
                    Gestures.action(Gestures.THREE_FINGER_PINCH) != Gestures.NONE) {
                    // A three-finger pinch: its action, and the rest of the touch is ignored.
                    main.removeCallbacks(threeHold)
                    gestureDone()
                    runGesture(Gestures.action(Gestures.THREE_FINGER_PINCH))
                    return true
                }
                if (e.pointerCount > 3 || e.eventTime - e.downTime > THREE_TAP_MS || fingersMoved(e)) threeTap = false
                if (fingersMoved(e)) { threeMoved = true; main.removeCallbacks(threeHold) }
                if (act == MotionEvent.ACTION_MOVE && e.pointerCount == 3) threeFingerSwipe(e)?.let { g ->
                    // A three-finger swipe: its action, and the rest of the touch is ignored.
                    gestureDone()
                    runGesture(Gestures.action(g))
                    return true
                }
                if (act == MotionEvent.ACTION_POINTER_UP) main.removeCallbacks(threeHold)
                if (act == MotionEvent.ACTION_UP) {
                    hold = 0
                    main.removeCallbacks(threeHold)
                    if (threeTap) runGesture(Gestures.action(Gestures.THREE_FINGER_TAP))
                } else if (act == MotionEvent.ACTION_CANCEL) { hold = 0; main.removeCallbacks(threeHold) }
                return true
            }
        }
        // hold == 1: maybe a swipe in from holdZone.
        val dx = e.rawX - downX
        val dy = e.rawY - downY
        val along = when (holdZone) { Gestures.LEFT -> dx; Gestures.RIGHT -> -dx; Gestures.TOP, STATUS_ZONE -> dy; else -> -dy }
        val across = if (holdZone == Gestures.LEFT || holdZone == Gestures.RIGHT) abs(dy) else abs(dx)
        if (holdZone == STATUS_ZONE && (act == MotionEvent.ACTION_CANCEL ||
                (act == MotionEvent.ACTION_MOVE && along > dp(24f) && along > across * 1.5f))) {
            // Android's status bar coming down: the desktop never sees this touch.
            gestureDone()
            return true
        }
        if (act == MotionEvent.ACTION_MOVE && along > dp(48f) && along > across * 1.5f) {
            gestureDone()
            // The app drawer comes up under the finger; other actions just happen.
            if (Gestures.action(holdZone) == Gestures.APP_DRAWER && holdZone != Gestures.LEFT && holdZone != Gestures.RIGHT &&
                holdZone != Gestures.TOP) { startDrawerFollow(e); hideCornerBars(); return true }
            runGesture(Gestures.action(holdZone))
            hideCornerBars()
            return true
        }
        val notASwipe = end || act == MotionEvent.ACTION_POINTER_DOWN ||
            across > dp(32f) || e.eventTime - e.downTime > SWIPE_MS
        if (!notASwipe) { held.add(MotionEvent.obtain(e)); return true }
        hideCornerBars()
        return replayWith(e)
    }

    /**
     * A third finger just landed: if it's soon enough after the first for a
     * three-finger tap, and that tap has an action, the desktop's touch is
     * cancelled (no click, no drag) and the rest of it is watched here.
     */
    private fun startThreeFingers(e: MotionEvent): Boolean {
        if (!started || menu.visibility == android.view.View.VISIBLE ||
                e.eventTime - e.downTime > THREE_DOWN_MS ||
                (Gestures.THREE_FINGER_GESTURES + Gestures.THREE_FINGER_PINCH + Gestures.FOUR_FINGER_PINCH)
                    .all { Gestures.action(it) == Gestures.NONE }) return false
        val cancel = MotionEvent.obtain(e)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
        hold = 3
        threeTap = true
        threeMoved = false
        fourFingers = false
        grabButton = 0
        threeAt.clear()
        for (i in 0 until e.pointerCount) threeAt[e.getPointerId(i)] = android.graphics.PointF(e.getX(i), e.getY(i))
        main.removeCallbacks(threeHold)
        if (Gestures.action(Gestures.THREE_FINGER_HOLD) != Gestures.NONE) main.postDelayed(threeHold, THREE_HOLD_MS)
        return true
    }

    /** Three fingers moved together far enough, mostly one way: that swipe's gesture (with an action), or null. */
    private fun threeFingerSwipe(e: MotionEvent): String? {
        var dx = 0f; var dy = 0f
        for (i in 0 until 3) {
            val p = threeAt[e.getPointerId(i)] ?: return null
            dx += e.getX(i) - p.x; dy += e.getY(i) - p.y
        }
        dx /= 3; dy /= 3
        val g = when {
            abs(dy) > dp(THREE_SWIPE_DP) && abs(dy) > abs(dx) * 1.5f -> if (dy < 0) Gestures.THREE_FINGER_UP else Gestures.THREE_FINGER_DOWN
            abs(dx) > dp(THREE_SWIPE_DP) && abs(dx) > abs(dy) * 1.5f -> if (dx < 0) Gestures.THREE_FINGER_LEFT else Gestures.THREE_FINGER_RIGHT
            else -> return null
        }
        return if (Gestures.action(g) != Gestures.NONE) g else null
    }

    /**
     * Three fingers rested THREE_HOLD_MS: the hold's action. Move or Resize
     * a window grabs the window under them (Direct touch) or under the pointer
     * (Touchpad) with Meta and a mouse button held, the way Win+drag does,
     * and the window follows the fingers until they lift.
     */
    private fun threeFingerHold() {
        if (hold != 3 || threeMoved || grabButton != 0) return
        val action = Gestures.action(Gestures.THREE_FINGER_HOLD)
        threeTap = false
        if (action != Gestures.MOVE_WINDOW && action != Gestures.RESIZE_WINDOW) {
            hold = -1
            runGesture(action)
            return
        }
        grabButton = if (action == Gestures.MOVE_WINDOW) 1 else 2
        val w = surfaceView.width.toFloat(); val h = surfaceView.height.toFloat()
        if (Prefs.touchMode(this) == "direct") {
            var cx = 0f; var cy = 0f
            for (p in threeAt.values) { cx += p.x; cy += p.y }
            grabX = cx / threeAt.size - surfaceView.left; grabY = cy / threeAt.size - surfaceView.top
        } else {
            val (x, y) = touchpad.position() ?: Pair(w / 2, h / 2)
            grabX = x; grabY = y
        }
        grabX = grabX.coerceIn(0f, w - 1); grabY = grabY.coerceIn(0f, h - 1)
        grabLastX = Float.NaN
        NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, true)
        NativeDesk.nativePointer(grabX, grabY, 0)
        NativeDesk.nativePointer(grabX, grabY, grabButton)
        surfaceView.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    /** The grabbed window follows the fingers' middle (Touchpad: at the touchpad's speed); lifting them lets go. */
    private fun grabMove(e: MotionEvent) {
        val act = e.actionMasked
        val skip = if (act == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        var cx = 0f; var cy = 0f; var n = 0
        for (i in 0 until e.pointerCount) if (i != skip) { cx += e.getX(i); cy += e.getY(i); n++ }
        if (n > 0) { cx /= n; cy /= n }
        if (act == MotionEvent.ACTION_MOVE && !grabLastX.isNaN()) {
            val speed = if (Prefs.touchMode(this) == "direct") 1f else Touchpad.speed
            val w = surfaceView.width.toFloat(); val h = surfaceView.height.toFloat()
            grabX = (grabX + (cx - grabLastX) * speed).coerceIn(0f, w - 1)
            grabY = (grabY + (cy - grabLastY) * speed).coerceIn(0f, h - 1)
            NativeDesk.nativePointer(grabX, grabY, grabButton)
            if (Prefs.touchMode(this) != "direct") touchpad.moveTo(grabX, grabY)
        }
        // Re-anchored whenever the finger count changes, so the window doesn't jump.
        grabLastX = cx; grabLastY = cy
        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            NativeDesk.nativePointer(grabX, grabY, 0)
            NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, false)
            grabButton = 0
            hold = 0
        }
    }

    /**
     * A second finger just landed together with the first, and the two-finger
     * tap has an action: the touch is held back from here until it's clearly
     * a tap or clearly not (releaseHeld after TWO_TAP_MS).
     */
    private fun startTwoFingers(e: MotionEvent): Boolean {
        if (!started || menu.visibility == android.view.View.VISIBLE ||
                e.eventTime - e.downTime > TWO_DOWN_MS ||
                Gestures.action(Gestures.TWO_FINGER_TAP) == Gestures.NONE) return false
        hold = 2
        held.forEach { it.recycle() }; held.clear()
        held.add(MotionEvent.obtain(e))
        threeAt.clear()
        for (i in 0 until e.pointerCount) threeAt[e.getPointerId(i)] = android.graphics.PointF(e.getX(i), e.getY(i))
        main.postDelayed(releaseHeld, TWO_TAP_MS - (e.eventTime - e.downTime))
        return true
    }

    /**
     * The fingers in [at] (all of them still down, and no others) closed in
     * on their middle to PINCH_RATIO of their first spread, without the
     * middle wandering off as in a swipe: a pinch.
     */
    private fun pinched(e: MotionEvent, at: Map<Int, android.graphics.PointF>): Boolean {
        if (at.size < 2 || e.pointerCount != at.size) return false
        var sx = 0f; var sy = 0f; var nx = 0f; var ny = 0f
        for (i in 0 until e.pointerCount) {
            val p = at[e.getPointerId(i)] ?: return false
            sx += p.x; sy += p.y; nx += e.getX(i); ny += e.getY(i)
        }
        val n = e.pointerCount
        sx /= n; sy /= n; nx /= n; ny /= n
        var was = 0f; var now = 0f
        for (i in 0 until n) {
            val p = at.getValue(e.getPointerId(i))
            was += kotlin.math.hypot(p.x - sx, p.y - sy)
            now += kotlin.math.hypot(e.getX(i) - nx, e.getY(i) - ny)
        }
        was /= n; now /= n
        return was > dp(PINCH_MIN_DP) && now < was * PINCH_RATIO && kotlin.math.hypot(nx - sx, ny - sy) < was * 0.6f
    }

    /**
     * Two fingers on the bare desktop in Direct touch, when the two-finger
     * pinch has an action: they're the desktop's as usual until they pinch,
     * then the desktop's touch is cancelled and the action runs. On a window
     * or a panel (or in Touchpad mode) a pinch stays the app's, to zoom.
     */
    private fun twoFingerPinch(e: MotionEvent): Boolean {
        val act = e.actionMasked
        if (pinchAt.isEmpty()) return false
        if (e.pointerCount > 2 || act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) { pinchAt.clear(); return false }
        if (act != MotionEvent.ACTION_MOVE || NativeDesk.touched != 0 || !pinched(e, pinchAt)) return false
        pinchAt.clear()
        val cancel = MotionEvent.obtain(e)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
        gestureDone()
        runGesture(Gestures.action(Gestures.TWO_FINGER_PINCH))
        return true
    }

    /** A second finger landed (whatever holds the touch): where the two are, if a two-finger pinch could follow. */
    private fun seedPinch(e: MotionEvent) {
        pinchAt.clear()
        if (started && menu.visibility != android.view.View.VISIBLE && !appDrawerOpen &&
            Gestures.action(Gestures.TWO_FINGER_PINCH) != Gestures.NONE && Prefs.touchMode(this) == "direct" &&
            NativeDesk.touched != 1) // the bare desktop (or not heard yet: checked again as they pinch)
            for (i in 0 until 2) pinchAt[e.getPointerId(i)] = android.graphics.PointF(e.getX(i), e.getY(i))
    }

    /** One of the two or three fingers moved further than a tap does. */
    private fun fingersMoved(e: MotionEvent): Boolean {
        for (i in 0 until e.pointerCount) {
            val p = threeAt[e.getPointerId(i)] ?: return true // a finger that wasn't there
            if (kotlin.math.hypot(e.getX(i) - p.x, e.getY(i) - p.y) > dp(TAP_SLOP_DP)) return true
        }
        return false
    }

    /** The held touch was a gesture: the desktop never sees it. */
    private fun gestureDone() {
        hold = -1
        main.removeCallbacks(releaseHeld)
        held.forEach { it.recycle() }; held.clear()
    }

    private fun replayHeld() {
        main.removeCallbacks(releaseHeld)
        held.forEach { super.dispatchTouchEvent(it); it.recycle() }; held.clear()
    }

    /** Not a gesture after all: the desktop gets the held touch, then this event. */
    private fun replayWith(e: MotionEvent): Boolean {
        hold = 0
        replayHeld()
        return super.dispatchTouchEvent(e)
    }

    /** Where a gesture with an action could start under this finger, or null. */
    private fun gestureZone(e: MotionEvent): String? {
        val v = window.decorView
        // The desktop's bottom: above the navigation bar while Android's bars stay shown.
        val bottom = v.height - ((surfaceView.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin ?: 0)
        val x = e.rawX
        val y = e.rawY
        if (y > bottom) return null
        val corner = y > bottom - dp(EDGE_DP)
        val zones = listOfNotNull(
            if (corner && x < v.width * 0.3f) Gestures.BOTTOM_LEFT else null,
            if (corner && x > v.width * 0.7f) Gestures.BOTTOM_RIGHT else null,
            if (x < dp(SIDE_DP)) Gestures.LEFT else null,
            if (x > v.width - dp(SIDE_DP)) Gestures.RIGHT else null,
            if (y < dp(SIDE_DP)) Gestures.TOP else null,
            if (y > bottom - dp(Gestures.number(Gestures.BOTTOM_GRACE).toFloat())) Gestures.BOTTOM else null,
        )
        return zones.firstOrNull { Gestures.action(it) != Gestures.NONE }
            // The top edge without an action is Android's status bar: a pull
            // down there is held back from the desktop like a gesture, so the
            // desktop doesn't scroll or drag under the bar as it comes down.
            ?: if (y < dp(SIDE_DP) && !keepBars()) STATUS_ZONE else null
    }

    /** What a gesture does (Gestures' actions). */
    private fun runGesture(action: String) {
        AppLog.i("Gestures: $action")
        when (action) {
            Gestures.APP_DRAWER -> showAppDrawer()
            Gestures.DD_MENU -> showMenu(true)
            Gestures.MOVE_WINDOW, Gestures.RESIZE_WINDOW -> {
                val button = if (action == Gestures.MOVE_WINDOW) 1 else 2
                if (Prefs.touchMode(this) == "direct") windowDrag.arm(button) else touchpad.armWindowDrag(button)
                windowDragToast(this, button)
            }
            Gestures.KEYBOARD ->
                if (Build.VERSION.SDK_INT >= 30 && surfaceView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true) softKeyboard(false)
                else toggleKeyboard()
            Gestures.TOUCH_MODE -> {
                val next = if (Prefs.touchMode(this) == "direct") "touchpad" else "direct"
                Prefs.setTouchMode(this, next)
                inputModeChanged()
                android.widget.Toast.makeText(this, Prefs.TOUCH_MODE_LABELS[Prefs.TOUCH_MODES.indexOf(next)],
                    android.widget.Toast.LENGTH_SHORT).show()
            }
            else -> desktopGesture(action)
        }
    }

    /**
     * Android's Back gesture takes swipes in from the side edges. While a
     * side edge has a gesture, its middle (as much as Android allows, 200dp)
     * is the desktop's; above and below it Back still works.
     */
    private fun claimSideEdges() {
        val v = window.decorView
        if (v.height == 0) return
        val band = minOf(dp(200f).toInt(), v.height)
        val top = (v.height - band) / 2
        val wide = dp(SIDE_DP).toInt()
        val rects = ArrayList<android.graphics.Rect>()
        if (Gestures.action(Gestures.LEFT) != Gestures.NONE) rects += android.graphics.Rect(0, top, wide, top + band)
        if (Gestures.action(Gestures.RIGHT) != Gestures.NONE) rects += android.graphics.Rect(v.width - wide, top, v.width, top + band)
        if (v.systemGestureExclusionRects != rects) v.systemGestureExclusionRects = rects
    }
    private val onGesturesChanged: () -> Unit = {
        main.post {
            claimSideEdges()
            if (appDrawerOpen && !Gestures.switch(Gestures.APP_DRAWER_ON)) appDrawer?.close()
            // The Private Space switched between the app drawer and Plasma's menus.
            val inDrawer = Gestures.privateSpaceInDrawer()
            if (inDrawer != NativeDesk.privateInDrawer) {
                NativeDesk.privateInDrawer = inDrawer
                NativeDesk.appsRefresher?.run()
            }
        }
    }

    /**
     * Android shows its hidden bars for a swipe from anywhere along the
     * bottom edge, and has no way to keep a part of that edge for an app: a
     * swipe that started in a corner hides them again as they arrive (over
     * the next moments, as the system takes a little while to show them).
     * Not while the DD menu is open (it shows the bars) or the bars are kept.
     */
    private val hideBars = Runnable {
        if (Build.VERSION.SDK_INT >= 30 && !wantBars())
            window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    /**
     * Android's bars show only when DeskDroid asks for them: the DD menu, the
     * app drawer, the phone's keyboard, or "Show Android bars". A swipe from
     * the bottom edge (the app drawer's, from its middle) or the top that
     * brings them up anyway has them hidden again at once.
     */
    private fun wantBars(): Boolean {
        if (keepBars() || appDrawerOpen) return true
        if (::menu.isInitialized && menu.visibility == android.view.View.VISIBLE) return true
        return Build.VERSION.SDK_INT >= 30 && lastInsets?.isVisible(WindowInsets.Type.ime()) == true
    }
    private fun unwantedBars(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT < 30 || external) return
        val shown = insets.isVisible(WindowInsets.Type.navigationBars()) || insets.isVisible(WindowInsets.Type.statusBars())
        if (!shown || wantBars()) return
        main.removeCallbacks(hideBars)
        main.post(hideBars)
        main.postDelayed(hideBars, 150)
    }
    private fun hideCornerBars() {
        if (Build.VERSION.SDK_INT < 30 || keepBars()) return
        main.removeCallbacks(hideBars)
        for (d in longArrayOf(0L, 150L, 400L, 900L)) main.postDelayed(hideBars, d)
    }

    // Home (button or swipe up) while the desktop is already showing: like
    // a phone launcher going back to its home screen, every window is
    // minimized (KWin's Show Desktop; Home again brings them back). Coming
    // back from another app, Home only brings the desktop forward.
    private var inFront = false
    override fun onResume() {
        super.onResume()
        inFront = true
        main.removeCallbacks(refreshBarGlass)
        main.postDelayed(refreshBarGlass, 700)
        if (monitorHasDesktop()) { backToTouchpad(); return }
        // The monitor went while this window waited behind the touchpad
        // screen with its surface: the desktop comes back here.
        val h = surfaceView.holder
        if (!external && NativeDesk.running && !NativeDesk.onMonitor && !started && h.surface.isValid) {
            started = NativeDesk.nativeStart(h.surface)
            if (started) { MonitorOverlay.replaced(); tookSurface(); NativeDesk.nativeResized(); main.post(tick) }
        }
    }
    override fun onPause() { super.onPause(); releaseMods(); inFront = false; main.removeCallbacks(refreshBarGlass); gameOverlay.releaseAll() }

    /** The phone's window while the desktop is on a monitor that's still plugged in. */
    private fun monitorHasDesktop() =
        !external && NativeDesk.running && NativeDesk.onMonitor && MonitorGuard.monitor(this) != null

    /** The phone's touchpad screen to the front (the phone's Home while on a monitor). */
    private fun backToTouchpad() {
        startActivity(android.content.Intent(this, PhoneTouchpadActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.ActivityOptions.makeBasic().setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY).toBundle())
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (intent.hasCategory(android.content.Intent.CATEGORY_HOME) && monitorHasDesktop()) { backToTouchpad(); return }
        // Home: every window minimized, and back again on the next press.
        // Home with the app drawer up puts it away, as on a phone's home screen.
        if (appDrawerOpen && intent.hasCategory(android.content.Intent.CATEGORY_HOME)) { appDrawer?.close(); return }
        if (inFront && started && intent.hasCategory(android.content.Intent.CATEGORY_HOME)) {
            showMenu(false)
            NativeDesk.nativeAction(NativeDesk.ACTION_SHOW_DESKTOP)
        }
    }

    /** The menu's Keep awake: the screen stays on while the desktop shows. */
    protected open fun applyKeepAwake() {
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (Prefs.keepAwake(this)) window.addFlags(flag) else window.clearFlags(flag)
    }

    /** "Scale 2.0", "Scale 1.25", "Scale 1.75 (auto)", "Monitor scale 1.0". */
    private fun scaleLabel(): String {
        val s = NativeDesk.desktopScale(this)
        val n = "%.2f".format(java.util.Locale.ROOT, s).trimEnd('0').let { if (it.endsWith('.')) it + "0" else it }
        return when {
            NativeDesk.onMonitor -> "Monitor scale $n"
            Prefs.nativeScale(this) == 0f -> "Scale $n (auto)"
            else -> "Scale $n"
        }
    }

    /**
     * While the DD menu is open Android's status and navigation bars show
     * (and stay), and the sheet sits above the navigation bar's buttons;
     * closed, the desktop is full screen again. The window is edge to edge,
     * so the desktop's size doesn't change when the bars come and go.
     */
    private fun systemBars(show: Boolean) {
        if (Build.VERSION.SDK_INT < 30) return
        window.insetsController?.apply {
            if (keepBars() && !show && landscape()) {
                // Kept bars, sideways: the navigation bar stays and the status
                // bar hides (a swipe down from the top shows it for a while).
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                show(WindowInsets.Type.navigationBars())
                hide(WindowInsets.Type.statusBars())
            } else if (show || keepBars()) {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_DEFAULT
                show(WindowInsets.Type.systemBars())
            } else {
                hide(WindowInsets.Type.systemBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    /**
     * The menu's "Show Android bars": the status and navigation bars stay on
     * the phone's screen, and the desktop fits between them (KWin sees a
     * smaller screen, as after a rotation) instead of going under them.
     * A monitor has no bars to keep.
     */
    private fun keepBars() = !external && Prefs.systemBars(this)

    /**
     * The desktop fills the whole screen, kept bars or not: the bars sit over
     * it, see-through with the wallpaper blurred behind them (barGlass), and
     * KWin keeps panels and windows out from under them (sendSafeArea).
     */
    private fun fitSurface() {
        if (!::surfaceView.isInitialized) return
        fitBox()
        sendSafeArea()
        layoutBarGlass()
    }

    /**
     * Space between the desktop and the window's edges (left, top, right,
     * bottom), black: all 0 unless the phone's screen has a forced aspect
     * ratio (Prefs.aspectRatio), whose box sits in the middle.
     */
    private val gap = android.graphics.Rect()

    /**
     * The desktop's box on the phone's screen: the whole window, or the
     * biggest box of the forced aspect ratio in its middle, the ratio's long
     * side along the screen's long side. The SurfaceView takes the box's size,
     * so the compositor and KWin see a screen of that size (surfaceChanged, as
     * after a rotation), and toSurface takes the box's corner off every touch.
     * A monitor's window always fills its screen.
     */
    private fun fitBox() {
        val (W, H) = windowSize()
        if (W <= 0 || H <= 0) return
        val sides = if (external) null else Prefs.aspectSides(Prefs.aspectRatio(this))
        var w = W; var h = H
        if (sides != null) {
            val (aw, ah) = if (W >= H) sides else sides.second to sides.first
            h = (W.toLong() * ah / aw).toInt()
            if (h > H) { h = H; w = (H.toLong() * aw / ah).toInt() }
            w = w and 1.inv(); h = h and 1.inv() // even, for the GPU's buffers
            // Within a few pixels of the screen's own shape: the whole screen.
            if (W - w <= 4 && H - h <= 4) { w = W; h = H }
        }
        val full = w == W && h == H
        gap.set((W - w) / 2, (H - h) / 2, W - w - (W - w) / 2, H - h - (H - h) / 2)
        val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams ?: return
        val want = if (full) Triple(-1, -1, -1) else Triple(w, h, android.view.Gravity.CENTER)
        if (lp.width == want.first && lp.height == want.second && lp.gravity == want.third) return
        lp.width = want.first; lp.height = want.second; lp.gravity = want.third
        surfaceView.layoutParams = lp
        AppLog.i("Native desktop: " + if (full) "the whole screen (${W}x$H)" else "aspect ratio ${Prefs.aspectRatio(this)}, ${w}x$h in ${W}x$H")
    }

    /** The window's size now, rotation included (the decor view's can lag behind it). */
    private fun windowSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) windowManager.currentWindowMetrics.bounds.let { return it.width() to it.height() }
        val v = window.decorView
        return v.width to v.height
    }

    /** The forced aspect ratio changed (NativeDesk.setAspectRatio): the box again, and the glass. */
    fun aspectChanged() {
        fitSurface()
        if (::menu.isInitialized && menu.visibility == android.view.View.VISIBLE)
            main.postDelayed({ if (menu.visibility == android.view.View.VISIBLE) glass.capture() }, 500)
    }

    /** Whether a touch (in the desktop's pixels, after toSurface) is off the desktop's box. */
    private fun offBox(e: MotionEvent) =
        e.x < 0f || e.y < 0f || e.x >= surfaceView.width || e.y >= surfaceView.height

    // ---- Frosted glass behind Android's kept bars: what's under them is the
    // desktop's wallpaper (panels and windows keep clear), blurred. The
    // desktop is its own surface, so it's a blurred snapshot (FrostedGlass),
    // taken again whenever the bars move and every little while they show.
    private val barGlass = ArrayList<android.view.View>() // top, bottom, left, right

    private fun buildBarGlass(): List<android.view.View> {
        val gravities = intArrayOf(android.view.Gravity.TOP, android.view.Gravity.BOTTOM,
            android.view.Gravity.LEFT, android.view.Gravity.RIGHT)
        for (g in gravities) {
            val v = android.view.View(this)
            v.background = io.deskdroid.app.ui.FrostedGlass(v, surfaceView, BAR_TINT, BAR_TINT_SOLID, edge = false)
            v.visibility = android.view.View.GONE
            v.layoutParams = FrameLayout.LayoutParams(0, 0, g)
            barGlass += v
        }
        return barGlass
    }

    private fun layoutBarGlass() {
        if (barGlass.isEmpty()) return
        val b = keptBars()
        val sizes = intArrayOf(b.top, b.bottom, b.left, b.right)
        var any = false
        for ((i, v) in barGlass.withIndex()) {
            val lp = v.layoutParams as FrameLayout.LayoutParams
            val (w, h) = if (i < 2) -1 to sizes[i] else sizes[i] to -1
            if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; v.layoutParams = lp }
            v.visibility = if (sizes[i] > 0) android.view.View.VISIBLE else android.view.View.GONE
            any = any || sizes[i] > 0
        }
        main.removeCallbacks(refreshBarGlass)
        // Once the desktop has redrawn for the new layout, then now and then.
        if (any) main.postDelayed(refreshBarGlass, 700)
    }

    private val refreshBarGlass: Runnable = object : Runnable {
        override fun run() {
            if (!inFront) return // again on onResume
            if (!started) { main.postDelayed(this, 1000); return } // the desktop isn't drawing yet
            var any = false
            for (v in barGlass) if (v.visibility == android.view.View.VISIBLE) {
                (v.background as? io.deskdroid.app.ui.FrostedGlass)?.capture(); any = true
            }
            if (any) main.postDelayed(this, BAR_REFRESH_MS)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Turned: the status bar hides in landscape and comes back upright.
        systemBars((::menu.isInitialized && menu.visibility == android.view.View.VISIBLE) || appDrawerOpen)
        fitSurface()
    }

    /** Touches and the mouse come in window coordinates; the desktop starts where its view does. */
    private fun toSurface(e: MotionEvent) {
        if (surfaceView.left != 0 || surfaceView.top != 0) e.offsetLocation(-surfaceView.left.toFloat(), -surfaceView.top.toFloat())
    }

    private fun padMenu() {
        if (!::menu.isInitialized) return
        padPanel()
    }

    private fun showMenu(open: Boolean) {
        // The DD menu is the app drawer's second page.
        if (appDrawer != null) {
            if (open) showAppDrawer(page = 1) else if (appDrawerOpen) appDrawer?.close()
            return
        }
        systemBars(open || appDrawerOpen)
        if (open) {
            softKeyboard(false) // the sheet takes the keyboard's place
            releaseMouse() // the mouse can reach the sheet
            fillMenu()
            glass.capture() // the desktop behind the glass, blurred
            menu.visibility = android.view.View.VISIBLE
            panel.translationY = resources.displayMetrics.heightPixels.toFloat()
            panel.animate().translationY(0f).setDuration(200).start()
        } else if (menu.visibility == android.view.View.VISIBLE) {
            panel.animate().translationY(menu.height.toFloat()).setDuration(150)
                .withEndAction { menu.visibility = android.view.View.GONE; glass.clear() }.start()
        }
    }

    private fun toggleKeyboard() {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        surfaceView.requestFocus()
        imm.showSoftInput(surfaceView, android.view.inputmethod.InputMethodManager.SHOW_FORCED)
    }

    /** The panel's keyboard button: opens the phone's keyboard, or closes it if it's up. */
    fun toggleSoftKeyboard() {
        val up = surfaceView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true
        if (!up && menu.visibility == android.view.View.VISIBLE) showMenu(false)
        softKeyboard(!up)
    }

    /** The phone's keyboard for a desktop text field (it follows the field's focus). */
    fun softKeyboard(show: Boolean) {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        if (show) {
            surfaceView.requestFocus()
            imm.showSoftInput(surfaceView, 0)
        } else {
            imm.hideSoftInputFromWindow(surfaceView.windowToken, 0)
        }
    }

    private fun confirmSession(restart: Boolean) {
        android.app.AlertDialog.Builder(this)
            .setTitle(if (restart) "Restart the desktop?" else "End the session?")
            .setMessage("Unsaved work in desktop apps will be lost.")
            .setPositiveButton(if (restart) "Restart Desktop" else "End Session") { _, _ ->
                if (restart) NativeDesk.restart(this, "Restart Desktop in the menu") else NativeDesk.stop(this, "End Session in the menu")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * The desktop's view, which takes the on-screen keyboard. In a desktop text
     * field the keyboard edits text there (DeskInput: swipe typing, corrections,
     * suggestions); elsewhere its text arrives as key events, handled like a
     * real keyboard's in onKeyDown/onKeyUp.
     */
    class KeyboardSurface(c: android.content.Context) : SurfaceView(c) {
        override fun onCheckIsTextEditor() = true
        override fun onCreateInputConnection(info: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection =
            DeskInput.connect(this, info)
    }

    /**
     * The phone screen as a laptop touchpad, like the desktop's Touchpad mode:
     * one finger moves the pointer, a tap clicks, a two-finger tap right-clicks,
     * two fingers scroll, a double tap double-clicks, and tap then hold drags.
     */
    class Touchpad {
        // One pointer for the desktop, wherever it's moved from: the phone's
        // touchpad screen, a captured mouse on it or on the monitor's window.
        private var px: Float
            get() = NativeDesk.cursorX
            set(v) { NativeDesk.cursorX = v }
        private var py: Float
            get() = NativeDesk.cursorY
            set(v) { NativeDesk.cursorY = v }
        private var lastX = 0f
        private var lastY = 0f
        private var downAt = 0L
        private var lastTapAt = 0L
        private var travel = 0f
        private var maxFingers = 0
        private var dragging = false
        // Two-finger scroll keeps to the axis it started on (0 not yet known,
        // 1 vertical, 2 horizontal), so a slightly slanted swipe through a page
        // doesn't also scroll it sideways.
        private var scrollAxis = 0
        private var scrollX = 0f
        private var scrollY = 0f
        // Tap, tap, then touch and hold: the middle button held (3D views, autoscroll).
        private var lastDoubleTapAt = 0L
        private var middle = false
        /** Scroll type (DD menu): a mouse wheel's steps, up and down only, or a touchpad's. */
        var wheel = true
        private var wheelSteps = 0f

        /**
         * Enhanced Touchpad Mode (Gestures.ENHANCED_TOUCHPAD): a finger that
         * lands while another already rests (or moves) is a mouse button,
         * the resting one keeps moving the pointer. That finger's tap clicks
         * (two taps double-click), and held it holds the left button for a
         * drag; its third tap right-clicks, and two taps then a hold holds the
         * right button. Its clicks wait DOUBLE_TAP_MS for a next tap. Two
         * fingers that land together still scroll and right-click.
         */
        var enhanced = false
        private var buttonMode = false
        private var anchorId = -1     // the finger that moves the pointer
        private var anchorX = 0f
        private var anchorY = 0f
        private var buttonId = -1     // the finger that's the button, while it's down
        private var buttonTaps = 0    // its taps so far, this one included while it's down
        private var buttonUpAt = 0L
        private var buttonHeld = 0    // the button it holds now (1 left, 2 right)
        private val buttonHold = Runnable {
            buttonHeld = if (buttonTaps >= 3) 2 else 1 // tap, tap, hold: the right button
            buttonTaps = 0
            point(px, py, hand(buttonHeld))
        }
        private val buttonClicks = Runnable {
            repeat(buttonTaps) { click(1) }
            buttonTaps = 0
        }

        // Move/Resize window (a gesture): the next touch drags with Meta and
        // this button held (1 moves the window, 2 resizes it).
        private var windowArmed = 0
        private var windowArmedAt = 0L
        private var windowHeld = 0
        fun armWindowDrag(button: Int) { windowArmed = button; windowArmedAt = android.os.SystemClock.uptimeMillis() }

        fun moveTo(x: Float, y: Float) { px = x; py = y }

        /**
         * The touchpad overlay's L and R held now (bit 1 left, 2 right, before
         * hand()), by fingers of their own: added to every press and move the
         * touchpad sends, so the pad's fingers drag with them.
         */
        private var overlayHeld = 0
        private fun point(x: Float, y: Float, b: Int) = NativeDesk.nativePointer(x, y, b or hand(overlayHeld))
        fun overlayButtons(b: Int) { if (b == overlayHeld) return; overlayHeld = b; if (px >= 0) point(px, py, 0) }

        /** A captured mouse's relative movement (each sample's distance since the one before), on a w × h desktop. */
        fun captured(e: MotionEvent, w: Float, h: Float) {
            var dx = e.x; var dy = e.y
            for (i in 0 until e.historySize) { dx += e.getHistoricalX(i); dy += e.getHistoricalY(i) }
            val k = Gestures.number(Gestures.MOUSE_SPEED) / 100f
            dx *= k; dy *= k
            val (ox, oy) = position() ?: Pair(w / 2, h / 2)
            val x = (ox + dx).coerceIn(0f, w - 1); val y = (oy + dy).coerceIn(0f, h - 1)
            moveTo(x, y)
            point(x, y, hand(e.buttonState))
        }
        fun position(): Pair<Float, Float>? = if (px < 0) null else Pair(px, py)

        /** The buttons held (bit 1 left, 2 right), from on-screen buttons, at the pointer. */
        fun buttons(b: Int) = overlayButtons(b)

        fun onTouch(e: MotionEvent, w: Float, h: Float) {
            if (px < 0) { px = w / 2; py = h / 2 }
            if (windowTouch(e, w, h)) return
            if (enhancedTouch(e, w, h)) return
            val n = e.pointerCount
            val cx = (0 until n).map { e.getX(it) }.average().toFloat()
            val cy = (0 until n).map { e.getY(it) }.average().toFloat()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = e.eventTime
                    travel = 0f
                    maxFingers = 1
                    scrollAxis = 0; scrollX = 0f; scrollY = 0f; wheelSteps = 0f
                    // Tap, tap, then touch and hold: the middle button, held until lifted.
                    middle = e.eventTime - lastDoubleTapAt < DOUBLE_TAP_MS
                    lastDoubleTapAt = 0L
                    // Tap, then touch again and hold: drag with the left button down. The
                    // tap's own click waits for this (pendingTap), so a drag is one press,
                    // not a click and then a press (a double click: title bars maximize).
                    dragging = !middle && e.eventTime - lastTapAt < DOUBLE_TAP_MS
                    if (middle) {
                        point(px, py, 4)
                    } else if (dragging) {
                        handler.removeCallbacks(pendingTap)
                        point(px, py, hand(1))
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> maxFingers = maxOf(maxFingers, n)
                MotionEvent.ACTION_MOVE -> {
                    val dx = cx - lastX
                    val dy = cy - lastY
                    travel += abs(dx) + abs(dy)
                    if (n >= 2 && !middle) {
                        scroll(dx, dy)
                    } else {
                        px = (px + dx * speed).coerceIn(0f, w - 1)
                        py = (py + dy * speed).coerceIn(0f, h - 1)
                        point(px, py, if (middle) 4 else if (dragging) hand(1) else 0)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // A cancel (a three-finger tap took the touch) releases, never clicks.
                    val tap = e.actionMasked == MotionEvent.ACTION_UP && travel < TAP_SLOP && e.eventTime - downAt < TAP_MS
                    when {
                        middle -> point(px, py, 0)
                        // Tap, tap: the second touch's press, its release, then one more
                        // click, so apps see a double click. Tap, hold (or move): a drag.
                        dragging && tap -> { point(px, py, 0); click(1) }
                        dragging -> point(px, py, 0)
                        tap && maxFingers >= 2 -> click(2)
                        tap -> handler.postDelayed(pendingTap, DOUBLE_TAP_MS)
                    }
                    lastDoubleTapAt = if (dragging && tap) e.eventTime else 0L
                    lastTapAt = if (tap && maxFingers == 1 && !dragging && !middle) e.eventTime else 0L
                    dragging = false
                    middle = false
                }
            }
            // Re-anchor after the finger count changes, so the pointer doesn't jump.
            lastX = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) avgWithout(e, e.actionIndex) { e.getX(it) } else cx
            lastY = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) avgWithout(e, e.actionIndex) { e.getY(it) } else cy
        }

        /** A Move/Resize window drag: one touch, Meta and a button held, the pointer following the finger(s). */
        private fun windowTouch(e: MotionEvent, w: Float, h: Float): Boolean {
            val cx = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
            val cy = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                if (windowArmed == 0 || e.eventTime - windowArmedAt > WINDOW_DRAG_MS) { windowArmed = 0; return false }
                windowHeld = windowArmed; windowArmed = 0
                handler.removeCallbacks(pendingTap)
                NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, true)
                point(px, py, windowHeld)
            } else if (windowHeld == 0) {
                return false
            } else when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    px = (px + (cx - lastX) * speed).coerceIn(0f, w - 1)
                    py = (py + (cy - lastY) * speed).coerceIn(0f, h - 1)
                    point(px, py, windowHeld)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    point(px, py, 0)
                    NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, false)
                    windowHeld = 0
                }
            }
            lastX = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) avgWithout(e, e.actionIndex) { e.getX(it) } else cx
            lastY = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) avgWithout(e, e.actionIndex) { e.getY(it) } else cy
            return true
        }

        /**
         * Enhanced Touchpad Mode's button finger (see enhanced). True while
         * this touch is in button mode: the usual touchpad handling skips it.
         */
        private fun enhancedTouch(e: MotionEvent, w: Float, h: Float): Boolean {
            val act = e.actionMasked
            if (act == MotionEvent.ACTION_DOWN) {
                buttonMode = false
                anchorId = e.getPointerId(0)
                anchorX = e.x; anchorY = e.y
                buttonId = -1
                return false
            }
            if (!buttonMode) {
                // A second finger on a finger already resting or moving: button mode.
                if (enhanced && act == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2 && !middle && !dragging &&
                        (e.eventTime - downAt > TWO_DOWN_MS || travel >= TAP_SLOP)) {
                    buttonMode = true
                    handler.removeCallbacks(pendingTap)
                    lastTapAt = 0L
                    val a = e.findPointerIndex(anchorId)
                    if (a >= 0) { anchorX = e.getX(a); anchorY = e.getY(a) }
                } else {
                    // Keep the resting finger's place, for when the second one comes.
                    val a = e.findPointerIndex(anchorId)
                    if (a >= 0) { anchorX = e.getX(a); anchorY = e.getY(a) }
                    return false
                }
            }
            val id = e.getPointerId(e.actionIndex)
            when (act) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (id == anchorId || buttonId >= 0) return true // a third finger: nothing
                    buttonId = id
                    handler.removeCallbacks(buttonClicks)
                    buttonTaps = if (e.eventTime - buttonUpAt < DOUBLE_TAP_MS) buttonTaps + 1 else 1
                    handler.postDelayed(buttonHold, TAP_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    val a = e.findPointerIndex(anchorId)
                    if (a >= 0) {
                        px = (px + (e.getX(a) - anchorX) * speed).coerceIn(0f, w - 1)
                        py = (py + (e.getY(a) - anchorY) * speed).coerceIn(0f, h - 1)
                        anchorX = e.getX(a); anchorY = e.getY(a)
                        point(px, py, hand(buttonHeld))
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    if (id == buttonId) {
                        buttonUp(e.eventTime)
                    } else if (id == anchorId) {
                        // The pointer finger lifted first: the other one moves the pointer now.
                        if (buttonId >= 0) { handler.removeCallbacks(buttonHold); releaseButton(); buttonTaps = 0 }
                        val other = (0 until e.pointerCount).firstOrNull { it != e.actionIndex }
                        if (other != null) { anchorId = e.getPointerId(other); anchorX = e.getX(other); anchorY = e.getY(other) }
                        buttonId = -1
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(buttonHold)
                    if (act == MotionEvent.ACTION_CANCEL) { handler.removeCallbacks(buttonClicks); buttonTaps = 0 }
                    else if (id == buttonId) buttonUp(e.eventTime)
                    releaseButton()
                    buttonId = -1
                    buttonMode = false
                    lastTapAt = 0L; lastDoubleTapAt = 0L
                    dragging = false; middle = false
                }
            }
            lastX = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
            lastY = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()
            return true
        }

        /** The button finger lifted: the end of its hold, or a tap (the third right-clicks, others wait for more). */
        private fun buttonUp(at: Long) {
            handler.removeCallbacks(buttonHold)
            buttonId = -1
            if (buttonHeld != 0) { releaseButton(); buttonTaps = 0; buttonUpAt = 0L; return }
            buttonUpAt = at
            if (buttonTaps >= 3) { click(2); buttonTaps = 0; buttonUpAt = 0L; return }
            handler.postDelayed(buttonClicks, DOUBLE_TAP_MS)
        }

        /** The touch mode changed: drop whatever this touchpad holds or waits to click. */
        fun release() {
            handler.removeCallbacks(pendingTap)
            handler.removeCallbacks(buttonClicks)
            handler.removeCallbacks(buttonHold)
            if (dragging || middle || buttonHeld != 0) point(px.coerceAtLeast(0f), py.coerceAtLeast(0f), 0)
            dragging = false; middle = false; buttonHeld = 0
            buttonId = -1; buttonTaps = 0; buttonMode = false
        }

        private fun releaseButton() {
            if (buttonHeld == 0) return
            point(px, py, 0)
            buttonHeld = 0
        }

        /** Two-finger scroll, kept to the axis the swipe starts along unless it's clearly diagonal. */
        private fun scroll(dx: Float, dy: Float) {
            if (wheel) {
                // Up and down only, as whole 120ths of a wheel click (natural:
                // the content follows the fingers).
                wheelSteps += -dy * WHEEL_PER_PX * scrollFactor
                val steps = wheelSteps.toInt()
                if (steps != 0) {
                    NativeDesk.nativeScroll(0f, steps.toFloat(), true)
                    wheelSteps -= steps
                }
                return
            }
            if (scrollAxis == 0) {
                scrollX += dx; scrollY += dy
                if (abs(scrollX) + abs(scrollY) < AXIS_SLOP) return
                scrollAxis = when {
                    abs(scrollY) >= abs(scrollX) * 2 -> 1
                    abs(scrollX) >= abs(scrollY) * 2 -> 2
                    else -> 3 // diagonal: both (panning a large image)
                }
                dxdy(scrollX, scrollY)
                return
            }
            dxdy(dx, dy)
        }

        private fun dxdy(dx: Float, dy: Float) {
            val sx = if (scrollAxis == 1) 0f else dx
            val sy = if (scrollAxis == 2) 0f else dy
            val k = SCROLL_SPEED * scrollFactor // natural scrolling unless switched off
            NativeDesk.nativeScroll(-sx * k, -sy * k, false)
        }

        /** The overlay's scroll strip: a finger moved dy up or down, scrolled like two fingers on the pad (up and down only). */
        fun strip(dy: Float) {
            scrollAxis = 1
            if (wheel) {
                wheelSteps += -dy * WHEEL_PER_PX * scrollFactor
                val steps = wheelSteps.toInt()
                if (steps != 0) { NativeDesk.nativeScroll(0f, steps.toFloat(), true); wheelSteps -= steps }
            } else dxdy(0f, dy)
        }
        fun stripStart() { wheelSteps = 0f }

        private val handler = Handler(Looper.getMainLooper())
        private val pendingTap = Runnable { click(1) }

        private fun click(button: Int) {
            point(px, py, hand(button))
            point(px, py, 0)
        }

        private inline fun avgWithout(e: MotionEvent, skip: Int, v: (Int) -> Float) =
            (0 until e.pointerCount).filter { it != skip }.map { v(it) }.average().toFloat()

        companion object {
            const val SPEED = 1.6f
            const val SCROLL_SPEED = 1.5f
            /** The pointer's speed, as System Settings › Mouse sets it (pointer_speed, % of SPEED). */
            val speed get() = SPEED * Gestures.number(Gestures.POINTER_SPEED) / 100f
            /** Scrolling's factor and direction (scroll_speed, natural_scroll). */
            val scrollFactor get() = Gestures.number(Gestures.SCROLL_SPEED) / 100f * if (Gestures.switch(Gestures.NATURAL_SCROLL)) 1f else -1f
            /** The left and right buttons swapped for a left hand (left_handed), the middle as it is. */
            fun hand(b: Int) = if (!Gestures.switch(Gestures.LEFT_HANDED)) b else (b and 3.inv()) or ((b and 1) shl 1) or ((b and 2) shr 1)
            const val TAP_MS = 220L
            val DOUBLE_TAP_MS get() = Gestures.number(Gestures.DOUBLE_CLICK).toLong()
            const val TAP_SLOP = 24f
            const val AXIS_SLOP = 12f
            const val WHEEL_PER_PX = 3f // a wheel click (120) per 40 px of finger travel
        }
    }

    override fun onDestroy() {
        if (Gestures.changed === onGesturesChanged) Gestures.changed = null
        if (external) MonitorGuard.dexMetaKeys(this, false)
        if (external && NativeDesk.owner?.get().let { it == null || it === this }) MonitorOverlay.hide()
        main.removeCallbacks(tick)
        // Stop (in the menu or the notification) ends the desktop; anything else
        // that destroys the window leaves it running in the background.
        // A monitor unplugged closes its window; the desktop goes on, back on the phone.
        // Only the current window: as the home app, Android opens a new desktop
        // window as soon as Stop finishes this one, and this one's late onDestroy
        // used to stop (and finish) the new one, over and over (the restart loop).
        val current = NativeDesk.activity?.get().let { it == null || it === this }
        if (isFinishing && !external && current && NativeDesk.running) NativeDesk.stop(this, "window closed")
        if (NativeDesk.activity?.get() === this) NativeDesk.activity = null
        super.onDestroy()
    }
}

/**
 * A desktop process's output, line by line, until it ends. Stopping the desktop
 * closes the stream under the reader; that ends the loop instead of crashing the app.
 */
internal inline fun java.io.BufferedReader.outputLines(action: (String) -> Unit) {
    try {
        while (true) action(readLine() ?: break)
    } catch (e: java.io.IOException) {
    } finally {
        runCatching { close() }
    }
}

/**
 * The desktop on a monitor (display out). Android starts it there as the
 * monitor's home when DeskDroid is the phone's home app, instead of its own
 * desktop mode; Start desktop with Monitor also opens it there. Its own class
 * because a monitor's home can't be a single-task activity like the phone's.
 */
class ExternalDeskActivity : NativeDeskActivity() {
    // Input comes from the phone's touchpad or a USB/Bluetooth mouse, which
    // Android doesn't count as activity on the monitor: without this it sleeps.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun applyKeepAwake() {} // always on (above)
}

/**
 * The phone's screen while the desktop is on a monitor: a touchpad (the same
 * gestures as Touchpad mode) and the keyboard. It closes when the monitor goes,
 * and the desktop comes back to the phone.
 */
class PhoneTouchpadActivity : Activity() {
    private val touchpad = NativeDeskActivity.Touchpad()
    // The phone's own apps, which open on the phone's screen (PhoneAppDrawer).
    private var drawer: PhoneAppDrawer? = null
    private val drawerOpen get() = drawer?.view?.visibility == android.view.View.VISIBLE
    private lateinit var pad: NativeDeskActivity.KeyboardSurface
    // Idle blackout: after Prefs.touchpadBlackout seconds without a touch the
    // screen turns pure black (OLED pixels off, backlight at its lowest), like
    // the phone sleeping. The tap that wakes it is swallowed, so it never clicks.
    private lateinit var blackout: android.view.View
    private val idle = Handler(Looper.getMainLooper())
    private val goBlack = Runnable { blackOut() }
    private val blackedOut get() = ::blackout.isInitialized && blackout.visibility == android.view.View.VISIBLE
    private var swallowing = false
    private var fingerDown = false
    // The touch area, where the edge and corner swipes start (Gestures).
    private lateinit var area: FrameLayout
    // The touchpad screen's own DD menu: a sheet over the phone's screen.
    private lateinit var menu: FrameLayout
    private lateinit var menuPanel: LinearLayout
    private val menuOpen get() = ::menu.isInitialized && menu.visibility == android.view.View.VISIBLE
    private val displays by lazy { getSystemService(android.hardware.display.DisplayManager::class.java) }
    private val listener = object : android.hardware.display.DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayChanged(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) {
            if (displays.displays.none { it.displayId != android.view.Display.DEFAULT_DISPLAY }) {
                AppLog.i("Native desktop: monitor unplugged, back to the phone")
                NativeDesk.setOnMonitor(applicationContext, false)
                finish()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeDesk.touchpad = java.lang.ref.WeakReference(this)
        Gestures.start(this) // the touch area's edge and corner swipes
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pad = NativeDeskActivity.KeyboardSurface(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setZOrderOnTop(false)
        }
        // The mockup (ui/mockups/Touchpad): a rainbow line, "On the big
        // screen", the touch area with its grid and glow, Left and Right
        // buttons, and keys a phone keyboard lacks.
        val ui = io.deskdroid.app.ui.Ui(this)
        val P = io.deskdroid.app.ui.Party
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        val header = ui.column(2) {
            addView(ui.text("ON THE BIG SCREEN", 15f).apply { typeface = P.orbitron(context); letterSpacing = 0.06f })
            addView(ui.text("${NativeDesk.surfaceW.toInt()} × ${NativeDesk.surfaceH.toInt()} · unplug to bring it back", 12f, P.MUTED))
        }
        area = FrameLayout(this).apply {
            addView(TouchpadArea(context), FrameLayout.LayoutParams(-1, -1))
            addView(pad, FrameLayout.LayoutParams(1, 1)) // takes the keyboard's text
            addView(ui.column(6) {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                addView(ui.text("☝", 34f, P.PINK).apply { gravity = android.view.Gravity.CENTER })
                for (line in listOf("Tap to click", "Two-finger tap to right-click", "Two fingers to scroll · tap, then hold to drag"))
                    addView(ui.text(line, 13f, P.MUTED).apply { gravity = android.view.Gravity.CENTER })
            }, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
        }
        fun bigButton(label: String, accent: Int, buttons: Int) = ui.text(label, 14f, P.TEXT, 700).apply {
            gravity = android.view.Gravity.CENTER
            letterSpacing = 0.08f
            typeface = P.orbitron(context, 700)
            minHeight = dp(64)
            background = io.deskdroid.app.ui.ChamferDrawable(0f, fill = P.SURFACE, stroke = P.BORDER_SOFT, strokeWidth = dp(1).toFloat(),
                cutTopLeft = false, cutBottomRight = false, accent = accent, accentEdge = android.view.Gravity.BOTTOM, accentWidth = dp(2).toFloat())
            // Held while the finger is on it: a click, or a drag with the touchpad.
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { v.isPressed = true; touchpad.buttons(buttons) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.isPressed = false; touchpad.buttons(0) }
                }
                true
            }
        }
        // Modifiers latch: tap Ctrl, then the key; tap Ctrl again to let go.
        val held = mutableSetOf<Int>()
        fun key(label: String, accent: Int, code: Int, latch: Boolean) = ui.text(label, 12f, P.TEXT, 700).apply {
            gravity = android.view.Gravity.CENTER
            typeface = P.orbitron(context, 700)
            minHeight = dp(48)
            fun paint(on: Boolean) {
                background = io.deskdroid.app.ui.ChamferDrawable(0f, fill = if (on) 0xFF24102A.toInt() else P.SURFACE,
                    stroke = if (on) P.PINK else P.BORDER_SOFT, strokeWidth = dp(1).toFloat(), cutTopLeft = false, cutBottomRight = false,
                    accent = accent, accentEdge = android.view.Gravity.BOTTOM, accentWidth = dp(2).toFloat())
            }
            paint(false)
            setOnClickListener {
                if (!latch) {
                    NativeDesk.nativeKey(code, 0, true); NativeDesk.nativeKey(code, 0, false)
                    // A plain key lets go of latched modifiers (Ctrl+Tab, then done).
                } else if (code in held) {
                    held -= code; NativeDesk.nativeKey(code, 0, false); paint(false)
                } else {
                    held += code; NativeDesk.nativeKey(code, 0, true); paint(true)
                }
            }
        }
        val keyboard = android.widget.ImageView(this).apply {
            setImageDrawable(object : android.graphics.drawable.Drawable() {
                val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                    style = android.graphics.Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); color = Color.WHITE
                }
                override fun draw(c: android.graphics.Canvas) {
                    val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
                    val r = android.graphics.RectF(w * 0.3f, h * 0.36f, w * 0.7f, h * 0.64f)
                    c.drawRoundRect(r, dp(2).toFloat(), dp(2).toFloat(), p)
                    c.drawLine(w * 0.4f, h * 0.56f, w * 0.6f, h * 0.56f, p)
                }
                override fun setAlpha(a: Int) {}
                override fun setColorFilter(f: android.graphics.ColorFilter?) {}
                @Suppress("OVERRIDE_DEPRECATION") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            })
            background = io.deskdroid.app.ui.ChamferDrawable(0f, rainbowFill = true, cutTopLeft = false, cutBottomRight = false)
            minimumHeight = dp(48)
            setOnClickListener { softKeyboard(true) }
        }
        val content = ui.column(10) {
            setPadding(dp(16), dp(20), dp(16), dp(16))
            addView(ui.row(8) {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(header, LinearLayout.LayoutParams(0, -2, 1f))
                // The monitor's own scale, apart from the phone's; 1× each time a monitor connects.
                lateinit var scale: android.widget.TextView
                scale = ui.outlineButton("SCALE ${NativeDesk.scaleText(Prefs.externalScale(context))}", P.YELLOW, P.YELLOW) {
                    scale.text = "SCALE ${NativeDesk.scaleText(NativeDesk.nextExternalScale(context))}"
                }
                addView(scale, LinearLayout.LayoutParams(-2, dp(44)))
                addView(ui.outlineButton("APPS", P.CYAN, P.CYAN) { showDrawer(true) }, LinearLayout.LayoutParams(-2, dp(44)))
                // The DD menu, also a swipe up from the touch area's bottom right corner (Gestures).
                addView(ui.outlineButton("MENU", P.PINK, P.PINK) { showMenu(true) }, LinearLayout.LayoutParams(-2, dp(44)))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(area, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(ui.row(8) {
                addView(ui.weight(bigButton("LEFT", P.CYAN, 1)))
                addView(ui.weight(bigButton("RIGHT", P.PINK, 2)))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(ui.row(6) {
                addView(ui.weight(key("ESC", P.RED, KeyEvent.KEYCODE_ESCAPE, false)))
                addView(ui.weight(key("TAB", P.ORANGE, KeyEvent.KEYCODE_TAB, false)))
                addView(ui.weight(key("CTRL", P.YELLOW, KeyEvent.KEYCODE_CTRL_LEFT, true)))
                addView(ui.weight(key("ALT", P.GREEN, KeyEvent.KEYCODE_ALT_LEFT, true)))
                addView(ui.weight(key("META", P.CYAN, KeyEvent.KEYCODE_META_LEFT, true)))
                addView(ui.weight(keyboard))
            }, LinearLayout.LayoutParams(-1, -2))
            addView(ui.text("Got a Bluetooth mouse and keyboard? This screen can go dark.", 12f, P.DIM).apply {
                gravity = android.view.Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2))
        }
        val apps = PhoneAppDrawer(this) { showDrawer(false) }
        drawer = apps
        apps.view.visibility = android.view.View.GONE
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(P.BG)
            addView(content, FrameLayout.LayoutParams(-1, -1))
            addView(apps.view, FrameLayout.LayoutParams(-1, -1))
            addView(buildMenu(), FrameLayout.LayoutParams(-1, -1))
            addView(io.deskdroid.app.ui.RainbowStrip(context), FrameLayout.LayoutParams(-1, dp(4)))
            blackout = android.view.View(context).apply {
                setBackgroundColor(Color.BLACK)
                visibility = android.view.View.GONE
            }
            addView(blackout, FrameLayout.LayoutParams(-1, -1))
        })
        displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    /** (Re)starts the idle countdown to the blackout. */
    private fun scheduleBlackout() {
        idle.removeCallbacks(goBlack)
        val seconds = Prefs.touchpadBlackout(this)
        if (seconds > 0) idle.postDelayed(goBlack, seconds * 1000L)
    }

    private fun blackOut() {
        // Not while a finger rests on the pad, the app drawer is up, or the
        // phone's keyboard is (it would stay lit over the black).
        val keyboardUp = Build.VERSION.SDK_INT >= 30 && pad.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        if (fingerDown || drawerOpen || menuOpen || keyboardUp) {
            scheduleBlackout(); return
        }
        if (blackedOut) return
        blackout.visibility = android.view.View.VISIBLE
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.navigationBars())
        }
        window.attributes = window.attributes.apply {
            screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
        }
    }

    private fun wake() {
        idle.removeCallbacks(goBlack)
        if (blackedOut) {
            blackout.visibility = android.view.View.GONE
            if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(WindowInsets.Type.navigationBars())
            window.attributes = window.attributes.apply {
                screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
        scheduleBlackout()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                fingerDown = true
                if (blackedOut) { wake(); swallowing = true }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> fingerDown = false
        }
        // The waking gesture, down to the last finger up, goes nowhere.
        if (swallowing) {
            if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) swallowing = false
            return true
        }
        scheduleBlackout()
        return gestureTouch(e)
    }

    // ---- Edge and corner swipes on the touch area, as on the phone's own
    // desktop (NativeDeskActivity, Gestures.kt; System Settings › Gestures sets
    // what each does): a swipe up from the area's bottom right corner opens the
    // DD menu unless changed, the bottom left corner the keyboard. A touch that
    // starts where a swipe could begin is held back until it's clearly that
    // swipe or clearly not; if not, the touchpad gets it as it happened. The
    // three-finger tap isn't one here: the touch mode is always Touchpad.
    private var hold = 0 // 0 passing through, 1 maybe a swipe, -1 swipe done (rest of the touch ignored)
    private var holdZone = ""
    private var downX = 0f
    private var downY = 0f
    private val held = ArrayList<MotionEvent>()
    private val releaseHeld = Runnable { if (hold == 1) { hold = 0; replayHeld() } }
    private fun px(dp: Float) = dp * resources.displayMetrics.density

    private fun gestureTouch(e: MotionEvent): Boolean {
        val act = e.actionMasked
        if (act == MotionEvent.ACTION_DOWN) {
            idle.removeCallbacks(releaseHeld)
            held.forEach { it.recycle() }; held.clear()
            hold = 0
            downX = e.rawX; downY = e.rawY
            if (!drawerOpen && !menuOpen) gestureZone(e)?.let {
                holdZone = it; hold = 1
                idle.postDelayed(releaseHeld, SWIPE_MS)
                held.add(MotionEvent.obtain(e))
                return true
            }
            return super.dispatchTouchEvent(e)
        }
        val end = act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL
        when (hold) {
            0 -> return super.dispatchTouchEvent(e)
            -1 -> { if (end) hold = 0; return true }
        }
        val dx = e.rawX - downX
        val dy = e.rawY - downY
        val along = when (holdZone) { Gestures.LEFT -> dx; Gestures.RIGHT -> -dx; Gestures.TOP -> dy; else -> -dy }
        val across = if (holdZone == Gestures.LEFT || holdZone == Gestures.RIGHT) abs(dy) else abs(dx)
        if (act == MotionEvent.ACTION_MOVE && along > px(48f) && along > across * 1.5f) {
            hold = -1
            idle.removeCallbacks(releaseHeld)
            held.forEach { it.recycle() }; held.clear()
            runGesture(Gestures.action(holdZone))
            return true
        }
        val notASwipe = end || act == MotionEvent.ACTION_POINTER_DOWN ||
            across > px(32f) || e.eventTime - e.downTime > SWIPE_MS
        if (!notASwipe) { held.add(MotionEvent.obtain(e)); return true }
        hold = 0
        replayHeld()
        return super.dispatchTouchEvent(e)
    }

    private fun replayHeld() {
        idle.removeCallbacks(releaseHeld)
        held.forEach { super.dispatchTouchEvent(it); it.recycle() }; held.clear()
    }

    /** Where a swipe with an action could start under this finger (inside the touch area), or null. */
    private fun gestureZone(e: MotionEvent): String? {
        if (!::area.isInitialized || area.width == 0) return null
        val at = IntArray(2).also { area.getLocationOnScreen(it) }
        val x = e.rawX - at[0]
        val y = e.rawY - at[1]
        val w = area.width.toFloat(); val h = area.height.toFloat()
        if (x < 0 || y < 0 || x > w || y > h) return null
        val corner = y > h - px(EDGE_DP)
        val zones = listOfNotNull(
            if (corner && x < w * 0.3f) Gestures.BOTTOM_LEFT else null,
            if (corner && x > w * 0.7f) Gestures.BOTTOM_RIGHT else null,
            if (x < px(SIDE_DP)) Gestures.LEFT else null,
            if (x > w - px(SIDE_DP)) Gestures.RIGHT else null,
            if (y < px(SIDE_DP)) Gestures.TOP else null,
            if (y > h - px(Gestures.number(Gestures.BOTTOM_GRACE).toFloat())) Gestures.BOTTOM else null,
        )
        return zones.firstOrNull { Gestures.action(it) != Gestures.NONE }
    }

    private fun runGesture(action: String) {
        AppLog.i("Gestures (touchpad screen): $action")
        when (action) {
            Gestures.APP_DRAWER -> showDrawer(true)
            Gestures.DD_MENU -> showMenu(true)
            Gestures.KEYBOARD -> toggleKeyboard()
            // Touchpad <-> Direct touch is for the phone's own desktop: this screen is always a touchpad.
            Gestures.TOUCH_MODE -> android.widget.Toast.makeText(this,
                "The phone is the touchpad while the desktop is on a monitor", android.widget.Toast.LENGTH_SHORT).show()
            Gestures.MOVE_WINDOW, Gestures.RESIZE_WINDOW -> {
                val button = if (action == Gestures.MOVE_WINDOW) 1 else 2
                touchpad.armWindowDrag(button)
                windowDragToast(this, button)
            }
            else -> desktopGesture(action)
        }
    }

    // ---- The DD menu on the touchpad screen: the parts of the phone's DD menu
    // that matter with the desktop on a monitor (the rest is on the monitor's
    // own System Settings), and in Debug Mode Save log and the log tiles, so
    // logs needn't wait for unplugging.

    private fun buildMenu(): android.view.View {
        menu = FrameLayout(this).apply {
            setBackgroundColor(0x55000000)
            visibility = android.view.View.GONE
            setOnClickListener { showMenu(false) } // a tap outside the sheet closes it
        }
        menuPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(io.deskdroid.app.ui.Party.PANEL)
            elevation = px(16f)
            isClickable = true
        }
        menu.addView(menuPanel, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
        return menu
    }

    fun showMenu(open: Boolean) {
        if (!::menu.isInitialized || open == menuOpen) return
        if (open) {
            if (drawerOpen) drawer?.close()
            softKeyboard(false)
            fillMenu()
            releaseMouse()
        }
        menu.visibility = if (open) android.view.View.VISIBLE else android.view.View.GONE
        if (!open) captureMouse()
    }

    private fun fillMenu() {
        val ui = io.deskdroid.app.ui.Ui(this)
        val P = io.deskdroid.app.ui.Party
        fun dp(v: Int) = px(v.toFloat()).toInt()
        menuPanel.removeAllViews()
        menuPanel.setPadding(dp(16), dp(10), dp(16), dp(16))
        menuPanel.addView(android.view.View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = px(2f); setColor(P.BORDER) }
        }, LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) })
        menuPanel.addView(ui.row {
            addView(ui.text("DESKDROID", 15f).apply { typeface = P.orbitron(context); letterSpacing = 0.08f })
            spacer()
            addView(ui.outlineButton("✕", P.TEXT) { showMenu(false) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        }, LinearLayout.LayoutParams(-1, -2))
        fun heading(title: String) = ui.text("— ${title.uppercase()} —", 11f, P.MUTED, 700).apply {
            gravity = android.view.Gravity.CENTER
            letterSpacing = 0.12f
        }
        val settings = ui.column(6) {
            addView(heading("Scroll behavior"), LinearLayout.LayoutParams(-1, -2))
            addView(io.deskdroid.app.ui.Segmented(ui, listOf("Wheel", "Touchpad"),
                if (Prefs.scrollWheel(context)) 0 else 1) { i -> Prefs.setScrollWheel(context, i == 0) }.view,
                LinearLayout.LayoutParams(-1, -2))
            addView(heading("Power profile"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(io.deskdroid.app.ui.Segmented(ui, listOf("Power Save", "Balanced", "Performance"),
                PowerProfile.NAMES.indexOf(Prefs.powerProfile(context)).coerceAtLeast(0)) { i ->
                PowerProfile.set(context, PowerProfile.NAMES[i])
            }.view, LinearLayout.LayoutParams(-1, -2))
        }
        menuPanel.addView(settings, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val actions = listOf(
            ui.tile("Agora (Software)", P.GREEN) { showMenu(false); NativeDesk.openAgora(this) },
            ui.tile("Restart desktop", P.YELLOW) {
                android.app.AlertDialog.Builder(this)
                    .setTitle("Restart the desktop?")
                    .setMessage("Unsaved work in desktop apps will be lost.")
                    .setPositiveButton("Restart Desktop") { _, _ ->
                        showMenu(false)
                        NativeDesk.restart(this, "Restart Desktop in the touchpad screen's menu")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            },
        )
        menuPanel.addView(ui.row(6) { actions.forEach { addView(ui.weight(it)) } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        // Debug Mode (DD Home › Settings): Save log and the log collection tiles.
        if (Prefs.debugMode(this)) {
            val debug = NativeDesk.debugTiles(this, ui) { showMenu(false) }
            menuPanel.addView(ui.row(6) { debug.forEach { addView(ui.weight(it)) } },
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
    }

    override fun onResume() {
        super.onResume()
        wake() // back from a phone app or the screen coming on: lit, countdown fresh
    }

    override fun onPause() {
        idle.removeCallbacks(goBlack)
        super.onPause()
    }

    /** The app drawer over the touchpad, or the touchpad again. */
    fun showDrawer(show: Boolean) {
        val d = drawer ?: return
        if (show == drawerOpen) return
        d.view.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
        if (show) { releaseMouse(); d.show() } else captureMouse()
    }

    // A USB or Bluetooth mouse while this screen has the focus (it takes it
    // whenever the phone is touched) moves the desktop's pointer on the
    // monitor too: captured here, Android's cursor never shows on either
    // screen, so it can't reach the monitor's edges and reveal Android's
    // taskbar there (MonitorGuard). The app drawer lets it go, for its search box.
    private fun captureMouse() {
        if (drawerOpen || menuOpen || !hasWindowFocus() || pad.hasPointerCapture() || NativeDesk.surfaceW <= 0f) return
        pad.setOnCapturedPointerListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_SCROLL)
                NativeDesk.nativeScroll(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120f,
                    -e.getAxisValue(MotionEvent.AXIS_VSCROLL) * 120f, true)
            else touchpad.captured(e, NativeDesk.surfaceW, NativeDesk.surfaceH)
            true
        }
        pad.requestFocus()
        pad.requestPointerCapture()
    }

    private fun releaseMouse() {
        if (pad.hasPointerCapture()) pad.releasePointerCapture()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) captureMouse() else NativeDesk.releaseKeys()
        if (hasFocus && NativeDesk.running) SharedClipboard.focused()
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        // A mouse that isn't captured yet (it was plugged in after the focus came here).
        if (e.isFromSource(InputDevice.SOURCE_MOUSE) && !drawerOpen && !menuOpen) { captureMouse(); return true }
        return super.onGenericMotionEvent(e)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (drawerOpen || menuOpen) return false
        if (NativeDesk.surfaceW <= 0f) return false
        touchpad.wheel = Prefs.scrollWheel(this)
        touchpad.enhanced = Gestures.switch(Gestures.ENHANCED_TOUCHPAD)
        touchpad.onTouch(e, NativeDesk.surfaceW, NativeDesk.surfaceH)
        return true
    }

    override fun onKeyDown(keyCode: Int, e: KeyEvent): Boolean {
        // Back closes the app drawer, or else is the desktop's Escape (as on
        // the phone's own desktop: edit mode, popups, dialogs).
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.repeatCount == 0) {
                if (menuOpen) showMenu(false)
                else if (drawerOpen) drawer?.close()
                else if (NativeDesk.running) NativeDesk.nativeAction(NativeDesk.ACTION_BACK)
            }
            return true
        }
        // Typing in the drawer's search box stays there.
        if (drawerOpen || menuOpen) return super.onKeyDown(keyCode, e)
        if (VolumeKeys.onKeyDown(this, keyCode, e)) return true
        if (!KeyEvent.isModifierKey(keyCode)) DeskInput.interrupted(click = false) // a real keyboard's key
        NativeDesk.physicalKey(keyCode, e, true)
        return true
    }

    override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return true
        if (drawerOpen || menuOpen) return super.onKeyUp(keyCode, e)
        if (VolumeKeys.isVolumeKey(keyCode)) return true
        NativeDesk.physicalKey(keyCode, e, false)
        return true
    }

    fun toggleKeyboard() =
        softKeyboard(pad.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) != true)

    fun softKeyboard(show: Boolean) {
        val imm = getSystemService(android.view.inputmethod.InputMethodManager::class.java)
        if (show) {
            pad.requestFocus()
            imm.showSoftInput(pad, 0)
        } else {
            imm.hideSoftInputFromWindow(pad.windowToken, 0)
        }
    }

    override fun onDestroy() {
        idle.removeCallbacks(goBlack)
        idle.removeCallbacks(releaseHeld)
        held.forEach { it.recycle() }; held.clear()
        displays.unregisterDisplayListener(listener)
        if (drawerOpen) drawer?.close()
        if (NativeDesk.touchpad?.get() === this) NativeDesk.touchpad = null
        super.onDestroy()
    }
}

/**
 * Direct touch: the screen works like a phone's, on the desktop's mouse. A tap
 * clicks where it lands; a slide scrolls what's under the finger (the content
 * follows it, as wheel steps or smoothly, per Scroll behavior); touch and
 * hold, then lift, is the right button; touch and hold, then move, drags with
 * the left button (selecting text, moving windows and files). A two-finger tap
 * is the right button too.
 */
/**
 * Direct touch: the phone's fingers go to KDE as a touchscreen's (Wayland
 * touch events through KWin), not as a mouse. KWin and the apps do what they
 * do with a touchscreen on a Linux tablet: lists and pages follow the finger
 * 1:1 and keep going with a flick, two fingers pinch to zoom, title bars and
 * panels take taps and drags. Qt Widgets lists get a flick scroller too
 * (patches/plasma-integration).
 *
 * One thing stays from the mouse: most desktop apps have no long-press menu,
 * so touch and hold (still) hands the touch back from the apps and right-
 * clicks where the finger is on lift; moving after the hold drags with the
 * left button (files, text selection), as before.
 */
class NativeTouch(private val view: android.view.View) {
    private enum class State { IDLE, TOUCH, HOLD, DRAG }
    private var state = State.IDLE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    // Where each finger was last sent, by Android's pointer id.
    private val sent = HashMap<Int, Pair<Float, Float>>()
    private val handler = Handler(Looper.getMainLooper())
    private val slop = view.context.resources.displayMetrics.density * 10f

    private val longPress = Runnable {
        if (state == State.TOUCH && sent.size == 1) {
            // The apps let go of this touch (wl_touch.cancel) before it turns into a mouse.
            NativeDesk.nativeTouch(NativeDesk.TOUCH_CANCEL, 0, 0f, 0f)
            sent.clear()
            state = State.HOLD
            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }
    }

    /** The touch mode changed: fingers lifted, a hold's drag let go. */
    fun release() {
        handler.removeCallbacks(longPress)
        if (state == State.DRAG) NativeDesk.nativePointer(lastX, lastY, 0)
        if (sent.isNotEmpty()) NativeDesk.nativeTouch(NativeDesk.TOUCH_CANCEL, 0, 0f, 0f)
        sent.clear()
        state = State.IDLE
    }

    fun onTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(longPress)
                if (sent.isNotEmpty()) NativeDesk.nativeTouch(NativeDesk.TOUCH_CANCEL, 0, 0f, 0f) // a lost lift
                sent.clear()
                state = State.TOUCH
                downX = e.x; downY = e.y
                // A tap may move a text field's cursor: the phone keyboard's word ends first.
                DeskInput.interrupted()
                down(e, 0)
                handler.postDelayed(longPress, LONG_PRESS_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(longPress)
                if (state == State.TOUCH) down(e, e.actionIndex)
            }
            MotionEvent.ACTION_MOVE -> when (state) {
                State.TOUCH -> {
                    if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) handler.removeCallbacks(longPress)
                    var any = false
                    for (i in 0 until e.pointerCount) {
                        val id = e.getPointerId(i)
                        val was = sent[id] ?: continue
                        val x = e.getX(i); val y = e.getY(i)
                        if (was.first == x && was.second == y) continue
                        sent[id] = x to y
                        NativeDesk.nativeTouch(NativeDesk.TOUCH_MOTION, id, x, y)
                        any = true
                    }
                    if (any) NativeDesk.nativeTouch(NativeDesk.TOUCH_FRAME, 0, 0f, 0f)
                }
                State.HOLD -> if (abs(e.x - downX) > slop || abs(e.y - downY) > slop) {
                    state = State.DRAG
                    NativeDesk.nativePointer(downX, downY, 1)
                    NativeDesk.nativePointer(e.x, e.y, 1)
                }
                State.DRAG -> NativeDesk.nativePointer(e.x, e.y, 1)
                else -> {}
            }
            MotionEvent.ACTION_POINTER_UP -> if (state == State.TOUCH) up(e.getPointerId(e.actionIndex))
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                when (state) {
                    State.TOUCH -> up(e.getPointerId(e.actionIndex))
                    State.HOLD -> { NativeDesk.nativePointer(downX, downY, 2); NativeDesk.nativePointer(downX, downY, 0) }
                    State.DRAG -> NativeDesk.nativePointer(e.x, e.y, 0)
                    else -> {}
                }
                if (sent.isNotEmpty()) NativeDesk.nativeTouch(NativeDesk.TOUCH_CANCEL, 0, 0f, 0f)
                sent.clear()
                state = State.IDLE
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                if (state == State.DRAG) NativeDesk.nativePointer(lastX, lastY, 0)
                if (sent.isNotEmpty()) NativeDesk.nativeTouch(NativeDesk.TOUCH_CANCEL, 0, 0f, 0f)
                sent.clear()
                state = State.IDLE
            }
        }
        lastX = e.x; lastY = e.y
    }

    private fun down(e: MotionEvent, i: Int) {
        val id = e.getPointerId(i)
        val x = e.getX(i); val y = e.getY(i)
        sent[id] = x to y
        NativeDesk.nativeTouch(NativeDesk.TOUCH_DOWN, id, x, y)
        NativeDesk.nativeTouch(NativeDesk.TOUCH_FRAME, 0, 0f, 0f)
    }

    private fun up(id: Int) {
        if (sent.remove(id) == null) return
        NativeDesk.nativeTouch(NativeDesk.TOUCH_UP, id, 0f, 0f)
        NativeDesk.nativeTouch(NativeDesk.TOUCH_FRAME, 0, 0f, 0f)
    }

    companion object {
        const val LONG_PRESS_MS = 500L
    }
}

/** The gesture actions the desktop itself does, the same on the phone's screen and its touchpad screen. */
/** Move/Resize window armed: what the next drag does. */
fun windowDragToast(c: android.content.Context, button: Int) {
    android.widget.Toast.makeText(c, if (button == 1) "Drag a window to move it"
        else "Drag near a window's corner or edge to resize it", android.widget.Toast.LENGTH_SHORT).show()
}

/**
 * Move/Resize window in Direct touch: the next one-finger drag is a mouse
 * drag with Meta held, KWin's window actions modifier: the left button
 * moves the window under the finger, the right one resizes it from the
 * corner or edge nearest to where the drag starts. Unused for WINDOW_DRAG_MS,
 * it's let go. (Touchpad mode: Touchpad.armWindowDrag.)
 */
class WindowDrag {
    private var armed = 0
    private var armedAt = 0L
    private var held = 0

    fun arm(button: Int) { armed = button; armedAt = android.os.SystemClock.uptimeMillis() }

    /** The touch mode changed mid-drag: the button and Meta let go. */
    fun release() {
        armed = 0
        if (held == 0) return
        held = 0
        NativeDesk.nativePointer(NativeDesk.cursorX.coerceAtLeast(0f), NativeDesk.cursorY.coerceAtLeast(0f), 0)
        NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, false)
    }

    /** True while this touch is the window drag (the desktop doesn't get it as touches). */
    fun onTouch(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            if (armed == 0 || e.eventTime - armedAt > WINDOW_DRAG_MS) { armed = 0; return false }
            held = armed; armed = 0
            NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, true)
            NativeDesk.nativePointer(e.x, e.y, 0)
            NativeDesk.nativePointer(e.x, e.y, held)
            return true
        }
        if (held == 0) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> NativeDesk.nativePointer(e.x, e.y, held)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                NativeDesk.nativePointer(e.x, e.y, 0)
                NativeDesk.nativeKey(KeyEvent.KEYCODE_META_LEFT, 0, false)
                held = 0
            }
        }
        return true
    }
}

fun desktopGesture(action: String) {
    when (action) {
        Gestures.START_MENU -> NativeDesk.nativeAction(NativeDesk.ACTION_LAUNCHER)
        Gestures.OVERVIEW -> NativeDesk.nativeAction(NativeDesk.ACTION_OVERVIEW)
        Gestures.SHOW_DESKTOP -> NativeDesk.nativeAction(NativeDesk.ACTION_SHOW_DESKTOP)
        Gestures.MINIMIZE_ALL -> NativeDesk.nativeAction(NativeDesk.ACTION_MINIMIZE_ALL)
        Gestures.BACK -> NativeDesk.nativeAction(NativeDesk.ACTION_BACK)
        Gestures.MAXIMIZE -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_MAXIMIZE)
        Gestures.MINIMIZE -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_MINIMIZE)
        Gestures.SNAP_LEFT -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_TILE_LEFT)
        Gestures.SNAP_RIGHT -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_TILE_RIGHT)
        Gestures.SNAP_TOP -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_TILE_TOP)
        Gestures.SNAP_BOTTOM -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_TILE_BOTTOM)
        Gestures.FULLSCREEN -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_FULLSCREEN)
        Gestures.CLOSE_WINDOW -> NativeDesk.nativeAction(NativeDesk.ACTION_WINDOW_CLOSE)
        Gestures.SWITCH_WINDOW -> {
            // Alt+Tab, let go at once: KWin goes to the window used before.
            NativeDesk.nativeKey(KeyEvent.KEYCODE_ALT_LEFT, 0, true)
            NativeDesk.nativeKey(KeyEvent.KEYCODE_TAB, 0, true)
            NativeDesk.nativeKey(KeyEvent.KEYCODE_TAB, 0, false)
            NativeDesk.nativeKey(KeyEvent.KEYCODE_ALT_LEFT, 0, false)
        }
    }
}

/** The phone-as-touchpad screen's touch area: a faint grid, a purple glow, a border with a cut corner. */
class TouchpadArea(c: android.content.Context) : android.view.View(c) {
    private val d = c.resources.displayMetrics.density
    private val grid = android.graphics.Paint().apply { color = 0x14FFFFFF; strokeWidth = d }
    private val glow = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val border = io.deskdroid.app.ui.ChamferDrawable(18 * d, fill = 0xFF0B0B14.toInt(),
        stroke = io.deskdroid.app.ui.Party.BORDER, strokeWidth = d, cutTopLeft = false)

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        border.setBounds(0, 0, width, height)
        border.draw(canvas)
        canvas.save()
        canvas.clipRect(d, d, w - d, h - d)
        glow.shader = android.graphics.RadialGradient(w / 2, h / 2, maxOf(w, h) * 0.55f,
            intArrayOf(0x558B5CFF, 0x008B5CFF), null, android.graphics.Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, glow)
        val step = 24 * d
        var x = step
        while (x < w) { canvas.drawLine(x, 0f, x, h, grid); x += step }
        var y = step
        while (y < h) { canvas.drawLine(0f, y, w, y, grid); y += step }
        canvas.restore()
    }
}
