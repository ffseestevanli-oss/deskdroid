#!/bin/bash
# The x86 half of deskdroid-steam: runs in DeskDroid's x86 system under
# FEX-Emu, where / is files/x86/rootfs (Ubuntu 24.04 for x86) and paths that
# aren't there (the app's files, $HOME) are Android's.
#   steam-x86.sh setup        downloads Valve's Steam bootstrap into ~/.local/share/Steam
#   steam-x86.sh run [ARGS]   starts an X server (Xwayland) and Steam in it
#   steam-x86.sh reset        Steam's own --reset: all but the games and userdata
#   steam-x86.sh exec FILE [ARGS]   any x86 Linux program, with an X server
#   steam-x86.sh wine FILE [ARGS]   a Windows program through Proton (or Wine)
#   steam-x86.sh wine-tool winecfg|uninstaller|explorer [PREFIX]
#
# Steam's windows are X11: they go to KWin's X server, as desktop windows,
# when KWin has one. Otherwise Xwayland from the x86 system runs as one
# window on the desktop ("rootful"), and Steam draws inside it. Its size:
# ~/.config/deskdroid-steam-geometry (WIDTHxHEIGHT, or "fullscreen"). Extra Steam arguments: ~/.config/deskdroid-steam-args.
# Extra variables (NAME=value lines, e.g. STEAM_FORCE_CLIENT=ubuntu12_32):
# ~/.config/deskdroid-steam-env.

STEAMDIR=$HOME/.local/share/Steam
DEB_URL=${DESKDROID_STEAM_DEB:-https://repo.steampowered.com/steam/archive/stable/steam_latest.deb}
# Chromium (steamwebhelper) can't use its sandbox here (no user namespaces on
# Android) and has no GPU (x86 Mesa draws on the CPU).
STEAM_ARGS="-no-cef-sandbox -cef-disable-gpu -cef-disable-gpu-compositing"
DISPLAY_NUM=7

say() { echo "steam-x86: $*" >&2; }
die() { splash "failed: $*"; say "$*"; exit 1; }

# The launch splash (deskdroid-steam, steam-assistant --splash): a new line
# in its file is what it shows; "done" closes it. Each step also goes to the
# log with the seconds since the menu entry was tapped, to see where the
# time goes.
splash() {
  if [ -n "${DESKDROID_STEAM_T0:-}" ]; then
    say "+$(($(date +%s) - DESKDROID_STEAM_T0))s: $*"
  fi
  [ -n "${DESKDROID_STEAM_SPLASH:-}" ] && echo "$*" >>"$DESKDROID_STEAM_SPLASH"
  return 0
}

# Closes the splash when Steam's first window shows on KWin's X server (its
# update dialog, the sign-in or the Steam window): one xprop watching the
# list of windows KWin keeps (_NET_CLIENT_LIST), each new window's class
# checked once. Windows already there (another X11 program's) don't count.
splash_watch() {
  [ -n "${DESKDROID_STEAM_SPLASH:-}" ] || return 0
  (
    seen=" $(xprop -root _NET_CLIENT_LIST 2>/dev/null | grep -o '0x[0-9a-f]*' | tr '\n' ' ') "
    coproc SPY { exec xprop -root -spy _NET_CLIENT_LIST 2>/dev/null; }
    trap 'kill "$SPY_PID" 2>/dev/null; exit 0' TERM
    while IFS= read -r line <&"${SPY[0]}"; do
      for id in $(echo "$line" | grep -o '0x[0-9a-f]*'); do
        case "$seen" in *" $id "*) continue ;; esac
        seen="$seen$id "
        case "$(xprop -id "$id" WM_CLASS 2>/dev/null)" in
          *[Ss][Tt][Ee][Aa][Mm]*)
            splash "Steam's first window is up"
            splash done
            kill "$SPY_PID" 2>/dev/null
            exit 0 ;;
        esac
      done
    done
  ) &
  SPLASH_WATCH=$!
}

