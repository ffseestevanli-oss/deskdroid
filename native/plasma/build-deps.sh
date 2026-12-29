#!/usr/bin/env bash
# Native Plasma, stage 3a (docs/native-plasma.md): builds the Linux libraries
# KWin needs for Android with the NDK, into <prefix> (include/, lib/,
# lib/pkgconfig/, share/). Host tools some of them need at build time
# (wayland-scanner) go into <prefix>/host.
#
#   native/plasma/build-deps.sh <prefix> <ndk-dir> [package...]
#
# With no packages, builds all of them in order; a package already in
# <prefix> with the same recipe (its stamp in <prefix>/stamps) is skipped, so a cached prefix only
# rebuilds what's new. Qt needs QT_HOST_PATH (see build_qtbase). Needs meson, ninja, cmake, pkg-config, bison, gperf,
# autoconf/automake/libtool and a host C compiler with expat. Sources come
# from their upstream release tarballs or tags.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
PREFIX="$(mkdir -p "$1" && cd "$1" && pwd)"
NDK="$2"
shift 2
API=29
HOSTPREFIX="$PREFIX/host"
STAMPS="$PREFIX/stamps"
mkdir -p "$STAMPS" "$HOSTPREFIX" "$PREFIX/lib"

host="$(uname -s | tr A-Z a-z)-x86_64"
BIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
CC="$BIN/aarch64-linux-android$API-clang"
CXX="$BIN/aarch64-linux-android$API-clang++"
TRIPLE=aarch64-linux-android
JOBS="$(nproc)"

CACHE="${DESKDROID_SRC_CACHE:-$HOME/.cache/deskdroid}/plasma"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$CACHE"

cat > "$WORK/cross.ini" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$BIN/llvm-ar'
strip = '$BIN/llvm-strip'
ranlib = '$BIN/llvm-ranlib'
pkg-config = 'pkg-config'

[built-in options]
c_args = ['-ffile-prefix-map=$WORK=.']
cpp_args = ['-ffile-prefix-map=$WORK=.']
c_link_args = ['-Wl,-z,noexecstack', '-L$PREFIX/lib']
cpp_link_args = ['-Wl,-z,noexecstack', '-L$PREFIX/lib']

[properties]
pkg_config_libdir = '$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF
cat > "$WORK/native.ini" <<EOF
[built-in options]
pkg_config_path = '$HOSTPREFIX/lib/pkgconfig:$HOSTPREFIX/share/pkgconfig'
EOF
export PATH="$HOSTPREFIX/bin:$PATH"
# Qt's toolchain file otherwise takes the runner's default NDK from these.
export ANDROID_NDK_ROOT="$NDK" ANDROID_NDK_HOME="$NDK" ANDROID_NDK="$NDK"
# Bionic has librt's and libpthread's functions in libc; some builds still
# ask for the libraries by name.
for lib in rt pthread; do
  [ -e "$PREFIX/lib/lib$lib.a" ] || "$BIN/llvm-ar" rc "$PREFIX/lib/lib$lib.a"
done
export PKG_CONFIG_PATH= PKG_CONFIG_LIBDIR=

