package io.deskdroid.app

import android.content.Context

/** Launcher preferences. */
object Prefs {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /**
     * Debug Mode (DD Home › Settings): the DD menu shows Save log and the log
     * collection tiles (DebugLogs). On by default while Steam and dd-hd are being debugged.
     */
    fun debugMode(c: Context) = prefs(c).getBoolean("debug_mode", true)
    fun setDebugMode(c: Context, on: Boolean) = prefs(c).edit().putBoolean("debug_mode", on).apply()
    /** The paths last pasted into More logs' dialog, one per line. */
    fun debugPaths(c: Context) = prefs(c).getString("debug_paths", "")!!
    fun setDebugPaths(c: Context, text: String) = prefs(c).edit().putString("debug_paths", text).apply()

    fun autoStart(c: Context) = prefs(c).getBoolean("auto_start", false)
    fun setAutoStart(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto_start", on).apply()

    /** "Lock my desktop": fingerprint/PIN in the app plus Plasma's lock screen at start. */
    fun lockDesktop(c: Context) = prefs(c).getBoolean("lock_desktop", false)
    fun setLockDesktop(c: Context, on: Boolean) = prefs(c).edit().putBoolean("lock_desktop", on).apply()

    /** "auto" picks from the GPU found on the device (GpuProfile). */
    fun gpuMode(c: Context) = prefs(c).getString("gpu_mode", "auto")!!.let { if (it == "virgl") "venus" else it }
    fun setGpuMode(c: Context, mode: String) = prefs(c).edit().putString("gpu_mode", mode).apply()

    /** Venus GPU memory sharing: "auto" (asks the driver), "dmabuf" or "ahb" (VenusServer). */
    fun venusMemory(c: Context) = prefs(c).getString("venus_memory", "auto")!!
    fun setVenusMemory(c: Context, m: String) = prefs(c).edit().putString("venus_memory", m).apply()

    /** In Venus mode, also put KWin (desktop effects) on the GPU. Off: KWin uses llvmpipe. */
    fun gpuDesktop(c: Context) = prefs(c).getBoolean("gpu_desktop", false)
    /** Flathub apps' OpenGL on Android's GLES through the virgl server (NativeDesk.startGpu). */
    fun linuxAppsGpu(c: Context) = prefs(c).getBoolean("linux_apps_gpu_virgl", true)
    fun setLinuxAppsGpu(c: Context, on: Boolean) = prefs(c).edit().putBoolean("linux_apps_gpu_virgl", on).apply()
    fun setGpuDesktop(c: Context, on: Boolean) = prefs(c).edit().putBoolean("gpu_desktop", on).apply()

    /** Plasma session: "x11" (default) or "wayland" (experimental: KWin nested in the X server, software rendering). */
    fun sessionType(c: Context) = prefs(c).getString("session_type", "x11")!!
    fun setSessionType(c: Context, type: String) = prefs(c).edit().putString("session_type", type).apply()

    /** touchpad (the screen moves a pointer) or direct (a phone's touch: tap clicks, slide scrolls, hold for the right button or to drag). */
    fun touchMode(c: Context) = prefs(c).getString("touch_mode", "touchpad")!!.let { if (it == "touch") "direct" else it }
    val TOUCH_MODES = listOf("touchpad", "direct")
    val TOUCH_MODE_LABELS = listOf("Touchpad", "Direct touch")
    fun setTouchMode(c: Context, mode: String) {
        prefs(c).edit().putString("touch_mode", mode).apply()
        writeTouchMode(c)
    }
    /** files/touch-mode ("touchpad" or "direct"): the system tray's touch mode item (org.deskdroid.touchmode) shows it. */
    fun writeTouchMode(c: Context) {
        try { java.io.File(c.filesDir, "touch-mode").writeText(touchMode(c)) } catch (e: Exception) { AppLog.i("Touch mode file: $e") }
    }

    /** Desktop scale: 1 = native pixels (default), 0 = from the display's density. */
    fun scale(c: Context) = prefs(c).getFloat("scale", 1f)
    fun setScale(c: Context, s: Float) = prefs(c).edit().putFloat("scale", s).apply()

    /** The native desktop's scale (KWin's output); 0 = from the display's density. */
    fun nativeScale(c: Context) = prefs(c).getFloat("native_scale", 0f)
    fun setNativeScale(c: Context, s: Float) = prefs(c).edit().putFloat("native_scale", s).apply()

    /**
     * The phone screen's forced aspect ratio (DD menu › Aspect ratio, System
     * Settings › Display Settings): "native" fills the screen; "16:9" and the
     * rest are the long side to the short, and the desktop is the biggest box
     * of that shape in the middle of the screen, black around it. It follows
     * the phone: 16:9 is 16 wide sideways and 9 wide upright. Not on a monitor.
     */
    fun aspectRatio(c: Context) = prefs(c).getString("aspect_ratio", "native")!!.takeIf { it in ASPECT_RATIOS } ?: "native"
    fun setAspectRatio(c: Context, r: String) = prefs(c).edit().putString("aspect_ratio", r).apply()
    val ASPECT_RATIOS = listOf("native", "1:1", "5:4", "4:3", "3:2", "16:10", "16:9", "18:9", "20:9", "21:9", "32:9")
    /** An aspect ratio's long and short sides, or null for native (or one not in the list). */
    fun aspectSides(r: String): Pair<Int, Int>? {
        if (r == "native") return null
        val (a, b) = r.split(':').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 } ?: return null
        return maxOf(a, b) to minOf(a, b)
    }
    fun aspectLabel(r: String) = if (r == "native") "Native" else r

