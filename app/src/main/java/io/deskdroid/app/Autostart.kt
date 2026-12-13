package io.deskdroid.app

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * System Settings › Autostart (Plasma's kcm_autostart) on a desktop with no
 * startplasma, plasma-session or plasma-shutdown. Apps and login scripts are
 * started by plasmashell once the desktop is drawn
 * (native/plasma/plasmashell/autostart-deskdroid.cpp); the two kinds of
 * script that belong before and after the desktop are run here:
 * - Pre-startup Scripts, ~/.config/plasma-workspace/env/[*].sh: sourced by
 *   Android's shell with the desktop's environment before plasmashell
 *   starts, and what they set or change reaches plasmashell and every app
 *   started from the desktop (not KWin, which is already running).
 * - Logout Scripts, ~/.config/plasma-workspace/shutdown/[*]: run when the
 *   desktop ends (End Session, Restart Desktop, Stop), given a few seconds.
 * A file named deskdroid-no-autostart in the config folder skips all of it.
 */
object Autostart {
    private const val SH = "/system/bin/sh"

    fun off(config: File) = File(config, "deskdroid-no-autostart").exists()

    /**
     * The variables the pre-startup scripts set or change, given the
     * desktop's environment [base]; empty when there are none (no shell is
     * started then). At most 3 s, so a script that hangs can't hold the desktop.
     */
    fun envScripts(config: File, base: Map<String, String>): Map<String, String> {
        val dir = File(config, "plasma-workspace/env")
        if (off(config) || dir.listFiles()?.any { it.name.endsWith(".sh") } != true) return emptyMap()
        return try {
            val p = ProcessBuilder(SH, "-c",
                "for f in \"\$1\"/*.sh; do [ -r \"\$f\" ] && . \"\$f\" >&2; done; exec env -0", "deskdroid-env", dir.path)
                .also { pb -> pb.environment().apply { clear(); putAll(base) } }
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
            p.outputStream.close()
            val out = ByteArray(1 shl 20)
            var n = 0
            val reader = Thread {
                p.inputStream.use { s -> while (n < out.size) { val r = s.read(out, n, out.size - n); if (r < 0) break; n += r } }
            }.apply { isDaemon = true; start() }
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                AppLog.i("Autostart: pre-startup scripts took over 3 s, left out")
                return emptyMap()
            }
            reader.join(1000)
            val vars = String(out, 0, n).split('\u0000').filter { it.contains('=') }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            val changed = vars.filter { (k, v) -> base[k] != v && k != "_" && k != "PWD" && k != "SHLVL" }
            AppLog.i("Autostart: pre-startup scripts set ${changed.keys.sorted().joinToString().ifEmpty { "nothing" }}")
            changed
        } catch (e: Exception) {
            AppLog.i("Autostart: couldn't run the pre-startup scripts: $e")
            emptyMap()
        }
    }

    /**
     * Runs the logout scripts with the desktop's environment [env], each through
     * the program on its #! line when Android has it, else Android's shell, and
     * waits for them for at most 3 s altogether before the desktop goes.
     */
    fun logoutScripts(config: File, env: (MutableMap<String, String>.() -> Unit)?) {
        val scripts = File(config, "plasma-workspace/shutdown").listFiles()?.filter { it.isFile }?.sortedBy { it.name }
        if (off(config) || scripts.isNullOrEmpty()) return
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val started = scripts.mapNotNull { f ->
            try {
                ProcessBuilder(command(f)).directory(f.parentFile).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .also { pb -> env?.let { pb.environment().apply(it) } }.start()
                    .also { AppLog.i("Autostart: logout script ${f.name}") }
            } catch (e: Exception) {
                AppLog.i("Autostart: couldn't run logout script ${f.name}: $e")
                null
            }
        }
        for (p in started) {
            val left = deadline - System.nanoTime()
            if (left <= 0 || !p.waitFor(left, TimeUnit.NANOSECONDS)) {
                AppLog.i("Autostart: logout scripts still running after 3 s, the desktop ends anyway")
                break
            }
        }
    }

    /** As sh would run [script]: its #! program if Android has it (/usr/bin/env looked up in PATH), else Android's shell. */
    private fun command(script: File): List<String> {
        val first = runCatching { script.bufferedReader().use { it.readLine() } }.getOrNull()?.trim().orEmpty()
        if (first.startsWith("#!")) {
            var words = first.removePrefix("#!").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.firstOrNull() == "/usr/bin/env" && words.size > 1) {
                val found = (System.getenv("PATH") ?: "").split(':').map { File(it, words[1]) }.firstOrNull { it.canExecute() }
                if (found != null) words = listOf(found.path) + words.drop(2)
            }
            if (words.isNotEmpty() && File(words[0]).canExecute()) return words + script.path
        }
        return listOf(SH, script.path)
    }
}
