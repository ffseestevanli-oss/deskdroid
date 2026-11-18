#!/usr/bin/env bash
# Builds Mesa's Zink (OpenGL on Vulkan) for Android, and the GPU bridge that
# sits between Zink and the phone's Vulkan driver (../gpubridge), for the GPU
# server's "Zink" backend (README.md):
#
#   libEGL_dd.so              Mesa's EGL (surfaceless), loaded by the GPU server (DD_VIRGL_EGL)
#   libGLESv2_dd.so           Mesa's GL entry points, for the server's first calls (virgl patch 0018)
#   libgallium-<version>.so   Mesa's OpenGL and Zink
#   libdd_vkbridge.so         the bridge Zink loads instead of libvulkan.so (ZINK_VULKAN_LIB)
#
#   native/mesa/build.sh <outdir> <ndk-dir> [api-level]
# Needs meson, ninja, pkg-config, python3 with mako and PyYAML, bison and flex.
# Sources are downloaded once (pinned by SHA-256) into $DESKDROID_SRC_CACHE.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$(mkdir -p "$1" && cd "$1" && pwd)"
NDK="$2"
API="${3:-29}"

MESA_VERSION=26.2.7
MESA_URL="https://archive.mesa3d.org/mesa-$MESA_VERSION.tar.xz"
MESA_SHA256=04294f75d22e9f61cd1e050206bc48b3d39366e788f1803a3368e3d5a872ce18
DRM_VERSION=2.4.125
DRM_URL="https://dri.freedesktop.org/libdrm/libdrm-$DRM_VERSION.tar.xz"
DRM_SHA256=d4bae92797a50f81a93524762e0410a49cd84cfa0f997795bc0172ac8fb1d96a

for tool in meson ninja pkg-config python3 bison flex; do
  command -v "$tool" >/dev/null || { echo "mesa: $tool not found" >&2; exit 1; }
done
python3 -c 'import mako, yaml' 2>/dev/null || { echo "mesa: python3 needs mako and PyYAML (pip install mako pyyaml)" >&2; exit 1; }