    /** The native desktop's scale on a monitor, apart from the phone's; back to 1 (100%) each time a monitor connects. */
    fun externalScale(c: Context) = prefs(c).getFloat("external_scale", 1f)
    fun setExternalScale(c: Context, s: Float) = prefs(c).edit().putFloat("external_scale", s).apply()

    /** The phone's touchpad screen (desktop on a monitor) goes pure black after this many seconds without a touch; 0 = never. A tap wakes it. */
    fun touchpadBlackout(c: Context) = prefs(c).getInt("touchpad_blackout", 60)
    fun setTouchpadBlackout(c: Context, s: Int) = prefs(c).edit().putInt("touchpad_blackout", s).apply()
    val BLACKOUT_SECONDS = listOf(30, 60, 300, 0)
    val BLACKOUT_LABELS = listOf("30 s", "1 min", "5 min", "Never")

    /** Keep panels and maximized windows clear of the camera cutout and rounded corners. */
    fun dodgeCutouts(c: Context) = prefs(c).getBoolean("dodge_cutouts", true)
    fun setDodgeCutouts(c: Context, on: Boolean) = prefs(c).edit().putBoolean("dodge_cutouts", on).apply()

    /** The phone's keyboard opens by itself for a desktop text field (else only from the menu). */
    fun autoKeyboard(c: Context) = prefs(c).getBoolean("auto_keyboard", false)
    fun setAutoKeyboard(c: Context, on: Boolean) = prefs(c).edit().putBoolean("auto_keyboard", on).apply()

    /** The phone's keyboard types into desktop text fields with swipe typing, autocorrect and suggestions (else plain keys). */
    fun smartTyping(c: Context) = prefs(c).getBoolean("smart_typing", true)
    fun setSmartTyping(c: Context, on: Boolean) = prefs(c).edit().putBoolean("smart_typing", on).apply()

    /** The desktop winds down while the phone's screen is off (SleepMode), back to full power when it's on. */
    fun sleepSaver(c: Context) = prefs(c).getBoolean("sleep_saver", true)
    fun setSleepSaver(c: Context, on: Boolean) = prefs(c).edit().putBoolean("sleep_saver", on).apply()

    /** The desktop's power profile (PowerProfile): "powersave", "balanced" or "performance". */
    fun powerProfile(c: Context) = prefs(c).getString("power_profile", "balanced")!!
        .takeIf { it in PowerProfile.NAMES } ?: "balanced"
    fun setPowerProfile(c: Context, p: String) = prefs(c).edit().putString("power_profile", p).apply()

