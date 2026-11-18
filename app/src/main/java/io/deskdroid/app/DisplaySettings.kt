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
 *   AutoScale     what automatic works out to on this phone (read only)
 *   OnMonitor     whether the desktop is on a monitor now (read only)
 * [Graphics] (backend, Legacy) is the GPU code's to read.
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
                "AutoScale" to num(NativeDesk.autoPhoneScale(c)),
                "OnMonitor" to NativeDesk.onMonitor.toString(),
            ))
        }.onFailure { AppLog.i("Display Settings: couldn't write deskdroidrc: $it") }
    }

    /** Publishes, then applies the page's changes as they're saved (once per process). */
    @Synchronized fun start(c: Context) {
        val app = c.applicationContext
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

    private fun apply(c: Context) {
        val d = DeskdroidRc.read(c)[GROUP] ?: return
        val phone = d["PhoneScale"]?.toFloatOrNull()?.takeIf { it == 0f || it in 0.5f..4f }
        val monitor = d["MonitorScale"]?.toFloatOrNull()?.takeIf { it in 0.5f..4f }
        var changed = false
        if (phone != null && phone != Prefs.nativeScale(c)) {
            Prefs.setNativeScale(c, phone)
            AppLog.i("Display Settings: phone scale ${if (phone == 0f) "automatic" else NativeDesk.scaleText(phone)}")
            changed = true
        }
        if (monitor != null && monitor != Prefs.externalScale(c)) {
            Prefs.setExternalScale(c, monitor)
            AppLog.i("Display Settings: monitor scale ${NativeDesk.scaleText(monitor)}")
            changed = true
        }
        if (changed && NativeDesk.running) NativeDesk.nativeSetScale(NativeDesk.desktopScale(c))
    }
}
