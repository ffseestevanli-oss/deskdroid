package io.deskdroid.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import java.io.File

/**
 * The phone's screen off with nothing else showing the desktop: DeskDroid
 * winds down until it comes back on (Prefs.sleepSaver, on by default).
 *
 *  - The compositor hands out one frame a second instead of twenty
 *    (nativeSetSleeping), so KWin, Plasma's animations and the apps, a
 *    playing video included, draw almost nothing. Sound goes on as before.
 *  - KWin marks every window suspended, as it does a minimized one, without
 *    moving it: apps stop drawing, Etherium treats its pages as hidden (no
 *    video decoding), and they come back to life in place on wake.
 *  - Every desktop process (KWin, Plasma, the Linux and Windows apps) runs at
 *    background priority, so Android keeps it off the fast cores when it can.
 *  - The battery, network and CPU widgets' status is written every 30 s, not 2.
 *  - Sound: the sound server works in 8192-frame cycles (~6 a second, not up to
 *    190 when a player asks for low latency), and so do the players and
 *    effects (ViPER FX, EasyEffects) it runs; AudioBridge plays through a
 *    power-saving track with a second of buffer, which Android can feed from
 *    its deep buffer with the processor asleep in between.
 *
 * Screen on, a monitor plugged in, or the desktop moved to a monitor: all of
 * it goes back to full power at once. Nothing is paused outright, so music,
 * downloads and calls in desktop apps keep working.
 */
object SleepMode {
    /** Background priority (Process.THREAD_PRIORITY_BACKGROUND). */
    private const val SLEEP_NICE = 10
    /** The sound server's cycle while asleep: 8192 frames at 48 kHz, ~170 ms. */
    private const val SLEEP_QUANTUM = 8192
    /** Awake on Power Save: 2048 frames, ~43 ms, ~23 cycles a second instead of up to 190. */
    private const val SAVE_QUANTUM = 2048

