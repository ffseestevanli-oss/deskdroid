package io.deskdroid.app

import android.content.Context
import android.os.FileObserver
import java.io.File

/**
 * How the native desktop's Linux programs (Flathub and store apps) get the GPU.
 * Every backend except "software" is the same GPU server (virglrenderer's vtest
 * server, native/virgl, VenusServer.startServer), which the apps reach with
 * Mesa's virpipe driver (native/flatpak/adpk-run.sh); what changes is what the
 * server draws with:
 *
 *  - virgl:    the phone's own GLES driver, the one KWin uses. Apps get up to
 *              OpenGL 4.x core on GLES 3.2 phones, limited by what GLES lacks.
 *  - zink:     DeskDroid HD (dd-hd), our GL layer: Mesa's Zink (native/mesa) turns the
 *              server's desktop OpenGL into Vulkan for the phone's own Vulkan
 *              driver, through the GPU bridge (native/gpubridge), which applies
 *              the GPU quirks file. Meant for PowerVR, whose GLES driver refuses
 *              things desktop apps rely on.
 *  - venus:    DeskDroid HD's Vulkan side, experimental: apps get Vulkan through
 *              Mesa's Venus driver (adpk-run.sh), and OpenGL through Zink in the
 *              app on top of it; the server runs the Vulkan calls on the phone's
 *              driver through the same GPU bridge and quirks file (virgl patch
 *              0020). Needs the driver to share memory with the app (dma-buf,
 *              or AHardwareBuffer: VenusServer.memoryMode).
 *  - turnip:   Adreno's open driver. Only the proot desktop uses it
 *              (GpuProfile, deskdroid-session); listed when its Mesa is installed.
 *  - software: no server; Mesa's llvmpipe in each app.
 *
 * The choice lives in deskdroidrc (DeskdroidRc), [Graphics] (Plasma's Display
 * Settings page writes it): Backend (auto, virgl, zink, venus, turnip, software),
 * Legacy (true: build 1115's GPU setup, virgl with DESKDROID_VIRGL_LEGACY=1)
 * and FpsOverlay (true: Mesa's frame counter in each app's corner). The app
 * writes Available, the backends this phone and build can use. Settings' old
 * "GPU for Linux apps" switch off still means software.
 */
object GpuBackend {
    const val GROUP = "Graphics"

    fun configFile(c: Context) = DeskdroidRc.file(c)

    /** The bundled quirks file (assets/gpu-quirks.conf) and the user's own, read in that order. */
    fun quirksFiles(c: Context) = listOf(File(c.filesDir, "gpu/gpu-quirks.conf"), File(File(c.filesDir, "config"), "deskdroid-gpu-quirks.conf"))

    /** What the GPU bridge writes about the Vulkan driver (DD_GPU_REPORT), for Save log. */
    fun vulkanReport(c: Context) = File(c.filesDir, "gpu/vulkan-report.txt")

    class Choice(val backend: String, val legacy: Boolean, val fps: Boolean, val asked: String)

    fun hasZink(c: Context): Boolean {
        val libs = File(c.applicationInfo.nativeLibraryDir)
        return File(libs, "libEGL_dd.so").exists() && File(libs, "libdd_vkbridge.so").exists() &&
            (libs.listFiles()?.any { it.name.startsWith("libgallium-") } ?: false)
    }

    /** The Venus server (either memory mode), the apps' Venus driver and the GPU bridge. */
    fun hasVenus(c: Context): Boolean {
        val libs = File(c.applicationInfo.nativeLibraryDir)
        return File(libs, "libdd_vulkan_virtio.so").exists() && File(libs, "libdd_vkbridge.so").exists() &&
            (File(libs, "libvirgl_render_server.so").exists() || File(libs, "libvirgl_render_server_ahb.so").exists())
    }

    fun hasVenusAhb(c: Context) = File(c.applicationInfo.nativeLibraryDir, "libvirgl_render_server_ahb.so").exists()

    /**
     * Venus's memory sharing for DeskDroid HD: Settings' choice if set, else the
     * quirks file's DD_VENUS_MEMORY (PowerVR: ahb, its dma-buf export fails),
     * else AHardwareBuffer once dma-buf has failed this session ([failed]), else
     * what the driver says (VenusServer.memoryMode).
     */
    fun venusMemory(c: Context, failed: Boolean): String {
        val pref = Prefs.venusMemory(c)
        if (pref == "dmabuf" || pref == "ahb") return pref
        val ahb = hasVenusAhb(c)
        if (ahb && (failed || quirkEnv(c)["DD_VENUS_MEMORY"] == "ahb")) return "ahb"
        return VenusServer.memoryMode(c, Paths(c))
    }

