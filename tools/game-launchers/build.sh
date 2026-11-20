#!/usr/bin/env bash
# Builds DeskDroid's game launchers as .adpk files:
#
#   runtime-wine.adpk   Wine (WineHQ's Ubuntu 24.04 build, WoW64 mode: 32-bit
#                       games without 32-bit Linux libraries), DXVK (built
#                       here from Debian's source tarball with MinGW), the
#                       launcher engine (runtime/game-run.sh, game-x86.sh), a
#                       /tmp shim for Wine (ddgame-tmp.so) and a folder picker
#                       (pickfolder.exe). Shared by every game launcher.
#   game-<name>.adpk    one per games/<name>: game.conf, game.sh, menu entry
#                       and icon. A few KB; needs runtime-wine.
#
#   tools/game-launchers/build.sh OUTDIR [runtime|games|all]
#
# On x86-64 Ubuntu 24.04 (or Debian) with: curl xz-utils python3 gcc
# gcc-mingw-w64-i686 g++-mingw-w64-i686 gcc-mingw-w64-x86-64 g++-mingw-w64-x86-64
# (their -posix variants selected: update-alternatives), meson ninja-build
# glslang-tools spirv-headers librsvg2-bin binutils-mingw-w64.
# ddapp (the packages' bionic main program, tools/flathub-adpk/ddapp.c) is
# built with $ANDROID_NDK_HOME, or taken from $DDAPP_BIN.
# Downloads are kept in $CACHE (default OUTDIR/.cache).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$(mkdir -p "${1:?usage: build.sh OUTDIR [runtime|games|all]}" && cd "$1" && pwd)"
WHAT="${2:-all}"
CACHE="${CACHE:-$OUT/.cache}"
WINE_BRANCH="${WINE_BRANCH:-staging}"       # stable, devel or staging
WINE_VERSION="${WINE_VERSION:-11.22}"
DXVK_VERSION="${DXVK_VERSION:-3.1.1}"
RUNTIME_RELEASE="${RUNTIME_RELEASE:-4}"      # bump for a new package of the same Wine
WINEHQ=https://dl.winehq.org/wine-builds/ubuntu
DEBIAN=https://deb.debian.org/debian
mkdir -p "$CACHE"

fetch() { # <url> <file>: once
  [ -s "$2" ] || { echo "downloading $1"; curl -fL --retry 3 -o "$2.part" "$1"; mv "$2.part" "$2"; }
}

ddapp() {
  local bin="$CACHE/ddapp"
  if [ -n "${DDAPP_BIN:-}" ]; then cp "$DDAPP_BIN" "$bin"
  elif [ ! -s "$bin" ]; then
    local cc="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME or DDAPP_BIN is needed for ddapp}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang"
    "$cc" -O2 -Wall -fPIE -pie -s -o "$bin" "$HERE/../flathub-adpk/ddapp.c"
  fi
  echo "$bin"
}

# A WineHQ package's file name for this version: <package> <arch>.
winehq_deb() {
  local idx="$CACHE/winehq-noble-$2.Packages"
  [ -s "$idx" ] || curl -fsL "$WINEHQ/dists/noble/main/binary-$2/Packages.gz" | gunzip >"$idx"
  awk -v P="$1" -v V="$WINE_VERSION" '
    $0 == "Package: " P { p = 1; next }
    p && /^Version:/ { v = $2 }
    p && /^Filename:/ { f = $2 }
    p && /^$/ { if (index(v, V "~noble") == 1 || index(v, V ".0.0~noble") == 1) print f; p = 0 }
  ' "$idx" | tail -n 1
}