# The desktop's settings are for Android's Qt and KDE; x86 programs get the
# x86 system's.
clean_env() {
  unset QT_PLUGIN_PATH QML_IMPORT_PATH QT_QPA_PLATFORM QT_QPA_PLATFORMTHEME QT_QPA_FONTDIR \
    QT_QUICK_CONTROLS_STYLE QT_QUICK_BACKEND QT_WAYLAND_CLIENT_BUFFER_INTEGRATION QT_LOGGING_RULES \
    QT_DISABLE_SHADER_DISK_CACHE QML_XHR_ALLOW_FILE_READ FONTCONFIG_FILE XKB_CONFIG_ROOT \
    GDK_BACKEND GSETTINGS_BACKEND KDE_DEBUG LD_LIBRARY_PATH LD_PRELOAD \
    VK_ICD_FILENAMES VN_DEBUG MESA_LOADER_DRIVER_OVERRIDE
  export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
  export XDG_DATA_DIRS=/usr/local/share:/usr/share XDG_CONFIG_DIRS=/etc/xdg SHELL=/bin/bash
  export USER=deskdroid LOGNAME=deskdroid
  # The desktop's pointer (System Settings, Cursors: kcminputrc; Breeze
  # unless it says otherwise) for X11 programs too: Steam and games drew X's
  # own small arrow. XCURSOR_PATH stays the desktop's (cursor themes are
  # pictures, the same for x86 programs). The size is set where the desktop's
  # scale is known (kwin_x): X11 windows are in the screen's own pixels.
  CURSOR_THEME=$(sed -n '/^\[Mouse\]/,/^\[/{s/^cursorTheme *= *//p}' "${XDG_CONFIG_HOME:-$HOME/.config}/kcminputrc" 2>/dev/null | tail -n 1)
  CURSOR_SIZE=$(sed -n '/^\[Mouse\]/,/^\[/{s/^cursorSize *= *//p}' "${XDG_CONFIG_HOME:-$HOME/.config}/kcminputrc" 2>/dev/null | tail -n 1)
  case "$CURSOR_SIZE" in '' | *[!0-9]*) CURSOR_SIZE=24 ;; esac
  export XCURSOR_THEME="${CURSOR_THEME:-breeze_cursors}" XCURSOR_SIZE="$CURSOR_SIZE"
  # FEX's x86 system is read-only for new folders: mkdir and most other
  # changes go to Android's own paths, and Android has no /tmp. Temporary
  # files go to a folder in the app's files instead.
  export TMPDIR="$HOME/.cache/deskdroid-x86-tmp"
  mkdir -p "$TMPDIR"
  # By a short name (~/.xt, a link to it). A socket's path may be 107
  # characters long, and Chromium puts one at
  # $TMPDIR/.org.chromium.Chromium.XXXXXX/SingletonSocket: under the full
  # name that is 106 or more, and Steam's web helper stops at Chromium's
  # CHECK that it fits (SIGTRAP in ProcessSingleton::Create, a second in).
  if ln -sfn .cache/deskdroid-x86-tmp "$HOME/.xt" 2>/dev/null && [ -d "$HOME/.xt/" ]; then
    TMPDIR="$HOME/.xt"
  fi
  # Programs that use /tmp by name (Steam's crash handler stops Steam when it
  # can't make /tmp/dumps) get this folder instead: deskdroid-tmp.so (the
  # source is fex/xtmp.c) maps /tmp to $DESKDROID_TMP in the C library's
  # calls. glibc picks the 32- or 64-bit build ($LIB) for each program.
  export DESKDROID_TMP="$TMPDIR"
  export LD_PRELOAD="${DESKDROID_X86:-$(dirname "$0")/..}/bin/\$LIB/deskdroid-tmp.so"
  # Steam starts its web helper (its store and library) through the Steam
  # Linux Runtime's container, which Android can't make. steamwebhelper.sh
  # takes the runtime's folder from this variable: DeskDroid's stand-in
  # (steamrt/_v2-entry-point) runs the helper directly.
  # ~/.config/deskdroid-steam-real-rt keeps Steam's own.
  if [ ! -e "$HOME/.config/deskdroid-steam-real-rt" ]; then
    export STEAM_RUNTIME_STEAMRT="${DESKDROID_X86:-$(dirname "$0")/..}/bin/steamrt"
  fi
  # Software OpenGL (llvmpipe): Android's GPU drivers aren't x86 ones.
  export LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe
}