    /** Android's Battery Saver puts the desktop on Power Save too, whatever the profile. */
    fun followBatterySaver(c: Context) = prefs(c).getBoolean("power_follow_saver", true)
    fun setFollowBatterySaver(c: Context, on: Boolean) = prefs(c).edit().putBoolean("power_follow_saver", on).apply()

    /** The screen stays on while the desktop is showing. */
    fun keepAwake(c: Context) = prefs(c).getBoolean("keep_awake", false)
    fun setKeepAwake(c: Context, on: Boolean) = prefs(c).edit().putBoolean("keep_awake", on).apply()

    /** Android's status and navigation bars stay on screen over the phone's desktop (else full screen). */
    fun systemBars(c: Context) = prefs(c).getBoolean("system_bars", false)
    fun setSystemBars(c: Context, on: Boolean) = prefs(c).edit().putBoolean("system_bars", on).apply()

    /** Two-finger scrolling as a mouse wheel (vertical, by lines; default) or a touchpad's (any direction, smooth). */
    /** A real mouse is captured: the desktop gets its movement, Android's cursor hides. */
    fun mouseCapture(c: Context) = prefs(c).getBoolean("mouse_capture", true)
    /** The touchpad overlay in Touchpad mode (DD menu › Touchpad overlay, TouchpadOverlay.kt). */
    fun touchpadOverlay(c: Context) = prefs(c).getBoolean("touchpad_overlay", true)
    fun setTouchpadOverlay(c: Context, on: Boolean) = prefs(c).edit().putBoolean("touchpad_overlay", on).apply()
    /** Ctrl, Alt and Super toggles above the touchpad overlay (DD menu › Touchpad modifier keys). */
    fun touchpadMods(c: Context) = prefs(c).getBoolean("touchpad_mods", true)
    fun setTouchpadMods(c: Context, on: Boolean) = prefs(c).edit().putBoolean("touchpad_mods", on).apply()
    /** The touchpad overlay's opacity in percent (DD menu › Touchpad overlay › Opacity). */
    fun touchpadOpacity(c: Context) = prefs(c).getInt("touchpad_opacity", 100)
    fun setTouchpadOpacity(c: Context, p: Int) = prefs(c).edit().putInt("touchpad_opacity", p).apply()
    val TOUCHPAD_OPACITIES = listOf(100, 75, 50, 25)
    fun setMouseCapture(c: Context, on: Boolean) = prefs(c).edit().putBoolean("mouse_capture", on).apply()

    /** While the desktop is on a monitor, Android's desktop mode and DeX are kept off it (MonitorGuard, the desktop helper). */
    fun monitorGuard(c: Context) = prefs(c).getBoolean("monitor_guard", true)
    fun setMonitorGuard(c: Context, on: Boolean) = prefs(c).edit().putBoolean("monitor_guard", on).apply()

    fun scrollWheel(c: Context) = prefs(c).getBoolean("scroll_wheel", true)
    fun setScrollWheel(c: Context, on: Boolean) = prefs(c).edit().putBoolean("scroll_wheel", on).apply()

    /** The DD menu's dock: up to 10 phone apps, as flattened component names. */
    fun dockApps(c: Context): List<String> =
        prefs(c).getString("dock_apps", "")!!.split('\n').filter { it.isNotBlank() }
    fun setDockApps(c: Context, apps: List<String>) =
        prefs(c).edit().putString("dock_apps", apps.take(10).joinToString("\n")).apply()

    fun askedNotifications(c: Context) = prefs(c).getBoolean("asked_notifications", false)
    fun setAskedNotifications(c: Context) = prefs(c).edit().putBoolean("asked_notifications", true).apply()
    fun setupDone(c: Context) = prefs(c).getBoolean("setup_done", false)
    fun setSetupDone(c: Context, on: Boolean) = prefs(c).edit().putBoolean("setup_done", on).apply()

    /** Edition picked on the install screen; the download resumes with it. */
    fun pendingEdition(c: Context) = prefs(c).getString("pending_edition", null)
    fun setPendingEdition(c: Context, e: String?) = prefs(c).edit().putString("pending_edition", e).apply()
}