build_wine() { # -> $CACHE/wine-$WINE_VERSION
  local W="$CACHE/wine-$WINE_BRANCH-$WINE_VERSION"
  [ -f "$W/.done" ] && { echo "$W"; return; }
  local x="$CACHE/wine-x" pkg arch f
  rm -rf "$x" "$W"; mkdir -p "$x"
  for pkg in "wine-$WINE_BRANCH:amd64" "wine-$WINE_BRANCH-amd64:amd64" "wine-$WINE_BRANCH-i386:i386"; do
    arch="${pkg#*:}"; pkg="${pkg%:*}"
    f=$(winehq_deb "$pkg" "$arch")
    [ -n "$f" ] || { echo "no $pkg $WINE_VERSION for $arch at WineHQ" >&2; exit 1; }
    fetch "$WINEHQ/$f" "$CACHE/${f##*/}"
    dpkg-deb -x "$CACHE/${f##*/}" "$x"
  done
  local src="$x/opt/wine-$WINE_BRANCH"
  mkdir -p "$W/bin" "$W/lib/wine" "$W/share/wine"
  cp -a "$src/bin/wine" "$src/bin/wineserver" "$W/bin/"
  # WoW64 mode: the 64-bit Unix side runs the 32-bit Windows DLLs, so the
  # i386 package's Unix side (i386-unix, 32-bit Linux libraries) isn't needed.
  cp -a "$src/lib/wine/x86_64-unix" "$src/lib/wine/x86_64-windows" "$src/lib/wine/i386-windows" "$W/lib/wine/"
  cp -a "$src/share/wine/." "$W/share/wine/"
  find "$W" -name '*.a' -delete
  find "$W/lib/wine/x86_64-windows" -type f -print0 | xargs -0 -n 64 x86_64-w64-mingw32-strip --strip-debug 2>/dev/null || true
  find "$W/lib/wine/i386-windows" -type f -print0 | xargs -0 -n 64 i686-w64-mingw32-strip --strip-debug 2>/dev/null || true
  strip --strip-debug "$W/lib/wine/x86_64-unix/"*.so 2>/dev/null || true
  [ -z "$(find "$W" -type l)" ] || { echo "symbolic links in $W (the store can't carry them):" >&2; find "$W" -type l >&2; exit 1; }
  rm -rf "$x"
  : >"$W/.done"
  echo "$W"
}

build_dxvk() { # -> $CACHE/dxvk-$DXVK_VERSION (x32/, x64/, version)
  local D="$CACHE/dxvk-$DXVK_VERSION"
  [ -f "$D/.done" ] && { echo "$D"; return; }
  local tarball="$CACHE/dxvk_$DXVK_VERSION+ds.orig.tar.xz" s="$CACHE/dxvk-src-$DXVK_VERSION"
  fetch "$DEBIAN/pool/main/d/dxvk/dxvk_$DXVK_VERSION+ds.orig.tar.xz" "$tarball"
  rm -rf "$s"; mkdir -p "$s"
  tar -xJf "$tarball" -C "$s" --strip-components=1
  # Debian's tarball leaves out SPIRV-Headers (debian/rules links the system's).
  mkdir -p "$s/include/spirv/include" "$s/subprojects/dxbc-spirv/submodules/spirv_headers/include"
  ln -sfn /usr/include/spirv "$s/include/spirv/include/spirv"
  ln -sfn /usr/include/spirv "$s/subprojects/dxbc-spirv/submodules/spirv_headers/include/spirv"
  sed -i "s/command: \['git', 'describe', '--dirty=+'\]/command: ['echo', 'v$DXVK_VERSION']/" "$s/meson.build"
  local bits
  for bits in 32 64; do
    (cd "$s" && meson setup --cross-file "build-win$bits.txt" --buildtype release -Db_ndebug=if-release \
      --prefix "$s/out$bits" "build$bits" >/dev/null && ninja -C "build$bits" install >/dev/null)
    mkdir -p "$D/x$bits"
    cp "$s/out$bits/bin/"*.dll "$D/x$bits/"
  done
  cp "$s/LICENSE" "$D/LICENSE"
  echo "$DXVK_VERSION" >"$D/version"
  : >"$D/.done"
  echo "$D"
}

# The launcher window (frontend/) for the phone: aarch64, against Ubuntu
# 24.04's Qt 6.4 headers and libraries (ports.ubuntu.com), so it runs on the
# KDE runtime package's newer Qt 6. Needs aarch64-linux-gnu-g++.
UBUNTU_PORTS=http://ports.ubuntu.com/ubuntu-ports
QT_DEBS="qt6-base/qt6-base-dev_6.4.2+dfsg-21.1build5 qt6-base/libqt6core6t64_6.4.2+dfsg-21.1build5
  qt6-base/libqt6gui6t64_6.4.2+dfsg-21.1build5 qt6-declarative/qt6-declarative-dev_6.4.2+dfsg-4build3
  qt6-declarative/libqt6qml6_6.4.2+dfsg-4build3 qt6-declarative/libqt6quick6_6.4.2+dfsg-4build3"