# Steam's own icon for the menu and the taskbar: Valve's package has it
# (usr/share/icons/hicolor/<size>/apps/steam.png), the bootstrap doesn't. It
# goes to ~/.local/share/icons, and the menu entry X86.kt writes names the
# 256 one by its path (from the next desktop start by itself; here at once).
ICON_DIR=$HOME/.local/share/icons/hicolor
STEAM_ICON=$ICON_DIR/256x256/apps/steam.png

steam_icon_from() { # <unpacked package>
  local f size
  for f in "$1"/usr/share/icons/hicolor/*/apps/steam.png; do
    [ -f "$f" ] || continue
    size=${f%/apps/steam.png}; size=${size##*/}
    mkdir -p "$ICON_DIR/$size/apps" && cp -f "$f" "$ICON_DIR/$size/apps/steam.png"
  done
  [ -f "$STEAM_ICON" ] || return 1
  local entry="$HOME/.local/share/applications/deskdroid-steam.desktop"
  [ -f "$entry" ] && sed -i "s|^Icon=.*|Icon=$STEAM_ICON|" "$entry"
  say "Steam's icon is in $ICON_DIR"
}

# A Steam set up before DeskDroid kept the icon: Valve's package once more
# (20 MB), in the background, only for the icon. Nothing depends on it.
steam_icon() {
  [ -f "$STEAM_ICON" ] && return 0
  (
    tmp=$(mktemp -d) || exit 0
    curl -fsL --retry 2 --connect-timeout 30 --speed-limit 1024 --speed-time 60 -o "$tmp/steam.deb" "$DEB_URL" \
      && dpkg-deb -x "$tmp/steam.deb" "$tmp/deb" && steam_icon_from "$tmp/deb"
    rm -rf "$tmp"
  ) >/dev/null 2>&1 &
}

setup() {
  local tmp
  tmp=$(mktemp -d) || die "no temporary folder"
  say "downloading Valve's Steam bootstrap"
  curl -fL --retry 3 --connect-timeout 30 --speed-limit 1024 --speed-time 120 -o "$tmp/steam.deb" "$DEB_URL" || { rm -rf "$tmp"; die "couldn't download Steam (offline?)"; }
  dpkg-deb -x "$tmp/steam.deb" "$tmp/deb" || { rm -rf "$tmp"; die "the Steam download is damaged, try again"; }
  local boot
  boot=$(ls "$tmp"/deb/usr/lib/steam/bootstraplinux_ubuntu12_32.tar.xz 2>/dev/null | head -n 1)
  [ -f "$boot" ] || { rm -rf "$tmp"; die "no bootstrap in Valve's package"; }
  mkdir -p "$STEAMDIR"
  tar -xJf "$boot" -C "$STEAMDIR" || { rm -rf "$tmp"; die "couldn't unpack Steam"; }
  cp "$boot" "$STEAMDIR/bootstrap.tar.xz"
  steam_icon_from "$tmp/deb" || say "no icon in Valve's package"
  rm -rf "$tmp"
  [ -f "$STEAMDIR/steam.sh" ] || die "no steam.sh in Valve's bootstrap"
  chmod +x "$STEAMDIR/steam.sh"
  say "Steam bootstrap installed in $STEAMDIR"
}