    fun available(c: Context): List<String> = buildList {
        add("auto"); add("virgl")
        if (hasZink(c)) add("zink")
        if (hasVenus(c)) add("venus")
        if (GpuProfile.hasKgsl() && File(Paths(c).rootfs, "opt/deskdroid-mesa/lib").exists()) add("turnip")
        add("software")
    }

    /** The backend to start now, from the config file and what's available. */
    fun choose(c: Context): Choice {
        val cfg = DeskdroidRc.read(c)[GROUP].orEmpty()
        val asked = cfg["Backend"]?.lowercase()?.trim().orEmpty().ifEmpty { "auto" }
            .let { when (it) { "dd-hd" -> "zink"; "dd-hd-venus" -> "venus"; else -> it } } // DeskDroid HD's own names
        val legacy = cfg["Legacy"]?.trim() == "true"
        val fps = cfg["FpsOverlay"]?.trim() == "true"
        val avail = available(c)
        val backend = when {
            !Prefs.linuxAppsGpu(c) -> "software"
            legacy -> "virgl"
            asked !in avail -> "virgl"
            // Auto stays on Android's GLES until dd-hd has been proven
            // on a phone; Display Settings picks the layer by name meanwhile.
            asked == "auto" -> "virgl"
            // Turnip serves the proot desktop only; native apps keep virgl.
            asked == "turnip" -> "virgl"
            else -> asked
        }
        return Choice(backend, legacy, fps, asked)
    }

    fun describe(backend: String) = when (backend) {
        "zink" -> "DeskDroid HD, dd-hd (desktop OpenGL through Zink on the phone's Vulkan driver)"
        "venus" -> "DeskDroid HD Venus, experimental (apps' Vulkan through Venus to the phone's Vulkan driver)"
        "virgl" -> "Android's GLES (virgl)"
        "turnip" -> "Adreno (Turnip)"
        else -> "software (llvmpipe)"
    }

    /** Writes Available and copies the bundled quirks file; called as the desktop starts. */
    fun prepare(c: Context) {
        try {
            File(c.filesDir, "gpu").mkdirs()
            c.assets.open("gpu-quirks.conf").use { input ->
                File(c.filesDir, "gpu/gpu-quirks.conf").outputStream().use { input.copyTo(it) }
            }
        } catch (e: Exception) {
            AppLog.i("[gpu] couldn't copy the GPU quirks file: $e")
        }
        try { DeskdroidRc.set(c, GROUP, mapOf("Available" to available(c).joinToString(","))) } catch (e: Exception) {
            AppLog.i("[gpu] couldn't write deskdroidrc: $e")
        }
    }

    /**
     * The environment the GPU server needs for [backend], on top of
     * VenusServer.startServer's. The quirks files' env lines for the
     * sections matching this phone's GPU come last, so they can override.
     */
    fun serverEnv(c: Context, choice: Choice): Map<String, String> {
        val env = linkedMapOf<String, String>()
        if (choice.legacy) env["DESKDROID_VIRGL_LEGACY"] = "1"
        val libs = File(c.applicationInfo.nativeLibraryDir)
        if (choice.backend == "venus") {
            // The render server opens the GPU bridge instead of libvulkan (virgl patch 0020).
            env["DD_VK_LIBRARY"] = File(libs, "libdd_vkbridge.so").path
            env["DD_VK_REAL"] = "libvulkan.so"
            env["DD_GPU_QUIRKS"] = quirksFiles(c).joinToString(":") { it.path }
            env["DD_GPU_REPORT"] = vulkanReport(c).path
            return env
        }
        if (choice.backend != "zink") return env
        val cache = File(c.cacheDir, "mesa").apply { mkdirs() }
        env["LD_LIBRARY_PATH"] = libs.path // libEGL_dd.so needs libgallium-*.so beside it
        env["DD_VIRGL_EGL"] = File(libs, "libEGL_dd.so").path
        env["DD_VIRGL_DESKTOP_GL"] = "1"
        env["MESA_LOADER_DRIVER_OVERRIDE"] = "zink"
        env["GALLIUM_DRIVER"] = "zink"
        env["ZINK_VULKAN_LIB"] = File(libs, "libdd_vkbridge.so").path
        env["DD_VK_REAL"] = "libvulkan.so"
        env["DD_GPU_QUIRKS"] = quirksFiles(c).joinToString(":") { it.path }
        env["DD_GPU_REPORT"] = vulkanReport(c).path
        // Zink's compiled pipelines, kept between runs: the second start of a game is the smooth one.
        env["MESA_SHADER_CACHE_DIR"] = cache.path
        env["XDG_CACHE_HOME"] = c.cacheDir.path
        env.putAll(quirkEnv(c))
        return env
    }

