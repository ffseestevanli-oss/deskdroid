package io.deskdroid.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the desktop spends power on, for finding what keeps the phone warm.
 *
 *  - files/power.log: a line a minute while the desktop runs, awake or asleep:
 *    the battery (level, current, power, temperature), the profile, the
 *    desktop's CPU use in cores and the programs using most, and the
 *    busiest threads of DeskDroid's own process (the compositor, the audio
 *    bridge). Each sleep ends with a summary: how long, how much battery,
 *    the average drain and what used the CPU. Kept to the last ~500 KB.
 *  - dd-power in the desktop's terminal (deskdroid-shrc, through
 *    android-open deskdroid:power-report): a 5 second measurement of every
 *    desktop program and thread, with the current settings, written to
 *    ~/deskdroid-power.txt, followed by the log's last hour.
 *
 * Android lets an app see only its own processes, so other apps' and
 * Android's own CPU use isn't here; the battery current is the whole phone's.
 * More logs (DebugLogs) collects both files.
 */
object PowerLog {
    private const val PERIOD_MS = 60_000L
    private const val MAX_BYTES = 512 * 1024
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var app: Context? = null
    private val ticksPerSecond by lazy {
        try { Os.sysconf(OsConstants._SC_CLK_TCK).toDouble() } catch (e: Exception) { 100.0 }
    }
    private val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    // The last sample: per pid (and per thread of our own process) CPU ticks, and when.
    private var lastProcs = HashMap<Int, Long>()
    private var lastThreads = HashMap<Int, Long>()
    private var lastAt = 0L

    // The sleep in progress: when it began, the battery then, and what ran.
    private var sleepAt = 0L
    private var sleepBattery = -1
    private val sleepUse = HashMap<String, Double>() // name -> core-seconds
    private var sleepCharge = 0.0 // mW·s of drain measured, for the average
    private var sleepChargeSecs = 0.0

    fun file(c: Context) = File(c.filesDir, "power.log")
    fun reportFile(c: Context) = File(c.filesDir, "deskdroid-power.txt")

    @Synchronized fun start(c: Context) {
        if (thread != null) return
        app = c.applicationContext
        val t = HandlerThread("power-log").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        h.post {
            write("---- desktop started · ${Build.describe()} · cores ${PowerProfile.Cores.describe()}")
            sample() // the baseline; the first line comes a minute later
        }
        h.postDelayed(tick, PERIOD_MS)
    }

    @Synchronized fun stop() {
        val h = handler ?: return
        h.removeCallbacks(tick)
        h.post { write("---- desktop stopped") }
        thread?.quitSafely()
        thread = null; handler = null
    }

    private val tick = object : Runnable {
        override fun run() {
            try { line() } catch (e: Exception) { AppLog.i("Power log: $e") }
            handler?.postDelayed(this, PERIOD_MS)
        }
    }

    /** SleepMode: the phone fell asleep or woke up. */
    fun sleepChanged(asleep: Boolean) {
        handler?.post {
            try {
                line() // what ran up to now, under the old state
                val c = app ?: return@post
                if (asleep) {
                    sleepAt = System.currentTimeMillis()
                    sleepBattery = battery(c).level
                    sleepUse.clear(); sleepCharge = 0.0; sleepChargeSecs = 0.0
                    write("---- asleep")
                } else if (sleepAt > 0) {
                    val mins = (System.currentTimeMillis() - sleepAt) / 60000.0
                    val b = battery(c)
                    val top = sleepUse.entries.sortedByDescending { it.value }.take(6)
                        .joinToString(", ") { "${it.key} %.2f".format(it.value / (mins * 60).coerceAtLeast(1.0)) }
                    val drain = if (sleepChargeSecs > 0) " · average drain %.0f mW".format(sleepCharge / sleepChargeSecs) else ""
                    val pct = if (sleepBattery >= 0 && b.level >= 0) " · battery $sleepBattery% → ${b.level}%" else ""
                    write("---- awake after %.0f min".format(mins) + pct + drain + " · average cores: " + top.ifEmpty { "nothing measured" })
                    sleepAt = 0
                }
            } catch (e: Exception) { AppLog.i("Power log: $e") }
        }
    }