# KWin's own X server (its Xwayland support, NativeDesk.kt): each X11 window
# is a desktop window like any other, with KWin's title bar, in the taskbar.
# Its lock files are in $XDG_RUNTIME_DIR (.X<n>-lock, holding Xwayland's
# pid); X clients reach it at DISPLAY=:<n> (the same check as adpk-run.sh's
# for Flatpak apps). KWin lets the desktop's user in without a key.
kwin_x() {
  local lock n lpid
  [ -f "$HOME/.config/deskdroid-steam-own-x" ] && return 1
  for lock in "${XDG_RUNTIME_DIR:-/nonexistent}"/.X*-lock; do
    [ -f "$lock" ] || continue
    n="${lock##*/.X}"; n="${n%-lock}"
    case "$n" in '' | *[!0-9]*) continue ;; esac
    lpid=$(tr -cd '0-9' <"$lock" 2>/dev/null)
    [ -n "$lpid" ] && kill -0 "$lpid" 2>/dev/null || continue
    export DISPLAY=":$n"
    unset XAUTHORITY
    say "using KWin's X server on :$n (Steam's windows are desktop windows)"
    # KWin draws X11 windows at the size they ask for and leaves scaling to
    # the program: the desktop's scale is [Xwayland] Scale in kwinrc, or what
    # KWin tells X programs (Xft.dpi, 96 a unit) when kwinrc doesn't say.
    local xs width cap scale
    xs=$(sed -n '/^\[Xwayland\]/,/^\[/{s/^Scale *= *//p}' "${XDG_CONFIG_HOME:-$HOME/.config}/kwinrc" 2>/dev/null | tail -n 1)
    case "$xs" in '' | *[!0-9.]*) xs=$(xrdb -query 2>/dev/null | awk '/^Xft\.dpi:/ { printf "%.2f", $2 / 96 }') ;; esac
    case "$xs" in '' | *[!0-9.]*) xs=1 ;; esac
    # Steam's main window is at least 1080 wide at 1x and twice that at 2x. A
    # window wider than the screen froze the whole desktop on the phone
    # (Plasma 6.8, 2x on a screen 1080 wide), so the scale stops where the
    # window still fits, in quarter steps, never under 1. It is always given,
    # 1 too: Steam's own "Scale text and icons to match monitor settings"
    # would pick the desktop's scale by itself otherwise.
    width=$(xdpyinfo 2>/dev/null | awk '/dimensions:/ { split($2, d, "x"); print d[1]; exit }')
    case "$width" in '' | *[!0-9]*) width=0 ;; esac
    # ~/.config/deskdroid-steam-scale: "desktop" for the desktop's scale as it
    # is (no stop at the screen's width), or a number of your own.
    local own=""
    [ -f "$HOME/.config/deskdroid-steam-scale" ] && own=$(head -n 1 "$HOME/.config/deskdroid-steam-scale" | tr -d ' \t\r')
    scale=$(awk -v s="$xs" -v w="$width" -v own="$own" 'BEGIN {
      if (own ~ /^[0-9.]+$/ && own + 0 >= 0.5) s = own
      else if (own != "desktop" && w > 0) { cap = int(w / 1080 * 4) / 4; if (s > cap) s = cap }
      if (s < 1 && own !~ /^[0-9.]+$/) s = 1
      printf "%g", s }')
    # The pointer at the desktop's scale, whatever Steam's own ends up as.
    export XCURSOR_SIZE=$(awk -v c="${CURSOR_SIZE:-24}" -v s="$xs" 'BEGIN { printf "%d", c * s + 0.5 }')
    export STEAM_FORCE_DESKTOPUI_SCALING="${STEAM_FORCE_DESKTOPUI_SCALING:-$scale}"
    # The client's own windows take the scale as an argument too, and its
    # GTK dialogs (GTK: whole numbers, the rest as text size) from GDK_SCALE.
    STEAM_ARGS="$STEAM_ARGS -forcedesktopscaling $STEAM_FORCE_DESKTOPUI_SCALING"
    local whole="${scale%%.*}"; [ "${whole:-0}" -ge 1 ] 2>/dev/null || whole=1
    export GDK_SCALE="${GDK_SCALE:-$whole}"
    export GDK_DPI_SCALE="${GDK_DPI_SCALE:-$(awk -v s="$scale" -v w="$whole" 'BEGIN { printf "%.3f", s / w }')}"
    say "pointer $XCURSOR_THEME at $XCURSOR_SIZE"
    say "desktop scale $xs, screen ${width} wide: Steam at $STEAM_FORCE_DESKTOPUI_SCALING (STEAM_FORCE_DESKTOPUI_SCALING, -forcedesktopscaling, GDK_SCALE $GDK_SCALE)"
    return 0
  done
  return 1
}