build_frontend() { # <out: an /app tree>
  local A="$1" Q="$CACHE/qt6-arm64" d n
  if [ ! -e "$Q/.done" ]; then
    mkdir -p "$Q"
    for d in $QT_DEBS; do
      n="${d#*/}_arm64.deb"
      fetch "$UBUNTU_PORTS/pool/universe/q/$d"_arm64.deb "$CACHE/$n"
      dpkg-deb -x "$CACHE/$n" "$Q"
    done
    : >"$Q/.done"
  fi
  local I="$Q/usr/include/aarch64-linux-gnu/qt6" L="$Q/usr/lib/aarch64-linux-gnu"
  mkdir -p "$A/bin" "$A/share/ddgame-frontend/fonts"
  aarch64-linux-gnu-g++ -std=c++17 -O2 -fPIC -s -Wall \
    -I"$I" -I"$I/QtCore" -I"$I/QtGui" -I"$I/QtQml" -I"$I/QtQuick" -DQT_NO_DEBUG \
    "$HERE/frontend/main.cpp" -o "$A/bin/ddgame-frontend" \
    -Wl,--as-needed -Wl,--allow-shlib-undefined \
    "$L/libQt6Quick.so.6" "$L/libQt6Qml.so.6" "$L/libQt6Gui.so.6" "$L/libQt6Core.so.6"
  cp "$HERE"/frontend/qml/*.qml "$A/share/ddgame-frontend/"
  cp "$HERE"/frontend/qml/fonts/* "$A/share/ddgame-frontend/fonts/"
}

runtime() {
  local W D R="$OUT/stage/runtime-wine" P
  W=$(build_wine); D=$(build_dxvk)
  rm -rf "$R"; P="$R/program"; mkdir -p "$P/bin" "$P/tools" "$P/launcher" "$P/licenses"
  local version="$WINE_VERSION-$RUNTIME_RELEASE"
  printf 'runtime-wine\n' >"$R/app.txt"
  cat >"$R/app.json" <<JSON
{
 "id": "runtime-wine",
 "name": "Wine for games",
 "summary": "Wine $WINE_VERSION ($WINE_BRANCH, WoW64) and DXVK $DXVK_VERSION for DeskDroid's game launchers",
 "version": "$version",
 "kind": "runtime"
}
JSON
  printf 'bin/ddapp\n' >"$R/program.txt"
  printf 'DDAPP_RUN=@PROGRAM@/run.sh\nDDAPP_PROGRAM=@PROGRAM@\n' >"$R/program.env"
  install -m 755 "$(ddapp)" "$P/bin/ddapp"
  install -m 755 "$HERE/runtime/run.sh" "$P/run.sh"
  install -m 755 "$HERE/runtime/game-run.sh" "$HERE/runtime/game-x86.sh" "$P/launcher/"
  install -m 644 "$HERE/runtime/frontend.sh" "$P/launcher/"
  build_frontend "$P/frontend"
  cp -a "$W" "$P/wine"; rm -f "$P/wine/.done"
  echo "$WINE_VERSION ($WINE_BRANCH)" >"$P/wine/version"
  mkdir -p "$P/dxvk"; cp -a "$D/x32" "$D/x64" "$D/version" "$P/dxvk/"
  gcc -O2 -Wall -shared -fPIC -fvisibility=hidden -o "$P/tools/ddgame-tmp.so" "$HERE/runtime/ddgame-tmp.c" -ldl
  x86_64-w64-mingw32-gcc -O2 -s -municode -mwindows -o "$P/tools/pickfolder.exe" "$HERE/runtime/pickfolder.c" -lshell32 -lole32 -luuid
  cp "$D/LICENSE" "$P/licenses/DXVK-LICENSE"
  cat >"$P/licenses/README" <<TXT
Wine $WINE_VERSION ($WINE_BRANCH) is WineHQ's build for Ubuntu 24.04
(https://dl.winehq.org/wine-builds/ubuntu/), unchanged apart from leaving out
the development tools and debug symbols. Wine is under the GNU LGPL 2.1 or
later; its source is at https://dl.winehq.org/wine/source/ and
https://gitlab.winehq.org/wine/wine-staging.

DXVK $DXVK_VERSION is built from Debian's source tarball
($DEBIAN/pool/main/d/dxvk/) with MinGW-w64 by tools/game-launchers/build.sh.
DXVK is under the zlib/libpng licence (DXVK-LICENSE).

ddgame-tmp.so, pickfolder.exe and the launcher window (frontend/) are
DeskDroid's (tools/game-launchers). The window uses Qt 6 (LGPL 3) from the
KDE runtime package, and the Orbitron and Chakra Petch fonts (SIL Open Font
License, frontend/share/ddgame-frontend/fonts).
TXT
  python3 "$HERE/pack.py" "$R" "$OUT/runtime-wine-$version.adpk"
}

game() { # <games/name folder>
  local g="$1" id name R P
  id=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["id"])' "$g/package.json")
  R="$OUT/stage/$id"; P="$R/program"
  rm -rf "$R"; mkdir -p "$P/bin" "$R/share/applications" "$R/share/metainfo" \
    "$R/share/icons/hicolor/scalable/apps" "$R/share/icons/hicolor/128x128/apps"
  python3 - "$g/package.json" "$R" <<'PY'
import json, sys, html
m = json.load(open(sys.argv[1])); R = sys.argv[2]; i = m["id"]
json.dump({"id": i, "name": m["name"], "summary": m["summary"], "version": m["version"],
           "needs": ["runtime-wine"], "kind": "game", "source": "deskdroid"},
          open(f"{R}/app.json", "w"), indent=1)
open(f"{R}/app.txt", "w").write(i + "\n")
open(f"{R}/share/applications/{i}.desktop", "w").write(f"""[Desktop Entry]
Type=Application
Name={m["name"]}
GenericName={m["generic_name"]}
Comment={m["comment"]}
Exec={i}
Icon={i}
Categories={m["categories"]}
Keywords={m["keywords"]}
StartupNotify=true
Actions=play;pick-folder;settings;winecfg;log;

[Desktop Action play]
Name=Play now
Exec={i} --play

[Desktop Action pick-folder]
Name=Choose the game's folder…
Exec={i} --pick-folder

[Desktop Action settings]
Name=Settings (graphics, window size, FPS)
Exec={i} --settings

[Desktop Action winecfg]
Name=Wine settings
Exec={i} --winecfg

[Desktop Action log]
Name=Show the log
Exec={i} --log
""")
open(f"{R}/share/metainfo/{i}.metainfo.xml", "w").write(f"""<?xml version="1.0" encoding="UTF-8"?>
<component type="desktop-application">
  <id>{i}</id>
  <name>{html.escape(m["name"])}</name>
  <summary>{html.escape(m["summary"])}</summary>
  <metadata_license>CC0-1.0</metadata_license>
  <description><p>{html.escape(m["description"])}</p></description>
  <launchable type="desktop-id">{i}.desktop</launchable>
  <releases><release version="{m["version"]}"/></releases>
</component>
""")
PY
  printf 'bin/ddapp\n' >"$R/program.txt"
  printf 'DDAPP_RUN=@PROGRAM@/run.sh\nDDAPP_PROGRAM=@PROGRAM@\n' >"$R/program.env"
  install -m 755 "$(ddapp)" "$P/bin/ddapp"
  install -m 755 "$HERE/launcher/run.sh" "$P/run.sh"
  install -m 644 "$g/game.conf" "$P/game.conf"
  [ -f "$g/game.sh" ] && install -m 644 "$g/game.sh" "$P/game.sh"
  [ -f "$g/front.sh" ] && install -m 644 "$g/front.sh" "$P/front.sh"
  rsvg-convert -w 256 -h 256 "$g/icon.svg" -o "$P/icon.png"
  cp "$g/icon.svg" "$R/share/icons/hicolor/scalable/apps/$id.svg"
  rsvg-convert -w 128 -h 128 "$g/icon.svg" -o "$R/share/icons/hicolor/128x128/apps/$id.png"
  local version
  version=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["version"])' "$g/package.json")
  python3 "$HERE/pack.py" "$R" "$OUT/$id-$version.adpk"
}

case "$WHAT" in
  runtime) runtime ;;
  games) for g in "$HERE"/games/*/; do game "${g%/}"; done ;;
  all) runtime; for g in "$HERE"/games/*/; do game "${g%/}"; done ;;
  *) echo "build.sh OUTDIR [runtime|games|all]" >&2; exit 2 ;;
esac
