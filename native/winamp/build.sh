#!/usr/bin/env bash
# Builds Winamp (Steventechno Edition) for DeskDroid: aarch64, against
# Flathub's org.kde.Sdk//6.11, into <out>/app, the Flatpak-style /app tree
# adpk.sh packs.
#   native/winamp/build.sh <winamp source> <out dir>
# <winamp source>: lord3nd3r/winamp-linux with Steven's steventechno branch
# checked out (README.md). The patches here (0*.patch) are applied to a
# copy, each unless the source already has it.
# Needs clang, lld, aarch64-linux-gnu-g++ (AVS), cmake, ninja, qemu-aarch64 with binfmt_misc (Qt's moc,
# rcc and uic from the SDK run as aarch64 programs), and org.kde.Sdk//6.11
# for aarch64 in $FLATPAK_USER_DIR (default ~/.cache/deskdroid/flathub-adpk,
# as for tools/flathub-adpk).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC_IN="$(cd "$1" && pwd)"
OUT="$(mkdir -p "$2" && cd "$2" && pwd)"
FU="${FLATPAK_USER_DIR:-$HOME/.cache/deskdroid/flathub-adpk}"
SDK="$FU/runtime/org.kde.Sdk/aarch64/6.11/active/files"
[ -e "$SDK/lib/aarch64-linux-gnu/cmake/Qt6Multimedia" ] || {
  echo "needs org.kde.Sdk//6.11 for aarch64: FLATPAK_USER_DIR=$FU flatpak install --user --arch=aarch64 flathub runtime/org.kde.Sdk/aarch64/6.11" >&2; exit 1; }
[ -e /proc/sys/fs/binfmt_misc/qemu-aarch64 ] || { echo "needs qemu-aarch64 in binfmt_misc (qemu-user-binfmt)" >&2; exit 1; }
W="$OUT/.work"; mkdir -p "$W"

# projectM 3.1.12 (Milkdrop) isn't in the KDE runtime: Debian trixie's arm64
# build, linked against glibc 2.38 and libstdc++ 13, both older than the
# runtime's.
DEB="$W/deb"; DEP="$W/dep"; mkdir -p "$DEB"
while read -r sum url; do
  f="$DEB/${url##*/}"
  [ -e "$f" ] || curl -sSfL -o "$f" "$url"
  echo "$sum  $f" | sha256sum -c --quiet