# Xwayland as one window on the desktop, unless it's already up: when KWin
# has no X server (or ~/.config/deskdroid-steam-own-x exists).
start_x() {
  kwin_x && return 0
  export DISPLAY=:$DISPLAY_NUM
  # No /tmp here (see clean_env): Xwayland listens on its abstract socket,
  # which X clients try first, and keeps no lock file (-nolock). -pn: the X
  # server stops when one of its sockets fails (the /tmp one always does
  # here) unless it's told to carry on with the others. -nolock works only
  # for root: deskdroid-xroot.so makes Xwayland see itself as root (it changes
  # nothing else; the source is fex/xroot.c). -noreset: an X server starts
  # over each time its last client leaves (the xdpyinfo check below is one),
  # and Xwayland crashes doing that here.
  # Seeing itself as root, Xwayland would let in only root's programs without
  # a key: X clients use the key in $XAUTHORITY, made when Xwayland starts.
  export XAUTHORITY="$HOME/.cache/deskdroid-x86-Xauthority"
  local first
  if first=$(xdpyinfo 2>&1 >/dev/null); then
    say "using the X display :$DISPLAY_NUM that's already up"
    return 0
  fi
  say "no X display :$DISPLAY_NUM yet ($first)"
  [ -n "${WAYLAND_DISPLAY:-}" ] || export WAYLAND_DISPLAY=wayland-0
  local geometry="1280x800" size
  [ -f "$HOME/.config/deskdroid-steam-geometry" ] && geometry=$(head -n 1 "$HOME/.config/deskdroid-steam-geometry")
  if [ "$geometry" = fullscreen ]; then size="-fullscreen"; else size="-geometry $geometry"; fi
  local decorate=""
  Xwayland -help 2>&1 | grep -q -- '-decorate' && decorate="-decorate"
  say "starting Xwayland :$DISPLAY_NUM ($geometry)"
  local xroot="${DESKDROID_X86:-$(dirname "$0")/..}/bin/deskdroid-xroot.so"
  [ -f "$xroot" ] || say "no $xroot: Xwayland will stop at its lock file"
  [ -n "${XDG_RUNTIME_DIR:-}" ] || export XDG_RUNTIME_DIR="$TMPDIR"
  rm -f "$XAUTHORITY"; : >"$XAUTHORITY"
  xauth -q -f "$XAUTHORITY" add ":$DISPLAY_NUM" . "$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')" \
    || die "couldn't make the X key (xauth)"
  # Through the x86 loader (--preload) rather than LD_PRELOAD, which FEX would
  # pass on to Android's side too.
  # shellcheck disable=SC2086
  /lib64/ld-linux-x86-64.so.2 --preload "$xroot" "$(command -v Xwayland)" \
    :$DISPLAY_NUM $size $decorate -auth "$XAUTHORITY" -nolisten tcp -nolock -pn -noreset &
  XPID=$!
  # Every x86 program starts slowly under FEX the first time (xdpyinfo too),
  # so the wait is by the clock. The last error says why X clients can't
  # connect, if they can't.
  local deadline=$(($(date +%s) + 120)) err="" tries=0
  while [ "$(date +%s)" -lt "$deadline" ]; do
    err=$(xdpyinfo 2>&1 >/dev/null) && { say "X display :$DISPLAY_NUM is ready"; OWN_X=1; return 0; }
    tries=$((tries + 1))
    kill -0 $XPID 2>/dev/null || die "Xwayland exited (see above); X clients said: $err"
    sleep 1
  done
  say "X clients can't connect to Xwayland after $tries tries; the last one said: $err"
  say "abstract X sockets: $(grep -c '@/tmp/.X11-unix/X' /proc/net/unix 2>/dev/null)"
  kill "$XPID" 2>/dev/null
  die "Xwayland didn't get ready in 2 minutes"
}

