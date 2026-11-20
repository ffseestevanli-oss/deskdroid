package io.deskdroid.app

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The desktop's sound server from the app's side: running its tools
 * (libdd_sound.so pactl / pw-metadata ...) and which processes are playing
 * sound right now.
 *
 * Power saving must never hold back a process that is playing: players keep
 * only a few tens of milliseconds queued (Qt's FFmpeg player 22–64 ms, in a
 * 110 ms buffer), so a pause by the CPU cap or a late wakeup at background
 * priority is heard as a skip. PowerProfile.Throttle and SleepMode.renice
 * leave these processes, and their child processes (a browser's content
 * processes decode what its parent plays), alone.
 */
object SoundStreams {
    @Volatile private var app: Context? = null
    private var playing = emptySet<Int>()
    private var checkedAt = 0L
    private const val FRESH_MS = 5_000L

    fun init(c: Context) { app = c.applicationContext }

    /** Runs a sound tool; its exit code and output, or null when the sound server isn't up. */
    fun run(c: Context, vararg args: String, timeoutSec: Long = 5): Pair<Int, String>? {
        val script = File(c.applicationInfo.nativeLibraryDir, "libdd_sound.so")
        val runtime = File(c.cacheDir, "runtime")
        if (!script.exists() || !File(runtime, "pipewire-0").exists()) return null
        val p = ProcessBuilder(listOf("/system/bin/sh", script.path) + args).redirectErrorStream(true).also { pb ->
            pb.environment().apply {
                remove("LD_PRELOAD")
                put("DESKDROID_FILES", c.filesDir.path)
                put("HOME", File(c.filesDir, "home").path)
                put("XDG_RUNTIME_DIR", runtime.path)
                put("PIPEWIRE_RUNTIME_DIR", runtime.path)
                DdmaskModule.dir(c.filesDir)?.let { put("DDMASK_MODULE", it.path) }
            }
        }.start()
        // Read while it runs, so a long listing can't fill the pipe and stall it.
        val out = StringBuilder()
        val reader = Thread { try { out.append(p.inputStream.bufferedReader().readText()) } catch (_: Exception) {} }
        reader.start()
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroy(); return -1 to "" }
        reader.join(500)
        return p.exitValue() to out.toString().trim()
    }

    /** Process ids with a sound stream playing (not paused), at most [FRESH_MS] old. */
    @Synchronized fun playingPids(): Set<Int> {
        val now = System.currentTimeMillis()
        if (now - checkedAt < FRESH_MS) return playing
        checkedAt = now
        val c = app ?: return playing
        val (code, out) = try { run(c, "pactl", "list", "sink-inputs", timeoutSec = 2) } catch (e: Exception) { null } ?: return playing
        if (code != 0) return playing
        val pids = HashSet<Int>()
        for (block in out.split(Regex("(?m)^Sink Input #"))) {
            if (Regex("(?m)^\\s*Corked:\\s*yes").containsMatchIn(block)) continue
            Regex("application\\.process\\.id = \"(\\d+)\"").find(block)?.groupValues?.get(1)?.toIntOrNull()?.let(pids::add)
        }
        playing = pids
        return pids
    }

    /** [pid] plays sound, or its parent does. */
    fun isPlaying(pid: Int): Boolean {
        val p = playingPids()
        if (p.isEmpty()) return false
        return pid in p || parent(pid) in p
    }

    private fun parent(pid: Int): Int = try {
        val stat = File("/proc/$pid/stat").readText()
        stat.substring(stat.lastIndexOf(')') + 2).split(' ')[1].toInt()
    } catch (e: Exception) { -1 }

    /** The sound server and the effects that run in its cycle: never slowed. */
    val SOUND_PROCESSES = listOf("pipewire", "wireplumber", "viperfx", "easyeffects")
}