done <<'DEBS'
b49215eb70a73307524fe6ce89068e26d7dd267f08ac0daac7752297b777e4fd https://deb.debian.org/debian/pool/main/p/projectm/libprojectm3_3.1.12-4+b2_arm64.deb
928b69db888f892caa31e1f4d3a559d7d33b3755f77be228b3c8dcad136218bf https://deb.debian.org/debian/pool/main/p/projectm/libprojectm-dev_3.1.12-4+b2_arm64.deb
b0253f7f4a2ad920a667c4c04b1040da371f7d53abfe1dc94ad696214056124f https://deb.debian.org/debian/pool/main/p/projectm/projectm-data_3.1.12-4_all.deb
DEBS
rm -rf "$DEP"; for d in "$DEB"/*.deb; do dpkg-deb -x "$d" "$DEP"; done

# The source, with DeskDroid's patches (each one only if it isn't in yet).
SRC="$W/src"; rm -rf "$SRC"; mkdir -p "$SRC"
(cd "$SRC_IN" && git archive HEAD) | tar -x -C "$SRC"
for p in "$HERE"/0*.patch; do
  patch -d "$SRC" -p1 -s -R --dry-run -f < "$p" >/dev/null 2>&1 || patch -d "$SRC" -p1 -s < "$p"
done

# A sysroot: the SDK as /usr, projectM as /dep/usr.
SR="$W/sysroot"; mkdir -p "$SR"
ln -sfn "$SDK" "$SR/usr"; ln -sfn usr/lib "$SR/lib"; ln -sfn "$DEP" "$SR/dep"
PCD="$W/pc"; mkdir -p "$PCD"
sed 's|^prefix=/usr|prefix=/dep/usr|' "$DEP/usr/lib/aarch64-linux-gnu/pkgconfig/libprojectM.pc" > "$PCD/libprojectM.pc"
cat > "$W/aarch64.cmake" <<TC
set(CMAKE_SYSROOT $SR)
set(CMAKE_C_COMPILER clang)
set(CMAKE_CXX_COMPILER clang++)
set(CMAKE_C_COMPILER_TARGET aarch64-unknown-linux-gnu)
set(CMAKE_CXX_COMPILER_TARGET aarch64-unknown-linux-gnu)
set(CMAKE_EXE_LINKER_FLAGS_INIT "-fuse-ld=lld -Wl,--as-needed -Wl,-rpath-link,$SR/usr/lib/aarch64-linux-gnu -Wl,-rpath-link,$DEP/usr/lib/aarch64-linux-gnu")
set(CMAKE_SHARED_LINKER_FLAGS_INIT "-fuse-ld=lld")
set(CMAKE_PREFIX_PATH $SR/usr)
set(CMAKE_FIND_ROOT_PATH $SR)
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY)
TC
export PKG_CONFIG_SYSROOT_DIR="$SR"
export PKG_CONFIG_LIBDIR="$SR/usr/lib/aarch64-linux-gnu/pkgconfig:$SR/usr/share/pkgconfig:$PCD"
export QEMU_LD_PREFIX="$SR"
cmake -S "$SRC" -B "$W/build" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$W/aarch64.cmake" \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/app -DENABLE_DISC=OFF
cmake --build "$W/build" --target winamp
# AVS (64-bit since build 16): Steven's packaging/avs/build.sh, cross-compiled.
# Its engine is linked as a normal glibc program, not a static one: on the
# phone ddflatpak maps /app and /usr only for programs that go through glibc.
if [ -e "$SRC/packaging/avs/build.sh" ] && grep -q aarch64 "$SRC/packaging/avs/build.sh"; then
  # vis_avs builds only with GCC: the distribution's aarch64 cross compiler
  # (aarch64-linux-gnu-g++), whose glibc and libstdc++ are older than the runtime's.
  for t in gcc g++; do
    cat > "$W/aarch64-$t" <<CC
#!/bin/sh
for a in "\$@"; do [ "\$a" = -static ] || set -- "\$@" "\$a"; shift; done
exec aarch64-linux-gnu-$t "\$@"
CC
    chmod +x "$W/aarch64-$t"
  done
  rm -rf "$W/build/avs" "$W/build/_deps/vis_avs/build"
  CC="$W/aarch64-gcc" CXX="$W/aarch64-g++" bash "$SRC/packaging/avs/build.sh" "$W/build" \
    -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64
fi
rm -rf "$W/inst"; DESTDIR="$W/inst" cmake --install "$W/build" >/dev/null

A="$OUT/app"; ID=org.deskdroid.WinampSE
rm -rf "$A"; cp -a "$W/inst/app" "$A"
llvm-strip --strip-all "$A/bin/winamp"
mkdir -p "$A/lib" "$A/share/licenses/winamp" "$A/share/licenses/projectm" "$A/share/fonts/truetype/dejavu"
cp -a "$DEP"/usr/lib/aarch64-linux-gnu/libprojectM.so.3* "$A/lib/"
cp -a "$DEP/usr/share/projectM" "$A/share/projectM"
cp "$DEP/usr/share/doc/libprojectm3/copyright" "$A/share/licenses/projectm/copyright"
cp "$SRC/LICENSE.md" "$A/share/licenses/winamp/"
# Milkdrop's title font, from the runtime.
ln -s /usr/share/fonts/dejavu/DejaVuSans.ttf "$A/share/fonts/truetype/dejavu/DejaVuSans.ttf"
mv "$A/share/applications/winamp.desktop" "$A/share/applications/$ID.desktop"
M="$A/share/metainfo/$ID.metainfo.xml"
mv "$A/share/metainfo/io.github.lord3nd3r.winamp.metainfo.xml" "$M"
sed -i "s|<id>io.github.lord3nd3r.winamp</id>|<id>$ID</id>|;s|desktop-id\">winamp.desktop|desktop-id\">$ID.desktop|" "$M"
cat > "$OUT/metadata" <<META
[Application]
name=$ID
runtime=org.kde.Platform/aarch64/6.11
sdk=org.kde.Sdk/aarch64/6.11
command=winamp

[Context]
shared=network;ipc;
sockets=wayland;fallback-x11;pulseaudio;
devices=dri;
filesystems=xdg-run/pipewire-0;home;xdg-music;

[Session Bus Policy]
org.mpris.MediaPlayer2.winamp=own
META
echo "built $A/bin/winamp"