# Steam hands its arguments to the Steam that's already running and exits
# ("Steam is already running, exiting (command line was forwarded)") when
# ~/.steam/steam.pid names a live process. Android reuses process numbers
# quickly, so after Steam stops without cleaning up (a crash, the desktop
# closing) that number is often some other program by now. Only a process
# that is Steam's client keeps the file.
stale_pid() {
  local f="$HOME/.steam/steam.pid" pid cmd
  [ -f "$f" ] || return 0
  pid=$(tr -cd '0-9' <"$f" 2>/dev/null)
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; then
    cmd=$(tr '\0' ' ' <"/proc/$pid/cmdline" 2>/dev/null)
    case "$cmd" in
      *ubuntu12_32/steam* | *ubuntu12_64/steam* | *steamrt64/steam*)
        say "Steam is already running (process $pid: $cmd)"
        return 0 ;;
    esac
    say "~/.steam/steam.pid names process $pid, which isn't Steam (${cmd:-unknown}): removing it"
  else
    say "~/.steam/steam.pid names process ${pid:-?}, which has stopped: removing it"
  fi
  rm -f "$f"
}

# Steam's new 64-bit client (steamrt64, "SteamRT3") re-runs itself inside
# pressure-vessel, a bubblewrap container, which can't be made on Android
# (pressure-vessel-wrap: "opendir(/proc/self/root): Permission denied"), so
# Steam ends with exit 2 straight after its update. Valve's own opt-out file
# keeps the client that runs without a container. ~/.config/deskdroid-steam-rt3
# lets the new client try anyway.
steamrt_off() {
  local f="$STEAMDIR/.steam-disable-steamrt64-client"
  if [ -e "$HOME/.config/deskdroid-steam-rt3" ]; then
    rm -f "$f"
  elif [ ! -e "$f" ]; then
    : >"$f" && say "using Steam's client without a container ($f)"
  fi
}

# Games start through a Steam Linux Runtime too (Proton through
# "SteamLinuxRuntime_4" or "_sniper", native games through "_soldier"): each
# is a folder in a Steam library whose _v2-entry-point makes the same
# container, and the game ends within a second ("pressure-vessel-wrap: E:
# opendir(/proc/self/root): Permission denied"). Steam takes that file by its
# place, so a small script goes there that hands over to DeskDroid's stand-in
# (steamrt/_v2-entry-point) with that runtime's own libraries; Steam's file
# stays beside it as _v2-entry-point.steam. Steam puts its own back when it
# updates a runtime or checks its files: done again at each start, and every
# half minute while Steam runs (a runtime it has just downloaded).
# ~/.config/deskdroid-steam-real-rt keeps Steam's own.
steamrt_games() {
  [ -e "$HOME/.config/deskdroid-steam-real-rt" ] && return 0
  local standin lib rt f
  standin="$(cd "${DESKDROID_X86:-$(dirname "$0")/..}/bin/steamrt" 2>/dev/null && pwd)/_v2-entry-point"
  [ -f "$standin" ] || return 0
  {
    echo "$STEAMDIR"
    sed -n 's/^[[:space:]]*"path"[[:space:]]*"\(.*\)"[[:space:]]*$/\1/p' "$STEAMDIR/steamapps/libraryfolders.vdf" 2>/dev/null
  } | sort -u | while IFS= read -r lib; do
    for rt in "$lib"/steamapps/common/SteamLinuxRuntime*; do
      f="$rt/_v2-entry-point"
      [ -f "$f" ] || continue
      grep -q '^# DeskDroid stand-in' "$f" 2>/dev/null && continue
      mv -f "$f" "$f.steam" || continue
      {
        echo '#!/bin/sh'
        echo '# DeskDroid stand-in (steam-x86.sh steamrt_games): no container on Android.'
        echo "# Steam's own file is _v2-entry-point.steam."
        echo 'DESKDROID_STEAMRT_REAL="$(cd "$(dirname "$0")" && pwd)"'
        echo 'export DESKDROID_STEAMRT_REAL'
        echo "exec '$standin' \"\$@\""
      } >"$f" && chmod 755 "$f" && say "games of ${rt##*/} run without its container"
    done
  done
}

