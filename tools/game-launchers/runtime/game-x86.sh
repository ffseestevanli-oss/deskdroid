#!/bin/bash
# DeskDroid game launchers, the x86 half: runs one Windows game through Wine
# in DeskDroid's x86 system (FEX-Emu), with a Wine prefix of its own, the
# best graphics path the phone has, and the game's own tweaks.
#
# game-run.sh (the Android half) starts it through steam-x86.sh's `exec`,
# which gives it an X server (KWin's, else its own Xwayland), the x86
# environment and /tmp. It's part of the runtime-wine package, so a fix here
# reaches every game launcher without rebuilding them.
#
#   game-x86.sh run [ARGS]      set up what's missing, then start the game
#   game-x86.sh pick-folder     choose the game's folder again, then start it
#   game-x86.sh pick-only       choose the game's folder again (the launcher window)
#   game-x86.sh winecfg         Wine's settings for the game's prefix
#
# From game-run.sh: GAME_ID, GAME_PKG (the game package's program/ folder:
# game.conf, game.sh), WINE_RT (the runtime's program/ folder), GAME_DATA
# (the prefix, caches and logs), GAME_CONF (the person's settings file).
#
# game.conf (in the package) sets the defaults, the settings file overrides
# them. Both are shell. What they can set:
#   GAME_NAME="The Sims 3"
#   GAME_EXES="Game/Bin/TS3W.exe Game/Bin/TS3.exe"   relative to the game folder
#   GAME_SEARCH="The Sims 3|Sims 3"   folder names to look for
#   GAME_DIR=/path                    where the game is (saved after picking)
#   GAME_ARGS="..."                   arguments for the game
#   RENDERER=auto|dxvk|wined3d|software
#       auto: DXVK on Venus when the desktop runs a Venus server, else
#       WineD3D (OpenGL) on virgl, else WineD3D on llvmpipe
#   RESOLUTION=1280x720|native        a Wine desktop of that size, or none
#   FPS_LIMIT=30                      0 for none (DXVK only)
#   GPU_VENDOR_ID=10de GPU_DEVICE_ID=0e22 GPU_NAME="..." VRAM_MB=2048
#       the graphics card the game is told it has (games that pick their
#       settings from a list of known cards)
#   DXVK_EXTRA="d3d9.foo = bar;..."   more dxvk.conf lines, ;-separated
#   DLL_OVERRIDES="..."               more WINEDLLOVERRIDES
#   WINE_ENV="NAME=value NAME=value"  more environment for Wine
#   WINDOWS_VERSION=win10             winecfg's Windows version
# game.sh may define game_prepare (runs before each start, after the prefix
# and the game folder are known; it may change GAME_EXE and GAME_CWD) and
# game_check <folder> (whether a folder is the game's, beyond GAME_EXES).

set -u
# Wine's messages and ours go to the game's own log (game-run.sh's run.log).
[ -n "${GAME_LOG:-}" ] && exec >>"$GAME_LOG" 2>&1
say() { echo "game-x86 [$GAME_ID]: $*" >&2; }
# GAME_UI=window: the launcher window started this and shows what happened
# (the log, the crash window): no Wine message boxes.
die() { say "$*"; [ "${GAME_UI:-}" != window ] && [ -n "${WINEPREFIX:-}" ] && [ -d "$WINEPREFIX/drive_c" ] && tell "$GAME_NAME" "$*"; exit 1; }

: "${GAME_ID:?}" "${GAME_PKG:?}" "${WINE_RT:?}" "${GAME_DATA:?}" "${GAME_CONF:?}"
mode="${1:-run}"; [ $# -gt 0 ] && shift
pick=false; case "$mode" in pick-folder|pick-only) pick=true ;; esac

# Defaults, the game's, the person's.
GAME_NAME="$GAME_ID"; GAME_EXES=""; GAME_SEARCH=""; GAME_DIR=""; GAME_ARGS=""
RENDERER=auto; RESOLUTION=native; FPS_LIMIT=0
GPU_VENDOR_ID=""; GPU_DEVICE_ID=""; GPU_NAME=""; VRAM_MB=""
DXVK_EXTRA=""; DLL_OVERRIDES=""; WINE_ENV=""; WINDOWS_VERSION=win10
# shellcheck disable=SC1091
. "$GAME_PKG/game.conf"
[ -f "$GAME_PKG/game.sh" ] && . "$GAME_PKG/game.sh"
# shellcheck disable=SC1090
[ -f "$GAME_CONF" ] && . "$GAME_CONF"

