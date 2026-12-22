#!/usr/bin/env bash
# Builds the native desktop test (compositor.c as the JNI library
# libnativedesk.so, testclient.c as the executable libnativedesk_client.so)
# into <outdir>. Android-only: it links the NDK's EGL, GLES and
# AHardwareBuffer libraries.
# With DESKDROID_QT_ANDROID (Qt for Android, arm64) and DESKDROID_QT_HOST (the
# matching desktop Qt) set, also builds the Qt demo (qt/) as
# libnativedesk_qt.so and copies the Qt libraries it needs next to it. When
# that Qt is DeskDroid's own build with KWin (native/plasma), bundles KWin too.
#   native/nativedesk/build.sh <outdir> <ndk-dir> [api-level]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
# The app's files folder: DeskDroid Debug's is io.deskdroid.dbg's (app/build.gradle.kts).
FILES="/data/data/${DESKDROID_APP_ID:-io.deskdroid.app}/files"
OUT="$(mkdir -p "$1" && cd "$1" && pwd)"
NDK="$2"
API="${3:-29}"
host="$(uname -s | tr A-Z a-z)-x86_64"
BIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
CC="$BIN/aarch64-linux-android$API-clang"
FLAGS=(-O2 -Wall -Wextra -Wno-unused-result "-ffile-prefix-map=$HERE=." -Wl,--build-id=none -Wl,-z,noexecstack)

"$CC" "${FLAGS[@]}" -shared -fPIC "$HERE/compositor.c" -o "$OUT/libnativedesk.so" \
  -landroid -lnativewindow -lEGL -lGLESv2 -llog
"$CC" "${FLAGS[@]}" -fPIE -pie "$HERE/testclient.c" -o "$OUT/libnativedesk_client.so" \
  -lnativewindow -lEGL -lGLESv2 -lm
"$BIN/llvm-strip" --strip-unneeded "$OUT/libnativedesk.so" "$OUT/libnativedesk_client.so"

