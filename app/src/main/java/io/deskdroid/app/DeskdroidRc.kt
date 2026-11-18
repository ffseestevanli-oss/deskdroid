package io.deskdroid.app

import android.content.Context
import java.io.File

/**
 * deskdroidrc, the native desktop's settings file shared with Plasma: KConfig
 * INI in XDG_CONFIG_HOME (the app's files/config), so System Settings pages
 * read and write it with KSharedConfig::openConfig("deskdroidrc").
 *   [Display]   scaling (DisplaySettings.kt, System Settings › Display Settings)
 *   [Graphics]  Backend, Available, FpsOverlay, Legacy (the GPU code)
 * Writes keep every other group and key, and go through a rename, the way
 * KConfig saves, so a reader never sees half a file.
 */
object DeskdroidRc {
    const val NAME = "deskdroidrc"

    fun file(c: Context) = File(c.filesDir, "config/$NAME")

    /** group -> key -> value; values unescaped only as far as plain numbers, words and lists need. */
    @Synchronized fun read(c: Context): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, LinkedHashMap<String, String>>()
        val f = file(c)
        if (!f.exists()) return out
        var group = ""
        runCatching { f.readLines() }.getOrDefault(emptyList()).forEach { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() || line.startsWith("#") -> {}
                line.startsWith("[") && line.endsWith("]") -> group = line.substring(1, line.length - 1)
                '=' in line -> {
                    val k = line.substringBefore('=').trim().substringBefore('[') // drop [$e] and locale marks
                    out.getOrPut(group) { LinkedHashMap() }[k] = line.substringAfter('=').trim()
                }
            }
        }
        return out
    }

    fun get(c: Context, group: String, key: String): String? = read(c)[group]?.get(key)

    /** Sets keys in one group, leaving the rest of the file as it is. Returns false if nothing changed. */
    @Synchronized fun set(c: Context, group: String, values: Map<String, String>): Boolean {
        val f = file(c)
        val lines = if (f.exists()) runCatching { f.readLines() }.getOrDefault(emptyList()).toMutableList() else mutableListOf()
        val todo = LinkedHashMap(values)
        var changed = false
        var inGroup = false
        var groupEnd = -1
        var i = 0
        while (i < lines.size) {
            val t = lines[i].trim()
            if (t.startsWith("[") && t.endsWith("]")) {
                if (inGroup) groupEnd = i
                inGroup = t == "[$group]"
            } else if (inGroup && '=' in t) {
                val k = t.substringBefore('=').trim()
                todo.remove(k)?.let { v ->
                    if (t.substringAfter('=').trim() != v) { lines[i] = "$k=$v"; changed = true }
                }
            }
            i++
        }
        if (todo.isNotEmpty()) {
            val add = todo.map { (k, v) -> "$k=$v" }
            val at = lines.indexOfFirst { it.trim() == "[$group]" }
            if (at < 0) {
                if (lines.isNotEmpty() && lines.last().isNotBlank()) lines += ""
                lines += "[$group]"; lines += add
            } else {
                // After the group's last key (before the next group's blank line, if any).
                var end = if (groupEnd > at) groupEnd else lines.size
                while (end > at + 1 && lines[end - 1].isBlank()) end--
                lines.addAll(end, add)
            }
            changed = true
        }
        if (!changed) return false
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, ".$NAME.tmp")
        tmp.writeText(lines.joinToString("\n", postfix = "\n"))
        if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
        return true
    }
}