WINE="$WINE_RT/wine/bin/wine"
[ -x "$WINE" ] || [ -f "$WINE" ] || die "Wine isn't in $WINE_RT (reinstall runtime-wine)"
export PATH="$WINE_RT/wine/bin:$PATH"
export WINEPREFIX="$GAME_DATA/prefix"
export WINEDEBUG="${WINEDEBUG:-fixme-all}"
# No Mono or Gecko download prompts, from the prefix's first start on and
# after a Wine update (games don't need them; a .NET game can say so in
# DLL_OVERRIDES and install Mono itself). The graphics DLLs are added below.
export WINEDLLOVERRIDES="mscoree=;mshtml="
# Wine finds its server under /tmp with calls deskdroid-tmp.so doesn't map,
# and Android won't let it make its DLLs' code executable in place: both are
# ddgame-tmp.so's (runtime/ddgame-tmp.c). The APK's own libddmask.so (an ARM
# library, FEX drops it only when it's alone) would make x86 ld.so complain
# at every Wine program: it's left out.
pre=""
IFS=: read -r -a _pre <<<"${LD_PRELOAD:-}"
for p in "${_pre[@]}"; do
  case "$p" in ''|*libddmask*|*/ddgame-tmp.so) ;; *) pre="${pre:+$pre:}$p" ;; esac
done
export LD_PRELOAD="${pre:+$pre:}$WINE_RT/tools/ddgame-tmp.so"
unset pre _pre p
mkdir -p "$GAME_DATA" "$GAME_DATA/cache"

# The person's settings file: made once with every setting commented out.
settings_file() {
  [ -f "$GAME_CONF" ] && return 0
  mkdir -p "${GAME_CONF%/*}"
  cat >"$GAME_CONF" <<CONF
# $GAME_NAME on DeskDroid: settings. Remove the # in front of a line to use it.
# The game's folder (the launcher asks for it the first time):
#GAME_DIR="/storage/emulated/0/Games/$GAME_NAME"
# Graphics: auto, dxvk (Vulkan, needs Venus), wined3d (OpenGL), software
#RENDERER=$RENDERER
# The game's window: a Wine desktop of this size, or native
#RESOLUTION=$RESOLUTION
# Frames per second at most (DXVK), 0 for no limit. Lower is cooler and lasts longer.
#FPS_LIMIT=$FPS_LIMIT
# Arguments for the game:
#GAME_ARGS="$GAME_ARGS"
CONF
}

# A setting saved in the person's file (replacing an earlier one).
save_setting() { # <NAME> <value>
  settings_file
  local tmp="$GAME_CONF.new"
  grep -v "^$1=" "$GAME_CONF" >"$tmp" 2>/dev/null
  printf '%s=%q\n' "$1" "$2" >>"$tmp"
  mv "$tmp" "$GAME_CONF"
}

# Windows' message boxes and folder picker (pickfolder.exe), in a Wine
# desktop window: without one, Wine's shell views are empty or crash in a
# new prefix. It writes the folder into a file (no stdout there).
PICK="$WINE_RT/tools/pickfolder.exe"
dialog() { "$WINE" explorer "/desktop=$GAME_ID-launcher,960x640" "$PICK" "$@" >/dev/null 2>&1; }
tell() { dialog tell "$1" "$2"; }

# --- the Wine prefix -------------------------------------------------------

prefix_ready() { [ -f "$WINEPREFIX/.deskdroid-ready" ]; }
make_prefix() {
  say "making the Wine prefix $WINEPREFIX (first start: this takes a few minutes)"
  mkdir -p "$WINEPREFIX"
  "$WINE" wineboot --init >&2 || die "Wine couldn't make its prefix (see the log)"
  "$WINE_RT/wine/bin/wineserver" -w
  # The phone's storage as D:, next to Z: (all of Android's /).
  if [ -d /storage/emulated/0 ]; then
    ln -sfn /storage/emulated/0 "$WINEPREFIX/dosdevices/d:"
  fi
  [ -n "$WINDOWS_VERSION" ] && "$WINE" winecfg -v "$WINDOWS_VERSION" >/dev/null 2>&1
  date >"$WINEPREFIX/.deskdroid-ready"
}

# --- the game's folder -----------------------------------------------------

# The game's main program in folder $1, or nothing.
exe_in() {
  local e f
  [ -d "$1" ] || return 1
  for e in $GAME_EXES; do
    if [ -f "$1/$e" ]; then echo "$1/$e"; return 0; fi
    # Folder names on phone storage may differ in case from the game's own.
    f=$(find "$1" -maxdepth 4 -ipath "$1/$e" -type f 2>/dev/null | head -n 1)
    [ -n "$f" ] && { echo "$f"; return 0; }
  done
  return 1
}