CACHE="${DESKDROID_SRC_CACHE:-$HOME/.cache/deskdroid}"
mkdir -p "$CACHE"
fetch() { # url sha256 file
  local f="$CACHE/$3"
  if ! echo "$2  $f" | sha256sum -c --status 2>/dev/null; then
    curl -fL --retry 4 -o "$f.part" "$1" >&2
    echo "$2  $f.part" | sha256sum -c --status || { echo "mesa: checksum mismatch for $1" >&2; exit 1; }
    mv "$f.part" "$f"
  fi
  echo "$f"
}
mesa_tar="$(fetch "$MESA_URL" "$MESA_SHA256" "mesa-$MESA_VERSION.tar.xz")"
drm_tar="$(fetch "$DRM_URL" "$DRM_SHA256" "libdrm-$DRM_VERSION.tar.xz")"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/mesa" "$WORK/drm"
tar -xJf "$mesa_tar" -C "$WORK/mesa" --strip-components=1
tar -xJf "$drm_tar" -C "$WORK/drm" --strip-components=1
for p in "$HERE"/patches/*.patch; do
  echo "== patch $(basename "$p")"
  patch -d "$WORK/mesa" -p1 --forward --quiet < "$p"
done

host="$(uname -s | tr A-Z a-z)-x86_64"
BIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
PREFIX="$WORK/prefix"
mkdir -p "$PREFIX/lib/pkgconfig" "$PREFIX/include/cutils"
# Mesa's Android code includes AOSP's native_handle.h, which the NDK lacks;
# only the struct is used.
cp "$HERE/native_handle.h" "$PREFIX/include/cutils/native_handle.h"
cat > "$PREFIX/lib/pkgconfig/zlib.pc" <<EOF
Name: zlib
Description: zlib from the NDK
Version: 1.3
Libs: -lz
Cflags:
EOF
cat > "$WORK/cross.ini" <<EOF
[binaries]
c = '$BIN/aarch64-linux-android$API-clang'
cpp = '$BIN/aarch64-linux-android$API-clang++'
ar = '$BIN/llvm-ar'
strip = '$BIN/llvm-strip'
pkg-config = 'pkg-config'

[built-in options]
c_args = ['-ffile-prefix-map=$WORK=.', '-DDESKDROID_NO_LIBSYNC', '-DDESKDROID_DESKTOP_GL', '-I$PREFIX/include']
cpp_args = ['-ffile-prefix-map=$WORK=.', '-DDESKDROID_NO_LIBSYNC', '-DDESKDROID_DESKTOP_GL', '-I$PREFIX/include']
c_link_args = ['-llog', '-Wl,--build-id=none', '-Wl,-z,noexecstack']
cpp_link_args = ['-llog', '-Wl,--build-id=none', '-Wl,-z,noexecstack']

[properties]
pkg_config_libdir = '$PREFIX/lib/pkgconfig'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF
export SOURCE_DATE_EPOCH="${SOURCE_DATE_EPOCH:-0}"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig" PKG_CONFIG_PATH=

echo "== libdrm (static, for Mesa's EGL)"
meson setup "$WORK/drm-build" "$WORK/drm" --cross-file "$WORK/cross.ini" \
  --prefix="$PREFIX" --libdir=lib --buildtype=release -Ddefault_library=static \
  -Dintel=disabled -Dradeon=disabled -Damdgpu=disabled -Dnouveau=disabled -Dvmwgfx=disabled \
  -Dfreedreno=disabled -Dvc4=disabled -Detnaviv=disabled -Dexynos=disabled -Domap=disabled \
  -Dtegra=disabled -Dcairo-tests=disabled -Dvalgrind=disabled -Dman-pages=disabled -Dtests=false
ninja -C "$WORK/drm-build" install

echo "== Mesa $MESA_VERSION (Zink, surfaceless EGL)"
# No platforms: the GPU server draws off screen (EGL surfaceless) and sends
# frames back to the app over vtest. The library names get a _dd suffix so
# they can never be mistaken for the phone's own libEGL.so.
meson setup "$WORK/mesa-build" "$WORK/mesa" --cross-file "$WORK/cross.ini" \
  --prefix=/nonexistent --libdir=lib --buildtype=release \
  -Dplatforms= -Dgallium-drivers=zink -Dvulkan-drivers= \
  -Degl=enabled -Degl-lib-suffix=_dd -Dgles1=disabled -Dgles2=enabled -Dgles-lib-suffix=_dd \
  -Dglx=disabled -Dopengl=true -Dgbm=disabled -Dllvm=disabled -Dshared-llvm=disabled \
  -Dxmlconfig=disabled -Dzstd=disabled -Dexpat=disabled -Dvalgrind=disabled -Dlibunwind=disabled \
  -Dandroid-libbacktrace=disabled -Dplatform-sdk-version="$API" -Dbuild-tests=false
ninja -C "$WORK/mesa-build"
install -m 644 "$WORK/mesa-build/src/egl/libEGL_dd.so" "$OUT/libEGL_dd.so"
install -m 644 "$WORK/mesa-build/src/mesa/glapi/es2api/libGLESv2_dd.so" "$OUT/libGLESv2_dd.so"
install -m 644 "$WORK/mesa-build/src/gallium/targets/dri/libgallium-$MESA_VERSION.so" "$OUT/libgallium-$MESA_VERSION.so"

echo "== GPU bridge (Vulkan, ../gpubridge)"
"$BIN/aarch64-linux-android$API-clang" -O2 -Wall -Wextra -shared -fPIC -fvisibility=hidden \
  -ffile-prefix-map="$HERE/.."=. -I"$WORK/mesa/include" \
  "$HERE/../gpubridge/vkbridge.c" -ldl \
  -Wl,-soname,libdd_vkbridge.so -Wl,--build-id=none -Wl,-z,noexecstack -o "$OUT/libdd_vkbridge.so"

"$BIN/llvm-strip" --strip-unneeded "$OUT/libEGL_dd.so" "$OUT/libGLESv2_dd.so" "$OUT/libgallium-$MESA_VERSION.so" "$OUT/libdd_vkbridge.so"
ls -l "$OUT/libEGL_dd.so" "$OUT/libGLESv2_dd.so" "$OUT/libgallium-$MESA_VERSION.so" "$OUT/libdd_vkbridge.so"