if [ -n "${DESKDROID_QT_ANDROID:-}" ]; then
  echo "== native desktop test: Qt demo ($DESKDROID_QT_ANDROID)"
  WORK="$(mktemp -d)"
  trap 'rm -rf "$WORK"' EXIT
  cmake -S "$HERE/qt" -B "$WORK" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$DESKDROID_QT_ANDROID/lib/cmake/Qt6/qt.toolchain.cmake" \
    -DQT_HOST_PATH="$DESKDROID_QT_HOST" -DANDROID_NDK_ROOT="$NDK" -DANDROID_SDK_ROOT="${ANDROID_HOME:-}"
  cmake --build "$WORK"
  install -m 755 "$WORK/libnativedesk_qt.so" "$OUT/libnativedesk_qt.so"
  "$BIN/llvm-strip" --strip-unneeded "$OUT/libnativedesk_qt.so"
  # Every Qt library it needs, directly or through another Qt library.
  todo=("$OUT/libnativedesk_qt.so")
  while [ ${#todo[@]} -gt 0 ]; do
    f="${todo[0]}"; todo=("${todo[@]:1}")
    for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\(libQt6[^]]*\)\].*/\1/p'); do
      [ -e "$OUT/$lib" ] && continue
      install -m 644 "$DESKDROID_QT_ANDROID/lib/$lib" "$OUT/"
      echo "   + $lib"
      todo+=("$OUT/$lib")
    done
  done
  install -m 644 "$NDK/toolchains/llvm/prebuilt/$host/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so" "$OUT/"

  # Stage 3: KWin, when the Qt is DeskDroid's own build (native/plasma), which
  # has it. Everything libkwin_wayland.so needs from that prefix goes next to
  # it. APKs only carry files named lib*.so, so versioned names (libfoo.so.6)
  # lose the version. And Android has its own libinput, libdrm, libexpat...,
  # which ours would shadow (app_process itself then fails to link), so
  # libraries other than Qt's, KDE's and KWin's get a libdd_ prefix. Both
  # renames apply to the files, their sonames and what the libraries ask for.
  if [ -e "$DESKDROID_QT_ANDROID/lib/libkwin_wayland.so" ]; then
    echo "== native desktop test: KWin"
    command -v patchelf >/dev/null || { echo "patchelf is needed to bundle KWin"; exit 1; }
    sysroot="$NDK/toolchains/llvm/prebuilt/$host/sysroot/usr/lib/aarch64-linux-android"
    unversioned() { echo "${1%%.so*}.so"; }
    # A store package: files in a fixed order with fixed times, so a package
    # whose files didn't change keeps its checksum from build to build.
    storezip() {
      (cd "$1" && find . -type f -exec touch -h -d @315532800 {} + && find . -type f | LC_ALL=C sort | zip -q -X "$2" -@)
    }
    # app.json: what the package is, so the package on its own (an .adpk,
    # DeskDroid's package file) can be installed without the catalog (Store.kt).
    storemanifest() {
      python3 -c 'import json, sys; print(json.dumps(dict(format=1, id=sys.argv[1], name=sys.argv[2], summary=sys.argv[3], version=sys.argv[4])))' \
        "$2" "$3" "$4" "$5" > "$1/app.json"
    }
    bundlename() {
      local n; n="$(unversioned "$1")"
      case "$n" in libdd_*|libQt6*|libKF6*|libkwin*|libkdecorations*|libKWayland*|libplasmashell*) echo "$n" ;; *) echo "libdd_${n#lib}" ;; esac
    }
    install -m 755 "$DESKDROID_QT_ANDROID/lib/libkwin_wayland.so" "$OUT/libkwin_wayland.so"
    # The Qt libraries already copied count too: some need non-Qt libraries
    # (QtDBus needs libdbus-1).
    bundled=("$OUT/libkwin_wayland.so" "$OUT/libnativedesk_qt.so" "$OUT"/libQt6*.so)
    # Stage 4: plasmashell, a library started by QtHost like KWin.
    if [ -e "$DESKDROID_QT_ANDROID/lib/libplasmashell.so" ]; then
      install -m 755 "$DESKDROID_QT_ANDROID/lib/libplasmashell.so" "$OUT/libplasmashell.so"
      bundled+=("$OUT/libplasmashell.so")
    fi
    # Stage 5: apps, built as libraries too (native/plasma/apps/as-library.py),
    # each started by its command bin/<app>, a link to libdd_qtapp.so (qtapp.sh).
    apps=()
    # Apps in DeskDroid's app store instead of the APK: packaged below.
    # The ones from other repositories (native/store/apps.json) are built into
    # the prefix by native/store/build-apps.sh first.
    store_apps=(gwenview kate kcalc $(jq -r '.apps[].id' "$HERE/../store/apps.json" 2>/dev/null))
    # Store apps that are whole folders of programs and libraries, packaged below too.
    store_programs=()
    [ -x "$DESKDROID_QT_ANDROID/bin/gimp-3.2" ] && store_programs+=(gimp)
    # Etherium (Firefox, native/firefox, published by firefox.yml) is in the
    # store too, run through ddmask like GIMP.
    [ -n "${DESKDROID_FIREFOX:-}" ] && [ -e "$DESKDROID_FIREFOX" ] && store_programs+=(firefox)
    for app in dolphin kioworker konsole ksmserver-logout-greeter kwrite systemsettings kcolorschemeeditor steam-assistant software ksplashqml; do
      [ -e "$DESKDROID_QT_ANDROID/lib/lib$app.so" ] || continue
      install -m 755 "$DESKDROID_QT_ANDROID/lib/lib$app.so" "$OUT/libdd_$app.so"
      bundled+=("$OUT/libdd_$app.so"); apps+=("$app")
    done
    printf '%s\n' "${apps[@]}" > "$WORK/apps.txt"
    # Stage 6: GTK programs (towards Firefox), plain executables named like
    # libraries (the APK's library folder is where Android lets apps run
    # programs from), started as bin/<name> (gtkapps.txt).
    : > "$WORK/gtkapps.txt"
    if [ -e "$DESKDROID_QT_ANDROID/lib/pkgconfig/gtk+-3.0.pc" ]; then
      gtkflags="$(PKG_CONFIG_LIBDIR="$DESKDROID_QT_ANDROID/lib/pkgconfig:$DESKDROID_QT_ANDROID/share/pkgconfig" \
        PKG_CONFIG_SYSROOT_DIR= pkg-config --cflags --libs gtk+-3.0)"
      "$BIN/aarch64-linux-android$API-clang" -O2 -fPIE -pie -o "$OUT/libdd_gtktest.so" "$HERE/gtktest.c" \
        -L"$DESKDROID_QT_ANDROID/lib" $gtkflags
      # Not in the menu any more (GIMP and Etherium are the real GTK apps), but
      # still built: it keeps GTK's libraries in the APK, which the store's
      # GTK programs use instead of carrying their own.
      bundled+=("$OUT/libdd_gtktest.so")
      echo "   gtk: libraries (gtktest, not in the menu)"
    fi
    if [ ${#apps[@]} -gt 0 ]; then
      install -m 755 "$HERE/qtapp.sh" "$OUT/libdd_qtapp.so"
      # Open with Android app: bin/android-open (android-open.sh).
      install -m 755 "$HERE/android-open.sh" "$OUT/libdd_android-open.so"
      # The app store's programs (GIMP...): bin/<app> (store-program.sh).
      install -m 755 "$HERE/store-program.sh" "$OUT/libdd_store-program.so"
      # GIO's launcher for GTK programs opening files and folders (gio-launch-desktop.sh).
      install -m 755 "$HERE/gio-launch-desktop.sh" "$OUT/libdd_gio-launch-desktop.so"
      echo "   apps: ${apps[*]}"
    fi
    # Plugins (Qt's Wayland client, KDE's and KWin's), also flat in the
    # library folder: Qt and KDE on Android look there for files named
    # libplugins_<plugin folder, / as _>_<name>.so. Qt's Android build names
    # its plugins that way already. Android's own platform plugin stays out.
    # The D-Bus session bus, a program shipped under a library's name.
    if [ -e "$DESKDROID_QT_ANDROID/bin/dbus-daemon" ]; then
      install -m 755 "$DESKDROID_QT_ANDROID/bin/dbus-daemon" "$OUT/libdd_dbus-daemon.so"
      bundled+=("$OUT/libdd_dbus-daemon.so")
    fi
    # dbus-send, for Set as Wallpaper (set-wallpaper.sh asks plasmashell).
    if [ -e "$DESKDROID_QT_ANDROID/bin/dbus-send" ]; then
      install -m 755 "$DESKDROID_QT_ANDROID/bin/dbus-send" "$OUT/libdd_dbus-send.so"
      bundled+=("$OUT/libdd_dbus-send.so")
      install -m 755 "$HERE/set-wallpaper.sh" "$OUT/libdd_set-wallpaper.so"
    fi
    plugins=0
    : > "$WORK/plugins.txt" # flat name, then the path under plugins/ (KDE looks there by namespace)
    if [ -d "$DESKDROID_QT_ANDROID/plugins" ]; then
      while IFS= read -r rel; do
        dir="$(dirname "$rel")"; base="$(basename "$rel")"
        case "$base" in
          libplugins_*) name="$base" ;;
          *) name="libplugins_${dir//\//_}_${base#lib}" ;;
        esac
        # KDE plugins installed flat (kcoreaddons_add_plugin's Android
        # naming) go back into their namespace folder, where KDE looks.
        linkrel="$rel"
        if [ "$dir" = . ]; then
          for ns in kf6/packagestructure kf6/urifilters kf6/kiod kf6/kio_dnd kf6/kio kf6/kded kf6/parts kf6/thumbcreator kf6/kfileitemaction kf6/kfilemetadata \
                    kwin/effects/plugins kwin/plugins plasma/kcms/systemsettings_qwidgets plasma/kcms/systemsettings plasma/applets plasma/containmentactions plasma5support/dataengine org.kde.kdecoration3; do
            flatns="libplugins_${ns//\//_}_"
            case "$base" in "$flatns"*) linkrel="$ns/${base#"$flatns"}"; break ;; esac
          done
        fi
        case "$rel" in platforms/*) case "$base" in *wayland*) ;; *) continue ;; esac ;; esac
        # Discover was removed (Agora is the app store); a cached prefix may still have its plugins.
        case "$rel" in discover/*|*discover*) continue ;; esac
        install -m 644 "$DESKDROID_QT_ANDROID/plugins/$rel" "$OUT/$name"
        bundled+=("$OUT/$name"); plugins=$((plugins + 1))
        printf '%s\t%s\n' "$name" "$linkrel" >> "$WORK/plugins.txt"
      done < <(cd "$DESKDROID_QT_ANDROID/plugins" && find . -name '*.so' | sed 's|^\./||' | sort)
      echo "   $plugins plugins"
    fi
    # QML modules (Qt's, KDE's), for plasmashell: their plugins flat in the
    # library folder like the others (libqml_<path, / as _>.so), the rest
    # (qmldir, .qml files) in the data; the app links each plugin back under
    # its own name next to its qmldir, where Qt looks for it.
    : > "$WORK/qml.txt"
    # Qt's modules are in <prefix>/qml, KDE's may be in <prefix>/lib/qml.
    qmlroots=()
    for d in "$DESKDROID_QT_ANDROID" "$DESKDROID_QT_ANDROID/lib"; do [ -d "$d/qml" ] && qmlroots+=("$d"); done
    if [ -e "$OUT/libplasmashell.so" ] && [ ${#qmlroots[@]} -gt 0 ]; then
      qmlskip='^(QtTest|QtWayland|Qt3D|QtQuick3D|QtMultimedia|QtQuick/VirtualKeyboard|QtQuick/Scene[23]D|QtQuick/Controls/(Imagine|FluentWinUI3|iOS|macOS|Windows))(/|$)'
      qmlplugins=0
      for root in "${qmlroots[@]}"; do
        while IFS= read -r rel; do
          name="libqml_$(echo "${rel%.so}" | tr '/' '_').so"
          install -m 644 "$root/qml/$rel" "$OUT/$name"
          bundled+=("$OUT/$name"); qmlplugins=$((qmlplugins + 1))
          printf '%s\t%s\n' "$name" "$rel" >> "$WORK/qml.txt"
        done < <(cd "$root/qml" && find . -name '*.so' | sed 's|^\./||' | grep -Ev "$qmlskip" | grep -v '^org/kde/discover' | sort)
      done
      echo "   $qmlplugins QML plugins"
    fi
    todo=("${bundled[@]}")
    while [ ${#todo[@]} -gt 0 ]; do
      f="${todo[0]}"; todo=("${todo[@]:1}")
      for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
        [ -e "$sysroot/$API/$(unversioned "$lib")" ] || [ -e "$sysroot/$(unversioned "$lib")" ] && continue # Android's own
        name="$(bundlename "$lib")"
        [ -e "$OUT/$name" ] && continue
        src="$DESKDROID_QT_ANDROID/lib/$lib"
        # The NDK's own runtime libraries (libomp, for code built with OpenMP).
        [ -e "$src" ] || src="$(find "$NDK/toolchains/llvm/prebuilt/$host/lib" -path '*aarch64*' -name "$lib" 2>/dev/null | head -1)"
        if [ ! -e "$src" ]; then echo "   ? $lib (not in the prefix)"; continue; fi
        install -m 644 "$src" "$OUT/$name"
        echo "   + $name"
        bundled+=("$OUT/$name")
        todo+=("$src")
      done
    done
    for f in "${bundled[@]}"; do
      args=()
      for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
        name="$(bundlename "$lib")"
        [ "$name" != "$lib" ] && [ -e "$OUT/$name" ] && args+=(--replace-needed "$lib" "$name")
      done
      soname="$("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Library soname: \[\([^]]*\)\].*/\1/p')"
      [ -n "$soname" ] && [ "$soname" != "$(basename "$f")" ] && args+=(--set-soname "$(basename "$f")")
      [ ${#args[@]} -gt 0 ] && patchelf --page-size 16384 "${args[@]}" "$f"
      "$BIN/llvm-strip" --strip-unneeded "$f"
    done
    echo "   ${#bundled[@]} libraries, $(du -ch "${bundled[@]}" | tail -1 | cut -f1)"
    # The app store's packages (StoreActivity.kt installs them): one zip per
    # app with its library, the libraries it needs that the APK doesn't have
    # (lib/), its menu entry, icons and data (share/), and its catalog entry.
    # They go next to the APK's libraries' folder; CI publishes them.
    STORE_OUT="$(dirname "$(dirname "$OUT")")/store"
    rm -rf "$STORE_OUT" && mkdir -p "$STORE_OUT"
    store_entries=()
    for app in "${store_apps[@]}"; do
      [ -e "$DESKDROID_QT_ANDROID/lib/lib$app.so" ] || continue
      pkg="$WORK/store/$app"; rm -rf "$pkg"; mkdir -p "$pkg/lib" "$pkg/share"
      install -m 644 "$DESKDROID_QT_ANDROID/lib/lib$app.so" "$pkg/lib/libdd_$app.so"
      todo=("$pkg/lib/libdd_$app.so"); own=("$pkg/lib/libdd_$app.so")
      while [ ${#todo[@]} -gt 0 ]; do
        f="${todo[0]}"; todo=("${todo[@]:1}")
        for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
          [ -e "$sysroot/$API/$(unversioned "$lib")" ] || [ -e "$sysroot/$(unversioned "$lib")" ] && continue
          name="$(bundlename "$lib")"
          [ -e "$OUT/$name" ] || [ -e "$pkg/lib/$name" ] && continue
          src="$DESKDROID_QT_ANDROID/lib/$lib"
          if [ ! -e "$src" ]; then echo "   ? $lib (for $app, not in the prefix)"; continue; fi
          install -m 644 "$src" "$pkg/lib/$name"
          own+=("$pkg/lib/$name"); todo+=("$src")
        done
      done
      for f in "${own[@]}"; do
        args=()
        for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
          name="$(bundlename "$lib")"
          [ "$name" != "$lib" ] && { [ -e "$OUT/$name" ] || [ -e "$pkg/lib/$name" ]; } && args+=(--replace-needed "$lib" "$name")
        done
        soname="$("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Library soname: \[\([^]]*\)\].*/\1/p')"
        [ -n "$soname" ] && [ "$soname" != "$(basename "$f")" ] && args+=(--set-soname "$(basename "$f")")
        [ ${#args[@]} -gt 0 ] && patchelf --page-size 16384 "${args[@]}" "$f"
        "$BIN/llvm-strip" --strip-unneeded "$f"
      done
      (cd "$DESKDROID_QT_ANDROID" && for d in share/applications/*"$app"*.desktop share/"$app" share/kxmlgui5/"$app" \
          share/icons/hicolor/*/apps/"$app".* share/config.kcfg/"$app"* share/metainfo/*"$app"*; do
        [ -e "$d" ] && mkdir -p "$pkg/$(dirname "$d")" && cp -r "$d" "$pkg/$d"
      done; true)
      desktop="$(ls "$pkg"/share/applications/*.desktop 2>/dev/null | head -1)"
      title="$(sed -n 's/^Name=//p' "$desktop" | head -1)"; summary="$(sed -n 's/^GenericName=//p' "$desktop" | head -1)"
      version="$(sed -n 's/.*<release version="\([^"]*\)".*/\1/p' "$pkg"/share/metainfo/*"$app"* 2>/dev/null | head -1)"
      echo "$app" > "$pkg/app.txt"
      storemanifest "$pkg" "$app" "${title:-$app}" "$summary" "${version:-}"
      rm -f "$STORE_OUT/$app.zip"; storezip "$pkg" "$STORE_OUT/$app.zip"
      size="$(stat -c %s "$STORE_OUT/$app.zip")"; sha="$(sha256sum "$STORE_OUT/$app.zip" | cut -d' ' -f1)"
      cp "$(ls "$pkg"/share/icons/hicolor/128x128/apps/"$app".png "$pkg"/share/icons/hicolor/*/apps/"$app".png 2>/dev/null | head -1)" "$STORE_OUT/$app.png" 2>/dev/null || true
      # Built from another repository: which commit (store-watch.yml compares it with upstream).
      source=""
      if [ -s "$DESKDROID_QT_ANDROID/share/deskdroid-store/$app.source" ]; then
        read -r srcrepo srcsha < "$DESKDROID_QT_ANDROID/share/deskdroid-store/$app.source"
        source="$(printf ',"repo":"%s","commit":"%s"' "$srcrepo" "$srcsha")"
      fi
      store_entries+=("$(printf '{"id":"%s","name":"%s","summary":"%s","version":"%s","size":%s,"sha256":"%s","file":"%s.zip","icon":"%s.png"%s}' \
        "$app" "${title:-$app}" "$summary" "${version:-}" "$size" "$sha" "$app" "$app" "$source")")
      echo "   store: $app ($(du -h "$STORE_OUT/$app.zip" | cut -f1), ${#own[@]} libraries)"
    done
    # Store programs: a folder (program/) with the app's programs, its plug-ins
    # and modules, the libraries they need that the APK doesn't have (lib/,
    # under the APK's naming) and its data, started through Android's linker
    # (store-program.sh, with program.txt and program.env); its menu entry and
    # icons (share/) as for the other apps.
    for app in "${store_programs[@]}"; do
      pkg="$WORK/store/$app"; rm -rf "$pkg"; P="$pkg/program"; mkdir -p "$P/bin" "$P/lib" "$pkg/share"
      case "$app" in
        gimp)
          # GIMP finds its data, plug-ins and settings through these (not its
          # build's paths); babl and GEGL their modules. Its plug-ins are
          # programs too, which GIMP starts plainly: ddmask (native/ddmask,
          # preloaded into the desktop's apps) runs them through the linker.
          install -m 755 "$DESKDROID_QT_ANDROID/bin/gimp-3.2" "$P/bin/gimp-3.2"
          for d in lib/gimp lib/babl-0.1 lib/gegl-0.4 share/gimp etc/gimp share/mypaint-data; do
            [ -e "$DESKDROID_QT_ANDROID/$d" ] && mkdir -p "$(dirname "$P/$d")" && cp -a "$DESKDROID_QT_ANDROID/$d" "$P/$d"
          done
          # Script plug-ins (Python, JavaScript, Lua) have no interpreter on the phone.
          find "$P/lib/gimp" -type f -print0 | while IFS= read -r -d '' f; do
            [ "$(head -c 2 "$f" | tr -d '\0')" = '#!' ] && rm -f "$f"; true; done
          # GTK aborts when an icon is missing and the theme has no
          # "image-missing" either; on Linux Adwaita supplies it, here GIMP's
          # own themes get one (native/nativedesk/gimp).
          for theme in "$P"/share/gimp/3.0/icons/*/; do
            for d in "$theme"*x*/apps; do
              [ -d "$d" ] || continue
              size="${d%/apps}"; size="${size##*/}"; size="${size%%x*}"
              src="$HERE/gimp/image-missing-$size.png"
              [ -e "$src" ] || src="$HERE/gimp/image-missing-24.png"
              cp "$src" "$d/image-missing.png"
              # Its own window icon, which it looks for under its build's prefix.
              icon="$DESKDROID_QT_ANDROID/share/icons/hicolor/${size}x${size}/apps/gimp.png"
              [ -e "$icon" ] && cp "$icon" "$d/gimp.png"
            done
          done
          echo bin/gimp-3.2 > "$pkg/program.txt"
          printf '%s\n' GIMP3_DATADIR=@PROGRAM@/share/gimp/3.0 GIMP3_PLUGINDIR=@PROGRAM@/lib/gimp/3.0 \
            GIMP3_SYSCONFDIR=@PROGRAM@/etc/gimp/3.0 BABL_PATH=@PROGRAM@/lib/babl-0.1 GEGL_PATH=@PROGRAM@/lib/gegl-0.4 \
            GDK_BACKEND=wayland > "$pkg/program.env"
          ;;
        firefox)
          # Etherium: Firefox's own folder as it comes (its program, libraries
          # and omni.ja side by side, where it looks for them), its menu entry
          # and rainbow icon (native/firefox/etherium).
          rm -rf "$WORK/ff" && mkdir -p "$WORK/ff" && tar xf "$DESKDROID_FIREFOX" -C "$WORK/ff"
          cp -a "$WORK/ff/$(ls "$WORK/ff" | head -1)/." "$P/"
          rm -rf "$WORK/ff"
          # H.264, HEVC, AAC and MP3 (Facebook, Reddit...): the FFmpeg Firefox
          # opens by name (native/plasma: firefox_ffmpeg), next to the browser.
          install -m 644 "$DESKDROID_QT_ANDROID/ffmpeg-firefox/libavcodec.so.61" "$P/libavcodec.so.61"
          # uBlock Origin's policy names the folder the browser lives in.
          [ -e "$P/distribution/policies.json" ] && sed -i \
            "s|/data/data/io.deskdroid.app/files/kwin/firefox/|$FILES/store/apps/firefox/program/|g" \
            "$P/distribution/policies.json"
          # Sound into the desktop's sound server (PipeWire: ViPER FX, EasyEffects
          # hear it): Firefox's audio library (cubeb) tries PulseAudio before
          # AAudio and opens libpulse.so.0 by that name. A stand-in by that name
          # that needs the APK's libdd_pulse.so (Qt Multimedia's libpulse) lets
          # it; with no sound server running it falls back to AAudio.
          : > "$WORK/pulse0.c"
          "$BIN/clang" --target="aarch64-linux-android$API" -shared -fPIC -nostdlib -Wl,-soname,libpulse.so.0 \
            -Wl,-z,max-page-size=16384 "$WORK/pulse0.c" -o "$P/libpulse.so.0"
          patchelf --add-needed libdd_pulse.so "$P/libpulse.so.0"
          # Etherium's settings as they are now, over the ones it was built with.
          "$HERE/../firefox/etherium/settings.sh" "$P" "$FILES/store/apps/firefox/program"
          echo firefox > "$pkg/program.txt"
          # Firefox finds its files next to its program, which it would take
          # from /proc/self/exe (deskdroid.py); Termux's patches put /tmp
          # under files/usr (NativeDesk.kt makes it).
          printf '%s\n' DESKDROID_FIREFOX_BINARY=@PROGRAM@/firefox MOZ_ENABLE_WAYLAND=1 GDK_BACKEND=wayland > "$pkg/program.env"
          eth="$HERE/../firefox/etherium"
          for png in "$eth"/etherium-*.png; do
            size="${png##*-}"; size="${size%.png}"
            mkdir -p "$pkg/share/icons/hicolor/${size}x${size}/apps"
            cp "$png" "$pkg/share/icons/hicolor/${size}x${size}/apps/firefox-etherium.png"
          done
          mkdir -p "$pkg/share/icons/hicolor/scalable/apps" "$pkg/share/applications" "$pkg/share/metainfo"
          cp "$eth/etherium.svg" "$pkg/share/icons/hicolor/scalable/apps/firefox-etherium.svg"
          printf '[Desktop Entry]\nType=Application\nName=Etherium\nGenericName=Web Browser\nComment=Browse the web (built from Firefox, with nothing phoning home)\nIcon=firefox-etherium\nExec=firefox %%u\nStartupWMClass=firefox-default\nCategories=Network;WebBrowser;\nMimeType=text/html;application/xhtml+xml;application/pdf;x-scheme-handler/http;x-scheme-handler/https;\nActions=new-window;new-private-window;\n\n[Desktop Action new-window]\nName=New Window\nExec=firefox --new-window\n\n[Desktop Action new-private-window]\nName=New Private Window\nExec=firefox --private-window\n' \
            > "$pkg/share/applications/org.deskdroid.firefox.desktop"
          version="$(sed -n 's/^Version=//p' "$P/application.ini" | head -1)"
          printf '<?xml version="1.0" encoding="UTF-8"?>\n<component type="desktop-application">\n  <id>org.deskdroid.firefox</id>\n  <name>Etherium</name>\n  <releases><release version="%s"/></releases>\n</component>\n' \
            "$version" > "$pkg/share/metainfo/org.deskdroid.firefox.metainfo.xml"
          ;;
      esac
      (cd "$DESKDROID_QT_ANDROID" && for d in share/applications/*"$app"*.desktop share/icons/hicolor/*/apps/*"$app"*.png share/metainfo/*"$app"*; do
        [ -e "$d" ] && mkdir -p "$pkg/$(dirname "$d")" && cp -r "$d" "$pkg/$d"
      done; true)
      # Its menu entry runs bin/<app>.
      sed -i -e "s/^Exec=[^ ]*/Exec=$app/" -e '/^TryExec=/d' "$pkg"/share/applications/*.desktop 2>/dev/null || true
      # Every ELF file in it, then the libraries they need, as for the other apps.
      mapfile -t own < <(find "$P" -type f -print0 | while IFS= read -r -d '' f; do
        [ "$(head -c 4 "$f" | od -An -c | tr -d ' ')" = '177ELF' ] && echo "$f"; done)
      todo=("${own[@]}")
      while [ ${#todo[@]} -gt 0 ]; do
        f="${todo[0]}"; todo=("${todo[@]:1}")
        for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
          [ -e "$sysroot/$API/$(unversioned "$lib")" ] || [ -e "$sysroot/$(unversioned "$lib")" ] && continue
          # Its own, next to it (Firefox's libxul...): found there as they are.
          [ -e "$(dirname "$f")/$lib" ] && continue
          name="$(bundlename "$lib")"
          [ -e "$OUT/$name" ] || [ -e "$P/lib/$name" ] && continue
          src="$DESKDROID_QT_ANDROID/lib/$lib"
          if [ ! -e "$src" ]; then echo "   ? $lib (for $app, not in the prefix)"; continue; fi
          install -m 644 "$src" "$P/lib/$name"
          own+=("$P/lib/$name"); todo+=("$P/lib/$name")
        done
      done
      for f in "${own[@]}"; do
        args=()
        for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
          [ -e "$(dirname "$f")/$lib" ] && continue
          name="$(bundlename "$lib")"
          [ "$name" != "$lib" ] && { [ -e "$OUT/$name" ] || [ -e "$P/lib/$name" ]; } && args+=(--replace-needed "$lib" "$name")
        done
        soname="$("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Library soname: \[\([^]]*\)\].*/\1/p')"
        [ -n "$soname" ] && [ "$(dirname "$f")" = "$P/lib" ] && [ "$soname" != "$(basename "$f")" ] && args+=(--set-soname "$(basename "$f")")
        [ ${#args[@]} -gt 0 ] && patchelf --page-size 16384 "${args[@]}" "$f"
        "$BIN/llvm-strip" --strip-unneeded "$f"
      done
      desktop="$(ls "$pkg"/share/applications/*.desktop 2>/dev/null | head -1)"
      title="$(sed -n 's/^Name=//p' "$desktop" | head -1)"; summary="$(sed -n 's/^GenericName=//p' "$desktop" | head -1)"
      version="$(sed -n 's/.*<release version="\([^"]*\)".*/\1/p' "$pkg"/share/metainfo/*"$app"* 2>/dev/null | head -1)"
      echo "$app" > "$pkg/app.txt"
      storemanifest "$pkg" "$app" "${title:-$app}" "$summary" "${version:-}"
      rm -f "$STORE_OUT/$app.zip"; storezip "$pkg" "$STORE_OUT/$app.zip"
      size="$(stat -c %s "$STORE_OUT/$app.zip")"; sha="$(sha256sum "$STORE_OUT/$app.zip" | cut -d' ' -f1)"
      cp "$(ls "$pkg"/share/icons/hicolor/128x128/apps/*"$app"*.png "$pkg"/share/icons/hicolor/*/apps/*"$app"*.png 2>/dev/null | head -1)" "$STORE_OUT/$app.png" 2>/dev/null || true
      store_entries+=("$(printf '{"id":"%s","name":"%s","summary":"%s","version":"%s","size":%s,"sha256":"%s","file":"%s.zip","icon":"%s.png"}' \
        "$app" "${title:-$app}" "$summary" "${version:-}" "$size" "$sha" "$app" "$app")")
      echo "   store: $app ($(du -h "$STORE_OUT/$app.zip" | cut -f1), program, ${#own[@]} programs and libraries)"
    done
    # Store themes: data only (share/), with app.json and icon.png ready made
    # (none now: the flat DD Party was dropped in DD Party 1.5).
    # open.txt is what Open runs: Global Theme, to pick it.
    for t in "$HERE/../store/themes"/*/; do
      [ -e "$t/app.json" ] || continue
      app="$(jq -r .id "$t/app.json")"
      pkg="$WORK/store/$app"; rm -rf "$pkg"; mkdir -p "$pkg"
      cp -r "$t/share" "$t/app.json" "$pkg/"
      echo "$app" > "$pkg/app.txt"
      echo "systemsettings kcm_lookandfeel" > "$pkg/open.txt"
      rm -f "$STORE_OUT/$app.zip"; storezip "$pkg" "$STORE_OUT/$app.zip"
      size="$(stat -c %s "$STORE_OUT/$app.zip")"; sha="$(sha256sum "$STORE_OUT/$app.zip" | cut -d' ' -f1)"
      cp "$t/icon.png" "$STORE_OUT/$app.png"
      store_entries+=("$(jq -c --argjson size "$size" --arg sha "$sha" --arg file "$app.zip" --arg icon "$app.png" \
        '{id, name, summary, version, size: $size, sha256: $sha, file: $file, icon: $icon}' "$t/app.json")")
      echo "   store: $app ($(du -h "$STORE_OUT/$app.zip" | cut -f1), theme)"
    done
    # Ready-made packages (native/store/prebuilt.txt): .adpk files from
    # $DESKDROID_STORE_PREBUILT, published as they are, with their app.json's
    # "needs" in the catalog so Software installs a Flathub app's runtimes first.
    if [ -n "${DESKDROID_STORE_PREBUILT:-}" ] && [ -d "$DESKDROID_STORE_PREBUILT" ]; then
      while read -r f; do
        case "$f" in ''|'#'*) continue ;; esac
        src="$DESKDROID_STORE_PREBUILT/$f"
        [ -f "$src" ] || { echo "   ? store: $f (not in $DESKDROID_STORE_PREBUILT)"; continue; }
        meta="$(unzip -p "$src" app.json)" || { echo "   ? store: $f has no app.json"; continue; }
        app="$(jq -r .id <<<"$meta")"
        cp "$src" "$STORE_OUT/$app.zip"
        size="$(stat -c %s "$STORE_OUT/$app.zip")"; sha="$(sha256sum "$STORE_OUT/$app.zip" | cut -d' ' -f1)"
        icon=""
        png="$(unzip -Z1 "$src" 'share/icons/hicolor/128x128/apps/*.png' 2>/dev/null | head -1)"
        [ -n "$png" ] && unzip -p "$src" "$png" > "$STORE_OUT/$app.png" && icon="$app.png"
        kind=""; case "$app" in runtime-*) kind=runtime ;; esac
        source=""; [ "$(jq -r '.flatpak // empty' <<<"$meta")" != "" ] && source=flathub
        store_entries+=("$(jq -c --argjson size "$size" --arg sha "$sha" --arg file "$app.zip" --arg icon "$icon" \
          --arg kind "$kind" --arg source "$source" \
          '{id, name, summary, version, size: $size, sha256: $sha, file: $file, icon: $icon,
            needs: (.needs // []), kind: $kind, source: $source}' <<<"$meta")")
        echo "   store: $app ($(du -h "$STORE_OUT/$app.zip" | cut -f1), ready-made${kind:+, $kind})"
      done < "$HERE/../store/prebuilt.txt"
    fi
    (IFS=,; echo "{\"version\":1,\"apps\":[${store_entries[*]}]}") > "$STORE_OUT/index.json"
    # Data KWin reads at run time (keyboard layouts, its own files), as a zip
    # named like a library so it ships the same way; the app unpacks it.
    rm -f "$OUT/libkwin_data.so"
    (cd "$DESKDROID_QT_ANDROID" && zip -qr -X "$OUT/libkwin_data.so" share/X11/xkb \
      $(ls -d share/kwin* share/icons/breeze_cursors share/color-schemes 2>/dev/null))
    (cd "$WORK" && zip -q -X "$OUT/libkwin_data.so" plugins.txt)
    if [ -e "$OUT/libplasmashell.so" ]; then
      # plasmashell's: Plasma's themes and packages, DeskDroid's first shell
      # (native/plasma/shell), the application menu's categories (NativeDesk.kt
      # writes the menu from share/deskdroid/menus), and the QML modules' files.
      (cd "$DESKDROID_QT_ANDROID" && zip -qr -X "$OUT/libkwin_data.so" $(ls -d share/plasma share/kf6 share/desktop-directories share/deskdroid/menus 2>/dev/null))
      rm -rf "$WORK/shell" && mkdir -p "$WORK/shell/share/plasma"
      cp -r "$HERE/../plasma/shell/shells" "$HERE/../plasma/shell/plasmoids" "$HERE/../plasma/shell/wallpapers" "$WORK/shell/share/plasma/"
      # DD Party Glass, DeskDroid's default look: colour scheme, Plasma style, icons,
      # global theme, window borders, editor and terminal colours (made by
      # theme/dd-party/gen/native.sh).
      cp -r "$HERE/../plasma/shell/ddparty/." "$WORK/shell/share/"
      test -e "$WORK/shell/share/color-schemes/DDParty.colors"
      # DeskDroid Sober, the other look the welcome screen offers (Flavor.kt):
      # the same pieces in Graphite (theme/dd-party/gen/sober.sh).
      cp -r "$HERE/../plasma/shell/sober/." "$WORK/shell/share/"
      test -e "$WORK/shell/share/color-schemes/SoberGlass.colors"
      # Every icon a real SVG: a symlink checked out without symlink support
      # (core.symlinks=false) is a text file naming its target, which the
      # desktop draws as a blank icon.
      bad="$(find "$WORK/shell/share/icons" -name '*.svg' \( -type l -o -size -100c \) | head -5)"
      [ -z "$bad" ] || { echo "   ! icons that aren't SVGs (symlinks or their stand-ins):"; echo "$bad"; exit 1; }
      # Wallpapers: DeskDroid's own (the Debian desktop's), the default, and a
      # few of Plasma's (breeze's Next, plasma-workspace-wallpapers), shrunk to
      # 4K and phone sizes (native/plasma/shell/images/README.md).
      mkdir -p "$WORK/shell/share/wallpapers"
      for w in "$HERE/../plasma/shell/images"/*/; do
        [ -e "$w/metadata.json" ] && cp -r "${w%/}" "$WORK/shell/share/wallpapers/"
      done
      # Default apps (folders in Dolphin, text in KWrite...), where KDE reads
      # the system's mimeapps.list from: XDG_DATA_DIRS/applications.
      mkdir -p "$WORK/shell/share/applications"
      cp "$HERE/mimeapps.list" "$WORK/shell/share/applications/mimeapps.list"
      # Etherium's settings (search, privacy: native/firefox/etherium), which
      # the app copies into the installed browser at every start (Etherium.kt).
      "$HERE/../firefox/etherium/settings.sh" "$WORK/shell/share/deskdroid/etherium" \
        "$FILES/store/apps/firefox/program"
      # GSettings schemas (GTK's file and color choosers, GIMP's...), compiled:
      # GIO aborts the first time a GTK program opens a schema it can't find
      # ("No GSettings schemas are installed"). GIO looks in
      # XDG_DATA_DIRS/glib-2.0/schemas; the values themselves stay in memory
      # (GSETTINGS_BACKEND=memory, NativeDesk.kt).
      if command -v glib-compile-schemas >/dev/null && ls "$DESKDROID_QT_ANDROID"/share/glib-2.0/schemas/*.gschema.xml >/dev/null 2>&1; then
        mkdir -p "$WORK/shell/share/glib-2.0/schemas"
        glib-compile-schemas --targetdir="$WORK/shell/share/glib-2.0/schemas" "$DESKDROID_QT_ANDROID/share/glib-2.0/schemas"
        echo "   gsettings: $(ls "$DESKDROID_QT_ANDROID"/share/glib-2.0/schemas/*.gschema.xml | wc -l) schemas"
      else
        echo "   gsettings: no schemas in the prefix, or no glib-compile-schemas"
      fi
      # KDE's MIME types (share/mime), written again here: the prefix's lost
      # them to update-mime-database (mime-types.py). Without them no file or
      # folder has a default app, and Open With choices aren't remembered.
      fdo=/usr/share/mime/packages/freedesktop.org.xml
      [ -e "$fdo" ] || sudo apt-get install -y shared-mime-info >/dev/null
      python3 "$HERE/mime-types.py" "$WORK/shell/share/mime" "$fdo" \
        $(ls "$DESKDROID_QT_ANDROID"/share/mime/packages/*.xml 2>/dev/null | grep -v '/freedesktop.org.xml$')
      (cd "$WORK/shell" && zip -qr -X "$OUT/libkwin_data.so" share)
      for root in "${qmlroots[@]}"; do
        (cd "$root" && find qml -type f ! -name '*.so' ! -name '*.qmltypes' ! -name '*.metainfo' \
          | grep -Ev "^qml/${qmlskip#^}" | zip -q -X "$OUT/libkwin_data.so" -@)
      done
      (cd "$WORK" && zip -q -X "$OUT/libkwin_data.so" qml.txt apps.txt gtkapps.txt)
      [ -d "$WORK/gtkshare" ] && (cd "$WORK/gtkshare" && zip -qr -X "$OUT/libkwin_data.so" share)
      # The apps' menu entries, window layouts (kxmlgui) and own data.
      (cd "$DESKDROID_QT_ANDROID" && zip -qr -X "$OUT/libkwin_data.so" \
        $(ls -d share/applications share/kxmlgui5 share/config.kcfg share/knotifications6 share/sounds share/kcmkeys share/themes share/icons/breeze share/icons/breeze-dark share/icons/hicolor $(for a in $(cat "$WORK/apps.txt"); do echo "share/$a"; done) 2>/dev/null) \
        -x 'share/applications/*discover*' 'share/knotifications6/*discover*' 'share/kxmlgui5/plasmadiscover/*' \
           $(for a in "${store_apps[@]}" "${store_programs[@]}"; do echo "share/applications/*$a*"; done))
      # No TryExec in the menu entries: KDE hides an entry whose TryExec
      # isn't on PATH where the app database is built, which here isn't
      # where bin/<app> lives (Konsole's entry has one, so Konsole was missing).
      rm -rf "$WORK/tryexec" && mkdir -p "$WORK/tryexec/share/applications"
      for d in $(grep -l '^TryExec=' "$DESKDROID_QT_ANDROID"/share/applications/*.desktop 2>/dev/null); do
        n="$(basename "$d")"; skip=
        for a in "${store_apps[@]}" "${store_programs[@]}"; do case "$n" in *"$a"*) skip=1 ;; esac; done
        [ -n "$skip" ] && continue
        sed '/^TryExec=/d' "$d" > "$WORK/tryexec/share/applications/$n"
        echo "   menu: $n without TryExec"
      done
      (cd "$WORK/tryexec" && zip -qr -X "$OUT/libkwin_data.so" share)
    fi
    echo "   data: $(du -h "$OUT/libkwin_data.so" | cut -f1)"
  fi
else
  echo "== native desktop test: no DESKDROID_QT_ANDROID, skipping the Qt demo"
fi