# The game's folder for a folder the person picked: it, or one above it
# (they picked Game/Bin), or one below (they picked the folder it's in).
game_root() {
  local d="$1" up
  for up in 0 1 2 3; do
    exe_in "$d" >/dev/null && { echo "$d"; return 0; }
    d=$(dirname "$d")
  done
  local sub
  while IFS= read -r sub; do
    exe_in "$sub" >/dev/null && { echo "$sub"; return 0; }
  done < <(find "$1" -mindepth 1 -maxdepth 3 -type d 2>/dev/null)
  return 1
}

# Places a copied game usually is.
search_game() {
  local base name
  local IFS_OLD="$IFS"
  for base in "$HOME/Games" "/storage/emulated/0/Games" "/storage/emulated/0/Download" \
    "/storage/emulated/0/Documents" "/storage/emulated/0" "$HOME/Downloads" "$HOME"; do
    [ -d "$base" ] || continue
    IFS='|'
    for name in $GAME_SEARCH; do
      IFS="$IFS_OLD"
      local d
      while IFS= read -r d; do
        game_root "$d" && return 0
      done < <(find "$base" -maxdepth 3 -type d -iname "$name" 2>/dev/null)
      IFS='|'
    done
    IFS="$IFS_OLD"
  done
  return 1
}

pick_game() {
  local tries=0 win unix root out="$GAME_DATA/picked.txt" text
  text="Choose the folder you copied $GAME_NAME into (the one with the game's files in it).

Your phone's storage is drive D:, and the whole system is drive Z:. The game files are yours: DeskDroid doesn't come with them."
  while [ $tries -lt 3 ]; do
    tries=$((tries + 1))
    rm -f "$out"
    dialog pick "Where is $GAME_NAME?" "$(winepath_w "$out")" "$text"
    win=$(tr -d '\r' <"$out" 2>/dev/null | head -n 1)
    [ -n "$win" ] || return 1
    unix=$("$WINE" winepath -u "$win" 2>/dev/null | tr -d '\r')
    say "picked $win ($unix)"
    root=$(game_root "$unix") && { echo "$root"; return 0; }
    text="That folder doesn't have $GAME_NAME in it (looked for $GAME_EXES there and in the folders around it). Choose another one."
  done
  return 1
}

find_game() {
  if [ -n "$GAME_DIR" ] && ! $pick && exe_in "$GAME_DIR" >/dev/null; then return 0; fi
  [ -n "$GAME_DIR" ] && ! $pick && say "the saved folder $GAME_DIR no longer has the game"
  local found=""
  if ! $pick; then
    found=$(search_game) && say "found the game in $found"
  fi
  [ -n "$found" ] || [ "${GAME_UI:-}" != window ] || die "$GAME_NAME's folder isn't where it was: choose it again in the launcher window"
  [ -n "$found" ] || found=$(pick_game) || die "$GAME_NAME's folder wasn't chosen. Open $GAME_NAME again to choose it."
  GAME_DIR="$found"
  save_setting GAME_DIR "$GAME_DIR"
}

# --- graphics --------------------------------------------------------------

R="${XDG_RUNTIME_DIR:-}"
# What the desktop's GPU server draws with (Display Settings, Graphics; the
# app writes gpu.env): zink is DeskDroid HD (dd-hd), venus dd-hd's Vulkan side.
GPU_BACKEND=$(sed -n 's/^DESKDROID_GPU_BACKEND=//p' "$R/gpu.env" 2>/dev/null | head -n 1)
venus_ok() { [ -n "$R" ] && [ -S "$R/venus.sock" ] && [ -f /usr/share/vulkan/icd.d/virtio_icd.json ]; }
virgl_ok() { [ -n "$R" ] && [ -S "$R/virgl.sock" ]; }

# Whether the x86 system's Venus driver (its own Mesa, not the desktop's)
# gets a Vulkan device from the desktop's server: vulkaninfo, once per
# desktop session (the socket's age) and x86 system. A DXVK start that found
# no device (see the end) marks it failed too.
VENUS_CHECK="$GAME_DATA/venus-check"
venus_key() { echo "$(cat /etc/deskdroid-x86-version 2>/dev/null) $(stat -c %Y "$R/venus.sock" 2>/dev/null)"; }
venus_works() {
  local key out res
  key=$(venus_key)
  if [ "$(sed -n 2p "$VENUS_CHECK" 2>/dev/null)" = "$key" ]; then
    [ "$(head -n 1 "$VENUS_CHECK")" = ok ]; return
  fi
  command -v vulkaninfo >/dev/null || return 0
  say "checking the x86 system's Venus driver (vulkaninfo, once per desktop start)"
  out=$(VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/virtio_icd.json VN_DEBUG=vtest VTEST_SOCKET_NAME="$R/venus.sock" \
    timeout 120 vulkaninfo --summary 2>&1)
  if echo "$out" | grep -qi 'deviceName.*venus'; then res=ok; else res=failed; fi
  printf '%s\n%s\n' "$res" "$key" >"$VENUS_CHECK"
  say "Venus from the x86 system: $res"
  [ "$res" = failed ] && echo "$out" | tail -n 15 | sed 's/^/  vulkaninfo: /' >&2
  [ "$res" = ok ]
}