    @Volatile var asleep = false
        private set
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    // Renicing walks every desktop thread; off the main thread, one at a time.
    private val worker by lazy { HandlerThread("sleep-mode").also { it.start() }.let { Handler(it.looper) } }
    // Each desktop thread's priority before the phone went to sleep.
    private val before = HashMap<Int, Int>()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = update(intent.action ?: "")
    }
    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = update("display added")
        override fun onDisplayRemoved(id: Int) = update("display removed")
        override fun onDisplayChanged(id: Int) = update("display changed")
    }

    /** With the desktop: from now on, the screen going off winds it down. */
    fun start(c: Context) {
        main.post {
            if (app != null) return@post
            val a = c.applicationContext
            app = a
            worker.post { lastQuantum = -1 } // a new sound server
            a.registerReceiver(receiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            })
            a.getSystemService(DisplayManager::class.java)?.registerDisplayListener(displays, main)
        }
    }

    /** The desktop stopped: back to normal (its processes are gone anyway). */
    fun stop() {
        main.post {
            val a = app ?: return@post
            app = null
            try { a.unregisterReceiver(receiver) } catch (e: Exception) {}
            a.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displays)
            if (asleep) setAsleep(a, false, "desktop stopped")
        }
    }

    /** The setting changed: applies now (only matters with the screen off). */
    fun prefChanged() = main.post { update("setting changed") }

    private fun update(why: String) {
        val a = app ?: return
        val sleep = Prefs.sleepSaver(a) && NativeDesk.running && !NativeDesk.onMonitor && !anyScreenOn(a)
        if (sleep != asleep) setAsleep(a, sleep, why)
    }

    /**
     * The phone's own screen is on (interactive), or another display is: a
     * monitor, or Android's desktop mode on one. Always-on display counts as off.
     */
    private fun anyScreenOn(c: Context): Boolean = awakeReason(c) != null

    /**
     * Why the desktop counts as awake (power log), or null when it may sleep.
     * DeskDroid's own private virtual displays (the Android widgets on the
     * desktop, AndroidWidgets) are always "on" and don't count: before build
     * 1130 they kept the desktop awake with the screen off whenever a widget
     * was on the desktop.
     */
    fun awakeReason(c: Context): String? {
        if (c.getSystemService(PowerManager::class.java)?.isInteractive != false) return "screen on"
        val dm = c.getSystemService(DisplayManager::class.java) ?: return "no display service"
        val on = dm.displays.filter {
            it.displayId != Display.DEFAULT_DISPLAY && it.state == Display.STATE_ON && it.flags and Display.FLAG_PRIVATE == 0
        }
        return if (on.isEmpty()) null else "display on: " + on.joinToString { "${it.displayId} ${it.name}" }
    }

    private fun setAsleep(c: Context, sleep: Boolean, why: String) {
        asleep = sleep
        if (NativeDesk.running) {
            NativeDesk.nativeSetSleeping(sleep)
            // Windows behave as minimized (they stop drawing, Etherium's pages count as hidden) but stay put.
            NativeDesk.nativeAction(if (sleep) NativeDesk.ACTION_SLEEP else NativeDesk.ACTION_WAKE)
        }
        PhoneStatus.setSlow(sleep)
        PowerProfile.sleepChanged(sleep)
        PowerLog.sleepChanged(sleep)
        NativeDesk.sound?.setPowerSave(sleep)
        val pkg = c.packageName
        worker.post { renice(pkg, sleep); soundCycles(c) }
        AppLog.i("Native desktop: " + (if (sleep) "asleep, saving power" else "awake, full power") + " ($why)")
    }

    /**
     * Desktop threads to background priority (sleep), or back to what they
     * had (wake). Threads started while asleep inherit background priority
     * and come back at the usual 0; threads that were at background priority
     * or lower already are left as they were.
     */
    private fun renice(pkg: String, sleep: Boolean) {
        var changed = 0
        if (sleep) before.clear()
        for (tid in desktopThreads(pkg)) {
            val now = try { android.os.Process.getThreadPriority(tid) } catch (e: Exception) { continue }
            val target = if (sleep) {
                before[tid] = now
                if (now < SLEEP_NICE) SLEEP_NICE else continue
            } else {
                if (now != SLEEP_NICE) continue
                before[tid] ?: 0
            }
            if (target == now) continue
            // Android may refuse the scheduling group yet still set the
            // priority, so whether it took is read back rather than assumed.
            try { android.os.Process.setThreadPriority(tid, target) } catch (e: Exception) {}
            try { if (android.os.Process.getThreadPriority(tid) == target) changed++ } catch (e: Exception) {}
        }
        if (!sleep) before.clear()
        AppLog.i("Native desktop: $changed desktop threads " + if (sleep) "to background priority" else "back to full priority")
    }

    /**
     * The sound server's cycle (clock.force-quantum in its settings metadata,
     * as `pw-metadata -n settings 0 clock.force-quantum 8192` in a terminal
     * would): 8192 frames asleep; 2048 awake on Power Save (~43 ms, which
     * players are told about, so video stays in sync); otherwise 0, what
     * players ask for. Also called by PowerProfile when the profile changes.
     */
    private var lastQuantum = -1
    private var quantumTries = 0
    fun soundCycles(c: Context) = worker.post {
        // The desktop not on any screen (another app in front): nobody watches a video, bigger cycles too.
        val shown = NativeDesk.owner?.get() != null || MonitorOverlay.active
        setQuantum(c, if (asleep) SLEEP_QUANTUM else if (PowerProfile.effective == "powersave" || !shown) SAVE_QUANTUM else 0)
    }

    private fun setQuantum(c: Context, q: Int) {
        if (q == lastQuantum) return
        val libs = c.applicationInfo.nativeLibraryDir
        val script = File(libs, "libdd_sound.so")
        val runtime = File(c.cacheDir, "runtime")
        if (!script.exists()) return
        // The sound server may still be starting: a few more tries.
        if (!File(runtime, "pipewire-0").exists()) {
            if (quantumTries++ < 6) worker.postDelayed({ soundCycles(c) }, 10_000)
            return
        }
        quantumTries = 0
        try {
            val p = ProcessBuilder("/system/bin/sh", script.path, "pw-metadata", "-n", "settings", "0",
                "clock.force-quantum", q.toString()).redirectErrorStream(true).also { pb ->
                pb.environment().apply {
                    remove("LD_PRELOAD")
                    put("DESKDROID_FILES", c.filesDir.path)
                    put("HOME", File(c.filesDir, "home").path)
                    put("XDG_RUNTIME_DIR", runtime.path)
                    put("PIPEWIRE_RUNTIME_DIR", runtime.path)
                    DdmaskModule.dir(c.filesDir)?.let { put("DDMASK_MODULE", it.path) }
                }
            }.start()
            val done = p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            if (!done) p.destroy()
            val out = if (done) p.inputStream.bufferedReader().readText().trim() else ""
            val code = if (done) p.exitValue() else -1
            if (code == 0) lastQuantum = q
            AppLog.i("Native desktop: sound cycles " + (if (q > 0) "of $q frames" else "back to normal") +
                if (code != 0) " failed ($code${if (out.isNotEmpty()) ": " + out.take(200) else ""})" else "")
        } catch (e: Exception) {
            AppLog.i("Native desktop: couldn't change the sound cycles: $e")
        }
    }

    /**
     * Every thread of DeskDroid's own processes that aren't Android app
     * processes (those are named after the package): the compositor's
     * clients, KWin, Plasma, proot and what runs in it.
     */
    private fun desktopThreads(pkg: String): List<Int> {
        val me = android.os.Process.myPid()
        val uid = android.os.Process.myUid()
        val out = ArrayList<Int>()
        for (dir in File("/proc").listFiles() ?: return out) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid == me) continue
            try {
                if (android.system.Os.stat(dir.path).st_uid != uid) continue
                val cmd = File(dir, "cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
                if (cmd.isEmpty() || cmd.startsWith(pkg)) continue
                File(dir, "task").list()?.forEach { t -> t.toIntOrNull()?.let(out::add) }
            } catch (e: Exception) {
                // Gone already, or not ours to look at.
            }
        }
        return out
    }
}
