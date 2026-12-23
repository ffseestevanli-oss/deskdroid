package io.deskdroid.app

import java.io.InputStream
import java.io.OutputStream

/**
 * Which DeskDroid this is: mainline (io.deskdroid.app) or DeskDroid Debug
 * (io.deskdroid.dbg, built with -PdeskdroidEdition=debug), the side-by-side
 * app for work on the next Plasma (app/build.gradle.kts).
 *
 * Android keeps each app's files to itself, so Debug never sees mainline's
 * desktop. What Debug changes beyond its ID: it isn't offered as the home app,
 * its desktop folder stays its own instead of the phone's shared Desktop, and
 * store packages built for mainline's folder are pointed at its own.
 */
object Edition {
    val debug: Boolean = BuildConfig.EDITION == "debug"

    /** The compositor's socket in the abstract namespace all apps share (native/nativedesk/protocol.h). */
    val ndeskSocket: String = if (debug) "deskdroid-dbg-nativedesk" else "deskdroid-nativedesk"

    /** The accessibility service's name in Android's lists (power_menu_service_label). */
    val helperName: String = if (debug) "DeskDroid Debug desktop helper" else "DeskDroid desktop helper"

    /** Mainline's and this app's files folder as prebuilt programs name them; the IDs have the same length. */
    private val mainline = "/io.deskdroid.app/files".toByteArray()
    private val own = "/${BuildConfig.APPLICATION_ID}/files".toByteArray()

    /**
     * Copies a store package's file, with mainline's files folder replaced by
     * this app's (Firefox, Wine and the like have it built in). Same length,
     * so offsets in programs and libraries stay as they are. Mainline copies as is.
     */
    fun copyRelocated(input: InputStream, out: OutputStream) {
        if (!debug || mainline.contentEquals(own)) { input.copyTo(out); return }
        val m = mainline.size
        check(own.size == m)
        val buf = ByteArray((1 shl 16) + m)
        var len = 0
        while (true) {
            val n = input.read(buf, len, buf.size - len)
            if (n < 0) break
            len += n
            var i = 0
            while (i <= len - m) {
                if (buf[i] == mainline[0] && matchesAt(buf, i)) { System.arraycopy(own, 0, buf, i, m); i += m } else i++
            }
            // The last m-1 bytes wait for the next read: a match may straddle it.
            val emit = maxOf(0, len - (m - 1))
            out.write(buf, 0, emit)
            System.arraycopy(buf, emit, buf, 0, len - emit)
            len -= emit
        }
        out.write(buf, 0, len)
    }

    private fun matchesAt(buf: ByteArray, at: Int): Boolean {
        for (k in mainline.indices) if (buf[at + k] != mainline[k]) return false
        return true
    }
}