choose_renderer() {
  local r="$RENDERER"
  if [ "$r" = auto ]; then
    if venus_ok && venus_works; then r=dxvk; elif virgl_ok; then r=wined3d; else r=software; fi
  fi
  if [ "$r" = dxvk ] && ! venus_ok; then
    say "DXVK needs the desktop's Venus server (Display Settings: DeskDroid HD Venus); using WineD3D"
    if virgl_ok; then r=wined3d; else r=software; fi
  fi
  RENDERER_USED="$r"
  unset VK_ICD_FILENAMES VK_DRIVER_FILES VN_DEBUG MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_ALWAYS_SOFTWARE
  case "$r" in
    dxvk)
      # Venus: Vulkan to the APK's server, which runs it on the phone's
      # driver; frames are copied into the X window (no dma-buf to KWin's X).
      export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/virtio_icd.json VN_DEBUG=vtest \
        VTEST_SOCKET_NAME="$R/venus.sock" MESA_VK_WSI_DEBUG=sw
      say "graphics: DXVK on DeskDroid HD Venus (the phone's Vulkan driver)" ;;
    wined3d)
      if virgl_ok; then
        export GALLIUM_DRIVER=virpipe LIBGL_ALWAYS_SOFTWARE=1 VTEST_SOCKET_NAME="$R/virgl.sock"
        if [ "$GPU_BACKEND" = zink ]; then
          say "graphics: WineD3D (OpenGL) on DeskDroid HD (dd-hd: Zink on the phone's Vulkan driver)"
        else
          say "graphics: WineD3D (OpenGL) on virgl (the phone's GLES driver, backend ${GPU_BACKEND:-unknown})"
          # Desktop OpenGL games want dd-hd; say so once.
          if [ "${GAME_UI:-}" != window ] && [ ! -e "$GAME_DATA/dd-hd-hint" ] && [ -d "$WINEPREFIX/drive_c" ]; then
            : >"$GAME_DATA/dd-hd-hint"
            tell "$GAME_NAME" "$GAME_NAME runs best with DeskDroid HD (dd-hd). The desktop draws with Android's GLES driver now: choose DeskDroid HD in Display Settings (Graphics), then open $GAME_NAME again. It starts anyway this time." &
          fi
        fi
      else
        export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe
        say "graphics: WineD3D on llvmpipe (no GPU server is running)"
      fi ;;
    software)
      export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe
      say "graphics: WineD3D on llvmpipe (software)" ;;
    *) die "RENDERER=$r isn't one of auto, dxvk, wined3d, software" ;;
  esac
}

DXVK_DLLS="d3d9 d3d8 d3d11 d3d10core dxgi"
setup_dxvk() {
  local stamp="$WINEPREFIX/.deskdroid-dxvk" want
  want=$(cat "$WINE_RT/dxvk/version" 2>/dev/null)
  if [ "$(cat "$stamp" 2>/dev/null)" != "$want" ]; then
    local d
    for d in $DXVK_DLLS; do
      cp -f "$WINE_RT/dxvk/x64/$d.dll" "$WINEPREFIX/drive_c/windows/system32/$d.dll" 2>/dev/null
      cp -f "$WINE_RT/dxvk/x32/$d.dll" "$WINEPREFIX/drive_c/windows/syswow64/$d.dll" 2>/dev/null
    done
    echo "$want" >"$stamp"
    say "DXVK $want in the prefix"
  fi
  local conf="$GAME_DATA/dxvk.conf"
  {
    echo "# Written by DeskDroid's game launcher at each start: change game.conf or $GAME_CONF instead."
    [ -n "$GPU_VENDOR_ID" ] && echo "d3d9.customVendorId = $GPU_VENDOR_ID" && echo "dxgi.customVendorId = $GPU_VENDOR_ID"
    [ -n "$GPU_DEVICE_ID" ] && echo "d3d9.customDeviceId = $GPU_DEVICE_ID" && echo "dxgi.customDeviceId = $GPU_DEVICE_ID"
    [ -n "$GPU_NAME" ] && echo "d3d9.customDeviceDesc = \"$GPU_NAME\"" && echo "dxgi.customDeviceDesc = \"$GPU_NAME\""
    [ -n "$VRAM_MB" ] && echo "d3d9.maxAvailableMemory = $VRAM_MB" && echo "dxgi.maxDeviceMemory = $VRAM_MB"
    if [ "${FPS_LIMIT:-0}" -gt 0 ] 2>/dev/null; then
      echo "d3d9.maxFrameRate = $FPS_LIMIT"; echo "dxgi.maxFrameRate = $FPS_LIMIT"
    fi
    echo "$DXVK_EXTRA" | tr ';' '\n' | sed 's/^ *//;/^$/d'
  } >"$conf"
  export DXVK_CONFIG_FILE="$conf" DXVK_STATE_CACHE_PATH="$GAME_DATA/cache" DXVK_LOG_PATH="$GAME_DATA"
  local o="" d
  for d in $DXVK_DLLS; do o="$o${o:+,}$d"; done
  OVERRIDES="$o=n,b"
}

