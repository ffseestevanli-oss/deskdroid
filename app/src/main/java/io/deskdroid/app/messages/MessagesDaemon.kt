package io.deskdroid.app.messages

import android.content.Context
import android.util.Log
import io.deskdroid.app.Paths
import kotlin.concurrent.thread
import java.io.File

/**
 * Starts ddmsgd (shipped in the APK as libddmsgd.so so it can be executed) once per app
 * process. It runs with this app's uid, which is what lets it into SmsBridge's socket.
 */
object MessagesDaemon {
    /** For the desktop's start: the service and the SMS bridge, off the main thread. */
    fun startInBackground(c: Context) {
        val app = c.applicationContext
        thread(name = "messages-start", isDaemon = true) {
            try { SmsBridge.start(app); start(app) } catch (e: Exception) { Log.w("MessagesDaemon", "start", e) }
        }
    }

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
            // The native desktop's home is filesDir: Etherium's profile (for Google pairing)
            // is under it, and desktop programs find the token at ~/messages/token.
            // If an earlier ddmsgd still holds the port, this one exits and that one serves.
            proc = ProcessBuilder(exe.path, "-data", data.path, "-home", c.filesDir.path)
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
