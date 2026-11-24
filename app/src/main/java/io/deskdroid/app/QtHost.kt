package io.deskdroid.app

import java.io.File

/**
 * Runs a Qt program of the native desktop test (the Qt demo in
 * native/nativedesk/qt, or KWin) in its own app_process, started by
 * NativeDeskActivity. The program is a library with a QtHost.run() entry point. Qt for Android expects a Java VM
 * with its Java side (Qt6Android.jar, bundled in builds made with Qt): QtCore's
 * JNI_OnLoad registers natives on those classes and asks QtNative for a class
 * loader. There is no Activity, so Qt sees no Android Context; its windows go
 * to the nativedesk compositor through DeskDroid's own platform plugin.
 *
 *   app_process / io.deskdroid.app.QtHost <nativeLibraryDir> <program.so> [arguments]
 */
object QtHost {
    @JvmStatic external fun run(args: Array<String>): Int

    @JvmStatic
    fun main(args: Array<String>) {
        val libs = args[0]
        // A Java exception here would end the process with signal 9 (Android's own
        // handler kills it) and its stack trace would only reach logcat: print it
        // to DeskDroid's log instead.
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            println("QtHost: CRASH in ${t.name}: ${android.util.Log.getStackTraceString(e).take(6000)}")
            System.out.flush()
            Runtime.getRuntime().halt(70)
        }
        val app = File(args[1]).isAbsolute || args[1].startsWith("libdd_")
        // Qt's Java side makes Handlers on the main Looper (Qt Multimedia's
        // QtAudioDeviceManager), which an app_process doesn't have. Apps get one
        // that runs on its own thread, like an Android app's UI thread beside
        // Qt's: Android's MediaPlayer delivers "prepared", "position" and
        // errors through it, so a Looper nobody runs leaves every song at 0:00.
        // KWin and plasmashell keep an idle one on their own thread.
        if (android.os.Looper.getMainLooper() == null) {
            if (app) startMainLooper() else {
                @Suppress("DEPRECATION")
                android.os.Looper.prepareMainLooper()
            }
        }
        giveQtClassLoader()
        // Qt Multimedia plays through FFmpeg in the program's own process, never
        // Android's media service (Android's backend isn't even built), so the
        // desktop's sound and video run beside Android's apps on their own.
        try { android.system.Os.setenv("QT_MEDIA_BACKEND", "ffmpeg", true) } catch (e: Throwable) { println("QtHost: no media backend setting ($e)") }
        if (app) {
            // Qt Multimedia's own messages (backend, player states, audio
            // output) go to DeskDroid's log, unless the app sets its own rules.
            try { android.system.Os.setenv("QT_LOGGING_RULES", "qt.multimedia.*=true", false) } catch (e: Throwable) { println("QtHost: no multimedia logging ($e)") }
            // Apps (not KWin or plasmashell) get an Android Context: Qt Multimedia's
            // audio output lists and follows output devices through AudioManager,
            // which needs one. QtCore reads it from QtNative when it loads, so first.
            // Made on the main Looper's thread: ActivityThread makes a Handler
            // on the Looper of the thread that constructs it.
            onMainLooper { giveQtContext() }
        }
        val t0 = System.nanoTime()
        // Core first: only the library passed to System.load gets JNI_OnLoad.
        load(File(libs, "libc++_shared.so"))
        load(File(libs, "libQt6Core_arm64-v8a.so"))
        // Apps and KIO workers load only the Qt libraries they use (lean): the
        // linker finds each one in the APK's folder by itself (no "later" in
        // 1139's logs, with libraries loaded before what they need), so loading
        // all 62 (68 MB, Designer and QmlCompiler included) up front cost every
        // launch and every file operation. Those with a JNI_OnLoad are handed
        // to System.load once they are in (javaSides). KWin and plasmashell
        // keep loading them all. A file named qthost-load-all in the home
        // folder brings the old way back for apps too.
        val lean = app && !File(System.getenv("HOME") ?: "/nonexistent", "qthost-load-all").exists()
        val qt = File(libs).listFiles { f -> f.name.startsWith("libQt6") }.orEmpty().sortedBy { it.name }
        if (lean) {
            // Qt Multimedia's Java side calls its natives back (output devices):
            // registered before anything uses it, as before.
            File(libs, "libQt6Multimedia_arm64-v8a.so").takeIf { it.exists() }?.let {
                try { load(it, quiet = true) } catch (e: UnsatisfiedLinkError) { println("QtHost: ${it.name}: ${e.message?.take(200)}") }
            }
        } else loadInAnyOrder(qt)
        // An app from DeskDroid's app store comes as a full path (qtapp.sh), its
        // own libraries next to it; the rest come from the APK.
        loadWithDependencies(File(args[1]).takeIf { it.isAbsolute } ?: File(libs, args[1]), libs)
        // Qt loads its plugins with dlopen, which skips JNI_OnLoad. The FFmpeg
        // multimedia plugin's gives FFmpeg the Java VM and registers the natives
        // its Java side calls back, so load it here first; Qt's own dlopen of
        // the same file later gets this copy.
        if (app) File(libs, "libplugins_multimedia_ffmpegmediaplugin_arm64-v8a.so").takeIf { it.exists() }?.let {
            try { loadWithDependencies(it, libs) } catch (e: UnsatisfiedLinkError) { println("QtHost: ${it.name}: ${e.message?.take(200)}") }
        }
        if (lean) javaSides(qt)
        println("QtHost: libraries loaded in ${(System.nanoTime() - t0) / 1_000_000} ms" +
            (if (lean) " (lean)" else "") + ", starting ${args[1]}")
        System.out.flush()
        System.exit(run(args.copyOfRange(2, args.size)))
    }

    /**
     * Loads a library after whatever it needs from the same directory, found
     * from the linker's own "library ... not found" errors.
     */
    private fun loadWithDependencies(lib: File, libs: String, tried: MutableSet<String> = mutableSetOf()) {
        while (true) {
            try {
                load(lib)
                return
            } catch (e: UnsatisfiedLinkError) {
                val missing = Regex("library \"([^\"]+)\" not found").find(e.message.orEmpty())?.groupValues?.get(1)
                val dep = missing?.let { File(lib.parentFile, it).takeIf { f -> f.exists() } ?: File(libs, it) }
                if (dep == null || !dep.exists() || !tried.add(dep.name)) throw e
                loadWithDependencies(dep, libs, tried)
            }
        }
    }

    /** Loads one library, saying so first: a crash while loading prints nothing else. */
    private fun load(lib: File, quiet: Boolean = false) {
        if (!quiet) {
            println("QtHost: loading ${lib.name}")
            System.out.flush()
        }
        System.load(lib.path)
    }

    /**
     * The Qt libraries the linker brought in on its own (as what the program
     * needs) go through System.load too, so the ones with a Java side
     * (JNI_OnLoad: Qt Quick's) register their natives as when every library
     * was loaded up front. For a library already in, the linker only hands
     * back the copy it has.
     */
    private fun javaSides(qt: List<File>) {
        val mapped = try {
            File("/proc/self/maps").readLines().mapNotNullTo(HashSet()) { l ->
                l.substringAfterLast('/', "").takeIf { it.startsWith("libQt6") }
            }
        } catch (e: Exception) { return }
        for (lib in qt) if (lib.name in mapped) {
            try { load(lib, quiet = true) } catch (e: UnsatisfiedLinkError) { println("QtHost: ${lib.name}: ${e.message?.take(160)}") }
        }
        println("QtHost: ${mapped.size} of ${qt.size} Qt libraries in use")
    }

    /**
     * Loads the rest of Qt's libraries, each after the ones it needs: the
     * linker may not find them on its own from this process's class loader.
     */
    private fun loadInAnyOrder(libs: List<File>) {
        var left = libs.filter { !it.name.startsWith("libQt6Core_") }
        while (left.isNotEmpty()) {
            val failed = left.filter { lib ->
                try { load(lib); false } catch (e: UnsatisfiedLinkError) {
                    if (e.message.orEmpty().contains("JNI_OnLoad")) {
                        // Its Java side is missing or failed: never loads, so leave it
                        // out; only what needs it goes without.
                        println("QtHost: skipping ${lib.name} (${e.message?.take(120)})")
                        false
                    } else {
                        println("QtHost: ${lib.name} later (${e.message?.substringAfter("library ")?.take(80)})")
                        true
                    }
                }
            }
            if (failed.size == left.size) {
                // None of these load: say why and go on without them.
                failed.forEach { println("QtHost: couldn't load ${it.name}") }
                return
            }
            left = failed
        }
    }

    /** Starts the process's main Looper on a thread of its own, and waits until it runs. */
    private fun startMainLooper() {
        val ready = java.util.concurrent.CountDownLatch(1)
        Thread({
            @Suppress("DEPRECATION")
            android.os.Looper.prepareMainLooper()
            ready.countDown()
            android.os.Looper.loop()
        }, "android-main").apply { isDaemon = true }.start()
        ready.await()
        println("QtHost: Android main Looper running on its own thread")
    }

    /** Runs [block] on the main Looper's thread and waits for it. */
    private fun onMainLooper(block: () -> Unit) {
        val looper = android.os.Looper.getMainLooper()
        if (looper == null || looper == android.os.Looper.myLooper()) return block()
        val done = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(looper).post { try { block() } finally { done.countDown() } }
        done.await()
    }

    private var service: android.app.Service? = null

    /** Stands in for the Service Qt for Android normally runs in, wrapping our Context. */
    private class HostService(base: android.content.Context) : android.app.Service() {
        init { attachBaseContext(base) }
        override fun onBind(intent: android.content.Intent?): android.os.IBinder? = null
    }

    private var application: android.app.Application? = null

    /** The Application an app process would have, so getApplicationContext() isn't null. */
    private class HostApplication(base: android.content.Context) : android.app.Application() {
        init { attachBaseContext(base) }
    }

    /**
     * Gives the package's LoadedApk an Application. Without one,
     * getApplicationContext() is null, and services made from this Context
     * keep that null: AudioManager.setMode() then throws, so Qt Multimedia
     * has no output device and plays nothing.
     */
    private fun giveApplication(thread: Any, threadClass: Class<*>, context: android.content.Context) {
        try {
            val app = HostApplication(context)
            val loadedApk = Class.forName("android.app.ContextImpl").getDeclaredField("mPackageInfo")
                .apply { isAccessible = true }.get(context)
            if (loadedApk != null) {
                loadedApk.javaClass.getDeclaredField("mApplication").apply { isAccessible = true }.set(loadedApk, app)
            }
            threadClass.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(thread, app)
            application = app
        } catch (e: Throwable) {
            println("QtHost: no Application for Qt's Context (${e.cause ?: e})")
        }
    }

    /**
     * An app_process has no Context. This one is made like a system process
     * makes its own (ActivityThread's system context), then narrowed to
     * DeskDroid's package, and handed to Qt as its Service (QtNative.setService).
     */
    private fun giveQtContext() {
        try {
            val threadClass = Class.forName("android.app.ActivityThread")
            val thread = threadClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            threadClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, thread)
            val system = threadClass.getDeclaredMethod("getSystemContext").apply { isAccessible = true }
                .invoke(thread) as android.content.Context
            val context = system.createPackageContext(BuildConfig.APPLICATION_ID, android.content.Context.CONTEXT_IGNORE_SECURITY)
            giveApplication(thread, threadClass, context)
            val native = Class.forName("org.qtproject.qt.android.QtNative")
            // QtNative keeps only a weak reference.
            service = HostService(context)
            native.getDeclaredMethod("setService", android.app.Service::class.java).apply { isAccessible = true }
                .invoke(null, service)
            println("QtHost: gave Qt an Android Context")
        } catch (e: Throwable) {
            println("QtHost: no Android Context for Qt (${e.cause ?: e})")
        }
    }

    /** QtNative.classLoader() normally comes from Qt's loader; point it at ours. */
    private fun giveQtClassLoader() {
        val loader = QtHost::class.java.classLoader
        try {
            val native = Class.forName("org.qtproject.qt.android.QtNative")
            val setter = native.declaredMethods.firstOrNull {
                it.name == "setClassLoader" && it.parameterTypes.contentEquals(arrayOf(ClassLoader::class.java))
            }
            if (setter != null) {
                setter.isAccessible = true
                setter.invoke(null, loader)
                return
            }
            val field = native.declaredFields.firstOrNull { it.type == ClassLoader::class.java }
            if (field != null) {
                field.isAccessible = true
                field.set(null, loader)
            } else {
                println("QtHost: QtNative has no class loader to set")
            }
        } catch (e: Throwable) {
            println("QtHost: Qt's Java classes are missing: $e")
        }
    }
}
