package io.deskdroid.app

import android.app.Activity
import android.content.Context
import java.io.File

/**
 * Debug Mode's log tiles in the DD menu (DD Home › Settings › Debug Mode).
 * Unlike Save log, which puts the tail of each log in one text file, these
 * copy whole files, so nothing is cut, and zip them into one file on the
 * desktop's Desktop folder, for a single upload:
 *
 *  - Steam logs → ~/Desktop/steam_logs.zip: every Steam log, DeskDroid's own
 *    Steam logs (x86/), the x86 shim's trace and the Steam Runtime's logs.
 *  - More logs → ~/Desktop/logs.zip: the dd-hd (DeskDroid HD, the GL layer)
 *    logs and settings, the apps' launcher logs, and any files or folders
 *    pasted into the dialog.
 *
 * Each zip is replaced by the next collection, and has a _collected.txt
 * saying what was copied from where and what wasn't there. Paths are relative
 * to the app's files folder, which is $HOME on the desktop.
 */
object DebugLogs {
    const val STEAM_DIR = "Desktop/steam_logs"
    const val MORE_DIR = "Desktop/logs"

    /** One file to copy: where it is, and its name inside the collection folder. */
    private class Item(val src: File, val dest: String)

    /** What a collection did, for the toast and _collected.txt. */
    private class Report(val title: String) {
        val copied = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var bytes = 0L
        var zip: File? = null
    }

    // ---- Steam logs

