package io.deskdroid.app

import android.content.Context
import java.io.File

/**
 * DeskDroid's two looks, picked on the welcome screen at first launch and
 * later in Settings: Party (DD Party Glass, colourful) and Sober (the same
 * glass, shapes and fonts in Graphite's greys with one steel-blue accent).
 * It sets the phone app's look (ui/Party.kt) and the desktop's
 * (NativeDesk.applyFlavor: colours, Plasma style, window borders, icons,
 * wallpaper and terminal colours), together.
 */
object Flavor {
    const val PARTY = "party"
    const val SOBER = "sober"

    @Volatile private var current: String? = null

    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Sober's look is on. Reads the saved choice the first time (any context will do). */
    val sober: Boolean
        get() = (current ?: appContext()?.let { load(it) } ?: PARTY) == SOBER

    fun load(c: Context): String =
        (prefs(c).getString("flavor", null) ?: PARTY).also { current = it; writeFile(c, it) }

    /** Picked on the welcome screen yet. Earlier builds' users never were: they keep Party. */
    fun chosen(c: Context) = prefs(c).contains("flavor")

    fun get(c: Context): String = current ?: load(c)

    fun set(c: Context, flavor: String) {
        prefs(c).edit().putString("flavor", flavor).commit()
        current = flavor
        chosenNow = true
        writeFile(c, flavor)
    }

    /** Set by the last set(): a preview that follows isn't put back. */
    @Volatile var chosenNow = false
        private set

    /** Shows a look in the app without saving it (the welcome screen's choices). */
    fun preview(flavor: String) { current = flavor; chosenNow = false }

    /** files/flavor, which the desktop's setup reads at its start. */
    private fun writeFile(c: Context, flavor: String) {
        try {
            val f = File(c.filesDir, "flavor")
            if (!f.exists() || f.readText() != flavor) f.writeText(flavor)
        } catch (e: Exception) { AppLog.i("Flavor file: $e") }
    }

    /** The app's context before any screen has passed one (overlays, services). */
    @android.annotation.SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun appContext(): Context? = try {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Context?
    } catch (e: Throwable) { null }
}
