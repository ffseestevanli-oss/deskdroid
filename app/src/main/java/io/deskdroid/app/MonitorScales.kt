package io.deskdroid.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import org.json.JSONObject
import java.io.File

/**
 * Each monitor's desktop scale, remembered by the monitor's EDID identity.
 * Android doesn't hand apps the raw EDID; Display.getDeviceProductInfo()
 * (Android 12+) gives the fields it read from it: manufacturer PNP id, product
 * code, model year or manufacture date, and the monitor's name. Older Android,
 * or a monitor with no EDID, falls back to its name and resolution.
 *
 * files/monitor-scales.json, one entry per monitor seen:
 *   {"GSM:30454:2021": {"name": "LG ULTRAGEAR", "pnp": "GSM", "product": "30454", "year": 2021,
 *                       "width": 2560, "height": 1440, "scale": 1.5, "user": true, "last_seen": 1763478000000}}
 * "user" is true once the scale was picked (DD menu, Scale button, Display
 * Settings); a picked scale is always used again. Otherwise the monitor gets
 * the default for its resolution: 1080p 100%, 1440p 150%, 4K 200%.
 */
object MonitorScales {
    const val FILE = "monitor-scales.json"

    data class Monitor(val key: String, val name: String, val pnp: String, val product: String, val year: Int,
                       val width: Int, val height: Int)

    private fun file(c: Context) = File(c.filesDir, FILE)

    @Synchronized private fun load(c: Context): JSONObject =
        runCatching { JSONObject(file(c).readText()) }.getOrDefault(JSONObject())

    @Synchronized private fun save(c: Context, o: JSONObject) {
        val f = file(c)
        val tmp = File(f.parentFile, ".$FILE.tmp")
        tmp.writeText(o.toString(2))
        if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
    }

    /** The monitor the desktop is on (the first display other than the phone's), or null. */
    fun current(c: Context): Monitor? {
        val d = c.getSystemService(DisplayManager::class.java)?.displays
            ?.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY } ?: return null
        val mode = d.mode
        val w = maxOf(mode.physicalWidth, mode.physicalHeight)
        val h = minOf(mode.physicalWidth, mode.physicalHeight)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) d.deviceProductInfo else null
        if (info != null) {
            val pnp = info.manufacturerPnpId ?: ""
            val product = info.productId ?: ""
            val year = info.modelYear.takeIf { it > 0 } ?: info.manufactureDate?.year ?: -1
            val name = info.name ?: d.name
            if (pnp.isNotEmpty() || product.isNotEmpty())
                return Monitor("$pnp:$product:$year", name, pnp, product, year, w, h)
        }
        return Monitor("name:${d.name}:${w}x$h", d.name, "", "", -1, w, h)
    }

    /** The default for a resolution, by its short side: 1080p 100%, 1440p 150%, 4K (2160p) and up 200%. */
    fun defaultScale(m: Monitor?): Float = when {
        m == null -> 1f
        m.height >= 2160 -> 2f
        m.height >= 1440 -> 1.5f
        else -> 1f
    }

    /** The scale for the monitor just connected: the one picked for it before, else its default. Recorded as seen. */
    fun scaleFor(c: Context, m: Monitor?): Float {
        if (m == null) return 1f
        val all = load(c)
        val e = all.optJSONObject(m.key)
        val scale = if (e != null && e.optBoolean("user") && e.optDouble("scale", 0.0) > 0) e.getDouble("scale").toFloat()
            else defaultScale(m)
        record(c, all, m, scale, e?.optBoolean("user") ?: false)
        AppLog.i("Monitor ${m.name} (${m.key}, ${m.width}x${m.height}): scale ${NativeDesk.scaleText(scale)}" +
            if (e?.optBoolean("user") == true) " (your choice)" else " (default)")
        return scale
    }

    /** The user picked [scale] for the monitor in use: remembered and used each time it connects. */
    fun remember(c: Context, scale: Float) {
        val m = current(c) ?: return
        record(c, load(c), m, scale, true)
    }

    private fun record(c: Context, all: JSONObject, m: Monitor, scale: Float, user: Boolean) {
        all.put(m.key, JSONObject()
            .put("name", m.name).put("pnp", m.pnp).put("product", m.product).put("year", m.year)
            .put("width", m.width).put("height", m.height)
            .put("scale", scale.toDouble()).put("user", user)
            .put("last_seen", System.currentTimeMillis()))
        runCatching { save(c, all) }.onFailure { AppLog.i("Monitor scales: couldn't save: $it") }
    }

    fun count(c: Context) = load(c).length()

    /** Display Settings › Reset all scaling: every monitor forgotten. */
    fun forgetAll(c: Context) {
        file(c).delete()
    }
}