# WineD3D: the same graphics card for games that look it up.
setup_wined3d() {
  local d
  OVERRIDES=""
  for d in $DXVK_DLLS; do OVERRIDES="$OVERRIDES${OVERRIDES:+,}$d"; done
  OVERRIDES="$OVERRIDES=b"
  local reg="$GAME_DATA/wined3d.reg"
  {
    echo "REGEDIT4"; echo
    echo "[HKEY_CURRENT_USER\\Software\\Wine\\Direct3D]"
    [ -n "$GPU_VENDOR_ID" ] && printf '"VideoPciVendorID"=dword:%08x\n' "0x$GPU_VENDOR_ID"
    [ -n "$GPU_DEVICE_ID" ] && printf '"VideoPciDeviceID"=dword:%08x\n' "0x$GPU_DEVICE_ID"
    [ -n "$VRAM_MB" ] && printf '"VideoMemorySize"="%s"\n' "$VRAM_MB"
    echo
  } >"$reg"
  "$WINE" regedit /S "$(winepath_w "$reg")" >/dev/null 2>&1
}

winepath_w() { "$WINE" winepath -w "$1" 2>/dev/null | tr -d '\r'; }

# --- start -----------------------------------------------------------------

settings_file
prefix_ready || make_prefix

if [ "$mode" = winecfg ]; then
  exec "$WINE" winecfg
fi

find_game
[ "$mode" = pick-only ] && exit 0
GAME_EXE=$(exe_in "$GAME_DIR")
GAME_CWD=$(dirname "$GAME_EXE")

choose_renderer
OVERRIDES=""
if [ "$RENDERER_USED" = dxvk ]; then setup_dxvk; else setup_wined3d; fi
export WINEDLLOVERRIDES="mscoree=;mshtml=;$OVERRIDES${DLL_OVERRIDES:+;$DLL_OVERRIDES}"
for kv in $WINE_ENV; do export "${kv?}"; done

if declare -F game_prepare >/dev/null; then
  game_prepare || die "$GAME_NAME's setup step failed (see the log)"
fi

cd "$GAME_CWD" || die "can't open $GAME_CWD"
say "starting $GAME_EXE $GAME_ARGS (WINEDLLOVERRIDES=$WINEDLLOVERRIDES)"
# shellcheck disable=SC2086
if [ "$RESOLUTION" != native ] && [ -n "$RESOLUTION" ]; then
  "$WINE" explorer "/desktop=$GAME_ID,$RESOLUTION" "$GAME_EXE" $GAME_ARGS "$@"
else
  "$WINE" "$GAME_EXE" $GAME_ARGS "$@"
fi
status=$?
"$WINE_RT/wine/bin/wineserver" -w
say "$GAME_NAME exited ($status)"
# DXVK found no Vulkan device on Venus: WineD3D from the next start on (in
# auto), until the desktop starts again.
if [ "$RENDERER_USED" = dxvk ] && cat "$GAME_DATA"/*_d3d9.log "$GAME_DATA"/*_dxgi.log 2>/dev/null |
  grep -q 'Failed to create Vulkan instance\|No adapters found\|Failed to create device'; then
  say "DXVK found no Vulkan device through Venus: the next start uses WineD3D (RENDERER=dxvk in the settings forces it)"
  printf 'failed\n%s\n' "$(venus_key)" >"$VENUS_CHECK"
fi
exit $status