run() {
  [ -f "$STEAMDIR/steam.sh" ] || die "Steam isn't set up (run deskdroid-steam in Konsole)"
  local extra=""
  [ -f "$HOME/.config/deskdroid-steam-args" ] && extra=$(head -n 1 "$HOME/.config/deskdroid-steam-args")
  XPID="" OWN_X=""
  splash "Preparing Steam"
  stale_pid
  steamrt_off
  start_x
  splash "Connected to the desktop's X server"
  # Steam's windows go to Xwayland, not straight to the desktop's Wayland.
  unset WAYLAND_DISPLAY
  export SDL_VIDEODRIVER=x11 SDL_VIDEO_DRIVER=x11
  export STEAMSCRIPT="$STEAMDIR/steam.sh"
  if [ -f "$HOME/.config/deskdroid-steam-env" ]; then
    set -a
    # shellcheck disable=SC1091
    . "$HOME/.config/deskdroid-steam-env"
    set +a
  fi
  cd "$STEAMDIR" || die "no $STEAMDIR"
  steam_icon
  # Games' runtimes (steamrt_games) are looked at in the background: no game
  # starts before Steam's window is up, and it is a dozen x86 programs less
  # before Steam itself starts.
  ( steamrt_games; while sleep 30; do steamrt_games; done ) &
  local watch=$!
  splash "Starting Steam (it checks for updates first)"
  # Rootful Xwayland: its window is what shows first, and Steam draws in it.
  SPLASH_WATCH=""
  if [ -n "$OWN_X" ]; then splash done; else splash_watch; fi
  say "starting Steam: steam.sh $STEAM_ARGS $extra $*"
  # shellcheck disable=SC2086
  "$STEAMDIR/steam.sh" $STEAM_ARGS $extra "$@"
  local status=$?
  kill "$watch" 2>/dev/null
  [ -n "$SPLASH_WATCH" ] && kill "$SPLASH_WATCH" 2>/dev/null
  splash "Steam exited ($status)"
  splash done
  say "Steam exited ($status)"
  [ -n "$XPID" ] && kill "$XPID" 2>/dev/null
  return $status
}

# Steam's own --reset (steam.sh): everything in STEAMDIR but the games, the
# players' data and the bootstrap goes, then the bootstrap is unpacked again.
reset() {
  [ -f "$STEAMDIR/bootstrap.tar.xz" ] || die "no bootstrap.tar.xz in $STEAMDIR (uninstall and set up Steam again)"
  local f
  for f in "$STEAMDIR"/* "$STEAMDIR"/.[!.]*; do
    [ -e "$f" ] || [ -L "$f" ] || continue
    case "${f##*/}" in steamapps | userdata | bootstrap.tar.xz) ;; *) rm -rf "$f" ;; esac
  done
  tar -xJf "$STEAMDIR/bootstrap.tar.xz" -C "$STEAMDIR" || die "couldn't unpack Steam's bootstrap"
  chmod +x "$STEAMDIR/steam.sh"
  say "Steam reset: it downloads its client again the next time it starts (games kept)"
}