    private fun steamItems(c: Context): List<Item> {
        val home = c.filesDir
        val out = mutableListOf<Item>()
        // Steam's own logs, every *.txt. ~/.steam/steam is usually a link to
        // ~/.local/share/Steam, so a file seen twice is copied once.
        val seen = HashSet<String>()
        listOf(".local/share/Steam/logs", ".steam/steam/logs").forEachIndexed { i, dir ->
            (File(home, dir).listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".txt") }
                .sortedBy { it.name }.forEach { f ->
                    if (seen.add(canonical(f))) out += Item(f, if (i == 0) f.name else "dot-steam-logs/${f.name}")
                }
        }
        // DeskDroid's side of Steam: setup, FEX's check and server, Steam's output, the apps it starts.
        listOf("x86/steam.log", "x86/install.log", "x86/apps.log", "x86/run/fex-check.log", "x86/run/fexserver.log")
            .forEach { out += Item(File(home, it), "deskdroid/" + it.substringAfterLast('/')) }
        // The x86 /tmp shim's trace (fex/xtmp.c).
        out += Item(File(home, ".cache/deskdroid-x86-tmp/deskdroid-tmp-steam.log"), "deskdroid/deskdroid-tmp-steam.log")
        // The Steam Runtime's logs and Steam's error.log, when there are any.
        (File(home, ".local/share/Steam/steamrt64/pv-runtime/steam-runtime-steamrt/var").listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".log") }.sortedBy { it.name }
            .forEach { out += Item(it, "steamrt/${it.name}") }
        out += Item(File(home, ".local/share/Steam/error.log"), "error.log")
        return out
    }

    // ---- More logs: dd-hd, the apps' launcher logs, pasted paths

    private fun moreItems(c: Context, pasted: List<String>): List<Item> {
        val home = c.filesDir
        val out = mutableListOf<Item>()
        // dd-hd: what the Vulkan driver offers, the GPU quirks, the backend choice
        // (deskdroidrc, from Display Settings) and what apps were told (gpu.env).
        out += Item(GpuBackend.vulkanReport(c), "dd-hd/vulkan-report.txt")
        GpuBackend.quirksFiles(c).forEach { out += Item(it, "dd-hd/" + it.name) }
        out += Item(DeskdroidRc.file(c), "dd-hd/deskdroidrc")
        out += Item(File(c.cacheDir, "runtime/gpu.env"), "dd-hd/gpu.env")
        // DeskDroid's whole session log (the GPU server's output is in it, as [virgl]).
        out += Item(File(home, "session.log"), "session.log")
        // What used power, a line a minute, and dd-power's last report (PowerLog).
        out += Item(PowerLog.file(c), "power/power.log")
        out += Item(PowerLog.reportFile(c), "power/deskdroid-power.txt")
        // Each store and flatpak-run app's launcher log: Mesa's errors on the app's side.
        listOf("store/apps", "flatpak-tmp/run").forEach { base ->
            (File(home, base).listFiles() ?: emptyArray()).filter { it.isDirectory }.sortedBy { it.name }.forEach { app ->
                listOf("run.log", "xwayland.log").map { File(app, it) }.filter { it.exists() }
                    .forEach { out += Item(it, "apps/${app.name}/${it.name}") }
            }
        }
        // Whatever was pasted: files, folders (copied whole) or a * in the last part.
        pasted.forEach { p -> out += pastedItems(c, p) }
        return out
    }

    /** A pasted path as files to copy, under pasted/ with its full path kept so names can't clash. */
    private fun pastedItems(c: Context, raw: String): List<Item> {
        val f = resolve(c, raw)
        val under = "pasted" + f.path.let { if (it.startsWith("/")) it else "/$it" }
        if ('*' in f.name) {
            val re = Regex(f.name.split('*').joinToString(".*") { Regex.escape(it) })
            val matches = (f.parentFile?.listFiles() ?: emptyArray()).filter { re.matches(it.name) }.sortedBy { it.name }
            if (matches.isEmpty()) return listOf(Item(f, under))
            return matches.flatMap { m -> tree(m, "pasted" + m.path) }
        }
        return tree(f, under)
    }

    /** A file, or every file in a folder (not following links to folders, at most [MAX_TREE] files). */
    private fun tree(f: File, dest: String): List<Item> {
        if (!f.isDirectory) return listOf(Item(f, dest))
        val out = mutableListOf<Item>()
        try {
            java.nio.file.Files.walk(f.toPath(), 16).use { s ->
                s.filter { java.nio.file.Files.isRegularFile(it) }.limit(MAX_TREE.toLong()).forEach { p ->
                    out += Item(p.toFile(), dest + "/" + f.toPath().relativize(p).toString())
                }
            }
        } catch (e: Exception) {
            AppLog.i("[debug-logs] couldn't list ${f.path}: $e")
        }
        return out
    }

    /** ~, $HOME and paths without a leading / are the desktop's home, the app's files folder. */
    fun resolve(c: Context, raw: String): File {
        val home = c.filesDir.path
        var p = raw.trim().removeSurrounding("\"").removeSurrounding("'").removePrefix("file://")
        p = when {
            p == "~" || p == "\$HOME" -> home
            p.startsWith("~/") -> home + p.substring(1)
            p.startsWith("\$HOME/") -> home + p.substring(5)
            p.startsWith("\${HOME}/") -> home + p.substring(7)
            !p.startsWith("/") -> "$home/$p"
            else -> p
        }
        return File(p)
    }

    // ---- Copying

    private const val MAX_TREE = 2000
    private const val MAX_FILE = 512L * 1024 * 1024

    /** Deletes a folder's contents without following links (a link is removed, not what it points to). */
    private fun clear(dir: File) {
        (dir.listFiles() ?: emptyArray()).forEach { f ->
            if (!java.nio.file.Files.isSymbolicLink(f.toPath()) && f.isDirectory) clear(f)
            f.delete()
        }
    }

    private fun canonical(f: File) = try { f.canonicalPath } catch (_: Exception) { f.absolutePath }

    private fun collect(c: Context, dirName: String, title: String, items: List<Item>, extra: (File, Report) -> Unit): Report {
        val r = Report(title)
        // Gathered in the app's cache, then zipped to ~/<dirName>.zip on the
        // desktop: one file to upload. A fresh collection each time: old copies
        // would look like new evidence.
        val dir = File(c.cacheDir, "debug-logs/" + dirName.substringAfterLast('/'))
        if (dir.exists()) clear(dir)
        dir.mkdirs()
        if (!dir.isDirectory) {
            r.failed += "couldn't make ${dir.path}"
            return r
        }
        // The folder builds 1125 and 1126 left on the Desktop (it has
        // _collected.txt; a Desktop/logs folder of the user's own is left alone).
        val oldFolder = File(c.filesDir, dirName)
        if (File(oldFolder, "_collected.txt").exists()) { clear(oldFolder); oldFolder.delete() }
        val used = HashSet<String>()
        items.forEach { item ->
            val src = item.src
            if (!src.exists()) { r.missing += src.path; return@forEach }
            if (!src.isFile) { r.failed += "${src.path} (not a file)"; return@forEach }
            if (src.length() > MAX_FILE) { r.failed += "${src.path} (${src.length() / 1048576} MB, too big)"; return@forEach }
            var name = item.dest.trimStart('/')
            while (!used.add(name)) name = name.substringBeforeLast('.') + "-2" + name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            try {
                val to = File(dir, name)
                to.parentFile?.mkdirs()
                src.inputStream().use { input -> to.outputStream().use { input.copyTo(it) } }
                r.bytes += to.length()
                r.copied += "$name  ←  ${src.path}"
            } catch (e: Exception) {
                r.failed += "${src.path}: ${e.message}"
            }
        }
        extra(dir, r)
        try {
            File(dir, "_collected.txt").writeText(buildString {
                appendLine("${r.title}, DeskDroid ${BuildConfig.VERSION_NAME}, " +
                    java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
                appendLine("Zip: ${File(c.filesDir, "$dirName.zip").path}")
                appendLine("\nCopied (${r.copied.size}, ${r.bytes / 1024} KB):")
                r.copied.forEach { appendLine("  $it") }
                if (r.missing.isNotEmpty()) { appendLine("\nNot there:"); r.missing.forEach { appendLine("  $it") } }
                if (r.failed.isNotEmpty()) { appendLine("\nCouldn't copy:"); r.failed.forEach { appendLine("  $it") } }
            })
        } catch (_: Exception) {}
        // One zip on the Desktop, written whole then renamed, so a half-written
        // zip never sits there. Its folder is <dirName>/ inside, as the old folder was.
        val zip = File(c.filesDir, "$dirName.zip")
        try {
            zip.parentFile?.mkdirs()
            val tmp = File(zip.parentFile, ".${zip.name}.tmp")
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(tmp.outputStream())).use { out ->
                val top = dir.name
                java.nio.file.Files.walk(dir.toPath()).use { s ->
                    s.filter { java.nio.file.Files.isRegularFile(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                        .sorted().forEach { p ->
                            out.putNextEntry(java.util.zip.ZipEntry(top + "/" + dir.toPath().relativize(p).toString()))
                            p.toFile().inputStream().use { it.copyTo(out) }
                            out.closeEntry()
                        }
                }
            }
            if (!tmp.renameTo(zip)) { zip.delete(); if (!tmp.renameTo(zip)) error("couldn't rename ${tmp.path}") }
            r.zip = zip
        } catch (e: Exception) {
            r.failed += "zip: ${e.message}"
            AppLog.i("[debug-logs] couldn't write ${zip.path}: $e")
        }
        clear(dir)
        AppLog.i("[debug-logs] ${r.title}: ${r.copied.size} files (${r.bytes / 1024} KB) zipped to ~/$dirName.zip " +
            "(${zip.length() / 1024} KB), ${r.missing.size} not there, ${r.failed.size} failed")
        return r
    }

    /** The combined Save log text as one more file in the collection. */
    private fun addSaveLog(c: Context, dir: File, r: Report) {
        try {
            File(dir, "deskdroid-log.txt").writeText(LogExport.text(c))
            r.copied += "deskdroid-log.txt  ←  Save log"
        } catch (e: Exception) { r.failed += "deskdroid-log.txt: ${e.message}" }
    }

    /** dd-hd's lines from DeskDroid's log, and the GPU summary Save log has. */
    private fun addDdHd(c: Context, dir: File, r: Report) {
        try {
            val tags = listOf("[virgl]", "[gpu]", "[venus", "dd-hd", "DeskDroid HD", "GL layer", "zink", "Zink", "vkbridge")
            val lines = AppLog.text().lineSequence().filter { l -> tags.any { it in l } }.joinToString("\n")
            File(dir, "dd-hd/dd-hd.txt").apply { parentFile?.mkdirs() }.writeText(
                (try { GpuBackend.summary(c) } catch (e: Exception) { "== GPU: ($e)\n" }) +
                    "\n== dd-hd lines from DeskDroid's log\n" + lines + "\n")
            r.copied += "dd-hd/dd-hd.txt  ←  GPU summary and DeskDroid's log"
        } catch (e: Exception) { r.failed += "dd-hd/dd-hd.txt: ${e.message}" }
        addSaveLog(c, dir, r)
    }

    private fun toast(c: Context, r: Report, dirName: String) {
        val msg = when {
            r.copied.isEmpty() -> "${r.title}: nothing copied (${r.failed.firstOrNull() ?: "no logs found"})"
            r.zip == null -> "${r.title}: couldn't make the zip (${r.failed.lastOrNull()})"
            else -> "${r.title}: ${r.copied.size} files in $dirName.zip" +
                (if (r.missing.isNotEmpty() || r.failed.isNotEmpty()) " (see _collected.txt inside)" else "")
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(c, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** The Steam logs tile: copies off the main thread, then a toast. */
    fun gatherSteam(c: Context) {
        val app = c.applicationContext
        Thread {
            val r = collect(app, STEAM_DIR, "Steam logs", steamItems(app)) { dir, rep -> addSaveLog(app, dir, rep) }
            toast(app, r, STEAM_DIR)
        }.apply { name = "steam-logs" }.start()
    }

    /** The More logs tile: a dialog for extra paths (remembered for next time), then the copy. */
    fun askAndGatherMore(a: Activity) {
        val pad = (16 * a.resources.displayMetrics.density).toInt()
        val input = android.widget.EditText(a).apply {
            setText(Prefs.debugPaths(a))
            hint = "One path per line, e.g.\n~/.local/share/Steam/logs\n/data/local/tmp/foo.log\n~/.cache/*.log"
            minLines = 3
            maxLines = 10
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
        }
        val box = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(android.widget.TextView(a).apply {
                text = "dd-hd's logs and the apps' launcher logs are always copied. Paste any other files or " +
                    "folders here, one per line (~ is the desktop's home). Everything goes into Desktop/logs.zip."
                textSize = 13f
                setPadding(0, 0, 0, pad / 2)
            })
            addView(input)
        }
        android.app.AlertDialog.Builder(a)
            .setTitle("Collect logs")
            .setView(box)
            .setPositiveButton("Collect") { _, _ ->
                val text = input.text.toString()
                Prefs.setDebugPaths(a, text)
                gatherMore(a, text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") })
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun gatherMore(c: Context, pasted: List<String>) {
        val app = c.applicationContext
        Thread {
            val r = collect(app, MORE_DIR, "More logs", moreItems(app, pasted)) { dir, rep -> addDdHd(app, dir, rep) }
            toast(app, r, MORE_DIR)
        }.apply { name = "more-logs" }.start()
    }
}
