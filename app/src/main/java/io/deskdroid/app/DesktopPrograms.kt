package io.deskdroid.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.content.res.Resources
import java.io.File

/**
 * The desktop's programs for the phone's app drawer (PhoneAppDrawer's Desktop
 * Programs section): the applications Plasma's menu lists, read from their
 * .desktop files the way the menu finds them, each under one category
 * (Development, Games...) from its freedesktop Categories, and started with
 * the desktop's environment when tapped.
 *
 * Icons come from the desktop's icon theme (System Settings › Icons, then
 * Breeze and hicolor), most of them SVG, which AndroidSVG draws.
 */
object DesktopPrograms {
    class Program(
        val id: String,
        val name: String,
        val category: String,
        val icon: Drawable?,
        val iconName: String,
        val exec: String,
        val workDir: String?,
        val terminal: Boolean,
        val file: File,
        /** Other words search matches: the generic name and keywords. */
        val words: String,
    )

    /**
     * Freedesktop main categories, the first that an app lists in this order
     * deciding its section (so Steam, Network and Game, is in Games), with
     * the names Plasma's menu gives them.
     */
    private val CATEGORIES = listOf(
        "Game" to "Games",
        "Development" to "Development",
        "Education" to "Education",
        "Science" to "Science & Math",
        "Graphics" to "Graphics",
        "AudioVideo" to "Multimedia",
        "Audio" to "Multimedia",
        "Video" to "Multimedia",
        "Office" to "Office",
        "Network" to "Internet",
        "Utility" to "Utilities",
        "Settings" to "Settings",
        "System" to "System",
    )
    const val OTHER = "Other"

    /** The desktop's environment, as its programs get it, or null while the desktop isn't up. */
    private fun env(): Map<String, String>? {
        val apply = NativeDesk.desktopEnv ?: return null
        return HashMap(System.getenv()).apply(apply)
    }

    /**
     * Every program Plasma's menu would list, A to Z: none while the desktop
     * isn't running (they can't start then). Slow (files, icons): not on the
     * main thread. [iconPx] is the icons' size.
     */
    fun load(res: Resources, iconPx: Int): List<Program> {
        val env = env() ?: return emptyList()
        val home = env["HOME"] ?: return emptyList()
        val dataDirs = listOf("$home/.local/share") +
            (env["XDG_DATA_DIRS"] ?: "").split(':').filter { it.isNotEmpty() }
        val path = (env["PATH"] ?: "").split(':').filter { it.isNotEmpty() }
        val lang = java.util.Locale.getDefault()
        val icons = IconTheme.get(dataDirs, iconTheme(env))
        // The first file with a desktop id wins, as in the menu: the user's own over the system's.
        val seen = HashSet<String>()
        val out = mutableListOf<Program>()
        for (dir in dataDirs) {
            val apps = File(dir, "applications")
            if (!apps.isDirectory) continue
            apps.walkTopDown().maxDepth(4).filter { it.isFile && it.name.endsWith(".desktop") }.forEach { f ->
                val id = f.relativeTo(apps).path.replace('/', '-')
                if (!seen.add(id)) return@forEach
                runCatching { read(f, id, lang, path, icons, res, iconPx) }
                    .onSuccess { if (it != null) out += it }
                    .onFailure { AppLog.i("Desktop programs: couldn't read $id: $it") }
            }
        }
        return out.sortedBy { it.name.lowercase() }
    }