    /** dd-power: a 5 s measurement into ~/deskdroid-power.txt, then the log's last hour. */
    fun report(c: Context) {
        val h = handler
        val run = Runnable {
            try { writeReport(c) } catch (e: Exception) {
                reportFile(c).writeText("dd-power: the measurement failed: $e\n")
            }
        }
        if (h != null) h.post(run) else Thread(run, "power-report").start()
    }

    private fun writeReport(c: Context) {
        val pkg = c.packageName
        val procs0 = procTicks(pkg)
        val threads0 = ownThreadTicks()
        val t0 = System.nanoTime()
        Thread.sleep(5000)
        val procs1 = procTicks(pkg)
        val threads1 = ownThreadTicks()
        val secs = (System.nanoTime() - t0) / 1e9
        val b = battery(c)
        val sb = StringBuilder()
        sb.append("DeskDroid power report · ${time.format(Date())} · ${Build.describe()}\n\n")
        sb.append("Battery: ${b.describe()}\n")
        sb.append("Profile: ${PowerProfile.label(PowerProfile.effective)}")
        if (PowerProfile.forcedBySaver) sb.append(" (Android's Battery Saver)")
        sb.append(" · picked: ${PowerProfile.label(Prefs.powerProfile(c))}")
        sb.append(" · ${state(c)}\n")
        sb.append("Save power when off: ${if (Prefs.sleepSaver(c)) "on" else "off"} · CPU cap holding back: ${PowerProfile.Throttle.pausedCount()} app(s)\n")
        sb.append("Cores: ${PowerProfile.Cores.describe()}\n")
        freqs()?.let { sb.append("Core speeds now (MHz): $it\n") }
        sb.append("\nCPU over 5 s, in cores (1.00 = one core flat out):\n")
        var total = 0.0
        val rows = procs1.keys.mapNotNull { pid ->
            val (ticks, name) = procs1[pid]!!
            val before = procs0[pid]?.first ?: return@mapNotNull null
            val use = (ticks - before) / ticksPerSecond / secs
            total += use
            Triple(pid, name, use)
        }.sortedByDescending { it.third }
        sb.append("  %5.2f  all of the desktop (%d programs)\n".format(total, rows.size))
        rows.forEach { (pid, name, use) ->
            sb.append("  %5.2f  %-40s pid %d · %s\n".format(use, name.take(40), pid, procInfo(pid)))
        }
        sb.append("\nDeskDroid's own process (compositor, sound to Android, status), busiest threads:\n")
        threads1.entries.mapNotNull { (tid, v) ->
            val before = threads0[tid]?.first ?: return@mapNotNull null
            Triple(tid, v.second, (v.first - before) / ticksPerSecond / secs)
        }.sortedByDescending { it.third }.take(8).forEach { (tid, name, use) ->
            sb.append("  %5.2f  %s (tid %d)\n".format(use, name, tid))
        }
        val log = file(c)
        if (log.exists()) {
            sb.append("\nThe last hour (power.log, one line a minute):\n")
            log.readLines().takeLast(70).forEach { sb.append("  ").append(it).append('\n') }
        }
        val out = reportFile(c)
        val tmp = File(out.path + ".new")
        tmp.writeText(sb.toString())
        tmp.renameTo(out)
        AppLog.i("Power report written (dd-power)")
    }

