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
    @Volatile private var playing = emptySet<Int>()
    @Volatile private var checkedAt = 0L
    private const val FRESH_MS = 15_000L
    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    private val checker by lazy {
        android.os.HandlerThread("sound-streams").also { it.start() }.let { android.os.Handler(it.looper) }
    }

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

    /**
     * Process ids with a sound stream playing (not paused). Checked at most
     * every [FRESH_MS], on its own thread: the CPU cap asks every 250 ms and
     * must never wait for it. [wait]: check now if the answer is stale
     * (SleepMode's renice, once when the phone goes to sleep).
     */
    fun playingPids(wait: Boolean = false): Set<Int> {
        if (System.currentTimeMillis() - checkedAt >= FRESH_MS) {
            if (wait) refresh()
            else if (refreshing.compareAndSet(false, true)) checker.post { try { refresh() } finally { refreshing.set(false) } }
        }
        return playing
    }

    @Volatile private var checks = 0
    @Synchronized private fun refresh() {
        if (System.currentTimeMillis() - checkedAt < FRESH_MS) return
        val c = app ?: return
        val t0 = System.nanoTime()
        val r = try { shellRun(c, "pactl list sink-inputs", 3_000) } catch (e: Exception) { null }
        checkedAt = System.currentTimeMillis()
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (checks++ == 0 || ms > 500) AppLog.i("Sound streams: checked in $ms ms" + if (r == null) " (no answer)" else "")
        val (code, out) = r ?: return
        if (code != 0) return
        val pids = HashSet<Int>()
        for (block in out.split(Regex("(?m)^Sink Input #"))) {
            if (Regex("(?m)^\\s*Corked:\\s*yes").containsMatchIn(block)) continue
            Regex("application\\.process\\.id = \"(\\d+)\"").find(block)?.groupValues?.get(1)?.toIntOrNull()?.let(pids::add)
        }
        playing = pids
    }

    /**
     * Runs a sound tool command through one long-lived shell. Starting a
     * program straight from the app forks the whole app process (the
     * compositor and its buffers) each time; the shell is a few hundred KiB.
     */
    private var shell: Process? = null
    private var shellLines: java.util.concurrent.LinkedBlockingQueue<String>? = null
    private fun shellRun(c: Context, args: String, timeoutMs: Long): Pair<Int, String>? {
        val script = File(c.applicationInfo.nativeLibraryDir, "libdd_sound.so")
        val runtime = File(c.cacheDir, "runtime")
        if (!script.exists() || !File(runtime, "pipewire-0").exists()) return null
        var p = shell
        if (p == null || !p.isAlive) {
            p = ProcessBuilder("/system/bin/sh").redirectErrorStream(true).also { pb ->
                pb.environment().apply {
                    remove("LD_PRELOAD")
                    put("DESKDROID_FILES", c.filesDir.path)
                    put("HOME", File(c.filesDir, "home").path)
                    put("XDG_RUNTIME_DIR", runtime.path)
                    put("PIPEWIRE_RUNTIME_DIR", runtime.path)
                    DdmaskModule.dir(c.filesDir)?.let { put("DDMASK_MODULE", it.path) }
                }
            }.start()
            val q = java.util.concurrent.LinkedBlockingQueue<String>()
            val proc = p
            Thread({
                try { proc.inputStream.bufferedReader().forEachLine { q.put(it) } } catch (_: Exception) {}
            }, "sound-streams-out").apply { isDaemon = true; start() }
            shell = p
            shellLines = q
        }
        val q = shellLines!!
        q.clear()
        p.outputStream.write("/system/bin/sh '${script.path}' $args 2>&1; echo \"$END \$?\"\n".toByteArray())
        p.outputStream.flush()
        val out = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            val line = if (left > 0) q.poll(left, TimeUnit.MILLISECONDS) else null
            if (line == null) { p.destroy(); shell = null; return null }
            if (line.startsWith(END)) return (line.substring(END.length).trim().toIntOrNull() ?: -1) to out.toString()
            out.append(line).append('\n')
        }
    }
    private const val END = "@@dd-sound-end"

    /** [pid] plays sound, or its parent does. */
    fun isPlaying(pid: Int, wait: Boolean = false): Boolean {
        val p = playingPids(wait)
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