    private fun read(f: File, id: String, lang: java.util.Locale, path: List<String>, icons: IconTheme,
                     res: Resources, iconPx: Int): Program? {
        val e = HashMap<String, String>()
        var inEntry = false
        f.forEachLine { raw ->
            val line = raw.trim()
            if (line.startsWith("[")) { inEntry = line == "[Desktop Entry]"; return@forEachLine }
            if (!inEntry || line.startsWith("#")) return@forEachLine
            val eq = line.indexOf('=')
            if (eq > 0) e.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
        }
        fun local(key: String): String? {
            val l = lang.language
            return e["$key[${l}_${lang.country}]"] ?: e["$key[$l]"] ?: e[key]
        }
        if (e["Type"] != "Application") return null
        if (e["NoDisplay"] == "true" || e["Hidden"] == "true") return null
        e["OnlyShowIn"]?.let { if ("KDE" !in it.split(';')) return null }
        e["NotShowIn"]?.let { if ("KDE" in it.split(';')) return null }
        val exec = e["Exec"]?.takeIf { it.isNotBlank() } ?: return null
        val cats = (e["Categories"] ?: "").split(';').filter { it.isNotEmpty() }
        // Android's own apps (NativeDesk.writeAndroidApps) are in the drawer already.
        if (cats.any { it.startsWith("X-DeskDroid-Android") } || exec.startsWith("android-open android-app:")) return null
        e["TryExec"]?.let { t -> if (find(unescape(t), path) == null) return null }
        val name = local("Name")?.let(::unescape)?.takeIf { it.isNotBlank() } ?: return null
        val category = CATEGORIES.firstOrNull { it.first in cats }?.second ?: OTHER
        val iconName = e["Icon"] ?: ""
        val icon = icons.find(iconName)?.let { draw(it, res, iconPx) }
        val words = listOfNotNull(local("GenericName"), local("Keywords")?.replace(';', ' ')).joinToString(" ")
        return Program(id, name, category, icon, iconName, exec, e["Path"]?.takeIf { it.isNotBlank() },
            e["Terminal"] == "true", f, words)
    }

    // ---- Starting one

    /**
     * Starts [p] as Plasma's menu would: its Exec line (with no files to
     * open), with the desktop's environment. False if the desktop isn't up or
     * the program can't be found.
     */
    fun launch(p: Program): Boolean {
        val env = env() ?: return false
        val path = (env["PATH"] ?: "").split(':').filter { it.isNotEmpty() }
        var argv = args(p)
        if (argv.isEmpty()) return false
        if (p.terminal) {
            val term = listOf("konsole", "xterm").firstNotNullOfOrNull { find(it, path) }
            if (term == null) { AppLog.i("Desktop programs: no terminal for ${p.id}"); return false }
            argv = listOf(term.path, "-e") + argv
        }
        // A program named without its folder is found on the desktop's PATH; one
        // in a Linux folder that isn't here (/usr/bin/x) by its name there too.
        val exe = find(argv[0], path) ?: find(File(argv[0]).name, path)
        if (exe == null) { AppLog.i("Desktop programs: ${p.id}: no ${argv[0]}"); return false }
        argv = listOf(exe.path) + argv.drop(1)
        return try {
            val pb = ProcessBuilder(argv).redirectErrorStream(true)
            pb.environment().apply { clear(); putAll(env) }
            (p.workDir?.let { File(it) } ?: env["HOME"]?.let { File(it) })?.takeIf { it.isDirectory }?.let { pb.directory(it) }
            val proc = pb.start()
            Thread {
                proc.inputStream.bufferedReader().forEachLine { AppLog.i("[${p.id}] $it") }
                AppLog.i("[${p.id}] exited (${proc.waitFor()})")
            }.apply { isDaemon = true }.start()
            AppLog.i("Desktop programs: started ${p.id}")
            true
        } catch (ex: Exception) {
            AppLog.i("Desktop programs: couldn't start ${p.id}: $ex")
            false
        }
    }

    /** A command on [path], or a file named by its full path, that can run. */
    private fun find(cmd: String, path: List<String>): File? {
        if (cmd.isEmpty()) return null
        if ('/' in cmd) return File(cmd).takeIf { it.isFile && it.canExecute() }
        return path.map { File(it, cmd) }.firstOrNull { it.isFile && it.canExecute() }
    }