# fetch <url> <file>: downloads once into the cache, prints the path.
fetch() {
  local f="$CACHE/$2"
  [ -s "$f" ] || { curl -fL --retry 4 -o "$f.part" "$1" && mv "$f.part" "$f"; } >&2 ||
    fetch_git_archive "$1" "$f" >&2
  echo "$f"
}
# A GitHub source archive (github.com/OWNER/REPO/archive/[refs/tags/]TAG.tar.gz)
# that can't be downloaded (some build machines' proxies refuse them): clone
# the tag instead and pack it the same way, one top folder.
fetch_git_archive() {
  local re='^https://github\.com/([^/]+)/([^/]+)/archive/(refs/tags/)?(.+)\.tar\.gz$'
  [[ "$1" =~ $re ]] || return 1
  local repo="https://github.com/${BASH_REMATCH[1]}/${BASH_REMATCH[2]}.git" tag="${BASH_REMATCH[4]}" d
  echo "   $1 failed; cloning $repo at $tag"
  d="$(mktemp -d)"
  git -c advice.detachedHead=false clone -q --depth 1 --branch "$tag" "$repo" "$d/src" &&
    tar -czf "$2.part" -C "$d" --exclude=.git src && mv "$2.part" "$2"
  local r=$?
  rm -rf "$d"
  return $r
}
# unpack <url> <file>: a fresh source tree in $WORK, prints its path.
unpack() {
  local tar d
  tar="$(fetch "$1" "$2")"
  d="$WORK/src/${2%%.tar*}"
  rm -rf "$d" && mkdir -p "$d"
  tar -xf "$tar" -C "$d" --strip-components=1
  if [ -d "$HERE/patches/${2%%-[0-9]*}" ]; then
    for p in "$HERE/patches/${2%%-[0-9]*}"/*.patch; do
      echo "   patch $(basename "$p")" >&2
      patch -d "$d" -p1 --forward --quiet < "$p" >&2
    done
  fi
  echo "$d"
}
meson_cross() { # <src> [options...]
  local src="$1"; shift
  meson setup "$src/_android" "$src" --cross-file "$WORK/cross.ini" --native-file "$WORK/native.ini" \
    --prefix="$PREFIX" --libdir=lib --buildtype=release -Ddefault_library=shared "$@"
  ninja -C "$src/_android" ${NINJA_KEEP_GOING:+-k 0} install
}
cmake_cross() { # <src> [options...]
  local src="$1"; shift
  cmake -S "$src" -B "$src/_android" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API -DANDROID_STL=c++_shared \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_INSTALL_LIBDIR=lib \
    -DCMAKE_FIND_ROOT_PATH="$PREFIX" -DCMAKE_PREFIX_PATH="$PREFIX" "$@"
  cmake --build "$src/_android" -j "$JOBS"
  cmake --install "$src/_android"
}
autotools_cross() { # <src> [configure options...]
  local src="$1"; shift
  (cd "$src" && [ -x configure ] || autoreconf -fi)
  (cd "$src" && CC="$CC" CXX="$CXX" AR="$BIN/llvm-ar" RANLIB="$BIN/llvm-ranlib" \
    PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig" \
    ./configure --host=$TRIPLE --prefix="$PREFIX" --libdir="$PREFIX/lib" "$@" && make -j"$JOBS" && make install)
}

# ---- the packages, in build order ------------------------------------------

build_expat() {
  local s; s="$(unpack https://github.com/libexpat/libexpat/releases/download/R_2_7_1/expat-2.7.1.tar.xz expat-2.7.1.tar.xz)"
  cmake_cross "$s" -DEXPAT_BUILD_TOOLS=OFF -DEXPAT_BUILD_EXAMPLES=OFF -DEXPAT_BUILD_TESTS=OFF -DEXPAT_BUILD_DOCS=OFF
}

build_libffi() {
  local s; s="$(unpack https://github.com/libffi/libffi/releases/download/v3.4.8/libffi-3.4.8.tar.gz libffi-3.4.8.tar.gz)"
  autotools_cross "$s" --disable-static --disable-docs --disable-multi-os-directory
}

# wayland-scanner for the build machine first, then the libraries for Android.
build_wayland() {
  local s; s="$(unpack https://gitlab.freedesktop.org/wayland/wayland/-/releases/1.26.0/downloads/wayland-1.26.0.tar.xz wayland-1.26.0.tar.xz)"
  meson setup "$s/_host" "$s" --prefix="$HOSTPREFIX" --libdir=lib --buildtype=release \
    -Dlibraries=false -Ddocumentation=false -Ddtd_validation=false -Dtests=false
  ninja -C "$s/_host" install
  meson_cross "$s" -Dscanner=false -Ddocumentation=false -Ddtd_validation=false -Dtests=false
  # Builds against the Android prefix look up wayland.xml through wayland-scanner.pc.
  cp "$(find "$HOSTPREFIX" -name wayland-scanner.pc | head -1)" "$PREFIX/lib/pkgconfig/"
}

build_wayland_protocols() {
  local s; s="$(unpack https://gitlab.freedesktop.org/wayland/wayland-protocols/-/releases/1.50/downloads/wayland-protocols-1.50.tar.xz wayland-protocols-1.50.tar.xz)"
  meson_cross "$s" -Dtests=false
}

build_xkbcommon() {
  local s; s="$(unpack https://github.com/xkbcommon/libxkbcommon/archive/refs/tags/xkbcommon-1.11.0.tar.gz libxkbcommon-1.11.0.tar.gz)"
  # Android has no /usr/share/X11/xkb: KWin's keymaps will ship with the app.
  meson_cross "$s" -Denable-x11=false -Denable-wayland=false -Denable-docs=false -Denable-tools=false -Denable-xkbregistry=false \
    -Denable-bash-completion=false -Dxkb-config-root=/system/usr/share/xkb
}

build_dbus() {
  local s; s="$(unpack https://dbus.freedesktop.org/releases/dbus/dbus-1.16.2.tar.xz dbus-1.16.2.tar.xz)"
  # The machine ID file's path is built in (under the CI's prefix), and
  # Android has no /etc/machine-id: the app names one in DBUS_MACHINE_ID_FILE.
  sed -i 's|_dbus_string_init_const (&filename, DBUS_MACHINE_UUID_FILE);|_dbus_string_init_const (\&filename, getenv ("DBUS_MACHINE_ID_FILE") ? getenv ("DBUS_MACHINE_ID_FILE") : DBUS_MACHINE_UUID_FILE);|g' \
    "$s/dbus/dbus-sysdeps-unix.c"
  grep -q 'getenv ("DBUS_MACHINE_ID_FILE")' "$s/dbus/dbus-sysdeps-unix.c"
  meson_cross "$s" -Dmodular_tests=disabled -Ddoxygen_docs=disabled -Dxml_docs=disabled -Dducktype_docs=disabled \
    -Dqt_help=disabled -Dsystemd=disabled -Dselinux=disabled -Dapparmor=disabled -Dlibaudit=disabled \
    -Dx11_autolaunch=disabled -Dinotify=enabled -Dmessage_bus=true -Dtools=true -Duser_session=false
}

build_epoxy() {
  local s; s="$(unpack https://github.com/anholt/libepoxy/archive/refs/tags/1.5.10.tar.gz libepoxy-1.5.10.tar.gz)"
  meson_cross "$s" -Degl=yes -Dglx=no -Dx11=false -Dtests=false
}

build_lcms2() {
  local s; s="$(unpack https://github.com/mm2/Little-CMS/releases/download/lcms2.17/lcms2-2.17.tar.gz lcms2-2.17.tar.gz)"
  meson_cross "$s" -Dutils=false
}

build_libdrm() { # 2.4.127+: KWin 6.8
  local s; s="$(unpack https://dri.freedesktop.org/libdrm/libdrm-2.4.131.tar.xz libdrm-2.4.131.tar.xz)"
  meson_cross "$s" -Dintel=disabled -Dradeon=disabled -Damdgpu=disabled -Dnouveau=disabled -Dvmwgfx=disabled \
    -Domap=disabled -Dexynos=disabled -Dfreedreno=disabled -Dtegra=disabled -Dvc4=disabled -Detnaviv=disabled \
    -Dcairo-tests=disabled -Dman-pages=disabled -Dvalgrind=disabled -Dtests=false -Dudev=false
}

# Vulkan's C++ headers (vulkan_raii.hpp), which KWin 6.8 builds against; the
# NDK's headers are older and C only. The loader is Android's libvulkan.so.
build_vulkan_headers() {
  local s; s="$(unpack https://github.com/KhronosGroup/Vulkan-Headers/archive/refs/tags/v1.4.369.tar.gz vulkan-headers-1.4.369.tar.gz)"
  cmake -S "$s" -B "$s/_build" -DCMAKE_INSTALL_PREFIX="$PREFIX" -DVULKAN_HEADERS_ENABLE_MODULE=OFF -DVULKAN_HEADERS_ENABLE_TESTS=OFF
  cmake --install "$s/_build"
  test -e "$PREFIX/include/vulkan/vulkan_raii.hpp"
}

build_libxcvt() {
  local s; s="$(unpack https://www.x.org/releases/individual/lib/libxcvt-0.1.3.tar.xz libxcvt-0.1.3.tar.xz)"
  meson_cross "$s"
}

build_hwdata() {
  local s; s="$(unpack https://github.com/vcrhonek/hwdata/archive/refs/tags/v0.400.tar.gz hwdata-0.400.tar.gz)"
  (cd "$s" && ./configure --prefix="$PREFIX" --datadir="$PREFIX/share" && make install)
}

# The keyboard layouts xkbcommon compiles keymaps from (data only). The app
# ships them and points XKB_CONFIG_ROOT at its copy.
build_xkeyboard_config() {
  local s; s="$(unpack https://xorg.freedesktop.org/archive/individual/data/xkeyboard-config/xkeyboard-config-2.44.tar.xz xkeyboard-config-2.44.tar.xz)"
  meson setup "$s/_build" "$s" --prefix="$PREFIX" -Dxorg-rules-symlinks=false -Dcompat-rules=true
  ninja -C "$s/_build" install
}

# libxcb: KWin includes <xcb/xcb.h> for its types even without X11 support.
XORG=https://xorg.freedesktop.org/archive/individual
build_xorgproto() {
  local s; s="$(unpack $XORG/proto/xorgproto-2024.1.tar.xz xorgproto-2024.1.tar.xz)"
  meson_cross "$s" -Dlegacy=false
}
build_xcb_proto() { # protocol XML and its Python generator, for the build machine
  local s; s="$(unpack $XORG/proto/xcb-proto-1.17.0.tar.xz xcb-proto-1.17.0.tar.xz)"
  (cd "$s" && ./configure --prefix="$PREFIX" && make install)
}
build_libxau() {
  local s; s="$(unpack $XORG/lib/libXau-1.0.12.tar.xz libXau-1.0.12.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_libxcb() {
  local s; s="$(unpack $XORG/lib/libxcb-1.17.0.tar.xz libxcb-1.17.0.tar.xz)"
  autotools_cross "$s" --disable-static --disable-devel-docs --without-doxygen
}

# X11 for KWin's Xwayland support (KWIN_BUILD_X11): KWin runs Xwayland
# rootless and manages X11-only apps (Flathub's VLC) as ordinary windows.
# The xcb-util helpers, libX11 (KWin and KWindowSystem's NETWM code use
# Xlib's types), and xkbcommon-x11 (rebuilt in build_xkbcommon_x11).
build_xcb_util() {
  local s; s="$(unpack $XORG/lib/xcb-util-0.4.1.tar.xz xcb-util-0.4.1.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xcb_util_renderutil() {
  local s; s="$(unpack $XORG/lib/xcb-util-renderutil-0.3.10.tar.xz xcb-util-renderutil-0.3.10.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xcb_util_image() {
  local s; s="$(unpack $XORG/lib/xcb-util-image-0.4.1.tar.xz xcb-util-image-0.4.1.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xcb_util_cursor() {
  local s; s="$(unpack $XORG/lib/xcb-util-cursor-0.1.5.tar.xz xcb-util-cursor-0.1.5.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xcb_util_keysyms() {
  local s; s="$(unpack $XORG/lib/xcb-util-keysyms-0.4.1.tar.xz xcb-util-keysyms-0.4.1.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xcb_util_wm() {
  local s; s="$(unpack $XORG/lib/xcb-util-wm-0.4.2.tar.xz xcb-util-wm-0.4.2.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xtrans() {
  local s; s="$(unpack $XORG/lib/xtrans-1.6.0.tar.xz xtrans-1.6.0.tar.xz)"
  autotools_cross "$s" --disable-docs
}
build_libx11() {
  local s; s="$(unpack $XORG/lib/libX11-1.8.12.tar.xz libX11-1.8.12.tar.xz)"
  # Cross-compiling: the keysym table generator runs on the build machine.
  autotools_cross "$s" --disable-static --disable-specs --without-xmlto --without-fop --enable-malloc0returnsnull \
    CC_FOR_BUILD=cc
  test -e "$PREFIX/lib/libX11-xcb.so"
}
build_libxfixes() { # KWindowSystem's X11 part links it
  local s; s="$(unpack $XORG/lib/libXfixes-6.0.1.tar.xz libXfixes-6.0.1.tar.xz)"
  autotools_cross "$s" --disable-static
}
build_xkbcommon_x11() {
  local s; s="$(unpack https://github.com/xkbcommon/libxkbcommon/archive/refs/tags/xkbcommon-1.11.0.tar.gz libxkbcommon-1.11.0.tar.gz)"
  meson_cross "$s" -Denable-x11=true -Denable-wayland=false -Denable-docs=false -Denable-tools=false -Denable-xkbregistry=false \
    -Denable-bash-completion=false -Dxkb-config-root=/system/usr/share/xkb
  test -e "$PREFIX/lib/libxkbcommon-x11.so"
}

build_libdisplay_info() {
  local s; s="$(unpack https://gitlab.freedesktop.org/emersion/libdisplay-info/-/archive/0.2.0/libdisplay-info-0.2.0.tar.gz libdisplay-info-0.2.0.tar.gz)"
  meson_cross "$s"
}

build_freetype() {
  local s; s="$(unpack https://download.savannah.gnu.org/releases/freetype/freetype-2.13.3.tar.xz freetype-2.13.3.tar.xz)"
  meson_cross "$s" -Dbrotli=disabled -Dbzip2=disabled -Dharfbuzz=disabled -Dpng=disabled -Dzlib=internal -Dtests=disabled
}

build_fontconfig() {
  local s; s="$(unpack https://gitlab.freedesktop.org/api/v4/projects/890/packages/generic/fontconfig/2.16.2/fontconfig-2.16.2.tar.xz fontconfig-2.16.2.tar.xz)"
  meson_cross "$s" -Ddoc=disabled -Dtests=disabled -Dtools=disabled -Dcache-build=disabled -Dnls=disabled \
    -Ddefault-fonts-dirs=/system/fonts
}

build_udev() { # libudev-zero: libudev without systemd
  local s; s="$(unpack https://github.com/illiliti/libudev-zero/archive/refs/tags/1.0.3.tar.gz libudev-zero-1.0.3.tar.gz)"
  make -C "$s" -j"$JOBS" CC="$CC" AR="$BIN/llvm-ar" PREFIX="$PREFIX" LIBDIR="$PREFIX/lib" install-shared install-headers install-pkgconfig 2>/dev/null \
    || make -C "$s" -j"$JOBS" CC="$CC" AR="$BIN/llvm-ar" PREFIX="$PREFIX" LIBDIR="$PREFIX/lib" install
}

build_mtdev() {
  local s; s="$(unpack https://bitmath.org/code/mtdev/mtdev-1.1.7.tar.bz2 mtdev-1.1.7.tar.bz2)"
  autotools_cross "$s" --disable-static
}

build_libevdev() {
  local s; s="$(unpack https://www.freedesktop.org/software/libevdev/libevdev-1.13.4.tar.xz libevdev-1.13.4.tar.xz)"
  # Android's kernel headers are Linux's: use libevdev's Linux copies.
  sed -i "s/host_machine.system()/'linux'/g" "$s/meson.build"
  meson_cross "$s" -Dtests=disabled -Ddocumentation=disabled -Dtools=disabled
}

build_libinput() {
  local s; s="$(unpack https://gitlab.freedesktop.org/libinput/libinput/-/archive/1.28.1/libinput-1.28.1.tar.gz libinput-1.28.1.tar.gz)"
  # Bionic dropped index()/rindex().
  meson_cross "$s" -Dc_args="-Dindex=strchr -Drindex=strrchr" -Dlibwacom=false -Ddebug-gui=false -Dtests=false -Ddocumentation=false -Dinstall-tests=false \
    -Dudev-dir="$PREFIX/lib/udev"
}

# gbm: a stand-in (gbm-stub/), Android has no DRM device to allocate from.
build_gbm() {
  install -D -m 644 "$HERE/gbm-stub/gbm.h" "$PREFIX/include/gbm.h"
  "$CC" -O2 -shared -fPIC -Wall -Wextra "$HERE/gbm-stub/gbm.c" -o "$PREFIX/lib/libgbm.so" -Wl,-soname,libgbm.so
  cat > "$PREFIX/lib/pkgconfig/gbm.pc" <<PC
prefix=$PREFIX
Name: gbm
Description: DeskDroid's gbm stand-in
Version: 25.0.0
Libs: -L\${prefix}/lib -lgbm
Cflags: -I\${prefix}/include
PC
}

# ---- Qt (stage 3b), built from source: the prebuilt Qt for Android has no
# D-Bus and no Wayland client, and KWin needs both. Needs QT_HOST_PATH, a
# desktop Qt of the same version for the build tools (moc, qtwaylandscanner...).

QT_VERSION=6.12.1
qt_src() { # <module>: unpacked source of one Qt module
  unpack "https://download.qt.io/archive/qt/${QT_VERSION%.*}/$QT_VERSION/submodules/$1-everywhere-src-$QT_VERSION.tar.xz" \
    "$1-everywhere-src-$QT_VERSION.tar.xz"
}
# The NDK's toolchain file only searches the sysroot (and CMAKE_FIND_ROOT_PATH
# re-roots absolute paths); let CMake take the include and library paths that
# pkg-config reports for the prefix as they are.
qt_find_args() {
  echo -DCMAKE_FIND_ROOT_PATH="$PREFIX" -DCMAKE_PREFIX_PATH="$PREFIX" \
    -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH
}
qt_module() { # <module> [cmake options...]: one module on top of qtbase
  local s; s="$(qt_src "$1")"; shift
  qt_module_in "$s" "$@"
}
qt_module_in() { # <unpacked source> [cmake options...]: qt_module on a source a recipe changed first
  local s="$1"; shift
  mkdir -p "$s/_android"
  (cd "$s/_android" && PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig" \
    "$PREFIX/bin/qt-configure-module" "$s" -- $(qt_find_args) "$@")
  cmake --build "$s/_android" -j "$JOBS"
  cmake --install "$s/_android"
}

build_qtbase() {
  : "${QT_HOST_PATH:?set QT_HOST_PATH to a desktop Qt $QT_VERSION}"
  local s; s="$(qt_src qtbase)"
  # Qt only looks for Wayland on Linux; KWin's Qt needs it (QtWaylandClient).
  # (Since Qt 6.10 the Wayland client, QtWaylandClient and its platform plugin, is part of qtbase.)
  perl -0pi -e 's/if\(LINUX OR FREEBSD OR QT_FIND_ALL_PACKAGES_ALWAYS\)(\s*qt_find_package\(Wayland)/if(LINUX OR FREEBSD OR ANDROID OR QT_FIND_ALL_PACKAGES_ALWAYS)$1/' \
    "$s/src/gui/configure.cmake"
  grep -q "FREEBSD OR ANDROID" "$s/src/gui/configure.cmake"
  # ...and the Wayland platform plugin needs qtwaylandscanner, which a cross
  # build takes from QT_HOST_PATH only when the tool's feature is on.
  perl -0pi -e 's/(qt_feature\("qtwaylandscanner" PRIVATE\s+CONDITION [^\n]*?) AND NOT ANDROID/$1/' "$s/src/tools/configure.cmake"
  ! sed -n '/qt_feature("qtwaylandscanner"/,/)/p' "$s/src/tools/configure.cmake" | grep -q "NOT ANDROID"
  # Likewise xkbcommon (only looked for with X11); KWin uses Qt's xkbcommon helpers.
  perl -0pi -e 's/if\(\(X11_SUPPORTED\) OR QT_FIND_ALL_PACKAGES_ALWAYS\)(\s*qt_find_package\(XKB 0)/if((X11_SUPPORTED OR ANDROID) OR QT_FIND_ALL_PACKAGES_ALWAYS)$1/' \
    "$s/src/gui/configure.cmake"
  grep -q "X11_SUPPORTED OR ANDROID" "$s/src/gui/configure.cmake"
  # Standard paths from the XDG variables, as on Linux: Qt for Android's
  # version asks the app's Context (a JNI call) and knows nothing of share/,
  # where KDE software looks for its data, and KWin runs outside an Activity.
  perl -0pi -e 's/(CONDITION ANDROID\s+SOURCES\s+)io\/qstandardpaths_android\.cpp/$1io\/qstandardpaths_unix.cpp/' \
    "$s/src/corelib/CMakeLists.txt"
  grep -q "qstandardpaths_unix.cpp" <(sed -n '/CONDITION ANDROID$/,/)/p' "$s/src/corelib/CMakeLists.txt")
  mkdir -p "$s/_android"
  (cd "$s/_android" && PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig" "$s/configure" \
    -platform android-clang -android-ndk "$NDK" -android-sdk "$ANDROID_HOME" -android-abis arm64-v8a \
    -android-ndk-platform android-$API -qt-host-path "$QT_HOST_PATH" -prefix "$PREFIX" \
    -release -nomake tests -nomake examples -dbus-linked -feature-dbus -feature-wayland -feature-xkbcommon -pkg-config -system-freetype -fontconfig \
    -- $(qt_find_args) -DQT_FEATURE_vulkan=OFF)
  cmake --build "$s/_android" -j "$JOBS"
  cmake --install "$s/_android"
}

build_qtshadertools() { qt_module qtshadertools; }
build_qtdeclarative() { qt_module qtdeclarative; }
build_qtsvg() { qt_module qtsvg; }
build_qt5compat() { qt_module qt5compat; }
build_qtsensors() { qt_module qtsensors; }
# FFmpeg for Qt Multimedia's FFmpeg backend, the only one desktop programs
# have (Sasha's music, Gwenview's videos): nothing goes through Android's
# media service, so the desktop plays on its own, beside Android's apps.
# Software decoders for common audio and video, no programs, no network, no
# encoders, no MediaCodec (that is Android's media service too). The few
# filters Dolphin's video thumbnails use (ffmpegthumbs: buffer, yadif).
# Static, in a folder of its own: it goes into Qt's FFmpeg plugin, and other
# recipes' pkg-config doesn't find it (GEGL would pick it up).
build_ffmpeg() {
  local s; s="$(unpack https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n7.1.1.tar.gz ffmpeg-7.1.1.tar.gz)"
  local dec="mp1,mp1float,mp2,mp2float,mp3,mp3float,mp3adu,mp3adufloat,mp3on4,mp3on4float,aac,aac_fixed,aac_latm"
  dec+=",alac,flac,vorbis,opus,wavpack,ape,tta,wmav1,wmav2,wmapro,wmalossless,ac3,eac3,dca,truehd,mlp"
  dec+=",mpc7,mpc8,pcm_*,adpcm_*,dsd_*,mjpeg,png,gif,webp"
  dec+=",h264,hevc,vp8,vp9,mpeg4,mpeg2video,mpeg1video,h263,h263p,msmpeg4v1,msmpeg4v2,msmpeg4v3,wmv1,wmv2,wmv3,vc1,theora,flv"
  local dmx="mp3,aac,flac,ogg,mov,matroska,wav,w64,aiff,ape,wv,tta,asf,ac3,eac3,dts,truehd,mlp,dsf,caf,au,mpc,mpc8"
  dmx+=",avi,mpegps,mpegts,flv,h264,hevc,m4v,mpegvideo,ivf"
  # Hidden symbols: the aarch64 assembly addresses FFmpeg's tables PC-relative,
  # which lld refuses against an exportable symbol inside Qt's shared plugin.
  rm -rf "$PREFIX/ffmpeg"
  (cd "$s" && PKG_CONFIG_LIBDIR="$PREFIX/ffmpeg/lib/pkgconfig" ./configure \
    --prefix="$PREFIX/ffmpeg" --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
    --cc="$CC" --cxx="$CXX" --nm="$BIN/llvm-nm" --ar="$BIN/llvm-ar" --ranlib="$BIN/llvm-ranlib" --strip="$BIN/llvm-strip" \
    --enable-static --disable-shared --enable-pic --extra-cflags=-fvisibility=hidden --disable-programs --disable-doc \
    --disable-avdevice --disable-postproc --disable-network \
    --disable-autodetect --enable-pthreads --enable-zlib --enable-jni \
    --disable-everything --enable-decoder="$dec" --enable-demuxer="$dmx" \
    --enable-parser=mpegaudio,aac,aac_latm,flac,vorbis,opus,ac3,dca,mlp,mjpeg,png,gif,webp,h264,hevc,vp8,vp9,mpeg4video,mpegvideo,h263,vc1 \
    --enable-protocol=file,pipe --enable-filter=buffer,buffersink,yadif,scale,format,null && make -j"$JOBS" && make install)
  test -e "$PREFIX/ffmpeg/lib/libavcodec.a"
  test -e "$PREFIX/ffmpeg/lib/libswscale.a"
}
# Etherium's (native/firefox) H.264, HEVC, AAC and MP3: Firefox decodes those
# with the system's FFmpeg, which it opens by name (libavcodec.so.61, from
# dom/media/platforms/ffmpeg) and finds libavutil's functions through, so
# FFmpeg 7.1's libavcodec with libavutil in it, its API exported. Its own
# FFmpeg (ffvpx) has only VP8, VP9, AV1, Opus, Vorbis, FLAC and MP3, so without
# it Facebook's and Reddit's videos (H.264/AAC) don't play. Not the desktop's
# FFmpeg above: that one's symbols are hidden, for Qt's plugin.
build_firefox_ffmpeg() {
  local s; s="$(unpack https://github.com/FFmpeg/FFmpeg/archive/refs/tags/n7.1.1.tar.gz ffmpeg-7.1.1.tar.gz)"
  (cd "$s" && ./configure --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
    --cc="$CC" --nm="$BIN/llvm-nm" --ar="$BIN/llvm-ar" --ranlib="$BIN/llvm-ranlib" --strip="$BIN/llvm-strip" \
    --enable-static --disable-shared --enable-pic --disable-programs --disable-doc \
    --disable-avdevice --disable-avformat --disable-avfilter --disable-swresample --disable-swscale --disable-postproc \
    --disable-network --disable-autodetect --enable-pthreads --disable-everything \
    --enable-decoder=h264,hevc,aac,aac_fixed,aac_latm,mp3,mp3float --enable-parser=h264,hevc,aac,aac_latm,mpegaudio \
    && make -j"$JOBS")
  printf 'LIBAVCODEC_61 {\n  global: av_*; avcodec_*; avutil_*;\n  local: *;\n};\n' > "$WORK/firefox-ffmpeg.ver"
  rm -rf "$PREFIX/ffmpeg-firefox" && mkdir -p "$PREFIX/ffmpeg-firefox"
  "$CC" -shared -fPIC -Wl,-soname,libavcodec.so.61 \
    -Wl,--whole-archive "$s/libavcodec/libavcodec.a" "$s/libavutil/libavutil.a" -Wl,--no-whole-archive \
    -Wl,--version-script="$WORK/firefox-ffmpeg.ver" -Wl,-Bsymbolic -Wl,--gc-sections \
    -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack -lm -o "$PREFIX/ffmpeg-firefox/libavcodec.so.61"
  "$BIN/llvm-nm" -D --defined-only "$PREFIX/ffmpeg-firefox/libavcodec.so.61" | grep " av_log_set_level@" >/dev/null
}
# Qt Multimedia with FFmpeg's backend only, FFmpeg linked in. Android's
# backend (MediaPlayer, Android's media service) isn't built, and its plugin
# from older builds goes. Qt's audio output (OpenSL ES) still asks Android's
# AudioManager to switch the phone's audio mode and routing for each sound
# (QtAudioDeviceManager.setAudioOutput): that would change calls and
# Android's apps too, so it only notes the device; Android routes the sound.
# libpulse (PulseAudio's client library, no server) and libsndfile, which it
# needs: Qt Multimedia plays into DeskDroid's sound server (native/sound,
# PipeWire) with them, so the desktop's own programs (Sasha...) go through
# EasyEffects like Linux programs. The server speaks PulseAudio's protocol.
build_libsndfile() {
  local s; s="$(unpack https://github.com/libsndfile/libsndfile/releases/download/1.2.2/libsndfile-1.2.2.tar.xz libsndfile-1.2.2.tar.xz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DBUILD_PROGRAMS=OFF -DBUILD_EXAMPLES=OFF -DBUILD_TESTING=OFF \
    -DENABLE_EXTERNAL_LIBS=OFF -DENABLE_MPEG=OFF -DINSTALL_MANPAGES=OFF -DENABLE_CPACK=OFF -DBUILD_REGTEST=OFF
  test -e "$PREFIX/lib/pkgconfig/sndfile.pc"
}
build_libpulse() {
  local s; s="$(unpack https://www.freedesktop.org/software/pulseaudio/releases/pulseaudio-17.0.tar.xz pulseaudio-17.0.tar.xz)"
  # Bionic declares backtrace() only from API 33: no execinfo.h, so no backtraces in its log.
  sed -i "/^  'execinfo.h',$/d" "$s/meson.build"
  ! grep -q "'execinfo.h'" "$s/meson.build"
  # Its messages go through gettext (libintl, built just before it).
  # Its symbol map names pa_simple_* and pa_glib_* (other libraries, not built
  # here); lld refuses that without --undefined-version.
  meson_cross "$s" -Dc_args="-I$PREFIX/include" -Dc_link_args="-Wl,--undefined-version -Wl,-z,noexecstack -L$PREFIX/lib" -Ddaemon=false -Dclient=true -Ddoxygen=false -Dman=false -Dtests=false -Ddatabase=simple \
    -Dalsa=disabled -Dasyncns=disabled -Davahi=disabled -Dbluez5=disabled -Ddbus=disabled -Dfftw=disabled \
    -Dglib=disabled -Dgsettings=disabled -Dgstreamer=disabled -Dgtk=disabled -Djack=disabled -Dlirc=disabled \
    -Dopenssl=disabled -Dorc=disabled -Dsoxr=disabled -Dspeex=disabled -Dsystemd=disabled -Dtcpwrap=disabled \
    -Dudev=disabled -Dvalgrind=disabled -Dx11=disabled -Doss-output=disabled -Dwebrtc-aec=disabled \
    -Delogind=disabled -Dconsolekit=disabled -Dipv6=false -Dbashcompletiondir=no -Dzshcompletiondir=no
  test -e "$PREFIX/lib/pkgconfig/libpulse.pc"
  # Next to libpulse, where the APK's packaging (native/nativedesk) finds what it needs.
  cp "$PREFIX/lib/pulseaudio/libpulsecommon-17.0.so" "$PREFIX/lib/"
}

# Notification sounds and System Settings › System Sounds: libcanberra (the
# freedesktop sound-theme player KNotifications and the page use) playing
# into the sound server through libpulse, with Ogg Vorbis for the themes'
# .oga files. Its PulseAudio driver is built in, so it loads no modules
# (libltdl, which it asks for regardless, isn't needed).
build_libogg() {
  local s; s="$(unpack https://downloads.xiph.org/releases/ogg/libogg-1.3.6.tar.xz libogg-1.3.6.tar.xz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DBUILD_TESTING=OFF -DINSTALL_DOCS=OFF
  test -e "$PREFIX/lib/pkgconfig/ogg.pc"
}
build_libvorbis() {
  local s; s="$(unpack https://downloads.xiph.org/releases/vorbis/libvorbis-1.3.7.tar.xz libvorbis-1.3.7.tar.xz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DBUILD_TESTING=OFF
  test -e "$PREFIX/lib/pkgconfig/vorbisfile.pc"
}
build_libcanberra() {
  local s; s="$(unpack https://deb.debian.org/debian/pool/main/libc/libcanberra/libcanberra_0.30.orig.tar.xz libcanberra-0.30.tar.xz)"
  cp /usr/share/misc/config.sub /usr/share/misc/config.guess "$s/build-aux/"
  perl -0pi -e 's/as_fn_error \$\? "Unable to find libltdl\." "\$LINENO" 5/:/ or die "ltdl check"' "$s/configure"
  # Its own malloc.h hides the system's from Bionic's stdlib.h (which includes
  # <malloc.h> for malloc() itself): it becomes ca-malloc.h, and malloc.h the system's.
  mv "$s/src/malloc.h" "$s/src/ca-malloc.h"
  echo '#include_next <malloc.h>' > "$s/src/malloc.h"
  sed -i 's/#include "malloc.h"/#include "ca-malloc.h"/' "$s"/src/*.c "$s"/src/*.h
  autotools_cross "$s" --disable-static --enable-pulse --disable-alsa --disable-oss --disable-gstreamer \
    --disable-null --disable-gtk --disable-gtk3 --disable-tdb --disable-udev --disable-lynx --with-builtin=pulse \
    --with-systemdsystemunitdir=no
  test -e "$PREFIX/lib/pkgconfig/libcanberra.pc"
  ! grep -q ltdl "$PREFIX/lib/pkgconfig/libcanberra.pc"
}
# Plasma's Ocean sound theme (share/sounds/ocean), the default one.
build_ocean_sound_theme() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/ocean-sound-theme-$PLASMA_VERSION.tar.xz" "ocean-sound-theme-$PLASMA_VERSION.tar.xz")"
  cmake -S "$s" -B "$s/_build" -DCMAKE_INSTALL_PREFIX="$PREFIX" -DECM_DIR="$PREFIX/share/ECM/cmake" \
    -DCMAKE_PREFIX_PATH="$QT_HOST_PATH"  # ECM 6.32 asks qtpaths (host Qt) for the install dirs
  cmake --install "$s/_build"
  test -e "$PREFIX/share/sounds/ocean/index.theme"
}

build_qtmultimedia() {
  # qt_src applies patches/qtmultimedia-everywhere-src (the demuxer's).
  local s; s="$(qt_src qtmultimedia)"
  grep -q "DeskDroid: the first packets and why demuxing ends" "$s/src/plugins/multimedia/ffmpeg/playbackengine/qffmpegdemuxer.cpp"
  local j="$s/src/android/jar/src/org/qtproject/qt/android/multimedia/QtAudioDeviceManager.java"
  perl -0pi -e 's/(private static boolean prepareAudioOutput\(int id\)\s*\{.*?if \(deviceInfo\.getId\(\) == id\) \{).*?(\n\s*\}\n\s*\}\n\s*return false;)/$1\n               \/\/ DeskDroid: the desktop leaves the phone audio mode and routing alone.\n               m_currentOutputId = id;\n               return true;$2/s' "$j"
  grep -q "DeskDroid: the desktop leaves" "$j"
  ! sed -n '/prepareAudioOutput(int id)/,/^    }/p' "$j" | grep -q "prepareAudioDevice"
  rm -f "$PREFIX"/plugins/multimedia/*androidmediaplugin* "$PREFIX"/lib/cmake/Qt6Multimedia/Qt6QAndroidMediaPlugin*
  qt_module_in "$s" -DFEATURE_ffmpeg=ON -DFFMPEG_DIR="$PREFIX/ffmpeg" -DFEATURE_native_android_backend=OFF \
    -DFEATURE_spatialaudio=OFF -DFEATURE_spatialaudio_quick3d=OFF
  test -n "$(find "$PREFIX/plugins" -name '*ffmpegmediaplugin*.so' | head -1)"
  test -z "$(find "$PREFIX/plugins" "$PREFIX/lib/cmake/Qt6Multimedia" -iname '*androidmediaplugin*' | head -1)"
  # PulseAudio's output (libpulse) next to Android's: patches/.../0002 picks
  # it on the desktop, where PULSE_SERVER names the sound server.
  grep -q "QT_FEATURE_pulseaudio 1" "$PREFIX/include/QtMultimedia/qtmultimedia-config.h"
}
inputs_qtmultimedia() { declare -f build_ffmpeg; cat "$HERE"/patches/qtmultimedia-everywhere-src/*; }
# Text to speech, which KTextEditor needs (its "Say" actions); Qt Speech
# builds nothing without Qt Multimedia.
build_qtspeech() { qt_module qtspeech; test -e "$PREFIX/lib/libQt6TextToSpeech_arm64-v8a.so" || test -e "$PREFIX/lib/libQt6TextToSpeech.so"; }
build_qtwayland() {
  local s; s="$(qt_src qtwayland)"
  # qtwayland skips Android outright; the client side is plain Linux code.
  sed -i 's/(ANDROID OR NOT LINUX)/(NOT LINUX AND NOT ANDROID)/' "$s/CMakeLists.txt"
  mkdir -p "$s/_android"
  (cd "$s/_android" && PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig" \
    "$PREFIX/bin/qt-configure-module" "$s" -- $(qt_find_args) -DFEATURE_wayland_server=OFF -DFEATURE_wayland_client=ON)
  cmake --build "$s/_android" -j "$JOBS"
  cmake --install "$s/_android"
}
# Qt apps draw on the GPU: Qt Wayland's client side for KWin's
# deskdroid_ahb_v1 (ahb/), standing in for wayland-egl.
build_deskdroid_ahb() {
  local s="$WORK/deskdroid-ahb"
  rm -rf "$s"; mkdir -p "$s"; cp "$HERE"/ahb/* "$s/"
  kde_cmake "$s"
  ls "$PREFIX"/plugins/wayland-graphics-integration-client/ | grep deskdroid-ahb
}
inputs_deskdroid_ahb() { cat "$HERE"/ahb/*; }
# Only for QUiLoader, which KWin's scripting configuration uses.
build_qttools() {
  qt_module qttools -DFEATURE_assistant=OFF -DFEATURE_designer=ON -DFEATURE_linguist=OFF \
    -DFEATURE_pixeltool=OFF -DFEATURE_qtdiag=OFF -DFEATURE_qtplugininfo=OFF -DFEATURE_qdoc=OFF \
    -DFEATURE_distancefieldgenerator=OFF -DFEATURE_qtattributionsscanner=OFF -DFEATURE_qev=OFF
}

# ---- KDE Frameworks and Plasma libraries (stage 3c) ------------------------

KF_VERSION=6.32.0
PLASMA_VERSION=6.8.3
kf_src() { # <name>: a framework's source
  unpack "https://download.kde.org/stable/frameworks/${KF_VERSION%.*}/$1-$KF_VERSION.tar.xz" "$1-$KF_VERSION.tar.xz"
}
# kde_cmake <src> [options...]: a KDE project for Android, through Qt's
# toolchain file, with build tools (kconfig_compiler...) from the host builds.
kde_cmake() {
  # Qt 6.10+ loads FooPrivate targets only when asked by name; Plasma 6.4 and
  # some apps use them without asking (QT_FIND_PRIVATE_MODULES brings them back).
  # AUTORCC on plain add_library targets uses the host rcc's zstd, which this Qt
  # (built without zstd) can't read: undefined qt_resourceFeatureZstd.
  local src="$1"; shift
  PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig" \
  cmake -S "$src" -B "$src/_android" -G Ninja -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_TOOLCHAIN_FILE="$PREFIX/lib/cmake/Qt6/qt.toolchain.cmake" -DQT_HOST_PATH="$QT_HOST_PATH" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_INSTALL_LIBDIR=lib $(qt_find_args) \
    -DKF6_HOST_TOOLING="$HOSTPREFIX/lib/cmake" -DKF_IGNORE_PLATFORM_CHECK=ON \
    -DWayland_DATADIR="$HOSTPREFIX/share/wayland" -DWaylandProtocols_DATADIR="$PREFIX/share/wayland-protocols" \
    -DCMAKE_AUTORCC_OPTIONS=--no-zstd \
    -DQT_FIND_PRIVATE_MODULES=ON \
    -DSKIP_APPSTREAM=ON -DBUILD_TESTING=OFF -DBUILD_QCH=OFF -DBUILD_PYTHON_BINDINGS=OFF -DBUILD_DESIGNERPLUGIN=OFF "$@"
  cmake --build "$src/_android" -j "$JOBS" ${KEEP_GOING:+-- -k 0}
  cmake --install "$src/_android"
}
# KDE's Android support is for Android apps (Java UI, Gradle, no D-Bus, no
# Wayland). Here KDE runs like on Linux, so drop those Android branches from
# the build files; C++ code keeps its Q_OS_ANDROID parts.
unandroid() {
  find "$1" -type f \( -name CMakeLists.txt -o -name '*.cmake' \) | xargs sed -i -E \
    -e 's/(AND|OR) NOT ANDROID//g' -e 's/NOT ANDROID AND //g' \
    -e 's/if ?\(ANDROID\)/if(FALSE)/g' -e 's/if ?\(NOT ANDROID\)/if(TRUE)/g' -e 's/\(ANDROID OR /(/g' -e 's/ OR ANDROID//g'
}
kf() { local s; s="$(kf_src "$1")"; shift; unandroid "$s"; kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON "$@"; }

build_ecm() {
  local s; s="$(kf_src extra-cmake-modules)"
  cmake -S "$s" -B "$s/_host" -DCMAKE_INSTALL_PREFIX="$PREFIX" -DBUILD_TESTING=OFF -DBUILD_DOC=OFF
  cmake --install "$s/_host"
}

# kconfig's build tools (kconfig_compiler_kf6, kconf_update), for the host.
build_kconfig_host() {
  local s; s="$(kf_src kconfig)"
  cmake -S "$s" -B "$s/_host" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_PREFIX_PATH="$QT_HOST_PATH;$PREFIX" \
    -DCMAKE_INSTALL_PREFIX="$HOSTPREFIX" -DKDE_INSTALL_LIBDIR=lib -DBUILD_TESTING=OFF -DBUILD_QCH=OFF -DKCONFIG_USE_GUI=OFF -DKCONFIG_USE_QML=OFF
  cmake --build "$s/_host" -j "$JOBS"
  cmake --install "$s/_host"
}

# libintl for ki18n: Android's libc has no gettext.
build_libintl() {
  local s; s="$(unpack https://ftp.gnu.org/pub/gnu/gettext/gettext-0.22.5.tar.xz gettext-0.22.5.tar.xz)"
  autotools_cross "$s/gettext-runtime" --disable-static --disable-java --disable-csharp --disable-libasprintf \
    --with-included-gettext --disable-openmp --without-emacs
  test -e "$PREFIX/lib/libintl.so" && test -e "$PREFIX/include/libintl.h"
  # GNU's own symbols (ki18n needs libintl_bind_textdomain_codeset), not GLib's
  # stand-in, which once replaced this library (see build_glib).
  "$BIN/llvm-nm" -D "$PREFIX/lib/libintl.so" | grep -q " libintl_bind_textdomain_codeset"
}

build_karchive() { kf karchive -DWITH_BZIP2=OFF -DWITH_LIBLZMA=OFF -DWITH_LIBZSTD=OFF -DWITH_OPENSSL=OFF; }
build_kconfig() { kf kconfig; }
# KDE's Android plugin lookup expects every plugin flat in the library folder
# as libplugins_<namespace>_<name>.so, and then takes that whole file name as
# the plugin's ID ("libplugins_org.kde.kdecoration3_org.kde.breeze" instead
# of "org.kde.breeze"), so nothing asked for by ID is found. KCoreAddons uses
# its Linux lookup instead: <plugin path>/<namespace>/<name>.so, which the app
# lays out as links to the flat files the APK carries.
inputs_kcoreaddons() { cat "$HERE"/patches/kcoreaddons/*; }
build_kcoreaddons() {
  local s; s="$(kf_src kcoreaddons)"
  sed -i '0,/^#include <unordered_map>/s//#include <unordered_map>\n#undef Q_OS_ANDROID/' "$s/src/lib/plugin/kpluginmetadata.cpp"
  grep -q "^#undef Q_OS_ANDROID" "$s/src/lib/plugin/kpluginmetadata.cpp"
  # A plugin's ID comes from its file name, but QPluginLoader follows the link
  # to the APK's flat file (libplugins_kf6_thumbcreator_imagethumbnail.so), so
  # every plugin found by folder got that as its ID and nothing asked for by
  # name (thumbnailers...) matched. The ID comes from the link's name instead.
  perl -0pi -e 's/(if \(!d->m_fileName\.isEmpty\(\)\) \{\n\s*d->m_pluginId = QFileInfo\()d->m_fileName(\)\.completeBaseName\(\);)/$1pluginFile.startsWith(QLatin1Char(\x27\/\x27)) ? pluginFile : d->m_fileName$2/' "$s/src/lib/plugin/kpluginmetadata.cpp"
  grep -q "QFileInfo(pluginFile.startsWith" "$s/src/lib/plugin/kpluginmetadata.cpp"
  python3 "$HERE/patches/kcoreaddons/user-name.py" "$s"
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON
  # kcoreaddons_add_plugin: plugins in their namespace folders, as on Linux
  # (unandroid takes out its Android branch, which installs them flat).
  ! grep -q 'if(NOT ANDROID)' "$PREFIX/lib/cmake/KF6CoreAddons/KF6CoreAddonsMacros.cmake"
}
build_ki18n() {
  local s; s="$(kf_src ki18n)"
  # Android apps' translations come from APK assets through a function KDE's
  # Android gettext adds; ours come from files like on Linux.
  sed -i 's/^\( *\)loadMessageCatalogFile(domain, moFile);/\1(void)domain;/' "$s/src/i18n/kcatalog.cpp"
  grep -q "(void)domain;" "$s/src/i18n/kcatalog.cpp"
  # The rest of KCatalog's Android code reads catalogs from APK assets through
  # the app's AssetManager (a JNI call on Qt's Context); KWin runs outside an
  # Activity, so catalogs are found in share/locale as on Linux.
  sed -i '0,/^#ifdef Q_OS_ANDROID/s//#undef Q_OS_ANDROID\n#ifdef Q_OS_ANDROID/' "$s/src/i18n/kcatalog.cpp"
  grep -q "^#undef Q_OS_ANDROID" "$s/src/i18n/kcatalog.cpp"
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON -DCMAKE_SHARED_LINKER_FLAGS=-landroid -DBUILD_WITH_QML=ON -DLibIntl_INCLUDE_DIRS="$PREFIX/include" -DLibIntl_LIBRARIES="$PREFIX/lib/libintl.so"
}
build_kwidgetsaddons() { kf kwidgetsaddons; }
build_kguiaddons() { kf kguiaddons -DWITH_WAYLAND=ON -DBUILD_GEO_SCHEME_HANDLER=OFF; }
# With its X11 part (NETWM, KSelectionOwner...) for KWin's Xwayland support.
# This Qt has no xcb platform, so Qt's private QX11Info is a stand-in
# (x11-qt/private/qtx11extras_p.h): not an X11 platform, no connection of
# Qt's. KWin hands NETWM its own connection to Xwayland.
build_kwindowsystem() {
  local s; s="$(kf_src kwindowsystem)"
  sed -i 's/^if (WIN32 OR APPLE OR ANDROID OR HAIKU)$/if (WIN32 OR APPLE OR HAIKU)/' "$s/CMakeLists.txt"
  grep -q "^if (WIN32 OR APPLE OR HAIKU)$" "$s/CMakeLists.txt"
  unandroid "$s"
  kde_cmake "$s" -DUSE_DBUS=ON -DKWINDOWSYSTEM_WAYLAND=ON -DKWINDOWSYSTEM_X11=ON -DCMAKE_CXX_FLAGS="-I$HERE/x11-qt"
  test -e "$PREFIX/include/KF6/KWindowSystem/netwm.h"
}  # after the Qt fixes
inputs_kwindowsystem() { cat "$HERE"/x11-qt/private/*; }
build_kdbusaddons() { kf kdbusaddons; }
build_kcolorscheme() { kf kcolorscheme; }
build_kidletime() { kf kidletime; }
build_kauth() { kf kauth -DKAUTH_BACKEND_NAME=FAKE; }
build_kcrash() { kf kcrash; }
build_kglobalaccel() { kf kglobalaccel; }
# kpackagetool6 only runs at build time to write AppStream files, which nothing
# here needs (SKIP_APPSTREAM), so the host side gets a stand-in target instead
# of a second, host build of KPackage and everything under it.
build_kpackage() {
  kf kpackage
  mkdir -p "$HOSTPREFIX/lib/cmake/KF6Package"
  cat > "$HOSTPREFIX/lib/cmake/KF6Package/KF6PackageToolsTargets.cmake" <<'CMAKE'
if(NOT TARGET KF6::kpackagetool6)
  add_executable(KF6::kpackagetool6 IMPORTED)
  set_target_properties(KF6::kpackagetool6 PROPERTIES IMPORTED_LOCATION /bin/true)
endif()
CMAKE
}
# Icons in the software renderer: Kirigami 6.16 adds an icon's image node
# while the scene is being drawn, which crashes Qt's software renderer.
# patches/kirigami holds upstream's later version of that node.
build_kirigami() {
  local s; s="$(kf_src kirigami)"
  cp "$HERE"/patches/kirigami/softwarerectanglenode.* "$s/src/primitives/scenegraph/"
  unandroid "$s"; kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON
}
inputs_kirigami() { cat "$HERE"/patches/kirigami/*; }
build_kservice() { kf kservice; }
build_ksvg() { kf ksvg; }

build_plasma_wayland_protocols() {
  local s; s="$(unpack https://download.kde.org/stable/plasma-wayland-protocols/plasma-wayland-protocols-1.23.0.tar.xz plasma-wayland-protocols-1.23.0.tar.xz)"
  kde_cmake "$s"
}
build_kiconthemes() {
  local s; s="$(kf_src kiconthemes)"
  python3 "$HERE/patches/kiconthemes/icon-theme.py" "$s"
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON -DUSE_BreezeIcons=OFF -DKICONTHEMES_USE_QTQUICK=ON # QML module org.kde.iconthemes: the desktop's Icons settings page
}
inputs_kiconthemes() { cat "$HERE"/patches/kiconthemes/*; }
# Breeze: KWin's window borders (and the Qt style, colors and cursors). The
# border and style settings pages need KCMUtils, which nothing else here
# does, so they stay out; KDE's Android switch would leave out the borders.
build_breeze() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/breeze-$PLASMA_VERSION.tar.xz" "breeze-$PLASMA_VERSION.tar.xz")"
  perl -0pi -e 's/find_package\(KF6KCMUtils[^)]*\)\s*set_package_properties\(KF6KCMUtils.*?\)\n//s' "$s/CMakeLists.txt"
  ! grep -q "KF6KCMUtils" "$s/CMakeLists.txt"
  sed -i 's/^add_subdirectory(config)/# add_subdirectory(config)/' "$s/kdecoration/CMakeLists.txt"
  grep -q "^# add_subdirectory(config)" "$s/kdecoration/CMakeLists.txt"
  unandroid "$s"
  kde_cmake "$s" -DBUILD_QT5=OFF -DBUILD_QT6=ON -DWITH_DECORATIONS=ON -DWITH_WALLPAPERS=OFF
  test -e "$PREFIX/plugins/org.kde.kdecoration3/org.kde.breeze.so"
}
# Aurorae: KWin's themeable window borders (SVG themes such as DD Party's,
# DeskDroid's default look), its own package since Plasma 6.4. It draws
# with Qt Quick, on the GPU or in software as KWin does. Its settings
# dialog and the Plastik theme stay out.
inputs_aurorae() { cat "$HERE"/patches/aurorae/*; }
build_aurorae() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/aurorae-$PLASMA_VERSION.tar.xz" "aurorae-$PLASMA_VERSION.tar.xz")"
  # (Plasma 6.6: the QML Aurorae, org.kde.kwin.aurorae, is in v1/; v2/ is the new C++ one.)
  sed -i 's/^add_subdirectory(config)/# add_subdirectory(config)/' "$s/CMakeLists.txt"
  grep -q "^# add_subdirectory(config)" "$s/CMakeLists.txt"
  sed -i 's/^add_subdirectory(themes)/# add_subdirectory(themes)/' "$s/v1/CMakeLists.txt"
  grep -q "^# add_subdirectory(themes)" "$s/v1/CMakeLists.txt"
  # GLES 2's headers have no GL_RGBA8 (its value is GLES 3's and desktop GL's).
  sed -i 's/setInternalTextureFormat(GL_RGBA8)/setInternalTextureFormat(0x8058 \/* GL_RGBA8 *\/)/' "$s/v1/renderer.cpp"
  grep -q "0x8058" "$s/v1/renderer.cpp"
  # The first window after Plasma starts: its title bar's SVGs load again
  # once things are up (patches/aurorae/reload-first-svgs.py).
  python3 "$HERE/patches/aurorae/reload-first-svgs.py" "$s"
  # DD Party's window titles in Orbitron (patches/aurorae/dd-party-title-font.py).
  python3 "$HERE/patches/aurorae/dd-party-title-font.py" "$s"
  unandroid "$s"
  kde_cmake "$s"
  test -e "$PREFIX/plugins/org.kde.kdecoration3/org.kde.kwin.aurorae.so"
  test -e "$PREFIX/share/kwin/aurorae/aurorae.qml"
}
# Plasma 6.6's day/night schedule library (plasma-workspace needs it: the
# wallpaper, the look-and-feel switcher). Without its daemon (knighttimed,
# Qt Positioning): the schedule falls back to fixed times.
# plasma5support 6.6's unit-conversion data engine.
build_kunitconversion() { kf kunitconversion; }
build_kholidays() { kf kholidays -DBUILD_QML=OFF; }
build_knighttime() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/knighttime-$PLASMA_VERSION.tar.xz" "knighttime-$PLASMA_VERSION.tar.xz")"
  sed -i 's/^add_subdirectory(daemon)/# add_subdirectory(daemon)/' "$s/src/CMakeLists.txt"
  perl -0pi -e 's/(find_package\(Qt6 [^)]*?)\n    Positioning\n/$1\n/s or die "positioning"' "$s/CMakeLists.txt"
  unandroid "$s"
  kde_cmake "$s"
  test -e "$PREFIX/lib/cmake/KNightTime/KNightTimeConfig.cmake"
}

build_kdecoration() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/kdecoration-$PLASMA_VERSION.tar.xz" "kdecoration-$PLASMA_VERSION.tar.xz")"
  kde_cmake "$s"
}

build_kwayland() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/kwayland-$PLASMA_VERSION.tar.xz" "kwayland-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  kde_cmake "$s"
}

# ---- KWin (stage 3d) ---------------------------------------------------------

build_kwin() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/kwin-$PLASMA_VERSION.tar.xz" "kwin-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  # Our backend: KWin's desktop as a window of DeskDroid's Android compositor.
  python3 "$HERE/kwin-nativedesk/add-to-kwin.py" "$s"
  # Launch feedback (the app's icon bouncing while it starts) for touch too:
  # upstream gives up while a finger has hidden the pointer.
  python3 "$HERE/kwin-nativedesk/startup-feedback.py" "$s"
  # Xwayland: sockets in $XDG_RUNTIME_DIR, the X server from $KWIN_XWAYLAND.
  python3 "$HERE/kwin-nativedesk/xwayland-android.py" "$s"
  # Plasma 6.8: a render device for Android's EGL, which has no DRM node.
  python3 "$HERE/kwin-nativedesk/render-device-android.py" "$s"
  # Blur behind apps that are see-through but don't ask for it (Etherium's
  # glass tab strip).
  python3 "$HERE/kwin-nativedesk/blur-behind-apps.py" "$s"
  # Android is Linux underneath: /proc/self/exe, the same scheduler and so on.
  grep -rl --include=CMakeLists.txt 'CMAKE_SYSTEM_NAME MATCHES "Linux"' "$s" | xargs sed -i 's/CMAKE_SYSTEM_NAME MATCHES "Linux"/CMAKE_SYSTEM_NAME MATCHES "Linux|Android"/'
  # The "kill this frozen window" helper is X11 only, and the wrapper that
  # restarts kwin_wayland after a crash is the Android app's job here.
  sed -i 's/^add_subdirectory(/# add_subdirectory(/' "$s/src/helpers/CMakeLists.txt"
  # No sound theme to play the system bell with.
  sed -i 's/^find_package(Canberra REQUIRED)/find_package(Canberra)/' "$s/CMakeLists.txt"
  sed -i 's/^add_subdirectory(systembell)/# add_subdirectory(systembell)/' "$s/src/plugins/CMakeLists.txt"
  # Plasma 6.6: Night Light needs KNightTime (Qt Positioning, KHolidays); Android has its own.
  perl -0pi -e 's/(find_package\(KNightTime [^\n]*\n.*?TYPE )REQUIRED/$1OPTIONAL/s or die "knighttime"' "$s/CMakeLists.txt"
  # KWin 6.8 asks for libcap on Linux (Android too, after the sed above) to
  # give kwin_wayland CAP_SYS_NICE, which an app can't have anyway.
  perl -0pi -e 's/(find_package\(Libcap\)\n.*?TYPE )REQUIRED/$1OPTIONAL/s or die "libcap"' "$s/CMakeLists.txt"
  sed -i 's/^add_subdirectory(nightlight)/# add_subdirectory(nightlight)/' "$s/src/plugins/CMakeLists.txt"
  # (6.6 draws the software cursor as a scene item, in the scene's own scale:
  # the old cursor-delegate fix for scale 1.5 is gone with it.)
  # memfd_create and friends are API 30+; the Pixel has them, so link them weakly.
  # Big build, many fixes to come: keep going past errors so a run shows them all.
  KEEP_GOING=1 kde_cmake "$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -I$HERE/x11-qt" -DCMAKE_C_FLAGS=-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -DKWIN_BUILD_KCMS=OFF -DKWIN_BUILD_NOTIFICATIONS=OFF -DKWIN_BUILD_SCREENLOCKER=OFF \
    -DKWIN_BUILD_X11=ON -DKWIN_BUILD_RUNNERS=OFF \
    -DKWIN_BUILD_ACTIVITIES=OFF -DKWIN_BUILD_EIS=OFF -DBUILD_DOC=OFF -DNATIVE_PREFIX="$QT_HOST_PATH"
}

# ---- plasmashell's libraries (stage 4a) --------------------------------------

build_kcodecs() { kf kcodecs; }
build_kitemviews() { kf kitemviews; }
build_kcompletion() { kf kcompletion; }
build_kbookmarks() { kf kbookmarks; }
build_kconfigwidgets() { kf kconfigwidgets; }
# Notification sounds play through libcanberra (build_libcanberra), from the
# sound theme System Settings › System Sounds picks. Notifications go out
# over D-Bus as on Linux, not through Android's notification API.
build_knotifications() {
  local s f; s="$(kf_src knotifications)"
  grep -q "find_package(Canberra REQUIRED)" "$s/CMakeLists.txt"
  for f in knotificationpermission.cpp knotificationmanager.cpp knotification.cpp; do
    sed -i '0,/^#include.*/s//&\n#undef Q_OS_ANDROID/' "$s/src/$f"
    grep -q "^#undef Q_OS_ANDROID" "$s/src/$f"
  done
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON
  "$BIN/llvm-readelf" -d "$PREFIX/lib/libKF6Notifications.so" | grep -q "libcanberra"
}
build_kjobwidgets() { kf kjobwidgets; }
# Solid's Android build has no device backends besides the fake one; its
# Linux ones need libmount and udisks. UPower (the battery) comes later.
build_solid() { local s; s="$(kf_src solid)"; kde_cmake "$s" -DUSE_DBUS=ON; }
# TLS for Qt (KIO needs QSslSocket; so will anything online). OpenSSL, and
# qtbase built again with it as a recipe of its own, so the packages built on
# the first qtbase don't all build again: TLS only adds to Qt's API.
build_openssl() {
  local s; s="$(unpack https://github.com/openssl/openssl/releases/download/openssl-3.5.9/openssl-3.5.9.tar.gz openssl-3.5.9.tar.gz)"
  (cd "$s" && export ANDROID_NDK_ROOT="$NDK" PATH="$BIN:$PATH" && ./Configure android-arm64 -D__ANDROID_API__=$API \
    --prefix="$PREFIX" --libdir=lib shared no-tests no-docs no-apps \
    && make -j"$JOBS" && make install_sw)
  test -e "$PREFIX/lib/libssl.so"
}
# Qt 6.10+ has the Wayland client in Qt Gui, and Qt Gui's plugins ask for
# the host's wayland-scanner: point every build on this prefix (the APK's
# nativedesk demo, the store's apps) at the one built here.
build_qt_toolchain_scanner() {
  local t="$PREFIX/lib/cmake/Qt6/qt.toolchain.cmake"
  sed -i '/# DeskDroid: the host wayland-scanner/d' "$t"
  echo 'set(WaylandScanner_EXECUTABLE "${CMAKE_CURRENT_LIST_DIR}/../../../host/bin/wayland-scanner" CACHE FILEPATH "") # DeskDroid: the host wayland-scanner' >> "$t"
  test -x "$PREFIX/host/bin/wayland-scanner"
}
build_qtbase_ssl() {
  eval "$(declare -f build_qtbase | sed '1s/build_qtbase/qtbase_with_ssl/; s/ -feature-dbus / -feature-dbus -openssl-linked /')"
  qtbase_with_ssl
  grep -q "define QT_FEATURE_ssl 1" "$PREFIX/include/QtNetwork/qtnetwork-config.h"
}
# Apps start by fork and exec here: there's no systemd to start them in scopes
# (KIO's build leaves that code out on Android, but one #if still uses it).
build_kio() {
  local s; s="$(kf_src kio)"
  sed -i 's/^#if defined(Q_OS_LINUX) && defined(WITH_QTDBUS)$/#if defined(Q_OS_LINUX) \&\& !defined(Q_OS_ANDROID) \&\& defined(WITH_QTDBUS)/' "$s/src/gui/kprocessrunner.cpp"
  grep -q "!defined(Q_OS_ANDROID) && defined(WITH_QTDBUS)" "$s/src/gui/kprocessrunner.cpp"
  # kioworker (KIO's helper program for workers outside the app) as a
  # library QtHost starts, found through PATH as bin/kioworker.
  python3 "$HERE/apps/as-library.py" "$s" src/kioworker/CMakeLists.txt kioworker src/kioworker/kioworker.cpp
  sed -i 's|install(TARGETS kioworker DESTINATION ${KDE_INSTALL_LIBEXECDIR_KF})|install(TARGETS kioworker LIBRARY DESTINATION ${KDE_INSTALL_LIBDIR})|' "$s/src/kioworker/CMakeLists.txt"
  grep -q "kioworker LIBRARY DESTINATION" "$s/src/kioworker/CMakeLists.txt"
  python3 "$HERE/patches/kio/preview-plugins.py" "$s"
  python3 "$HERE/patches/kio/diroperator-path.py" "$s"
  python3 "$HERE/patches/kio/file-shared-storage.py" "$s"
  python3 "$HERE/patches/kio/launch-feedback.py" "$s"
  python3 "$HERE/patches/kio/trash-android.py" "$s"
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON -DWITH_WAYLAND=ON
}
inputs_kio() { cat "$HERE"/apps/as-library.py "$HERE"/kwin-nativedesk/qthost_entry.cpp "$HERE"/patches/kio/*; }
build_kxmlgui() { kf kxmlgui; }
build_kstatusnotifieritem() { kf kstatusnotifieritem; }
# The library only: its QML imports need Boost, which isn't here yet.
build_plasma_activities() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-activities-$PLASMA_VERSION.tar.xz" "plasma-activities-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  kde_cmake "$s" -DPLASMA_ACTIVITIES_LIBRARY_ONLY=ON
}
build_libplasma() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/libplasma-$PLASMA_VERSION.tar.xz" "libplasma-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  # KX11Extras and KWindowInfo are X11 only, and libplasma (like plasmashell)
  # uses them, if only when on X11: do-nothing stand-ins (x11-stubs/) for them.
  # (6.8 dropped libplasma's own X11 code: the theme's compositing check and
  # the blur watcher's event filter, which needed patches for 6.4 and 6.6.)
  # Qt5Compat.GraphicalEffects is in the prefix, but ECM looks for QML modules
  # by running the target's qml tool, which can't run here.
  sed -i 's/^ecm_find_qmlmodule(Qt5Compat.GraphicalEffects REQUIRED)$//' "$s/CMakeLists.txt"
  KEEP_GOING=1 kde_cmake "$s" -DWITHOUT_X11=ON -DCMAKE_CXX_FLAGS="-I$HERE/x11-stubs"
}
inputs_libplasma() { cat "$HERE"/x11-stubs/* "$HERE"/patches/libplasma/*; }
build_layer_shell_qt() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/layer-shell-qt-$PLASMA_VERSION.tar.xz" "layer-shell-qt-$PLASMA_VERSION.tar.xz")"
  python3 "$HERE/patches/layer-shell-qt/popup-role.py" "$s"
  unandroid "$s"
  kde_cmake "$s"
}
inputs_layer_shell_qt() { cat "$HERE"/patches/layer-shell-qt/*; }

# Global shortcuts: KWin runs kglobalacceld's library in its own process (it
# answers org.kde.kglobalaccel on D-Bus for plasmashell and apps), with its own
# static platform plugin, so no separate daemon is started.
build_kglobalacceld() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/kglobalacceld-$PLASMA_VERSION.tar.xz" "kglobalacceld-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF
  test -e "$PREFIX/lib/cmake/KGlobalAccelD/KGlobalAccelDConfig.cmake"
}

# QML pieces Plasma's own panel and widgets use: item models, and
# kdeclarative's drag and drop, controls addons and calendar events.
build_kitemmodels() { kf kitemmodels; }
build_kdeclarative() { kf kdeclarative; }
# Settings pages' QML (org.kde.kcmutils): Plasma's widgets import it.
build_kcmutils() { kf kcmutils; }
# Plasma 5's data engines, which the digital clock still reads the time from.
build_plasma5support() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma5support-$PLASMA_VERSION.tar.xz" "plasma5support-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  KEEP_GOING=1 kde_cmake "$s" -DWITH_X11=OFF
  test -e "$PREFIX/lib/cmake/Plasma5Support/Plasma5SupportConfig.cmake"
}

# KDE's look for Qt apps and Plasma's dialogs: the Qt Quick Controls style
# (org.kde.desktop, instead of Android's Material: white windows, big controls)
# and the platform theme (colors, fonts, icons, KDE's file dialog). The theme's
# X11 part is a do-nothing stand-in.
# With its Kirigami platform plugin (kirigami-plasmadesktop-integration,
# built only when KIconThemes and KColorScheme are found): Kirigami pages
# then take the colour scheme and icon colours and follow changes to them.
build_qqc2_desktop_style() {
  kf qqc2-desktop-style
  test -e "$PREFIX/lib/qml/org/kde/desktop/qmldir"
  find "$PREFIX/plugins/kf6/kirigami/platform" -name '*org.kde.desktop*' | grep -q .
}
build_plasma_integration() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-integration-$PLASMA_VERSION.tar.xz" "plasma-integration-$PLASMA_VERSION.tar.xz")"
  local t="$s/qt6/src/platformtheme"
  # (6.8 has a WITH_X11 switch: no stand-in x11integration.cpp needed.)
  # Direct touch: Qt Widgets' scroll areas (lists, settings pages, text
  # views) follow the finger with a flick scroller, as QtQuick's do by
  # themselves; without it a touch drag there selects instead of scrolling.
  cp "$HERE/patches/plasma-integration/deskdroidtouchscroll.cpp" "$t/deskdroidtouchscroll.cpp"
  sed -i 's/^    kdeplatformtheme.cpp kdeplatformtheme.h$/&\n    deskdroidtouchscroll.cpp/' "$t/CMakeLists.txt"
  grep -q "deskdroidtouchscroll.cpp" "$t/CMakeLists.txt"
  perl -0pi -e 's/(KdePlatformTheme::KdePlatformTheme\(\)\n\{\n)/void deskdroidInstallTouchScroll();\n\n$1    deskdroidInstallTouchScroll();\n/ or die "touch scroll patch"' "$t/kdeplatformtheme.cpp"
  # "Open With" asks xdg-desktop-portal-kde for its app chooser over D-Bus;
  # there's no portal here, so the dialog never appeared. Without that
  # handler KIO shows its own Open With dialog in the app.
  sed -i 's/KIO::JobUiDelegate(flags, window, {makeOpenWithHandlerInterface(window)})/KIO::JobUiDelegate(flags, window, {})/' "$t/kiodelegate.cpp"
  grep -q "KIO::JobUiDelegate(flags, window, {})" "$t/kiodelegate.cpp"
  unandroid "$s"
  kde_cmake "$s" -DBUILD_QT5=OFF -DBUILD_QT6=ON -DWITH_X11=OFF
  test -e "$PREFIX/plugins/platformthemes/KDEPlasmaPlatformTheme6.so" || ls "$PREFIX"/plugins/platformthemes/ | grep -q KDEPlasma
}
inputs_plasma_integration() { cat "$HERE"/patches/plasma-integration/*; }

# ---- Apps' frameworks (stage 5) ----------------------------------------------

# Spell checking: no dictionaries backend yet (Hunspell comes later); the
# trigram data for language guessing needs a host tool, so it's left out.
build_sonnet() { kf sonnet -DSONNET_NO_BACKENDS=ON; }
build_ktextwidgets() { kf ktextwidgets -DWITH_TEXT_TO_SPEECH=OFF; }
build_kparts() { kf kparts; }
build_attica() { kf attica; }
build_syndication() { kf syndication; }
build_knewstuff() { kf knewstuff; }
# File metadata without extractors for now (no taglib, exiv2, poppler).
build_kfilemetadata() { kf kfilemetadata; }

# Breeze's icon theme, as files (KIconThemes here doesn't embed it).
# Its library needs tools it builds for the target (no host variants), so only
# the themes' files are installed. Breeze Dark's symbolic icons are made from
# the light ones by its generate-symbolic-dark, built here for the host; icons
# it doesn't recolor come from Breeze, which Breeze Dark inherits (instead of
# copies of them all).
# Breeze for GTK programs (Floorp...): CSS and images only, made on the
# build machine from the prefix's Plasma color schemes.
build_breeze_gtk() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/breeze-gtk-$PLASMA_VERSION.tar.xz" "breeze-gtk-$PLASMA_VERSION.tar.xz")"
  command -v sassc >/dev/null && python3 -c "import cairo" 2>/dev/null || sudo apt-get install -y -q sassc python3-cairo >/dev/null
  sed 's|@Python3_EXECUTABLE@|python3|g' "$s/src/build_theme.sh.cmake" > "$s/src/build_theme.sh"
  rm -rf "$PREFIX/share/themes/Breeze" "$PREFIX/share/themes/Breeze-Dark" "$PREFIX/share/themes/DD-Party"
  (cd "$s/src" && sh build_theme.sh -c BreezeDark -t "$PREFIX/share/themes/Breeze-Dark" -r "$PREFIX/share/color-schemes" \
    && sh build_theme.sh -c BreezeLight -t "$PREFIX/share/themes/Breeze" -r "$PREFIX/share/color-schemes")
  # DD Party, DeskDroid's default look: Breeze for GTK in its colours, the
  # same way (its colour scheme from native/plasma/shell/ddparty).
  # build_theme.sh reads BreezeLight.colors (the base scheme) from the same
  # folder, so both go into one.
  local cs="$s/dd-color-schemes"; mkdir -p "$cs"
  cp "$PREFIX/share/color-schemes/BreezeLight.colors" "$HERE/shell/ddparty/color-schemes/DDParty.colors" "$cs/"
  (cd "$s/src" && sh build_theme.sh -c DDParty -t "$PREFIX/share/themes/DD-Party" -r "$cs")
  cp "$s/src/settings.ini" "$PREFIX/share/themes/DD-Party/settings.ini"
  test -s "$PREFIX/share/themes/DD-Party/gtk-3.0/gtk.css"
  cp "$s/src/gtk-dark-3.0.css" "$PREFIX/share/themes/Breeze/gtk-3.0/gtk-dark.css"
  cp "$s/src/settings.ini" "$PREFIX/share/themes/Breeze/settings.ini"
  cp "$s/src/settings.ini" "$PREFIX/share/themes/Breeze-Dark/settings.ini"
  test -s "$PREFIX/share/themes/Breeze-Dark/gtk-3.0/gtk.css"
}
inputs_breeze_gtk() { cat "$HERE/shell/ddparty/color-schemes/DDParty.colors"; }
build_breeze_icons() {
  # KF 6.32: icons only (no library), built for the host with its own tools
  # (generate-symbolic-dark makes the dark theme's recoloured symbolic icons).
  local s; s="$(kf_src breeze-icons)"
  sed -i -E 's/^add_subdirectory\(autotests\)/# &/' "$s/CMakeLists.txt"
  # Qt Gui is for the library only (the host Qt's needs OpenGL headers).
  sed -i 's/^\(find_package(Qt6 .* COMPONENTS Core\) Gui)$/\1)/' "$s/CMakeLists.txt"
  grep -q 'REQUIRED COMPONENTS Core)$' "$s/CMakeLists.txt"
  # breeze-dark inherits breeze: no copies of every light icon in it.
  perl -0pi -e 's/\n\s*install\(DIRECTORY \$\{breeze_icon_dirs\} DESTINATION \$\{BREEZE_DARK_INSTALL_DIR\}\)//s or die "breeze-dark fallback copies"' "$s/icons/CMakeLists.txt"
  cmake -S "$s" -B "$s/_host" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_PREFIX_PATH="$QT_HOST_PATH" \
    -DECM_DIR="$PREFIX/share/ECM/cmake" -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DWITH_ICON_GENERATION=OFF -DWITH_ICONS_LIBRARY=OFF -DBUILD_TESTING=OFF
  cmake --build "$s/_host"
  # Only the icons library's resource would run it; run it before installing.
  "$(find "$s/_host" -type f -name generate-symbolic-dark -perm -u+x | head -1)" "$s/icons" "$s/_host/breeze/icons-dark"
  cmake --install "$s/_host"
  find "$PREFIX/share/icons/breeze-dark" -xtype l -delete
  test -e "$PREFIX/share/icons/breeze/index.theme"
  test -e "$PREFIX/share/icons/breeze-dark/index.theme"
  test -n "$(find "$PREFIX/share/icons/breeze-dark/places" -name 'folder*.svg' | head -1)"
}
# kcmutils' build tool (desktop files for settings pages), for the host: apps
# with settings pages (Dolphin) run it at build time.
build_kcmutils_host() {
  local s d; s="$(kf_src kcmutils)"; d="$(mktemp -d)"
  cat > "$d/CMakeLists.txt" <<EOF2
cmake_minimum_required(VERSION 3.16)
project(kcmutils_host_tools CXX)
find_package(Qt6 REQUIRED COMPONENTS Core)
add_executable(kcmdesktopfilegenerator "$s/tools/kcmmetadatagenerator.cpp")
target_link_libraries(kcmdesktopfilegenerator Qt6::Core)
# Run during KCM builds (kcmutils_add_qml_kcm), where nothing points at the host Qt.
set_target_properties(kcmdesktopfilegenerator PROPERTIES INSTALL_RPATH "$QT_HOST_PATH/lib")
install(TARGETS kcmdesktopfilegenerator EXPORT KF6KCMUtilsToolingTargets DESTINATION lib/libexec/kf6)
install(EXPORT KF6KCMUtilsToolingTargets DESTINATION lib/cmake/KF6KCMUtils FILE KF6KCMUtilsToolingTargets.cmake NAMESPACE KF6::)
EOF2
  cmake -S "$d" -B "$d/_host" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_PREFIX_PATH="$QT_HOST_PATH" -DCMAKE_INSTALL_PREFIX="$HOSTPREFIX"
  cmake --build "$d/_host" && cmake --install "$d/_host"
  test -e "$HOSTPREFIX/lib/cmake/KF6KCMUtils/KF6KCMUtilsToolingTargets.cmake"
  "$HOSTPREFIX/lib/libexec/kf6/kcmdesktopfilegenerator" --help >/dev/null 2>&1 || [ $? -ne 127 ]
}

# ---- Apps (stage 5) -----------------------------------------------------------

GEAR_VERSION=26.08.3
# Dolphin, as a library QtHost starts (apps/as-library.py), like plasmashell.
build_dolphin() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/dolphin-$GEAR_VERSION.tar.xz" "dolphin-$GEAR_VERSION.tar.xz")"
  python3 "$HERE/apps/as-library.py" "$s" src/CMakeLists.txt dolphin src/main.cpp
  # Wayland only: Dolphin assumes X11 on any Unix.
  sed -i 's/^    set(HAVE_X11 TRUE)/    set(HAVE_X11 FALSE)/' "$s/CMakeLists.txt"
  grep -q "set(HAVE_X11 FALSE)" "$s/CMakeLists.txt"
  unandroid "$s"
  KEEP_GOING=1 kde_cmake "$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libdolphin.so"
}
# System Settings, as a library QtHost starts (apps/as-library.py), and its
# pages (KCMs) one by one. For now only Default Applications, plasma-workspace's
# kcm_componentchooser (componentchooser/), which writes config/mimeapps.list.
build_systemsettings() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/systemsettings-$PLASMA_VERSION.tar.xz" "systemsettings-$PLASMA_VERSION.tar.xz")"
  python3 "$HERE/apps/as-library.py" "$s" app/CMakeLists.txt systemsettings app/main.cpp
  # Its UI tests (Appium) and docs aren't for the phone.
  sed -i 's/^add_subdirectory(appiumtests)$//' "$s/CMakeLists.txt"
  unandroid "$s"
  KEEP_GOING=1 kde_cmake "$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libsystemsettings.so"
  test -e "$PREFIX/share/applications/systemsettings.desktop"
}
inputs_systemsettings() { cat "$HERE"/apps/as-library.py "$HERE"/kwin-nativedesk/qthost_entry.cpp; }
build_kcm_componentchooser() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-workspace-$PLASMA_VERSION.tar.xz" "plasma-workspace-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  rm -rf "$s/_componentchooser" && cp -r "$HERE/componentchooser" "$s/_componentchooser"
  kde_cmake "$s/_componentchooser" -DWORKSPACE_SRC="$s"
  find "$PREFIX/plugins" -name '*kcm_componentchooser*' | grep -q .
}
inputs_kcm_componentchooser() { cat "$HERE"/componentchooser/*; }
# System › About This Phone (aboutphone/): DeskDroid's own page, in place of
# kinfocenter's About this System.
build_kcm_aboutphone() {
  local s="$WORK/src/aboutphone"
  rm -rf "$s" && mkdir -p "$WORK/src" && cp -r "$HERE/aboutphone" "$s"
  # The user manual it opens in a window (also the website's manual.html).
  cp "$HERE/../../docs/manual/deskdroid-manual.md" "$s/"
  kde_cmake "$s"
  find "$PREFIX/plugins" -name '*kcm_aboutphone*' | grep -q .
}
inputs_kcm_aboutphone() { cat "$HERE"/aboutphone/* "$HERE"/aboutphone/ui/* "$HERE"/../../docs/manual/deskdroid-manual.md; }
# Display & Monitor › Display Settings (displaysettings/): DeskDroid's own
# page, in place of kscreen's Display Configuration: scaling, the graphics
# backend and the Legacy Graphics Compatibility Fall back (deskdroidrc).
build_kcm_displaysettings() {
  local s="$WORK/src/displaysettings"
  rm -rf "$s" && mkdir -p "$WORK/src" && cp -r "$HERE/displaysettings" "$s"
  kde_cmake "$s"
  find "$PREFIX/plugins" -name '*kcm_displaysettings*' | grep -q .
}
inputs_kcm_displaysettings() { cat "$HERE"/displaysettings/* "$HERE"/displaysettings/ui/*; }
# Gestures (gestures/): DeskDroid's own System Settings category, with Edge
# Swipes and Taps pages for the phone's touch gestures (app: Gestures.kt).
build_kcm_gestures() {
  local s="$WORK/src/gestures"
  rm -rf "$s" && mkdir -p "$WORK/src" && cp -r "$HERE/gestures" "$s"
  kde_cmake "$s"
  find "$PREFIX/plugins" -name '*kcm_gestureswipes*' | grep -q .
  find "$PREFIX/plugins" -name '*kcm_gesturetaps*' | grep -q .
  find "$PREFIX/plugins" -name '*kcm_deskdroidtouchpad*' | grep -q .
  find "$PREFIX/plugins" -name '*kcm_deskdroidmouse*' | grep -q .
  test -e "$PREFIX/share/systemsettings/categories/settings-gestures.desktop"
}
inputs_kcm_gestures() { cat "$HERE"/gestures/*.* "$HERE"/gestures/CMakeLists.txt "$HERE"/gestures/swipes/* "$HERE"/gestures/taps/* "$HERE"/gestures/touchpad/* "$HERE"/gestures/mouse/*; }
# The Steam Installation Assistant (steamassistant/): DeskDroid's own app,
# bin/steam-assistant, in the party look with the phone app's fonts.
build_steam_assistant() {
  local s="$WORK/src/steamassistant"
  rm -rf "$s" && mkdir -p "$WORK/src" && cp -r "$HERE/steamassistant" "$s"
  kde_cmake "$s" -DQTHOST_ENTRY="$HERE/kwin-nativedesk/qthost_entry.cpp" -DFONTS_DIR="$HERE/../../app/src/main/assets/fonts"
  test -e "$PREFIX/lib/libsteam-assistant.so"
}
inputs_steam_assistant() { cat "$HERE"/steamassistant/*.* "$HERE"/steamassistant/qml/* "$HERE"/kwin-nativedesk/qthost_entry.cpp; }
# Software (software/): the app store's desktop app, bin/software, in the
# Steam Installation Assistant's party look (its qml/ components), and the
# .adpk MIME type (share/mime/packages), so a double-click opens it.
build_software() {
  local s="$WORK/src/software"
  rm -rf "$s" && mkdir -p "$WORK/src" && cp -r "$HERE/software" "$s"
  kde_cmake "$s" -DQTHOST_ENTRY="$HERE/kwin-nativedesk/qthost_entry.cpp" -DFONTS_DIR="$HERE/../../app/src/main/assets/fonts" \
    -DPARTY_DIR="$HERE/steamassistant/qml"
  test -e "$PREFIX/lib/libsoftware.so" && test -e "$PREFIX/share/mime/packages/deskdroid-adpk.xml"
}
inputs_software() { cat "$HERE"/software/*.* "$HERE"/software/qml/* "$HERE"/steamassistant/qml/* "$HERE"/kwin-nativedesk/qthost_entry.cpp; }
# Milou's QML module (org.kde.milou): KWin's Overview searches with it, and
# without it the Overview doesn't load. Not its search applet.
build_milou() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/milou-$PLASMA_VERSION.tar.xz" "milou-$PLASMA_VERSION.tar.xz")"
  sed -i 's/^add_subdirectory(plasmoid)$/# add_subdirectory(plasmoid)/' "$s/CMakeLists.txt"
  kde_cmake "$s"
  test -e "$PREFIX/qml/org/kde/milou/qmldir" || test -e "$PREFIX/lib/qml/org/kde/milou/qmldir"
}
# Union (Plasma 6.8's style engine): Application Style lists its styles, so
# plasma-workspace needs the library. Just the library: its styles' CSS input
# needs a Rust CSS parser, and nothing here draws with it yet.
build_union() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/union-$PLASMA_VERSION.tar.xz" "union-$PLASMA_VERSION.tar.xz")"
  kde_cmake "$s" -DBUILD_TOOLS=OFF -DBUILD_WITH_KDEFRAMEWORKS=OFF -DBUILD_INPUT_CSS=OFF -DBUILD_INPUT_PLASMASVG=OFF \
    -DBUILD_OUTPUT_QTQUICK=OFF -DBUILD_OUTPUT_QTWIDGETS=OFF
  test -e "$PREFIX/lib/cmake/Union/UnionConfig.cmake"
}
# Appearance & Style: plasma-workspace's Colors, Icons, Plasma Style,
# Application Style, Fonts, Cursors, Wallpaper, System Sounds and Global Theme pages,
# and System › Autostart (workspacekcms/).
build_kcms_workspace() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-workspace-$PLASMA_VERSION.tar.xz" "plasma-workspace-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  python3 "$HERE/workspacekcms/patch.py" "$s"
  # No kded: Global Theme's day/night switcher (6.6) is a kded module.
  sed -i 's/^add_subdirectory(kded)$/# add_subdirectory(kded)/' "$s/kcms/lookandfeel/CMakeLists.txt"
  cp "$HERE/workspacekcms/fonts.cmake" "$s/kcms/fonts/CMakeLists.txt"
  cp "$HERE/workspacekcms/cursortheme.cmake" "$s/kcms/cursortheme/CMakeLists.txt"
  # Colors › Edit Scheme starts kcolorschemeeditor: an app here, as a
  # library QtHost starts (bin/kcolorschemeeditor, apps/as-library.py).
  local e="$s/kcms/colors/editor/CMakeLists.txt"
  perl -0pi -e 's/add_executable\(kcolorschemeeditor \$\{scheme_editor_SRCS\}\)/add_executable(kcolorschemeeditor)\ntarget_sources(kcolorschemeeditor PRIVATE \${scheme_editor_SRCS})/ or die "editor exe"; s/install\(TARGETS kcolorschemeeditor DESTINATION \$\{KDE_INSTALL_TARGETS_DEFAULT_ARGS\}\)/install(TARGETS kcolorschemeeditor \${KDE_INSTALL_TARGETS_DEFAULT_ARGS})/ or die "editor install"' "$e"
  python3 "$HERE/apps/as-library.py" "$s" kcms/colors/editor/CMakeLists.txt kcolorschemeeditor kcms/colors/editor/kcolorschemeeditor.cpp
  rm -rf "$s/_kcms" && cp -r "$HERE/workspacekcms" "$s/_kcms"
  KEEP_GOING=1 kde_cmake "$s/_kcms" -DWORKSPACE_SRC="$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  # No kcminit here (it applies the style at login on Linux).
  rm -f "$PREFIX/plugins/plasma/kcminit/kcm_style_init.so"
  for k in colors icons desktoptheme style fonts lookandfeel cursortheme wallpaper soundtheme autostart; do
    find "$PREFIX/plugins/plasma/kcms/systemsettings" -name "*kcm_$k.so" | grep -q .
  done
  # Breeze and Breeze Dark (global themes, plasmashell's) use the Breeze
  # Light and Breeze Dark Plasma styles, as plain Breeze isn't offered.
  local l="$PREFIX/share/plasma/look-and-feel"
  perl -0pi -e 's/\[plasmarc\]\[Theme\]\nname=default\n/[plasmarc][Theme]\nname=breeze-light\n/' "$l/org.kde.breeze.desktop/contents/defaults"
  perl -0pi -e 's/\[plasmarc\]\[Theme\]\nname=default\n/[plasmarc][Theme]\nname=breeze-dark\n/' "$l/org.kde.breezedark.desktop/contents/defaults"
  ! grep -q "^name=default" "$l"/*/contents/defaults
  test -e "$PREFIX/lib/libkcolorschemeeditor.so"
  rm -f "$PREFIX/bin/kcolorschemeeditor" # an earlier build's program
}
# Again after plasmashell, whose look-and-feel packages it edits.
inputs_kcms_workspace() { cat "$HERE"/workspacekcms/*.* "$HERE"/apps/as-library.py "$HERE"/kwin-nativedesk/qthost_entry.cpp; cat "$STAMPS/plasmashell" 2>/dev/null || true; }
# Apps & Windows: KWin's pages (kwinkcms/), built against the installed KWin.
build_kcms_kwin() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/kwin-$PLASMA_VERSION.tar.xz" "kwin-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  rm -rf "$s/_kcms" && cp -r "$HERE/kwinkcms" "$s/_kcms"
  KEEP_GOING=1 kde_cmake "$s/_kcms" -DKWIN_SRC="$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -I$HERE/x11-stubs"
  for k in kcm_kwindecoration kcm_kwinrules kcm_kwin_effects kcm_kwin_virtualdesktops kcm_animations; do
    find "$PREFIX/plugins/plasma/kcms/systemsettings" -name "*$k.so" | grep -q .
  done
  for k in kcm_kwinoptions kcm_kwintabbox; do
    find "$PREFIX/plugins/plasma/kcms/systemsettings_qwidgets" -name "*$k.so" | grep -q .
  done
}
inputs_kcms_kwin() { cat "$HERE"/kwinkcms/*; }
# Workspace › General Behavior and the Quick Settings start page:
# The Global Theme's splash screen while the desktop starts (ksplash/):
# plasma-workspace's ksplashqml as a library (bin/ksplashqml).
build_ksplash() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-workspace-$PLASMA_VERSION.tar.xz" "plasma-workspace-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  python3 "$HERE/ksplash/patch.py" "$s"
  perl -0pi -e 's/add_executable\(ksplashqml \$\{ksplashqml_SRCS\}\)/add_executable(ksplashqml)\ntarget_sources(ksplashqml PRIVATE \${ksplashqml_SRCS})/ or die "ksplashqml exe"' "$s/ksplash/ksplashqml/CMakeLists.txt"
  python3 "$HERE/apps/as-library.py" "$s" ksplash/ksplashqml/CMakeLists.txt ksplashqml ksplash/ksplashqml/main.cpp
  rm -rf "$s/_ksplash" && cp -r "$HERE/ksplash" "$s/_ksplash"
  kde_cmake "$s/_ksplash" -DWORKSPACE_SRC="$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libksplashqml.so"
}
inputs_ksplash() { cat "$HERE"/ksplash/* "$HERE"/apps/as-library.py "$HERE"/kwin-nativedesk/qthost_entry.cpp; }
# plasma-desktop's pages (desktopkcms/).
build_kcms_desktop() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-desktop-$PLASMA_VERSION.tar.xz" "plasma-desktop-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  python3 "$HERE/desktopkcms/patch.py" "$s"
  rm -rf "$s/_kcms" && cp -r "$HERE/desktopkcms" "$s/_kcms"
  KEEP_GOING=1 kde_cmake "$s/_kcms" -DDESKTOP_SRC="$s"
  for k in kcm_workspace kcm_landingpage kcm_splashscreen kcm_keys kcm_access; do
    find "$PREFIX/plugins/plasma/kcms/systemsettings" -name "*$k.so" | grep -q .
  done
}
inputs_kcms_desktop() { cat "$HERE"/desktopkcms/*; }
# TagLib: audio files' tags and cover art, for kio-extras' audio thumbnails
# (album art on music files in Dolphin). The release tarball has utfcpp.
build_taglib() {
  local s; s="$(unpack https://github.com/taglib/taglib/releases/download/v2.1.1/taglib-2.1.1.tar.gz taglib-2.1.1.tar.gz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DBUILD_TESTING=OFF -DBUILD_EXAMPLES=OFF -DBUILD_BINDINGS=OFF -DWITH_ZLIB=ON
  test -e "$PREFIX/lib/libtag.so"
}
# Thumbnails (Dolphin, the wallpaper picker): kio-extras' thumbnail worker
# and its thumbnailers only; the rest of kio-extras isn't needed. With TagLib,
# music files show their cover art (audiothumbnail).
build_kio_extras() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/kio-extras-$GEAR_VERSION.tar.xz" "kio-extras-$GEAR_VERSION.tar.xz")"
  # Only the thumbnail worker and its thumbnailers (Gear 26.08: DNSSD and QCoro are only asked for by
  # the workers left out here).
  perl -0pi -e 's/^if\(BUILD_KCMS\)\n.*?(?=^configure_file \(config-runtime\.h\.cmake)/add_subdirectory(thumbnail)\n\n/ms or die "subdirs"' "$s/CMakeLists.txt"
  # The worker draws offscreen, a Qt platform this build leaves out on
  # Android: it keeps the app's Wayland one (it makes no windows).
  perl -0pi -e 's/^(    qputenv\("QT_QPA_PLATFORM", "offscreen"\);)$/#ifndef Q_OS_ANDROID\n$1\n#endif/m or die "offscreen"' "$s/thumbnail/thumbnail.cpp"
  # Thumbnailers are asked for by ID (imagethumbnail...); without one in
  # their metadata, KDE takes the file name, which on Android is the APK's
  # flat libplugins_kf6_thumbcreator_<name>. Each gets its ID written in.
  python3 - "$s/thumbnail" <<'PY'
import json, pathlib, sys
for f in pathlib.Path(sys.argv[1]).glob("*thumbnail.json"):
    if f.name == "thumbnail.json":
        continue
    d = json.loads(f.read_text())
    d.setdefault("KPlugin", {})["Id"] = f.stem
    f.write_text(json.dumps(d, indent=4) + "\n")
PY
  grep -q '"Id": "imagethumbnail"' "$s/thumbnail/imagethumbnail.json"
  # Comic books need KArchive's 7-Zip, built without here.
  perl -0pi -e 's/^kcoreaddons_add_plugin\(comicbookthumbnail\n.*?^target_link_libraries\(comicbookthumbnail\n.*?\)\n//ms or die "comic"' "$s/thumbnail/CMakeLists.txt"
  unandroid "$s"
  # Qt5Compat.GraphicalEffects is in the prefix, but ECM looks for QML modules
  # by running the target's qml tool, which can't run here.
  sed -i 's/^ecm_find_qmlmodule(Qt5Compat.GraphicalEffects REQUIRED)$//' "$s/CMakeLists.txt"
  KEEP_GOING=1 kde_cmake "$s" -DWITHOUT_X11=ON -DBUILD_DOC=OFF -DUSE_DBUS=ON -DBUILD_ACTIVITIES=OFF
  test -e "$PREFIX/plugins/kf6/kio/thumbnail.so"
  test -e "$PREFIX/plugins/kf6/thumbcreator/imagethumbnail.so"
  test -e "$PREFIX/plugins/kf6/thumbcreator/audiothumbnail.so"
}
inputs_kio_extras() { declare -f build_taglib; }
# Video thumbnails in Dolphin (ffmpegthumbs), on the desktop's own FFmpeg
# (static, linked in, as in Qt's FFmpeg plugin).
build_ffmpegthumbs() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/ffmpegthumbs-$GEAR_VERSION.tar.xz" "ffmpegthumbs-$GEAR_VERSION.tar.xz")"
  # Asked for by ID, like kio-extras' thumbnailers (see build_kio_extras).
  python3 - "$s/ffmpegthumbs.json" <<'PY'
import json, pathlib, sys
f = pathlib.Path(sys.argv[1]); d = json.loads(f.read_text())
d.setdefault("KPlugin", {})["Id"] = "ffmpegthumbs"
f.write_text(json.dumps(d, indent=4) + "\n")
PY
  # FFmpeg's static libraries need what they use after them: libavcodec's
  # Opus decoder uses libswresample, and all of them libavutil, zlib and libm.
  echo "target_link_libraries(ffmpegthumbs $PREFIX/ffmpeg/lib/libswresample.a $PREFIX/ffmpeg/lib/libavutil.a z m)" >> "$s/CMakeLists.txt"
  unandroid "$s"
  # FindFFmpeg falls back to find_path/find_library: FFmpeg's own prefix first.
  kde_cmake "$s" -DCMAKE_PREFIX_PATH="$PREFIX/ffmpeg;$PREFIX"
  test -e "$PREFIX/plugins/kf6/thumbcreator/ffmpegthumbs.so"
}
inputs_ffmpegthumbs() { declare -f build_ffmpeg; }
# KWrite: KDE's text editor, from Kate's sources without Kate and its
# plugins. KSyntaxHighlighting builds its indexer for the host itself.
build_syntax_highlighting() {
  local s; s="$(kf_src syntax-highlighting)"
  # The host's rcc compresses with zstd, which this Qt can't read.
  sed -i 's|COMMAND Qt6::rcc --name syntax_data|COMMAND Qt6::rcc --no-zstd --name syntax_data|' "$s/data/CMakeLists.txt"
  grep -q -- "--no-zstd" "$s/data/CMakeLists.txt"
  unandroid "$s"; kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON
}
build_ktexteditor() { kf ktexteditor -DENABLE_KAUTH=OFF; }
build_kwrite() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/kate-$GEAR_VERSION.tar.xz" "kate-$GEAR_VERSION.tar.xz")"
  sed -i 's|^add_executable(kwrite main.cpp data/kwrite.qrc)|add_executable(kwrite)\ntarget_sources(kwrite PRIVATE main.cpp data/kwrite.qrc)|' "$s/apps/kwrite/CMakeLists.txt"
  python3 "$HERE/apps/as-library.py" "$s" apps/kwrite/CMakeLists.txt kwrite apps/kwrite/main.cpp
  # Kate too (for the app store), without its plugins: same library, tabs,
  # sessions and split views. Its target is kate-bin, named kate.
  perl -0pi -e 's/^add_executable\(kate-bin\n/add_executable(kate-bin)\ntarget_sources(kate-bin PRIVATE\n/m or die "kate-bin"' "$s/apps/kate/CMakeLists.txt"
  python3 "$HERE/apps/as-library.py" "$s" apps/kate/CMakeLists.txt kate-bin apps/kate/main.cpp
  # Wayland only: no X11 startup handling (it wants Qt's private X11 header).
  grep -rl --include=main.cpp '^#define HAVE_X11 __has_include(<KX11Extras>)' "$s/apps" | xargs -r sed -i 's/^#define HAVE_X11 __has_include(<KX11Extras>)$/#define HAVE_X11 0/'
  ! grep -rq --include=main.cpp '^#define HAVE_X11 __has_include' "$s/apps"
  unandroid "$s"
  KEEP_GOING=1 kde_cmake "$s" -DBUILD_addons=OFF -DBUILD_doc=OFF -DENABLE_PCH=OFF -DUSE_DBUS=ON \
    -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libkwrite.so"
  test -e "$PREFIX/lib/libkate.so"
}
inputs_kwrite() { inputs_dolphin; }
# Gwenview: KDE's image viewer, with the image libraries it reads
# through (JPEG, PNG, and Exiv2 for metadata).
build_libjpeg_turbo() {
  local s; s="$(unpack https://github.com/libjpeg-turbo/libjpeg-turbo/releases/download/3.1.0/libjpeg-turbo-3.1.0.tar.gz libjpeg-turbo-3.1.0.tar.gz)"
  cmake_cross "$s" -DENABLE_STATIC=OFF -DWITH_TURBOJPEG=OFF
}
build_libpng() {
  local s; s="$(unpack https://github.com/pnggroup/libpng/archive/refs/tags/v1.6.47.tar.gz libpng-1.6.47.tar.gz)"
  cmake_cross "$s" -DPNG_STATIC=OFF -DPNG_TESTS=OFF -DPNG_TOOLS=OFF -DPNG_FRAMEWORK=OFF
}
build_exiv2() {
  local s; s="$(unpack https://github.com/Exiv2/exiv2/archive/refs/tags/v0.28.3.tar.gz exiv2-0.28.3.tar.gz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DEXIV2_ENABLE_INIH=OFF -DEXIV2_ENABLE_BROTLI=OFF -DEXIV2_ENABLE_NLS=OFF \
    -DEXIV2_ENABLE_WEBREADY=OFF -DEXIV2_ENABLE_XMP=ON -DEXIV2_BUILD_EXIV2_COMMAND=OFF -DEXIV2_BUILD_SAMPLES=OFF \
    -DEXIV2_BUILD_UNIT_TESTS=OFF -DEXIV2_BUILD_DOC=OFF -DEXIV2_ENABLE_LENSDATA=ON
}
build_gwenview() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/gwenview-$GEAR_VERSION.tar.xz" "gwenview-$GEAR_VERSION.tar.xz")"
  sed -i 's|^add_executable(gwenview ${gwenview_SRCS})|add_executable(gwenview)\ntarget_sources(gwenview PRIVATE ${gwenview_SRCS})|' "$s/app/CMakeLists.txt"
  python3 "$HERE/apps/as-library.py" "$s" app/CMakeLists.txt gwenview app/main.cpp
  unandroid "$s"
  # Qt5Compat.GraphicalEffects is in the prefix, but ECM looks for QML modules
  # by running the target's qml tool, which can't run here.
  sed -i 's/^ecm_find_qmlmodule(Qt5Compat.GraphicalEffects REQUIRED)$//' "$s/CMakeLists.txt"
  KEEP_GOING=1 kde_cmake "$s" -DWITHOUT_X11=ON -DGWENVIEW_IMAGEANNOTATOR=OFF -DGWENVIEW_NO_WAYLAND_GESTURES=ON \
    -DGWENVIEW_SEMANTICINFO_BACKEND=None -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libgwenview.so"
}
inputs_gwenview() { inputs_dolphin; }
# KCalc: KDE's calculator, on GMP, MPFR and MPC for its arbitrary precision.
build_gmp() {
  local s; s="$(unpack https://ftp.gnu.org/gnu/gmp/gmp-6.3.0.tar.xz gmp-6.3.0.tar.xz)"
  autotools_cross "$s" --disable-static --enable-shared --enable-cxx=no
}
build_mpfr() {
  local s; s="$(unpack https://ftp.gnu.org/gnu/mpfr/mpfr-4.2.2.tar.xz mpfr-4.2.2.tar.xz)"
  autotools_cross "$s" --disable-static --enable-shared --with-gmp="$PREFIX"
}
build_mpc() {
  local s; s="$(unpack https://ftp.gnu.org/gnu/mpc/mpc-1.3.1.tar.gz mpc-1.3.1.tar.gz)"
  autotools_cross "$s" --disable-static --enable-shared --with-gmp="$PREFIX" --with-mpfr="$PREFIX"
}
build_kcalc() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/kcalc-$GEAR_VERSION.tar.xz" "kcalc-$GEAR_VERSION.tar.xz")"
  python3 "$HERE/apps/as-library.py" "$s" CMakeLists.txt kcalc kcalc.cpp
  unandroid "$s"
  KEEP_GOING=1 kde_cmake "$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libkcalc.so"
}
inputs_kcalc() { inputs_dolphin; }
# Konsole: KDE's terminal, on KPty and KNotifyConfig. Its right-to-left text
# uses ICU's C API (ubidi, ushape), whose tables are compiled in: only ICU's
# libraries are built, its data left out (libicudata is the stub).
build_icu() {
  local s; s="$(unpack https://github.com/unicode-org/icu/releases/download/release-76-1/icu4c-76_1-src.tgz icu4c-76_1-src.tgz)"
  mkdir -p "$s/_host" "$s/_android"
  # The data tools run on the build machine, from a host build.
  (cd "$s/_host" && ../source/runConfigureICU Linux --disable-tests --disable-samples --disable-extras && make -j"$JOBS")
  (cd "$s/_android" && CC="$CC" CXX="$CXX" AR="$BIN/llvm-ar" RANLIB="$BIN/llvm-ranlib" \
    CXXFLAGS="-O2 -fPIC" LDFLAGS="-lc++_shared" \
    ../source/configure --host=$TRIPLE --prefix="$PREFIX" --libdir="$PREFIX/lib" --with-cross-build="$s/_host" \
      --with-data-packaging=archive --disable-tests --disable-samples --disable-extras --disable-tools --disable-icuio \
      --disable-layoutex --enable-shared --disable-static)
  # Only the libraries: the data build wants an ICU data list the host
  # tools would make, and no data is shipped. stubdata is the empty libicudata.
  mkdir -p "$s/_android/lib" "$s/_android/bin" # made by the top-level make, skipped here
  for d in stubdata common i18n; do make -C "$s/_android/$d" -j"$JOBS" || return 1; make -C "$s/_android/$d" install || return 1; done
  test -e "$PREFIX/lib/libicuuc.so"
}
build_kpty() {
  local s; s="$(kf_src kpty)"
  # Bionic's utmp.h has no updwtmp or getutline, and Android keeps no login
  # records: KPty's login() and logout() do nothing here.
  perl -0pi -e 's/(\nvoid KPty::(?:login\(const char \*user, const char \*remotehost\)|logout\(\))\n\{\n)(.*?)(\n\}\n)/$1#ifndef __ANDROID__ \/\/ no utmp on Android\n$2\n#endif$3/sg; $n = () = /no utmp on Android/g; die "kpty utmp" unless $n == 2' "$s/src/kpty.cpp"
  unandroid "$s"; kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON -DCMAKE_DISABLE_FIND_PACKAGE_UTEMPTER=ON
}
build_knotifyconfig() { kf knotifyconfig; }
build_konsole() {
  local s; s="$(unpack "https://download.kde.org/stable/release-service/$GEAR_VERSION/src/konsole-$GEAR_VERSION.tar.xz" "konsole-$GEAR_VERSION.tar.xz")"
  sed -i 's|^add_executable(konsole ${konsole_SRCS} ${ICONS_SOURCES})|add_executable(konsole)\ntarget_sources(konsole PRIVATE ${konsole_SRCS} ${ICONS_SOURCES})|' "$s/src/CMakeLists.txt"
  python3 "$HERE/apps/as-library.py" "$s" src/CMakeLists.txt konsole src/main.cpp
  # Android's shell, when $SHELL isn't set.
  sed -i 's|QStringLiteral("/bin/sh")};|QStringLiteral("/system/bin/sh")};|' "$s/src/session/Session.cpp"
  grep -q '"/system/bin/sh"' "$s/src/session/Session.cpp"
  unandroid "$s"
  KEEP_GOING=1 kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON -DENABLE_PLUGIN_SSHMANAGER=OFF -DWITH_LIBSSH=OFF -DENABLE_PLUGIN_QUICKCOMMANDS=OFF \
    -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__"
  test -e "$PREFIX/lib/libkonsole.so"
}
inputs_konsole() { inputs_dolphin; }
inputs_dolphin() { cat "$HERE"/apps/as-library.py "$HERE"/kwin-nativedesk/qthost_entry.cpp; }

# ---- GTK 3 (for Floorp, stage 6) ----------------------------------------------
# GNOME's toolkit for Android: GLib, Cairo, Pango and GTK 3 with only its
# Wayland backend, shown on KWin like the KDE apps.

build_pcre2() {
  local s; s="$(unpack https://github.com/PCRE2Project/pcre2/releases/download/pcre2-10.45/pcre2-10.45.tar.bz2 pcre2-10.45.tar.bz2)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DPCRE2_BUILD_PCRE2GREP=OFF -DPCRE2_BUILD_TESTS=OFF -DPCRE2_SUPPORT_JIT=ON
}
# GLib's build tools (glib-compile-resources, -schemas, glib-mkenums...) for
# the build machine first, then GLib for Android.
build_glib() {
  local s; s="$(unpack https://download.gnome.org/sources/glib/2.84/glib-2.84.1.tar.xz glib-2.84.1.tar.xz)"
  # g_file_query_exists() asks faccessat() with AT_EACCESS | AT_SYMLINK_NOFOLLOW,
  # flags Android's libc refuses (EINVAL), so every file looked missing: GIMP
  # found no theme, icons or config folder and aborted. lstat() answers the same
  # question (a broken link exists too).
  python3 - "$s/gio/glocalfile.c" <<'EOF'
import sys
p = sys.argv[1]; s = open(p).read()
old = "  return faccessat (0, local->filename, F_OK, AT_EACCESS | AT_SYMLINK_NOFOLLOW) == 0;"
new = """#ifdef __ANDROID__
  struct stat st; /* DeskDroid: bionic's faccessat() takes no flags */
  return lstat (local->filename, &st) == 0;
#else
""" + old + "\n#endif"
assert s.count(old) == 1, "glocalfile.c: faccessat call not found"
open(p, "w").write(s.replace(old, new))
EOF
  local opts=(-Dtests=false -Dintrospection=disabled -Dman-pages=disabled -Ddocumentation=false -Dsysprof=disabled
    -Dselinux=disabled -Dxattr=false -Dlibmount=disabled -Dnls=disabled -Dlibelf=disabled -Dglib_debug=disabled)
  # Static, so the tools don't pick up the runner's older GLib when they run.
  meson setup "$s/_host" "$s" --prefix="$HOSTPREFIX" --libdir=lib --buildtype=release -Ddefault_library=static "${opts[@]}"
  ninja -C "$s/_host" install
  "$HOSTPREFIX/bin/glib-compile-resources" --help >/dev/null
  # GNU gettext's libintl (build_libintl), found with its header's folder (meson checks with the C++ compiler too). Without
  # it GLib builds its own stand-in, installed over it as libintl.so with other
  # symbols, and KDE's i18n no longer loads (KWin died at start in build 210).
  build_libintl # gettext's again, in case an earlier GLib build replaced it
  meson_cross "$s" "${opts[@]}" -Dc_args="-ffile-prefix-map=$WORK=. -I$PREFIX/include" -Dcpp_args="-ffile-prefix-map=$WORK=. -I$PREFIX/include"
  grep -i -E "intl|ngettext|Checking for function|Library .* found|Header" "$s/_android/meson-logs/meson-log.txt" | grep -i -E "intl|ngettext" | tail -38 >&2 || true
  test -e "$PREFIX/lib/libgio-2.0.so" && test -x "$HOSTPREFIX/bin/glib-compile-resources"
  "$BIN/llvm-nm" -D "$PREFIX/lib/libintl.so" | grep -q " libintl_bind_textdomain_codeset"
}
build_pixman() {
  local s; s="$(unpack https://cairographics.org/releases/pixman-0.46.0.tar.gz pixman-0.46.0.tar.gz)"
  meson_cross "$s" -Dtests=disabled -Ddemos=disabled -Dgtk=disabled -Dlibpng=disabled
}
build_fribidi() {
  local s; s="$(unpack https://github.com/fribidi/fribidi/releases/download/v1.0.16/fribidi-1.0.16.tar.xz fribidi-1.0.16.tar.xz)"
  meson_cross "$s" -Ddocs=false -Dtests=false -Dbin=false
}
build_harfbuzz() {
  local s; s="$(unpack https://github.com/harfbuzz/harfbuzz/releases/download/11.2.1/harfbuzz-11.2.1.tar.xz harfbuzz-11.2.1.tar.xz)"
  meson_cross "$s" -Dglib=enabled -Dgobject=enabled -Dfreetype=enabled -Dcairo=disabled -Dicu=disabled \
    -Dtests=disabled -Ddocs=disabled -Dintrospection=disabled -Dutilities=disabled -Dbenchmark=disabled
}
build_cairo() {
  local s; s="$(unpack https://cairographics.org/releases/cairo-1.18.4.tar.xz cairo-1.18.4.tar.xz)"
  meson_cross "$s" -Dxlib=disabled -Dxcb=disabled -Dquartz=disabled -Dtee=disabled -Dpng=enabled \
    -Dfreetype=enabled -Dfontconfig=enabled -Dglib=enabled -Dtests=disabled -Dgtk_doc=false \
    -Dspectre=disabled -Dsymbol-lookup=disabled -Dlzo=disabled
  test -e "$PREFIX/lib/pkgconfig/cairo-gobject.pc"
}
build_pango() {
  : against GNU libintl, 2 # (rebuilt when GLib stopped bringing its own)
  local s; s="$(unpack https://download.gnome.org/sources/pango/1.56/pango-1.56.3.tar.xz pango-1.56.3.tar.xz)"
  meson_cross "$s" -Dintrospection=disabled -Dbuild-testsuite=false -Dbuild-examples=false -Dxft=disabled \
    -Dfontconfig=enabled -Dfreetype=enabled -Dcairo=enabled -Dlibthai=disabled -Dsysprof=disabled -Ddocumentation=false
  test -e "$PREFIX/lib/pkgconfig/pangoft2.pc"
}
build_gdk_pixbuf() {
  : against GNU libintl, 2 # (rebuilt when GLib stopped bringing its own)
  gimp_pc # libpng's pkg-config file asks for zlib's
  local s; s="$(unpack https://download.gnome.org/sources/gdk-pixbuf/2.42/gdk-pixbuf-2.42.12.tar.xz gdk-pixbuf-2.42.12.tar.xz)"
  meson_cross "$s" -Dpng=enabled -Djpeg=enabled -Dtiff=disabled -Dothers=disabled -Dbuiltin_loaders=png,jpeg \
    -Dintrospection=disabled -Dman=false -Dgtk_doc=false -Dtests=false -Dinstalled_tests=false
}
# ATK only (GTK 3 needs it; the D-Bus accessibility bus is for X11).
build_atk() {
  : against GNU libintl, 2 # (rebuilt when GLib stopped bringing its own)
  local s; s="$(unpack https://download.gnome.org/sources/at-spi2-core/2.56/at-spi2-core-2.56.0.tar.xz at-spi2-core-2.56.0.tar.xz)"
  # libxml2 is for the accessibility bus's tools, not ATK.
  sed -i "s/^libxml_dep = dependency('libxml-2.0', version: libxml_req_version)$/libxml_dep = dependency('libxml-2.0', version: libxml_req_version, required: not get_option('atk_only'))/" "$s/meson.build"
  grep -q "required: not get_option('atk_only'))" "$s/meson.build"
  meson_cross "$s" -Datk_only=true -Dintrospection=disabled -Ddocs=false -Dx11=disabled
  test -e "$PREFIX/lib/pkgconfig/atk.pc"
}
# GTK's resources need gdk-pixbuf-pixdata on the build machine (CI installs it).
build_gtk3() {
  : against GNU libintl, 2 # (rebuilt when GLib stopped bringing its own)
  command -v gdk-pixbuf-pixdata >/dev/null
  local s; s="$(unpack https://download.gnome.org/sources/gtk/3.24/gtk-3.24.49.tar.xz gtk-3.24.49.tar.xz)"
  # No shm_open in Android's libc: Wayland buffers use memfd_create, which
  # GTK tries first; its shm_open fallback just fails.
  sed -i 's|^#include <linux/memfd.h>$|&\n#ifdef __ANDROID__\n#define shm_open(n, f, m) (errno = ENOSYS, -1)\n#define shm_unlink(n) 0\n#endif|' "$s/gdk/wayland/gdkdisplay-wayland.c"
  grep -q 'define shm_open' "$s/gdk/wayland/gdkdisplay-wayland.c"
  # The Wayland input method is built in (backend): its loadable module
  # wasn't found on the phone, so GTK apps (Etherium) typed only with keys
  # and never heard the phone keyboard's words (swipe typing, corrections).
  # Keep going past errors while the port is new, so one run shows them all.
  NINJA_KEEP_GOING=1 meson_cross "$s" -Dx11_backend=false -Dwayland_backend=true -Dbroadway_backend=false -Dwin32_backend=false \
    -Dquartz_backend=false -Dprint_backends=file -Dcolord=no -Dintrospection=false -Ddemos=false \
    -Dexamples=false -Dtests=false -Dinstalled_tests=false -Dgtk_doc=false -Dman=false \
    -Dbuiltin_immodules=backend
  test -e "$PREFIX/lib/libgtk-3.so" && test -e "$PREFIX/lib/pkgconfig/gtk+-wayland-3.0.pc"
}

# ---- GIMP (for the app store) -------------------------------------------------
# GIMP 3 and what it needs on top of the GTK stack: GEGL and babl (its image
# engine), libmypaint (brushes), librsvg (icons), Poppler (PDF import),
# AppStream (its extensions' metadata) and GObject Introspection's library
# (Script-Fu). Packaged for the store by native/nativedesk/build.sh.

# pkg-config files for libraries without one: the NDK's zlib (exiv2.pc
# asks for it) and libpng's unversioned name (its CMake build installs
# libpng16.pc only).
gimp_pc() {
  mkdir -p "$PREFIX/lib/pkgconfig"
  [ -e "$PREFIX/lib/pkgconfig/zlib.pc" ] || printf 'Name: zlib\nDescription: zlib (the NDK'"'"'s)\nVersion: 1.3.0\nLibs: -lz\nCflags:\n' \
    > "$PREFIX/lib/pkgconfig/zlib.pc"
  [ -e "$PREFIX/lib/pkgconfig/libpng.pc" ] || ln -s libpng16.pc "$PREFIX/lib/pkgconfig/libpng.pc"
}
build_xz() {
  local s; s="$(unpack https://github.com/tukaani-project/xz/releases/download/v5.8.1/xz-5.8.1.tar.xz xz-5.8.1.tar.xz)"
  autotools_cross "$s" --disable-static --disable-xz --disable-xzdec --disable-lzmadec --disable-lzmainfo \
    --disable-lzma-links --disable-scripts --disable-doc --disable-nls
  test -e "$PREFIX/lib/liblzma.so"
}
# bzip2 (GIMP's compressed-file plug-in): a static library, as its own
# build makes only versioned shared ones.
build_bzip2() {
  local s; s="$(unpack https://sourceware.org/pub/bzip2/bzip2-1.0.8.tar.gz bzip2-1.0.8.tar.gz)"
  make -C "$s" libbz2.a CC="$CC" AR="$BIN/llvm-ar" RANLIB="$BIN/llvm-ranlib" CFLAGS="-O2 -fPIC -D_FILE_OFFSET_BITS=64"
  install -m 644 "$s/libbz2.a" "$PREFIX/lib/" && install -m 644 "$s/bzlib.h" "$PREFIX/include/"
}
build_libtiff() {
  local s; s="$(unpack https://download.osgeo.org/libtiff/tiff-4.7.0.tar.xz tiff-4.7.0.tar.xz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -Dtiff-tools=OFF -Dtiff-tests=OFF -Dtiff-contrib=OFF -Dtiff-docs=OFF \
    -Dwebp=OFF -Dzstd=OFF -Djbig=OFF -Dlerc=OFF -Dlibdeflate=OFF -Dlzma=ON -Djpeg=ON -Dzlib=ON
  test -e "$PREFIX/lib/pkgconfig/libtiff-4.pc"
}
build_libxml2() {
  local s; s="$(unpack https://download.gnome.org/sources/libxml2/2.13/libxml2-2.13.8.tar.xz libxml2-2.13.8.tar.xz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DLIBXML2_WITH_PYTHON=OFF -DLIBXML2_WITH_LZMA=OFF -DLIBXML2_WITH_ICU=OFF \
    -DLIBXML2_WITH_TESTS=OFF -DLIBXML2_WITH_PROGRAMS=OFF -DLIBXML2_WITH_ICONV=ON
  test -e "$PREFIX/lib/pkgconfig/libxml-2.0.pc"
}
build_json_glib() {
  local s; s="$(unpack https://download.gnome.org/sources/json-glib/1.10/json-glib-1.10.6.tar.xz json-glib-1.10.6.tar.xz)"
  meson_cross "$s" -Dintrospection=disabled -Ddocumentation=disabled -Dman=false -Dtests=false -Dconformance=false \
    -Dnls=disabled -Dinstalled_tests=false
  test -e "$PREFIX/lib/pkgconfig/json-glib-1.0.pc"
}
build_babl() {
  local s; s="$(unpack https://download.gimp.org/babl/0.1/babl-0.1.124.tar.xz babl-0.1.124.tar.xz)"
  meson_cross "$s" -Denable-gir=false -Dwith-docs=false -Denable-vapi=false -Dgi-docgen=disabled -Dwith-lcms=enabled \
    -Drelocatable=disabled
  test -e "$PREFIX/lib/pkgconfig/babl-0.1.pc"
}
build_gegl() {
  local s; s="$(unpack https://download.gimp.org/gegl/0.4/gegl-0.4.70.tar.xz gegl-0.4.70.tar.xz)"
  # Only what GIMP uses: everything optional off, then Cairo, Pango, LCMS,
  # gdk-pixbuf and libtiff back on.
  gimp_pc
  NINJA_KEEP_GOING=1 meson_cross "$s" -Dauto_features=disabled -Ddocs=false -Dgtk-doc=false -Dworkshop=false \
    -Dintrospection=false -Dvapigen=disabled -Dgi-docgen=disabled -Drelocatable-bundle=no \
    -Dcairo=enabled -Dpango=enabled -Dpangocairo=enabled -Dlcms=enabled -Dgdk-pixbuf=enabled -Dlibtiff=enabled
  test -e "$PREFIX/lib/pkgconfig/gegl-0.4.pc"
}
build_gexiv2() {
  local s; s="$(unpack https://download.gnome.org/sources/gexiv2/0.14/gexiv2-0.14.6.tar.xz gexiv2-0.14.6.tar.xz)"
  gimp_pc
  meson_cross "$s" -Dintrospection=false -Dvapi=false -Dtools=false -Dpython3=false -Dtests=false -Dgtk_doc=false
  test -e "$PREFIX/lib/pkgconfig/gexiv2.pc"
}
build_json_c() {
  local s; s="$(unpack https://s3.amazonaws.com/json-c_releases/releases/json-c-0.18.tar.gz json-c-0.18.tar.gz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DBUILD_STATIC_LIBS=OFF -DBUILD_TESTING=OFF -DBUILD_APPS=OFF -DDISABLE_EXTRA_LIBS=ON
  test -e "$PREFIX/lib/pkgconfig/json-c.pc"
}
build_libmypaint() {
  local s; s="$(unpack https://github.com/mypaint/libmypaint/releases/download/v1.6.1/libmypaint-1.6.1.tar.xz libmypaint-1.6.1.tar.xz)"
  autotools_cross "$s" --disable-static --disable-introspection --disable-gegl --disable-i18n --disable-docs \
    --disable-openmp --with-glib
  test -e "$PREFIX/lib/pkgconfig/libmypaint.pc"
}
build_mypaint_brushes() {
  local s; s="$(unpack https://github.com/mypaint/mypaint-brushes/releases/download/v2.0.2/mypaint-brushes-2.0.2.tar.xz mypaint-brushes-2.0.2.tar.xz)"
  autotools_cross "$s"
  test -e "$PREFIX/share/pkgconfig/mypaint-brushes-2.0.pc"
}
# librsvg's last C version (Rust from 2.41 on): GIMP needs 2.40.6 or later.
build_libcroco() {
  local s; s="$(unpack https://download.gnome.org/sources/libcroco/0.6/libcroco-0.6.13.tar.xz libcroco-0.6.13.tar.xz)"
  autotools_cross "$s" --disable-static --disable-gtk-doc
  test -e "$PREFIX/lib/pkgconfig/libcroco-0.6.pc"
}
build_librsvg() {
  local s; s="$(unpack https://download.gnome.org/sources/librsvg/2.40/librsvg-2.40.21.tar.xz librsvg-2.40.21.tar.xz)"
  # Written for libxml2 before 2.12, whose error callbacks took a non-const error.
  CFLAGS="-O2 -Wno-error=incompatible-function-pointer-types" autotools_cross "$s" --disable-static --disable-introspection --disable-vala --disable-tools \
    --disable-pixbuf-loader --disable-gtk-doc
  test -e "$PREFIX/lib/pkgconfig/librsvg-2.0.pc"
}
build_libarchive() {
  local s; s="$(unpack https://github.com/libarchive/libarchive/releases/download/v3.8.1/libarchive-3.8.1.tar.xz libarchive-3.8.1.tar.xz)"
  cmake_cross "$s" -DENABLE_TEST=OFF -DENABLE_TAR=OFF -DENABLE_CPIO=OFF -DENABLE_CAT=OFF -DENABLE_UNZIP=OFF \
    -DENABLE_OPENSSL=OFF -DENABLE_MBEDTLS=OFF -DENABLE_NETTLE=OFF -DENABLE_ACL=OFF -DENABLE_XATTR=OFF \
    -DENABLE_LIBB2=OFF -DENABLE_LZ4=OFF -DENABLE_ZSTD=OFF -DENABLE_EXPAT=OFF -DENABLE_LIBXML2=OFF \
    -DENABLE_BZip2=OFF -DENABLE_ICONV=OFF -DENABLE_LZMA=ON -DENABLE_ZLIB=ON
  test -e "$PREFIX/lib/pkgconfig/libarchive.pc"
}
build_curl() {
  local s; s="$(unpack https://curl.se/download/curl-8.23.0.tar.xz curl-8.23.0.tar.xz)"
  cmake_cross "$s" -DBUILD_SHARED_LIBS=ON -DBUILD_STATIC_LIBS=OFF -DBUILD_CURL_EXE=OFF -DBUILD_TESTING=OFF \
    -DBUILD_LIBCURL_DOCS=OFF -DBUILD_MISC_DOCS=OFF -DENABLE_CURL_MANUAL=OFF -DCURL_USE_OPENSSL=ON \
    -DCURL_USE_LIBPSL=OFF -DUSE_LIBIDN2=OFF -DCURL_USE_LIBSSH2=OFF -DCURL_BROTLI=OFF -DCURL_ZSTD=OFF \
    -DUSE_NGHTTP2=OFF -DCURL_CA_PATH=/system/etc/security/cacerts
  test -e "$PREFIX/lib/pkgconfig/libcurl.pc"
}
build_libfyaml() {
  local s; s="$(unpack https://github.com/pantoniou/libfyaml/releases/download/v0.9/libfyaml-0.9.tar.gz libfyaml-0.9.tar.gz)"
  LDFLAGS="-L$PREFIX/lib" autotools_cross "$s" --disable-static --disable-network
  test -e "$PREFIX/lib/pkgconfig/libfyaml.pc"
}
build_libxmlb() {
  local s; s="$(unpack https://github.com/hughsie/libxmlb/releases/download/0.3.24/libxmlb-0.3.24.tar.xz libxmlb-0.3.24.tar.xz)"
  meson_cross "$s" -Dgtkdoc=false -Dintrospection=false -Dtests=false -Dcli=false -Dlzma=disabled -Dzstd=disabled
  test -e "$PREFIX/lib/pkgconfig/xmlb.pc"
}
build_appstream() {
  local s; s="$(unpack https://www.freedesktop.org/software/appstream/releases/AppStream-1.2.2.tar.xz AppStream-1.2.2.tar.xz)"
  # Its tarball has one more folder level.
  [ -e "$s/meson.build" ] || s="$(dirname "$(ls "$s"/*/meson.build | head -1)")"
  # Its data folder (metainfo, translation rules) needs AppStream on the
  # build machine when cross-building; the library doesn't use it.
  sed -i "/^subdir('data\/')$/d" "$s/meson.build"
  if grep -q "^subdir('data/')" "$s/meson.build"; then return 1; fi
  # It quotes JSON strings with fy_node_set_style, which libfyaml's 0.9
  # release doesn't have yet (only its later code); strings stay unquoted.
  sed -i 's|^#if AS_FYAML_CHECK_VERSION(0, 9, 0)$|#if 0 /* DeskDroid: not in libfyaml 0.9 */|' "$s/src/as-reviews-client.c"
  grep -q "^#if 0 /\* DeskDroid" "$s/src/as-reviews-client.c"
  NINJA_KEEP_GOING=1 meson_cross "$s" -Dstemming=false -Dsystemd=false -Dvapi=false -Dqt=false -Dcompose=false \
    -Dapt-support=false -Dgir=false -Dtools=false -Dzstd-support=false -Dblake3-support=false \
    -Ddisplay-detection=none -Ddocs=false -Dapidocs=false \
    -Dinstall-docs=false -Dman=false -Dbash-completion=false
  test -e "$PREFIX/lib/pkgconfig/appstream.pc"
}
# C++ coroutines for Qt (Discover used them; kept so a fresh prefix matches the cached one).
build_qcoro() {
  local s; s="$(unpack https://github.com/qcoro/qcoro/archive/refs/tags/v0.12.0.tar.gz qcoro-0.12.0.tar.gz)"
  kde_cmake "$s" -DUSE_QT_VERSION=6 -DBUILD_SHARED_LIBS=ON -DQCORO_WITH_QTDBUS=ON -DQCORO_BUILD_EXAMPLES=OFF -DQCORO_WITH_QTWEBSOCKETS=OFF -DQCORO_WITH_QML=OFF -DQCORO_WITH_QTQUICK=OFF -DQCORO_WITH_QTTEST=OFF
  test -e "$PREFIX/lib/libQCoro6DBus.so"
}
# Sharing menus (KDE apps' Share actions).
build_purpose() {
  # KF 6.32: its QR code plugin needs Prison (not built here); share without it.
  local s; s="$(kf_src purpose)"
  sed -i 's/^ecm_find_qmlmodule(org.kde.prison REQUIRED)$//' "$s/CMakeLists.txt"
  sed -i 's/^\( *\)add_subdirectory(barcode)/\1# add_subdirectory(barcode)/' "$s/src/plugins/CMakeLists.txt"
  ! grep -q 'org.kde.prison' "$s/CMakeLists.txt"
  unandroid "$s"
  kde_cmake "$s" -DWITH_X11=OFF -DUSE_DBUS=ON
}
# The library only (Script-Fu calls GIMP through it); no typelibs, which
# would mean running Android programs on the build machine.
build_gobject_introspection() {
  local s; s="$(unpack https://download.gnome.org/sources/gobject-introspection/1.84/gobject-introspection-1.84.0.tar.xz gobject-introspection-1.84.0.tar.xz)"
  # Without the scanner, a Python module that would need Android's Python headers.
  sed -i -e "/^cc.check_header('Python.h'/d" -e "/^subdir('giscanner')$/d" "$s/meson.build"
  if grep -q "^subdir('giscanner')" "$s/meson.build"; then return 1; fi
  meson_cross "$s" -Dgi_cross_use_prebuilt_gi=true -Dbuild_introspection_data=false -Dtests=false \
    -Ddoctool=disabled -Dcairo=disabled -Dgtk_doc=false
  test -e "$PREFIX/lib/pkgconfig/gobject-introspection-1.0.pc"
}
build_poppler() {
  local s; s="$(unpack https://poppler.freedesktop.org/poppler-25.07.0.tar.xz poppler-25.07.0.tar.xz)"
  cmake_cross "$s" -DENABLE_QT5=OFF -DENABLE_QT6=OFF -DENABLE_CPP=OFF -DENABLE_GLIB=ON -DENABLE_UTILS=OFF \
    -DENABLE_BOOST=OFF -DENABLE_LIBOPENJPEG=none -DENABLE_NSS3=OFF -DENABLE_GPGME=OFF -DENABLE_LIBCURL=OFF \
    -DENABLE_GOBJECT_INTROSPECTION=OFF -DENABLE_LCMS=ON -DENABLE_DCTDECODER=libjpeg -DBUILD_GTK_TESTS=OFF \
    -DBUILD_CPP_TESTS=OFF -DBUILD_MANUAL_TESTS=OFF -DENABLE_GTK_DOC=OFF -DTESTDATADIR="$s"
  test -e "$PREFIX/lib/pkgconfig/poppler-glib.pc"
}
build_poppler_data() {
  local s; s="$(unpack https://poppler.freedesktop.org/poppler-data-0.4.12.tar.gz poppler-data-0.4.12.tar.gz)"
  make -C "$s" install prefix="$PREFIX"
  test -e "$PREFIX/share/pkgconfig/poppler-data.pc"
}
# GIMP itself. Its build normally runs GIMP to render the splash image; a
# cross build can't run it, so that image is left out (GIMP starts without
# a splash) and a stand-in answers its check for a GIMP on the build machine.
# Its few build tools are built for the build machine against the runner's
# GLib and librsvg.
build_gimp() {
  local s; s="$(unpack https://download.gimp.org/gimp/v3.2/gimp-3.2.6.tar.xz gimp-3.2.6.tar.xz)"
  gimp_pc
  python3 - "$s/gimp-data/images/meson.build" <<'EOF'
import re, sys
p = sys.argv[1]; s = open(p).read()
n = len(s)
s = re.sub(r"\nsplash = custom_target\('gimp-splash.png',.*?install: true\)\n", "\n# DeskDroid: no splash (rendered by running GIMP)\n", s, count=1, flags=re.S)
assert len(s) < n, "splash target not found"
open(p, "w").write(s)
EOF
  # A check that runs a test program (Pango's Thai line breaking, for a
  # warning only): skipped when the build can't run Android programs.
  python3 - "$s/meson.build" <<'EOF'
import sys
p = sys.argv[1]; s = open(p).read()
old = "if cc.run('''\n  #include <pango/pango.h>"
assert s.count(old) == 1, "Pango check not found"
open(p, "w").write(s.replace(old, "if meson.can_run_host_binaries() and cc.run('''\n  #include <pango/pango.h>"))
EOF
  # The NDK has execinfo.h, but backtrace() only from Android 13 (API 33).
  sed -i "s/^have_execinfo_h = opt_execinfo.found() or cc.has_header('execinfo.h')$/have_execinfo_h = false # DeskDroid: backtrace() is API 33+/" "$s/meson.build"
  grep -q "^have_execinfo_h = false # DeskDroid" "$s/meson.build"
  # The TIFF plug-in uses modf() without asking for libm (glibc's libtiff.pc brings it).
  sed -i 's/^                          libtiff,$/                          libtiff, math,/' "$s/plug-ins/file-tiff/meson.build"
  grep -q "libtiff, math," "$s/plug-ins/file-tiff/meson.build"
  local stub="$WORK/gimp-stub"; mkdir -p "$stub"
  for n in gimp-console-3.2 gimp-3.2; do printf '#!/bin/sh\nexit 0\n' > "$stub/$n"; chmod +x "$stub/$n"; done
  cat > "$WORK/gimp-native.ini" <<EOF
[built-in options]
pkg_config_path = '/usr/lib/x86_64-linux-gnu/pkgconfig:/usr/share/pkgconfig'
EOF
  rm -rf "$s/_android"
  PATH="$stub:$PATH" meson setup "$s/_android" "$s" --cross-file "$WORK/cross.ini" --native-file "$WORK/gimp-native.ini" \
    --prefix="$PREFIX" --libdir=lib --buildtype=release -Ddefault_library=shared -Dauto_features=disabled \
    -Dshmem-type=none -Dcheck-update=no -Denable-console-bin=false -Dcan-crosscompile-gir=false -Dvala=disabled \
    -Djavascript=disabled -Dlua=false -Dlinux-input=disabled -Dheadless-tests=disabled -Dgi-docgen=disabled \
    -Dappdata-test=disabled -Dlibunwind=false -Dlibbacktrace=false -Drelocatable-bundle=no \
    -Dprint=true -Dcairo-pdf=enabled -Dwebkit-unmaintained=false -Dvector-icons=false
  PATH="$stub:$PATH" ninja -C "$s/_android" -k 0 install
  test -e "$PREFIX/bin/gimp-3.2"
}

# ---- plasmashell (stage 4b) ---------------------------------------------------

build_plasmashell() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-workspace-$PLASMA_VERSION.tar.xz" "plasma-workspace-$PLASMA_VERSION.tar.xz")"
  python3 "$HERE/plasmashell/add-to-workspace.py" "$s"
  unandroid "$s"
  # Plasma 6.6's applets carry their QML in the plugin: an older prefix's
  # packages of them would shadow it.
  rm -rf "$PREFIX/share/plasma/plasmoids/org.kde.plasma."{digitalclock,icon,panelspacer,systemtray,mediacontroller}
  KEEP_GOING=1 kde_cmake "$s" -DCMAKE_CXX_FLAGS="-D__ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ -I$HERE/x11-stubs"
  test -e "$PREFIX/lib/libplasmashell.so"
  test -e "$PREFIX/lib/libksmserver-logout-greeter.so"
}
# plasma-desktop's QML-only packages: the panel containment, and the desktop
# shell's views and settings.
build_plasma_desktop_packages() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-desktop-$PLASMA_VERSION.tar.xz" "plasma-desktop-$PLASMA_VERSION.tar.xz")"
  # Plasma's desktop shell views and settings (edit mode, panel settings,
  # Add Widgets) under DeskDroid's shell; its own files go over these.
  python3 "$HERE/patches/desktoppackage/shell-from-desktop.py" "$s" "$PREFIX/share/plasma/shells/org.deskdroid.desktop"
  # Add Widgets: the phone's widgets in a section of their own, below Plasma's.
  python3 "$HERE/patches/desktoppackage/explorer-android.py" "$PREFIX/share/plasma/shells/org.deskdroid.desktop"
  test -e "$PREFIX/share/plasma/shells/org.deskdroid.desktop/contents/configuration/PanelConfiguration.qml"
  # Add Panel's choices (Default Panel, Empty Panel): without them its menu
  # was empty. The default panel leaves out widgets not built yet.
  python3 "$HERE/patches/desktoppackage/layout-templates.py" "$s" "$PREFIX/share/plasma/layout-templates"
  test -e "$PREFIX/share/plasma/layout-templates/org.kde.plasma.desktop.defaultPanel/contents/layout.js"
}
inputs_plasma_desktop_applets() { cat "$HERE"/desktopapplets/* "$HERE"/patches/desktoppackage/menus.py; }
# The panel, the application menu (Kickoff) and Application Menu (Kicker),
# the cascading one, with the same C++ plugin and categories: compiled
# applets since Plasma 6.6, built from plasma-desktop's source. No power
# options in either menu (Session only), apps sorted A to Z (menus.py).
build_plasma_desktop_applets() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-desktop-$PLASMA_VERSION.tar.xz" "plasma-desktop-$PLASMA_VERSION.tar.xz")"
  # The packages earlier builds installed would shadow the plugins.
  rm -rf "$PREFIX/share/plasma/plasmoids/org.kde.panel" "$PREFIX/share/plasma/plasmoids/org.kde.plasma.kickoff" "$PREFIX/share/plasma/plasmoids/org.kde.plasma.kicker"
  python3 "$HERE/patches/desktoppackage/menus.py" "$s"
  unandroid "$s"
  rm -rf "$s/_applets" && cp -r "$HERE/desktopapplets" "$s/_applets"
  kde_cmake "$s/_applets" -DDESKTOP_SRC="$s"
  for id in org.kde.panel org.kde.plasma.kickoff org.kde.plasma.kicker; do
    test -n "$(find "$PREFIX/plugins/plasma/applets" -name "*$id*.so" | head -1)"
  done
}
# The application menu (Kickoff): KRunner's library and activity stats for
# its models, Kirigami Addons for its header.
build_krunner() { kf krunner; }
build_plasma_activities_stats() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-activities-stats-$PLASMA_VERSION.tar.xz" "plasma-activities-stats-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  kde_cmake "$s"
}
KIRIGAMI_ADDONS_VERSION=1.16.1
build_kirigami_addons() {
  local s; s="$(unpack "https://download.kde.org/stable/kirigami-addons/kirigami-addons-$KIRIGAMI_ADDONS_VERSION.tar.xz" "kirigami-addons-$KIRIGAMI_ADDONS_VERSION.tar.xz")"
  unandroid "$s"
  sed -i 's/^\( *add_subdirectory(templates)\)/# \1/' "$s/CMakeLists.txt"
  # The date picker's Android integration (Java, built with Gradle) is left out.
  sed -i 's/^#ifdef Q_OS_ANDROID$/#if 0 \/\/ DeskDroid: no Android date picker/' "$s/src/dateandtime/types.h"
  grep -q "^#if 0 // DeskDroid" "$s/src/dateandtime/types.h"
  kde_cmake "$s"
}
# Plasma's desktop: the folder view containment (files, icons, drag and
# drop, right-click menu) and its C++ plugin.
build_plasma_desktop_folder() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-desktop-$PLASMA_VERSION.tar.xz" "plasma-desktop-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  rm -rf "$s/_folderview" && cp -r "$HERE/desktopcontainment" "$s/_folderview"
  kde_cmake "$s/_folderview" -DDESKTOP_SRC="$s"
  mkdir -p "$PREFIX/share/plasma/plasmoids"
  rm -rf "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment"
  cp -r "$s/containments/desktop/package" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment"
  test -e "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment/contents/ui/main.qml"
  # Desktop widgets dragged onto a Widget Pager go into it.
  python3 "$HERE/desktopcontainment/pager-drop.py" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment"
  grep -q "ddPagerDrop" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment/contents/ui/main.qml"
  # Widgets move only in edit mode, not after a press and hold.
  python3 "$HERE/desktopcontainment/widget-hold.py" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment"
  grep -q "widget-hold.py" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment/contents/ui/main.qml"
  # The selection box only follows a held button (a press that lost its
  # release made it draw with the button up after a touch mode switch).
  python3 "$HERE/desktopcontainment/marquee-reset.py" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment"
  grep -q "DeskDroid: no button held" "$PREFIX/share/plasma/plasmoids/org.kde.desktopcontainment/contents/ui/FolderView.qml"
  # The desktop containment alone is Plasma's "Desktop" layout, which shows
  # no files; "Folder View" (org.kde.plasma.folder) is its metadata with
  # the desktop containment's files as its root.
  rm -rf "$PREFIX/share/plasma/plasmoids/org.kde.plasma.folder"
  cp -r "$s/containments/folder" "$PREFIX/share/plasma/plasmoids/org.kde.plasma.folder"
  grep -q '"X-Plasma-RootPath": "org.kde.desktopcontainment"' "$PREFIX/share/plasma/plasmoids/org.kde.plasma.folder/metadata.json"
}
# The task manager: plasma-desktop's applet ("Icons-and-Text Task
# Manager") with its C++ plugin, and the icons-only one, which is the same
# applet under another name (plasma-desktop's applets/icontasks).
build_plasma_desktop_taskmanager() {
  local s; s="$(unpack "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-desktop-$PLASMA_VERSION.tar.xz" "plasma-desktop-$PLASMA_VERSION.tar.xz")"
  unandroid "$s"
  python3 "$HERE/taskmanager/patch.py" "$s"
  rm -rf "$s/_taskmanager" && cp -r "$HERE/taskmanager" "$s/_taskmanager"
  rm -rf "$PREFIX/share/plasma/plasmoids/org.kde.plasma.taskmanager"
  kde_cmake "$s/_taskmanager" -DDESKTOP_SRC="$s"
  test -n "$(find "$PREFIX/plugins/plasma/applets" -name '*org.kde.plasma.taskmanager*.so' | head -1)"
  mkdir -p "$PREFIX/share/plasma/plasmoids"
  rm -rf "$PREFIX/share/plasma/plasmoids/org.kde.plasma.icontasks"
  cp -r "$s/applets/icontasks" "$PREFIX/share/plasma/plasmoids/org.kde.plasma.icontasks"
  grep -q '"X-Plasma-RootPath": "org.kde.plasma.taskmanager"' "$PREFIX/share/plasma/plasmoids/org.kde.plasma.icontasks/metadata.json"
}
inputs_plasma_desktop_taskmanager() { cat "$HERE"/taskmanager/CMakeLists.txt "$HERE"/taskmanager/patch.py "$HERE"/taskmanager/stubs/*; }
# KDE's app database needs share/mime/<type>/<subtype>.xml to know MIME
# types (Qt has its own); made from the build machine's shared-mime-info.
build_mime_stubs() {
  local x=/usr/share/mime/packages/freedesktop.org.xml
  [ -e "$x" ] || { sudo apt-get install -y shared-mime-info >/dev/null; }
  rm -rf "$PREFIX/share/mime"
  python3 "$HERE/mime/stubs.py" "$x" "$PREFIX/share/mime"
  test -e "$PREFIX/share/mime/audio/mpeg.xml"
}
inputs_mime_stubs() { cat "$HERE"/mime/*; }
# KDE's application menu: the categories Kickoff and the other launchers
# show (Development, Games, Graphics, Internet...), and their names and icons
# in every language (.directory files), from plasma-workspace's menu/desktop.
# NativeDesk.kt puts the Android Apps folders into the menu at each start.
build_app_menu() {
  local tar d="$WORK/src/app-menu"
  tar="$(fetch "https://download.kde.org/stable/plasma/$PLASMA_VERSION/plasma-workspace-$PLASMA_VERSION.tar.xz" "plasma-workspace-$PLASMA_VERSION.tar.xz")"
  rm -rf "$d" && mkdir -p "$d"
  tar -xf "$tar" -C "$d" --strip-components=1 --wildcards '*/menu/desktop/*'
  rm -rf "$PREFIX/share/desktop-directories" "$PREFIX/share/deskdroid/menus"
  mkdir -p "$PREFIX/share/desktop-directories" "$PREFIX/share/deskdroid/menus"
  cp "$d"/menu/desktop/*.directory "$PREFIX/share/desktop-directories/"
  cp "$d/menu/desktop/plasma-applications.menu" "$PREFIX/share/deskdroid/menus/"
  test -e "$PREFIX/share/desktop-directories/kf5-games.directory"
  grep -q "<DefaultMergeDirs/>" "$PREFIX/share/deskdroid/menus/plasma-applications.menu"
}
inputs_plasma_desktop_folder() { cat "$HERE"/desktopcontainment/*; echo folder-package; }
inputs_plasma_desktop_packages() { cat "$HERE"/patches/desktoppackage/*; }
inputs_plasmashell() { cat "$HERE"/plasmashell/* "$HERE"/apps/as-library.py "$HERE"/kwin-nativedesk/qthost_entry.cpp "$HERE"/x11-stubs/*; }

ALL=(expat libffi wayland wayland_protocols xkbcommon dbus epoxy lcms2 libdrm vulkan_headers libxcvt hwdata
     libdisplay_info freetype fontconfig udev mtdev libevdev libinput xkeyboard_config xorgproto xcb_proto libxau libxcb gbm
     xcb_util xcb_util_renderutil xcb_util_image xcb_util_cursor xcb_util_keysyms xcb_util_wm xtrans libx11 libxfixes xkbcommon_x11
     qtbase qtdeclarative qtsvg qtshadertools qt5compat qtsensors ffmpeg firefox_ffmpeg libintl libsndfile libpulse libogg libvorbis libcanberra qtmultimedia qtspeech qtwayland qttools deskdroid_ahb
     ecm ocean_sound_theme plasma_wayland_protocols kconfig_host karchive kconfig kcoreaddons ki18n kwidgetsaddons kguiaddons kwindowsystem
     kdbusaddons kcolorscheme kidletime kauth kcrash kglobalaccel kpackage kservice kirigami ksvg
     kdecoration kwayland kiconthemes breeze kholidays knighttime
     kcodecs kitemviews kcompletion kbookmarks kconfigwidgets knotifications kjobwidgets solid openssl qtbase_ssl qt_toolchain_scanner kio kglobalacceld kwin
     kxmlgui kstatusnotifieritem plasma_activities libplasma layer_shell_qt kitemmodels kdeclarative kcmutils kcmutils_host kunitconversion plasma5support
     sonnet ktextwidgets kparts attica syndication knewstuff aurorae krunner milou plasma_activities_stats kirigami_addons qqc2_desktop_style plasma_integration plasmashell plasma_desktop_packages plasma_desktop_applets plasma_desktop_folder plasma_desktop_taskmanager mime_stubs app_menu kfilemetadata breeze_icons dolphin
     syntax_highlighting taglib kio_extras ffmpegthumbs ktexteditor kwrite libjpeg_turbo libpng exiv2 gwenview gmp mpfr mpc kcalc icu kpty knotifyconfig konsole
     pcre2 glib pixman fribidi harfbuzz cairo pango gdk_pixbuf atk gtk3 breeze_gtk
     xz bzip2 libtiff libxml2 json_glib babl gegl gexiv2 json_c libmypaint mypaint_brushes libcroco librsvg libarchive
     curl libfyaml libxmlb appstream gobject_introspection poppler poppler_data gimp
     systemsettings kcm_componentchooser kcm_aboutphone kcm_displaysettings kcm_gestures steam_assistant software union kcms_workspace kcms_kwin kcms_desktop ksplash
     qcoro purpose)

# Files outside a recipe that it builds from, so changing them builds it again.
inputs_kwin() { cat "$HERE"/x11-qt/private/* "$HERE"/kwin-nativedesk/*.* "$HERE"/kwin-nativedesk/CMakeLists.txt "$HERE/../nativedesk/protocol.h" "$HERE/ahb/deskdroid_ahb.h"; }

# The upstream versions a recipe builds: its body names only the variable (or
# a helper that does), so a version bump changes its stamp through these.
versions_of() {
  local b; b="$(declare -f "build_$1")"
  if grep -qE 'qt_src|qt_module|QT_VERSION' <<<"$b"; then echo "qt $QT_VERSION"; fi
  if grep -qE 'kf_src|(^|[^a-z_])kf |KF_VERSION' <<<"$b"; then echo "kf $KF_VERSION"; fi
  if grep -q PLASMA_VERSION <<<"$b"; then echo "plasma $PLASMA_VERSION"; fi
  if grep -q GEAR_VERSION <<<"$b"; then echo "gear $GEAR_VERSION"; fi
  if grep -q KIRIGAMI_ADDONS_VERSION <<<"$b"; then echo "kirigami-addons $KIRIGAMI_ADDONS_VERSION"; fi
}

failed=()
after_qtbase=0
for pkg in "${@:-${ALL[@]}}"; do
  pkg="${pkg//-/_}"
  # The stamp holds the recipe's hash, so a changed recipe builds again.
  # Everything after qtbase is built against it, so a new qtbase rebuilds them.
  recipe="$( { declare -f "build_$pkg"; if declare -F "inputs_$pkg" >/dev/null; then "inputs_$pkg"; fi; versions_of "$pkg"; if [ "$after_qtbase" = 1 ]; then cat "$STAMPS/qtbase" 2>/dev/null || true; fi; } | sha256sum | cut -c1-16)"
  [ "$pkg" = qtbase ] && after_qtbase=1
  if [ "$(cat "$STAMPS/$pkg" 2>/dev/null)" = "$recipe" ]; then echo "== $pkg: already built"; continue; fi
  echo "== $pkg"
  # Full output goes to <prefix>/logs; a failure prints its errors and tail.
  log="$PREFIX/logs/$pkg.log"
  mkdir -p "$PREFIX/logs"
  set +e
  ( set -euo pipefail; "build_$pkg" ) > "$log" 2>&1
  rc=$?
  set -e
  if [ $rc -ne 0 ]; then
    grep -A3 -E "CMake Error|ERROR:|error:|Error [0-9]|No such file|not found" "$log" | grep -v -E "meson-private|testfile|CMakeScratch|TryCompile|QMLModule|qmldir|ECMFindQmlModule|Call Stack|^--$" | head -40 || true
    echo "-- distinct compile errors:"
    grep -E "^/.*: (fatal )?error: " "$log" | sed 's|^.*/src/[^/]*-[0-9.]*/||' | sort -u | head -60 || true
    echo "-- last lines:"
    tail -40 "$log"
  fi
  if [ $rc -eq 0 ]; then
    echo "$recipe" > "$STAMPS/$pkg"
  else
    echo "== $pkg FAILED"
    failed+=("$pkg")
    # Later packages may need this one; keep going to learn about the rest.
  fi
done
if [ ${#failed[@]} -gt 0 ]; then
  echo "failed: ${failed[*]}"
  exit 1
fi
echo "all built"