    /** env = NAME=value lines from the quirks files' sections that match this phone's GPU. */
    fun quirkEnv(c: Context): Map<String, String> {
        val gpu = (PhoneInfo.gpuKey() + " " + (PhoneInfo.gpuName() ?: "")).lowercase()
        val out = linkedMapOf<String, String>()
        for (f in quirksFiles(c)) {
            if (!f.exists()) continue
            var section = ""
            var match = false
            f.readLines().forEach { raw ->
                val line = raw.substringBefore('#').trim()
                when {
                    line.startsWith("[") && line.endsWith("]") -> {
                        section = line.substring(1, line.length - 1).trim()
                        match = section == "*"
                    }
                    "=" in line -> {
                        val k = line.substringBefore('=').trim()
                        val v = line.substringAfter('=').trim()
                        if (k == "match-name" && v.isNotEmpty() && v.lowercase() in gpu) match = true
                        if (k == "match-android" && v.isNotEmpty() && v.lowercase() in gpu) match = true
                        if (k == "env" && match && "=" in v) out[v.substringBefore('=').trim()] = v.substringAfter('=').trim()
                    }
                }
            }
        }
        return out
    }

    /** Lines for the client side (adpk-run.sh reads $XDG_RUNTIME_DIR/gpu.env). */
    fun writeClientEnv(runtime: File, choice: Choice) {
        val lines = buildList {
            add("# Written by DeskDroid (GpuBackend.kt) for adpk-run.sh: the GPU backend's settings for apps.")
            add("DESKDROID_GPU_BACKEND=${choice.backend}")
            // Venus is experimental: its driver and Mesa's loaders say what they
            // do in each app's run.log (Save log, More logs), so a crash shows how
            // far the app got (instance, device, Zink, memory).
            if (choice.backend == "venus") {
                add("VN_DEBUG=vtest,init,result,log_ctx_info")
                add("LIBGL_DEBUG=verbose")
                add("EGL_LOG_LEVEL=debug")
                add("MESA_LOG_LEVEL=debug")
            }
            if (choice.fps) add("GALLIUM_HUD=simple,fps")
        }
        try { File(runtime, "gpu.env").writeText(lines.joinToString("\n") + "\n") } catch (e: Exception) {
            AppLog.i("[gpu] couldn't write gpu.env: $e")
        }
    }

    /** For Save log: what was asked, what runs, and what the Vulkan driver said. */
    fun summary(c: Context): String {
        val ch = choose(c)
        val sb = StringBuilder("\n== GPU\n")
        sb.appendLine("GPU: ${PhoneInfo.gpuName() ?: "unknown"} (ro.hardware.egl=${PhoneInfo.gpuKey().ifEmpty { "unset" }})")
        sb.appendLine("Backend asked: ${ch.asked}${if (ch.legacy) ", Legacy on" else ""}; running: ${describe(ch.backend)}")
        sb.appendLine("Available: ${available(c).joinToString(", ")}; FPS overlay: ${if (ch.fps) "on" else "off"}")
        quirkEnv(c).takeIf { it.isNotEmpty() }?.let { sb.appendLine("Quirks env: " + it.entries.joinToString(" ") { e -> "${e.key}=${e.value}" }) }
        vulkanReport(c).takeIf { it.exists() }?.let { sb.append(it.readText().take(20_000)) }
        return sb.toString()
    }

    /** Calls [onChange] when the Display Settings page saves deskdroidrc. */
    fun watch(c: Context, onChange: () -> Unit): FileObserver {
        val dir = configFile(c).parentFile!!.apply { mkdirs() }
        var last = choose(c).let { "${it.backend}/${it.legacy}/${it.fps}" }
        @Suppress("DEPRECATION")
        return object : FileObserver(dir.path, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path != "deskdroidrc") return
                val now = choose(c).let { "${it.backend}/${it.legacy}/${it.fps}" }
                if (now == last) return
                last = now
                onChange()
            }
        }.apply { startWatching() }
    }
}