    /** The Desktop Entry spec's string escapes (\s \n \t \r \\). */
    private fun unescape(s: String): String {
        if ('\\' !in s) return s
        val b = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                b.append(when (val n = s[i + 1]) { 's' -> ' '; 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> n })
                i += 2
            } else { b.append(c); i++ }
        }
        return b.toString()
    }

    /** The Exec line as arguments: quotes taken off, and its field codes filled in for no files. */
    private fun args(p: Program): List<String> {
        val s = unescape(p.exec)
        val words = mutableListOf<String>()
        val cur = StringBuilder()
        var quoted = false
        var any = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                quoted && c == '\\' && i + 1 < s.length -> { cur.append(s[i + 1]); i++ }
                c == '"' -> { quoted = !quoted; any = true }
                !quoted && c.isWhitespace() -> { if (any || cur.isNotEmpty()) words += cur.toString(); cur.clear(); any = false }
                else -> cur.append(c)
            }
            i++
        }
        if (any || cur.isNotEmpty()) words += cur.toString()
        val out = mutableListOf<String>()
        for (w in words) {
            when (w) {
                "%f", "%F", "%u", "%U", "%d", "%D", "%n", "%N", "%v", "%m" -> continue
                "%i" -> { if (p.iconName.isNotEmpty()) { out += "--icon"; out += p.iconName }; continue }
            }
            val b = StringBuilder()
            var j = 0
            while (j < w.length) {
                if (w[j] == '%' && j + 1 < w.length) {
                    when (w[j + 1]) {
                        '%' -> b.append('%')
                        'c' -> b.append(p.name)
                        'k' -> b.append(p.file.path)
                        else -> {} // a file's code inside a word: no file
                    }
                    j += 2
                } else { b.append(w[j]); j++ }
            }
            out += b.toString()
        }
        return out
    }

    // ---- Icons

    /** The icon theme chosen in System Settings › Icons (kdeglobals [Icons] Theme). */
    private fun iconTheme(env: Map<String, String>): String {
        val config = env["XDG_CONFIG_HOME"] ?: return "breeze"
        for (f in listOf(File(config, "kdeglobals"), File(config, "kdedefaults/kdeglobals"))) {
            val t = runCatching { f.readText() }.getOrNull() ?: continue
            val icons = t.substringAfter("[Icons]", "")
            if (icons.isEmpty()) continue
            Regex("(?m)^Theme=(.+)$").find(icons.substringBefore("\n["))?.let { return it.groupValues[1].trim() }
        }
        return "breeze"
    }

    /** Drawn icons by file and its time, kept while the app runs. */
    private val drawn = HashMap<String, Drawable>()

    private fun draw(f: File, res: Resources, px: Int): Drawable? {
        val key = "${f.path}@${f.lastModified()}@$px"
        synchronized(drawn) { drawn[key]?.let { return it } }
        val bmp = runCatching {
            if (f.name.endsWith(".png")) {
                BitmapFactory.decodeFile(f.path)?.let { b ->
                    if (b.width == px && b.height == px) b else Bitmap.createScaledBitmap(b, px, px, true).also { if (it != b) b.recycle() }
                }
            } else {
                val input = if (f.name.endsWith(".svgz")) java.util.zip.GZIPInputStream(f.inputStream()) else f.inputStream()
                val svg = input.use { com.caverock.androidsvg.SVG.getFromInputStream(it) }
                if (svg.documentViewBox == null && svg.documentWidth > 0 && svg.documentHeight > 0)
                    svg.setDocumentViewBox(0f, 0f, svg.documentWidth, svg.documentHeight)
                svg.setDocumentWidth(px.toFloat())
                svg.setDocumentHeight(px.toFloat())
                Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also { b ->
                    // Breeze's one-color icons follow the color scheme: light on the drawer's dark glass.
                    svg.renderToCanvas(Canvas(b), com.caverock.androidsvg.RenderOptions().css(
                        ".ColorScheme-Text { color:#fcfcfc } .ColorScheme-Background { color:#2a2e32 } " +
                        ".ColorScheme-Highlight { color:#3daee9 }"))
                }
            }
        }.onFailure { AppLog.i("Desktop programs: couldn't draw ${f.path}: $it") }.getOrNull() ?: return null
        val d = BitmapDrawable(res, bmp)
        synchronized(drawn) { drawn[key] = d }
        return d
    }

    /**
     * The icon theme's apps icons by name: the chosen theme, the themes it
     * inherits, then Breeze and hicolor, then pixmaps. Made once, and again
     * when an icon isn't found and the last look is older than half a minute
     * (a program installed since, with its own icon).
     */
    private class IconTheme(private val chain: List<Map<String, File>>, val made: Long, val key: String) {
        private var missed = false
        fun find(name: String): File? {
            if (name.isEmpty()) return null
            if (name.startsWith("/")) return File(name).takeIf { it.isFile }
            val base = name.removeSuffix(".png").removeSuffix(".svg").removeSuffix(".svgz")
            for (m in chain) m[base]?.let { return it }
            missed = true
            return null
        }

        companion object {
            private var last: IconTheme? = null

            @Synchronized fun get(dataDirs: List<String>, theme: String): IconTheme {
                val key = dataDirs.joinToString(":") + "|" + theme
                last?.let { if (it.key == key && (!it.missed || System.currentTimeMillis() - it.made < 30_000)) return it }
                val names = mutableListOf<String>()
                fun add(t: String) {
                    if (t in names || names.size > 8) return
                    names += t
                    // The themes it inherits, from its index.theme.
                    val index = dataDirs.map { File(it, "icons/$t/index.theme") }.firstOrNull { it.isFile } ?: return
                    runCatching { index.readLines() }.getOrDefault(emptyList())
                        .firstOrNull { it.startsWith("Inherits=") }?.substringAfter('=')
                        ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach(::add)
                }
                add(theme); add("breeze"); add("hicolor")
                val chain = names.map { t -> index(dataDirs.map { File(it, "icons/$t") }) } +
                    listOf(index(dataDirs.map { File(it, "pixmaps") }, flat = true))
                return IconTheme(chain, System.currentTimeMillis(), key).also { last = it }
            }

            /** A theme's icons in its apps folders, the best file for each name: large SVGs, then large PNGs. */
            private fun index(roots: List<File>, flat: Boolean = false): Map<String, File> {
                val best = HashMap<String, Pair<Int, File>>()
                for (root in roots) {
                    if (!root.isDirectory) continue
                    // Only into apps folders (breeze/apps/48, hicolor/48x48/apps), not the theme's thousands of others.
                    root.walkTopDown().maxDepth(if (flat) 1 else 4).onEnter { d ->
                        val parts = d.relativeTo(root).path.split('/').filter { it.isNotEmpty() }
                        parts.size < 2 || "apps" in parts
                    }.forEach { f ->
                        val n = f.name
                        val svg = n.endsWith(".svg") || n.endsWith(".svgz")
                        if (!svg && !n.endsWith(".png")) return@forEach
                        val parts = f.relativeTo(root).path.split('/').dropLast(1)
                        if (!flat && "apps" !in parts) return@forEach
                        if (!f.isFile) return@forEach
                        // The size from the folders' names (48, 48x48, 48@2x), 0 for scalable.
                        val size = parts.firstNotNullOfOrNull { Regex("^(\\d+)(x\\d+)?(@\\dx)?$").find(it)?.groupValues?.get(1)?.toIntOrNull() } ?: 0
                        val score = when {
                            svg && (size == 0 || size >= 48) -> 0
                            !svg && size >= 96 -> 1
                            size >= 48 || (!svg && size == 0) -> 2
                            else -> 3
                        } * 10_000 - size
                        val name = n.substringBeforeLast(".svgz").substringBeforeLast(".svg").substringBeforeLast(".png")
                        val had = best[name]
                        if (had == null || score < had.first) best[name] = score to f
                    }
                }
                return best.mapValues { it.value.second }
            }
        }
    }
}