    /** One log line: what ran since the last one. */
    private fun line() {
        val c = app ?: return
        val now = System.nanoTime()
        val secs = (now - lastAt) / 1e9
        val prevP = lastProcs; val prevT = lastThreads
        val ok = lastAt > 0 && secs > 1
        val (procs, threads) = sample()
        if (!ok) return
        val use = procs.mapNotNull { (pid, v) -> prevP[pid]?.let { v.second to (v.first - it) / ticksPerSecond / secs } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
        val mine = threads.mapNotNull { (tid, v) -> prevT[tid]?.let { v.second to (v.first - it) / ticksPerSecond / secs } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }
        val total = use.values.sum() + mine.values.sum()
        val b = battery(c)
        if (SleepMode.asleep && sleepAt > 0) {
            use.forEach { (n, u) -> sleepUse[n] = (sleepUse[n] ?: 0.0) + u * secs }
            mine.forEach { (n, u) -> sleepUse["DeskDroid:$n"] = (sleepUse["DeskDroid:$n"] ?: 0.0) + u * secs }
            if (b.mw > 0) { sleepCharge += b.mw * secs; sleepChargeSecs += secs }
        }
        fun top(m: Map<String, Double>, n: Int) = m.entries.filter { it.value >= 0.005 }.sortedByDescending { it.value }.take(n)
            .joinToString(", ") { "${it.key} %.2f".format(it.value) }.ifEmpty { "idle" }
        write("${state(c)} ${PowerProfile.effective} · ${b.short()} · " +
            "desktop %.2f cores: %s · DeskDroid: %s".format(total, top(use, 6), top(mine, 3)) +
            (PowerProfile.Throttle.takeStats()?.let { " · $it" } ?: ""))
    }

    /** asleep, or awake and why (screen on, a display on), and whether the desktop is on a screen. */
    private fun state(c: Context): String {
        if (SleepMode.asleep) return "asleep"
        val shown = NativeDesk.owner?.get() != null || MonitorOverlay.active
        val why = SleepMode.awakeReason(c) ?: if (!Prefs.sleepSaver(c)) "Full power when off" else "screen off"
        return "awake ($why, desktop ${if (shown) "shown" else "hidden"})"
    }

    /** Ticks per desktop process (by name, for the log) and per own thread; remembered for the next line. */
    private fun sample(): Pair<Map<Int, Pair<Long, String>>, Map<Int, Pair<Long, String>>> {
        val c = app
        val procs = if (c != null) procTicks(c.packageName) else emptyMap()
        val threads = ownThreadTicks()
        lastProcs = HashMap(procs.mapValues { it.value.first })
        lastThreads = HashMap(threads.mapValues { it.value.first })
        lastAt = System.nanoTime()
        return procs to threads
    }

    private fun procTicks(pkg: String): Map<Int, Pair<Long, String>> {
        val out = HashMap<Int, Pair<Long, String>>()
        for ((pid, cmd) in PowerProfile.desktopProcesses(pkg)) {
            val t = ticks("/proc/$pid/stat") ?: continue
            out[pid] = t to name(pid, cmd)
        }
        return out
    }

    private fun ownThreadTicks(): Map<Int, Pair<Long, String>> {
        val out = HashMap<Int, Pair<Long, String>>()
        for (t in File("/proc/self/task").list() ?: return out) {
            val tid = t.toIntOrNull() ?: continue
            val ticks = ticks("/proc/self/task/$t/stat") ?: continue
            val comm = try { File("/proc/self/task/$t/comm").readText().trim() } catch (e: Exception) { "?" }
            out[tid] = ticks to comm
        }
        return out
    }

    private fun ticks(path: String): Long? = try {
        val stat = File(path).readText()
        val f = stat.substring(stat.lastIndexOf(')') + 2).split(' ')
        f[11].toLong() + f[12].toLong()
    } catch (e: Exception) { null }

    /**
     * A name a person knows: the program from the command line (past
     * app_process, QtHost, the glibc loader and their options), with the
     * process's own name when it says more (Firefox's "Web Content").
     */
    private fun name(pid: Int, cmd: String): String {
        val args = cmd.split('\u0000').filter { it.isNotEmpty() }
        var skipNext = false
        var prog: String? = null
        for (a in args) {
            if (skipNext) { skipNext = false; continue }
            when {
                a == "--library-path" || a == "--argv0" || a == "--preload" -> skipNext = true
                a.startsWith("-") || a == "/" -> {}
                a.endsWith("app_process") || a.endsWith("app_process64") -> {}
                a == QtHost::class.java.name -> {}
                a.contains("ld-glibc") || a.contains("ld-linux") || a.endsWith("/sh") -> {}
                File(a).isDirectory -> {}
                else -> { prog = a; break }
            }
        }
        val base = (prog ?: args.firstOrNull() ?: "?").substringAfterLast('/')
            .removePrefix("libdd_").removePrefix("lib").removeSuffix(".so")
        val comm = try { File("/proc/$pid/comm").readText().trim() } catch (e: Exception) { "" }
        return if (comm.isEmpty() || base.startsWith(comm.take(6)) || comm == "main" || comm.startsWith("app_process")) base else "$base($comm)"
    }

    /** State, threads, allowed cores and priority, for the report. */
    private fun procInfo(pid: Int): String = try {
        val st = File("/proc/$pid/status").readLines()
        fun v(k: String) = st.firstOrNull { it.startsWith("$k:") }?.substringAfter(':')?.trim() ?: "?"
        val stat = File("/proc/$pid/stat").readText().let { it.substring(it.lastIndexOf(')') + 2).split(' ') }
        "${v("State").substringBefore(' ')} · ${v("Threads")} threads · cores ${v("Cpus_allowed_list")} · nice ${stat[16]}"
    } catch (e: Exception) { "gone" }

    private fun freqs(): String? {
        val ids = (0 until 16).filter { File("/sys/devices/system/cpu/cpu$it").exists() }
        val f = ids.map { i ->
            try { (File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq").readText().trim().toLong() / 1000).toString() } catch (e: Exception) { "?" }
        }
        return if (f.all { it == "?" }) null else f.joinToString(" ")
    }

    private class Battery(val level: Int, val mA: Double, val volts: Double, val tempC: Double, val charging: Boolean) {
        /** Drain in mW (0 when unknown or charging). */
        val mw get() = if (charging || mA == 0.0 || volts <= 0) 0.0 else kotlin.math.abs(mA) * volts
        fun short() = "battery $level%" + (if (charging) " charging" else if (mw > 0) " %.0f mW".format(mw) else "") +
            (if (tempC > 0) " %.1f°C".format(tempC) else "")
        fun describe() = "$level%, " + (if (charging) "charging" else "on battery") +
            (if (mA != 0.0) ", %.0f mA".format(kotlin.math.abs(mA)) else "") +
            (if (mw > 0) " (%.0f mW for the whole phone)".format(mw) else "") +
            (if (tempC > 0) ", %.1f°C".format(tempC) else "")
    }

    private fun battery(c: Context): Battery {
        val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING
        val volts = (b?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000.0
        val temp = (b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        // Microamps on most phones; a few report milliamps (then it's tiny): taken as is above 10 A.
        val raw = c.getSystemService(BatteryManager::class.java)?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0L
        val mA = if (raw == Long.MIN_VALUE) 0.0 else if (kotlin.math.abs(raw) > 10_000) raw / 1000.0 else raw.toDouble()
        return Battery(if (level >= 0 && scale > 0) level * 100 / scale else -1, mA, volts, temp, charging)
    }

    private fun write(s: String) {
        val c = app ?: return
        val f = file(c)
        try {
            if (f.length() > MAX_BYTES) {
                val keep = f.readText().takeLast(MAX_BYTES / 2)
                f.writeText(keep.substringAfter('\n'))
            }
            f.appendText("${time.format(Date())} $s\n")
        } catch (e: Exception) { AppLog.i("Power log: $e") }
    }

    private object Build {
        fun describe() = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}"
    }
}
