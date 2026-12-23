#!/bin/sh
# Builds the two files here: Mesa's software GL driver for KWin's Xwayland,
# so X11 programs get GLX (Steam draws its windows with OpenGL: "OpenGL GLX
# extension not supported by display", then "glXChooseVisual failed").
#
#   native/flatpak/mesa-swrast/build.sh <mesa source folder>
#
# Only softpipe, without LLVM (Debian's Mesa needs libLLVM, about 180 MB):
# the X server only needs a driver to describe its GL visuals. Clients draw
# with their own Mesa (Steam's is x86 llvmpipe, under FEX) and send the
# pixels over X. native/flatpak/build.sh puts them into flatpak-cli:
#   swrast_dri.so          Mesa's DRI loader stub (libdril_dri.so), which
#                          Xwayland's GLX opens (LIBGL_DRIVERS_PATH, xwayland.sh)
#   libgallium-<ver>.so    the driver itself
# Built here from Ubuntu 24.04's Mesa 25.2.8 source (apt-get source mesa) on
# x86-64 with gcc-aarch64-linux-gnu, meson >= 1.4, python3-mako, and the arm64
# -dev packages of libdrm, expat, zlib, libx11, libxcb (dri3, present, randr,
# sync, xfixes, glx, shm), libxshmfence, libxext, libxfixes, libxxf86vm,
# libxrandr. Its libraries come from Debian packages in build.sh's ROOTS.
set -e
SRC="$(cd "$1" && pwd)"
HERE="$(cd "$(dirname "$0")" && pwd)"
B="$(mktemp -d)"
cat > "$B/cross" <<X
[binaries]
c = 'aarch64-linux-gnu-gcc'
cpp = 'aarch64-linux-gnu-g++'
ar = 'aarch64-linux-gnu-ar'
strip = 'aarch64-linux-gnu-strip'
pkg-config = 'pkg-config'
[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
X
export PKG_CONFIG_LIBDIR=/usr/lib/aarch64-linux-gnu/pkgconfig:/usr/share/pkgconfig
meson setup "$B/build" "$SRC" --cross-file "$B/cross" -Dprefix=/usr -Dlibdir=lib/aarch64-linux-gnu \
  -Dllvm=disabled -Dgallium-drivers=softpipe -Dvulkan-drivers= -Dplatforms=x11 -Dglx=dri \
  -Degl=disabled -Dgbm=enabled -Dgles1=disabled -Dgles2=disabled -Dvalgrind=disabled \
  -Dlibunwind=disabled -Dzstd=disabled -Dbuildtype=release -Db_ndebug=true -Dstrip=true \
  -Dexpat=enabled -Dvideo-codecs= -Dgallium-va=disabled -Dgallium-vdpau=disabled
ninja -C "$B/build"
DESTDIR="$B/out" ninja -C "$B/build" install
L="$B/out/usr/lib/aarch64-linux-gnu"
rm -f "$HERE"/libgallium-*.so
cp "$L"/libgallium-*.so "$HERE/"
cp "$L/dri/libdril_dri.so" "$HERE/swrast_dri.so"
ls -l "$HERE"