# An x86 program: X11 ones get the Xwayland window, Wayland ones the desktop.
exec_x86() {
  [ -n "${1:-}" ] || die "usage: steam-x86.sh exec FILE [ARGS]"
  local wl=${WAYLAND_DISPLAY:-wayland-0}
  XPID=""
  start_x
  export WAYLAND_DISPLAY=$wl
  cd "$(dirname "$1")" 2>/dev/null || cd "$HOME"
  say "starting $*"
  "$@"
  local status=$?
  say "$1 exited ($status)"
  [ -n "$XPID" ] && kill "$XPID" 2>/dev/null
  return $status
}

# The newest Proton Steam has installed (Library > Tools), or the x86
# system's Wine if someone added one.
find_proton() {
  local p best=""
  for p in "$STEAMDIR"/steamapps/common/Proton*/proton; do
    [ -f "$p" ] && best=$p
  done
  [ -f "$STEAMDIR/steamapps/common/Proton - Experimental/proton" ] && best="$STEAMDIR/steamapps/common/Proton - Experimental/proton"
  echo "$best"
}

# Windows programs share one prefix of DeskDroid's own (~/.local/share/
# deskdroid-wine/default) unless another one is named; Steam's games keep
# theirs in steamapps/compatdata.
wine_run() { # <prefix> <program> [args]
  local prefix=$1; shift
  local proton
  proton=$(find_proton)
  mkdir -p "$prefix"
  if [ -n "$proton" ]; then
    export STEAM_COMPAT_DATA_PATH=$prefix STEAM_COMPAT_CLIENT_INSTALL_PATH=$STEAMDIR
    say "Proton: $proton, prefix $prefix"
    python3 "$proton" run "$@"
  elif command -v wine >/dev/null; then
    export WINEPREFIX=$prefix/pfx
    say "Wine: $(command -v wine), prefix $WINEPREFIX"
    wine "$@"
  else
    die "no Proton yet: in Steam, install Proton (Library > Tools > Proton), then try again"
  fi
}

wine_prefix() { # [prefix]: a prefix folder (the one with pfx/ in it)
  if [ -n "${1:-}" ]; then echo "$1"; else echo "$HOME/.local/share/deskdroid-wine/default"; fi
}

wine_main() {
  [ -n "${1:-}" ] || die "usage: steam-x86.sh wine FILE [ARGS]"
  local wl=${WAYLAND_DISPLAY:-wayland-0}
  XPID=""
  start_x
  export WAYLAND_DISPLAY=$wl
  cd "$(dirname "$1")" 2>/dev/null || cd "$HOME"
  wine_run "$(wine_prefix)" "$@"
  local status=$?
  [ -n "$XPID" ] && kill "$XPID" 2>/dev/null
  return $status
}

wine_tool() {
  case "${1:-}" in winecfg | uninstaller | explorer) ;; *) die "usage: steam-x86.sh wine-tool winecfg|uninstaller|explorer [PREFIX]" ;; esac
  local tool=$1 wl=${WAYLAND_DISPLAY:-wayland-0}
  XPID=""
  start_x
  export WAYLAND_DISPLAY=$wl
  cd "$HOME"
  wine_run "$(wine_prefix "${2:-}")" "$tool"
  local status=$?
  [ -n "$XPID" ] && kill "$XPID" 2>/dev/null
  return $status
}

clean_env
case "${1:-}" in
  setup) setup ;;
  run) shift; run "$@" ;;
  reset) reset ;;
  exec) shift; exec_x86 "$@" ;;
  wine) shift; wine_main "$@" ;;
  wine-tool) shift; wine_tool "$@" ;;
  *) die "usage: steam-x86.sh setup | run [ARGS] | reset | exec FILE | wine FILE | wine-tool TOOL" ;;
esac
