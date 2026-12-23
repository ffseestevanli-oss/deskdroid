plugins {
    id("com.android.application")
}

// DeskDroid Debug (-PdeskdroidEdition=debug): a second app next to DeskDroid,
// for work on the next Plasma. Its own application ID, so Android gives it its
// own data folder and it never installs over or reads mainline's; not offered
// as the home app. The ID has the same length as mainline's, so prebuilt store
// packages that name /data/data/io.deskdroid.app/files can be pointed at it
// byte for byte when they're installed (Edition.kt).
val edition = (project.findProperty("deskdroidEdition") as String?) ?: "mainline"
val debugEdition = edition == "debug"
val appId = if (debugEdition) "io.deskdroid.dbg" else "io.deskdroid.app"
check(appId.length == "io.deskdroid.app".length)

android {
    namespace = "io.deskdroid.app"
    compileSdk = 36
    // Same NDK as Termux:X11's lorie module (external/termux-x11/lorie/version.gradle),
    // pinned so F-Droid's build server uses what CI uses.
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = appId
        minSdk = 29
        targetSdk = 35
        // CI passes its run number, so every build has its own version and file name.
        val build = (project.findProperty("deskdroidBuildNumber") as String?)?.toIntOrNull()
        versionCode = if (build != null) 1000 + build else 5
        versionName = "0.1.3" + (build?.let { "-build.$it" } ?: "") + (if (debugEdition) "-debug" else "")
        buildConfigField("String", "EDITION", "\"$edition\"")
        // App and accessibility-service names, so the two editions can be told apart in Android's lists.
        val label = if (debugEdition) "DeskDroid Debug" else "DeskDroid"
        resValue("string", "app_name", label)
        resValue("string", "power_menu_service_label", "$label desktop helper")
        // Debug isn't offered as the home app until it's stable: its home
        // activities' HOME and SECONDARY_HOME categories become DEFAULT.
        manifestPlaceholders["homeCategory"] =
            if (debugEdition) "android.intent.category.DEFAULT" else "android.intent.category.HOME"
        manifestPlaceholders["secondaryHomeCategory"] =
            if (debugEdition) "android.intent.category.DEFAULT" else "android.intent.category.SECONDARY_HOME"
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField(
            "String", "ROOTFS_BASE_URL",
            "\"${project.findProperty("deskdroidRootfsBaseUrl")}\""
        )
        // The app store's catalog and packages (Store.kt), a release CI publishes.
        buildConfigField(
            "String", "STORE_BASE_URL",
            "\"${project.findProperty("deskdroidStoreBaseUrl") ?: "https://github.com/ffseestevanli-oss/deskdroid/releases/download/store-latest/"}\""
        )
        buildConfigField(
            "String", "IMAGE_PUBLIC_KEY",
            "\"${project.findProperty("deskdroidImagePublicKey") ?: ""}\""
        )
    }

    // A fixed debug key (not a secret), so each CI debug build installs over
    // the last one instead of needing an uninstall that wipes the desktop.
    signingConfigs.getByName("debug") {
        storeFile = file("debug.keystore")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
    }

    buildFeatures { buildConfig = true; resValues = true }

    // Native libs are extracted at install time to nativeLibraryDir, the only
    // place an app targeting API 29+ may exec proot and its helpers from (W^X).
    // The X server finds the extracted libXlorie.so via SessionService's class path.
    packaging { jniLibs { useLegacyPackaging = true } }
    sourceSets.getByName("main").jniLibs.srcDir("build/generated/nativeTools/lib")
    sourceSets.getByName("main").jniLibs.srcDir("build/generated/ddmsgd/lib")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":lorie"))
    // DesktopActivity extends lorie's MainActivity, an AppCompatActivity; lorie only
    // has appcompat as an implementation dependency, so name it here too.
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("org.apache.commons:commons-compress:1.27.1")
    // The desktop's icons (mostly SVG) in the app drawer's Desktop Programs (DesktopPrograms.kt).
    implementation("com.caverock:androidsvg-aar:1.4")
    // Native desktop test, stage 2: the Java side of Qt for Android, which
    // QtHost.kt's Qt demo needs (Qt Quick's library registers natives on
    // QtQuickView when it loads). Only in builds made with Qt (native/nativedesk/build.sh).
    System.getenv("DESKDROID_QT_ANDROID")?.let { qt ->
        // Every Qt module's Java side (Quick, Multimedia, TextToSpeech...): a
        // module's library fails to load (JNI_OnLoad) without its classes.
        implementation(fileTree("$qt/jar") { include("Qt6Android*.jar") })
    }
}

// proot, its loader, talloc, ddtool, the GPU report tool and the virgl server,
// compiled from native/ with the NDK (native/README.md).
val buildNativeTools by tasks.registering(Exec::class) {
    val script = rootProject.file("native/build.sh")
    val abiDir = layout.buildDirectory.dir("generated/nativeTools/lib/arm64-v8a")
    val ndkDir = androidComponents.sdkComponents.ndkDirectory
    inputs.dir(rootProject.file("native"))
    outputs.dir(abiDir)
    // The folder glibc, musl and ddmask are built for (/data/data/<id>/files).
    environment("DESKDROID_APP_ID", appId)
    inputs.property("appId", appId)
    doFirst {
        commandLine(script.path, abiDir.get().asFile.path, ndkDir.get().asFile.path, "29")
    }
}
tasks.named("preBuild") { dependsOn(buildNativeTools) }

// Messages service (messages/ddmsgd), packed as libddmsgd.so so Android extracts it to
// nativeLibraryDir where it may run. Needs Go 1.26+ (GOTOOLCHAIN=auto fetches it); without
// Go the APK simply has no Messages and MessagesActivity says so.
val buildDdmsgd by tasks.registering(Exec::class) {
    val src = rootProject.file("messages/ddmsgd")
    val out = layout.buildDirectory.file("generated/ddmsgd/lib/arm64-v8a/libddmsgd.so")
    inputs.dir(src)
    outputs.file(out)
    workingDir = src
    environment("GOOS", "android"); environment("GOARCH", "arm64"); environment("CGO_ENABLED", "0")
    environment("GOTOOLCHAIN", "auto")
    commandLine("go", "build", "-trimpath", "-ldflags=-s -w", "-o", out.get().asFile.path, ".")
    onlyIf { runCatching { ProcessBuilder("go", "version").start().waitFor() == 0 }.getOrDefault(false) }
}
tasks.named("preBuild") { dependsOn(buildDdmsgd) }
