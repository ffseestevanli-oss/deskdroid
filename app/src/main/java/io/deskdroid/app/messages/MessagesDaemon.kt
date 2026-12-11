package io.deskdroid.app.messages

import android.content.Context
import android.util.Log
import io.deskdroid.app.Paths
import java.io.File

/**
 * Starts ddmsgd (shipped in the APK as libddmsgd.so so it can be executed) once per app
 * process. It runs with this app's uid, which is what lets it into SmsBridge's socket.
 */
object MessagesDaemon {
    const val URL = "http://127.0.0.1:7342/"
    private var proc: Process? = null

    /** Returns the API token, or null if this build has no ddmsgd. */
    @Synchronized
    fun start(c: Context): String? {
        val paths = Paths(c)
        val exe = File(paths.nativeLibs, "libddmsgd.so")
        if (!exe.exists()) return null
        val data = File(c.filesDir, "messages").apply { mkdirs() }
        if (proc?.isAlive != true) {
            // The desktop session reads the token from /tmp/deskdroid inside the rootfs.
            val tokenOut = File(paths.runtime, "messages.token")
            proc = ProcessBuilder(exe.path, "-data", data.path, "-token-out", tokenOut.path)
                .redirectErrorStream(true)
                .redirectOutput(File(data, "ddmsgd.log"))
                .start()
            Log.i("MessagesDaemon", "started ddmsgd")
        }
        val token = File(data, "token")
        repeat(50) { if (token.length() >= 32) return token.readText().trim(); Thread.sleep(20) }
        return token.takeIf { it.exists() }?.readText()?.trim()
    }
}
