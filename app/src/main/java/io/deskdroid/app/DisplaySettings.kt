package io.deskdroid.app

import android.content.Context
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.util.Locale

/**
 * System Settings › Display Settings (native/plasma/displaysettings): the
 * page's Scaling saves deskdroidrc [Display], watched here and applied at
 * once, the same as the DD menu's Scale buttons. The app writes the scales in
 * use back, so the page always opens on what the desktop shows:
 *   PhoneScale    the phone's scale, 0 = automatic (Prefs.nativeScale)
 *   MonitorScale  a monitor's own scale (Prefs.externalScale)
 *   AspectRatio   the phone screen's forced aspect ratio, native or 16:9 and
 *                 the rest of Prefs.ASPECT_RATIOS (Prefs.aspectRatio)
 *   AutoScale     what automatic works out to on this phone (read only)
 *   OnMonitor     whether the desktop is on a monitor now (read only)
 *   MonitorName   the monitor in use or last used (read only)
 *   RememberedMonitors  how many monitors have a remembered scale (read only)
 *   ResetScaling  the page's Reset all scaling: a new value (a time) asks the
 *                 app to forget every monitor's scale and put the phone back to automatic
 * [Graphics] (backend, Legacy) is the GPU code's to read.
 *
 * The page applies a scale the moment it's picked, as an open request
 * (deskdroid:scale:phone:<s>, deskdroid:scale:monitor:<s>, deskdroid:scale:reset,
 * deskdroid:scale:aspect:<ratio>,
 * the same channel as android-open), handled by request() with the DD menu's
 * own setters. Watching deskdroidrc stays as a second way in: build 1153's
 * log showed no change from the page ever reaching the app through it.
 */
object DisplaySettings {
    private const val GROUP = "Display"
    private var watcher: FileObserver? = null

    private fun num(f: Float) = String.format(Locale.ROOT, "%.2f", f).trimEnd('0').trimEnd('.')

    /** Writes the scales in use for the page to show. */
    fun publish(c: Context) {
        runCatching {
            DeskdroidRc.set(c, GROUP, linkedMapOf(
                "PhoneScale" to num(Prefs.nativeScale(c)),
                "MonitorScale" to num(Prefs.externalScale(c).takeIf { it > 0f } ?: 1f),
                "AspectRatio" to Prefs.aspectRatio(c),
                "AutoScale" to num(NativeDesk.autoPhoneScale(c)),
                "OnMonitor" to NativeDesk.onMonitor.toString(),
                "MonitorName" to (MonitorScales.current(c)?.name ?: "").replace('\n', ' '),
                "RememberedMonitors" to MonitorScales.count(c).toString(),
            ))
        }.onFailure { AppLog.i("Display Settings: couldn't write deskdroidrc: $it") }
    }

    /** Reset all scaling: every monitor forgotten, the phone back to automatic, the monitor in use to its default. */
    private fun resetAll(c: Context) {
        MonitorScales.forgetAll(c)
        Prefs.setNativeScale(c, 0f)
        Prefs.setExternalScale(c, if (NativeDesk.onMonitor) MonitorScales.scaleFor(c, MonitorScales.current(c)) else 1f)
        AppLog.i("Display Settings: all scaling reset")
        if (NativeDesk.running) NativeDesk.nativeSetScale(NativeDesk.desktopScale(c))
        publish(c)
    }

    /** Publishes, then applies the page's changes as they're saved (once per process). */
    @Synchronized fun start(c: Context) {
        val app = c.applicationContext
        if (resetSeen == null) resetSeen = DeskdroidRc.get(app, GROUP, "ResetScaling") ?: ""
        publish(app)
        if (watcher != null) return
        val dir = DeskdroidRc.file(app).parentFile!!.apply { mkdirs() }
        // KConfig saves with a rename (QSaveFile): MOVED_TO.
        watcher = object : FileObserver(dir, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path != DeskdroidRc.NAME) return
                Handler(Looper.getMainLooper()).post { apply(app) }
            }
        }.also { it.startWatching() }
    }

    private var resetSeen: String? = null

    /** An open request from the page: phone:<s>, monitor:<s>, aspect:<ratio> or reset. On the main thread. */
    fun request(c: Context, what: String) {
        when {
            what == "reset" -> resetAll(c)
            what.startsWith("phone:") -> setPhone(c, what.removePrefix("phone:").toFloatOrNull())
            what.startsWith("monitor:") -> setMonitor(c, what.removePrefix("monitor:").toFloatOrNull())
            what.startsWith("aspect:") -> NativeDesk.setAspectRatio(c, what.removePrefix("aspect:"))
            else -> AppLog.i("Display Settings: unknown request $what")
        }
    }

    /** The phone's scale, as the DD menu sets it; false if it's the one in use or not a scale. */
    private fun setPhone(c: Context, s: Float?): Boolean {
        val phone = s?.takeIf { it == 0f || it in 0.5f..4f } ?: return false
        if (phone == Prefs.nativeScale(c)) return false
        AppLog.i("Display Settings: phone scale ${if (phone == 0f) "automatic" else NativeDesk.scaleText(phone)}")
        NativeDesk.setPhoneScale(c, phone)
        return true
    }

    /** The monitor's scale, as the DD menu sets it; false if it's the one in use or not a scale. */
    private fun setMonitor(c: Context, s: Float?): Boolean {
        val monitor = s?.takeIf { it in 0.5f..4f } ?: return false
        if (monitor == Prefs.externalScale(c)) return false
        AppLog.i("Display Settings: monitor scale ${NativeDesk.scaleText(monitor)}")
        NativeDesk.setExternalScale(c, monitor)
        return true
    }

    private fun apply(c: Context) {
        val d = DeskdroidRc.read(c)[GROUP] ?: return
        val reset = d["ResetScaling"]
        if (resetSeen == null) resetSeen = reset ?: "" // one from before this start isn't new
        if (reset != null && reset != resetSeen) {
            resetSeen = reset
            resetAll(c)
            return
        }
        setPhone(c, d["PhoneScale"]?.toFloatOrNull())
        setMonitor(c, d["MonitorScale"]?.toFloatOrNull())
        d["AspectRatio"]?.let { NativeDesk.setAspectRatio(c, it) }
    }
}
