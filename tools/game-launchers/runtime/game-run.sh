#!/system/bin/sh
# DeskDroid game launchers, the Android half. A game launcher package (an
# .adpk made by tools/game-launchers/build.sh) has its game.conf and game.sh
# and a small run.sh that hands over to this script in runtime-wine:
#
#   GAME_ID=<package id> GAME_PKG=<its program/ folder> game-run.sh [--play|--pick-folder|--winecfg|--settings|--log] [args]
#
# With no option it opens the launcher window (frontend.sh) when the KDE
# runtime package is installed, else it starts the game.
#
# Windows games run through Wine in DeskDroid's x86 system (FEX-Emu), the
# one Steam uses: deskdroid-steam (files/x86/bin, written by the app at each
# desktop start) starts FEX's server and runs game-x86.sh with an X server.
# The game's prefix, settings and log live in ~/.local/share/deskdroid-games/<id>
# and ~/.config/deskdroid-games/<id>.conf.

ID="${GAME_ID:?}"
GP="${GAME_PKG:?}"
RT="$(cd "$(dirname "$0")/.." && pwd)"            # runtime-wine's program/
F="${DESKDROID_FILES:-${GP%/store/apps/*}}"
X86="$F/x86"
STEAM="$X86/bin/deskdroid-steam"
H="${HOME:-$F}"
DATA="$H/.local/share/deskdroid-games/$ID"
CONF="$H/.config/deskdroid-games/$ID.conf"
LOG="$DATA/run.log"
NAME="$(sed -n 's/^GAME_NAME="*\([^"]*\)"*$/\1/p' "$GP/game.conf" | head -n 1)"
NAME="${NAME:-$ID}"
mkdir -p "$DATA" "${CONF%/*}"

note() {
  echo "$ID: $*" >&2
  command -v notify-send >/dev/null 2>&1 && notify-send -a "$NAME" "$NAME" "$*"
}

case "${1:-}" in
  --settings)
    # The settings file (game-x86.sh writes it on the first start).
    [ -f "$CONF" ] || printf '# %s on DeskDroid: start the game once to fill this in.\n' "$NAME" >"$CONF"
    for ed in kate kwrite xdg-open; do
      command -v $ed >/dev/null 2>&1 && exec $ed "$CONF"
    done
    note "settings: $CONF"; exit 0 ;;
  --log)
    for ed in kate kwrite xdg-open; do
      command -v $ed >/dev/null 2>&1 && exec $ed "$LOG"
    done
    exit 0 ;;
  --setup-x86)
    # In a Konsole window: FEX-Emu and the x86 system, then the game.
    shift
    echo "$NAME runs on Windows. DeskDroid runs it with Wine, through FEX-Emu in an"
    echo "x86 system (the one Steam uses): about 1.2 GB to download, 4 GB on the phone."
    echo
    if "$STEAM" --install; then
      echo; echo "Done. Starting $NAME."
      setsid "$0" "$@" </dev/null >/dev/null 2>&1 &
      sleep 3; exit 0
    fi
    echo; echo "Setup failed (see above). Open $NAME again to retry. Press Enter to close."
    read -r _; exit 1 ;;
esac

[ -e "$STEAM" ] || { note "this DeskDroid build has no x86 support (deskdroid-steam): update DeskDroid"; exit 1; }
if [ ! -f "$X86/ready" ] || [ ! -e "$X86/fex/bin/FEXInterpreter" ]; then
  note "$NAME needs FEX-Emu and the x86 system first (one-time setup)"
  if command -v konsole >/dev/null 2>&1; then
    exec konsole --hide-menubar -p tabtitle="Setting up $NAME" -e /system/bin/sh "$0" --setup-x86 "$@"
  fi
  exec "$STEAM"
fi

# The launcher window first (runtime/frontend.sh), unless a menu action
# asked for something else: --play starts the game straight away.
mode=window
case "${1:-}" in
  --play) mode=run; shift ;;
  --pick-folder) mode=pick-folder; shift ;;
  --winecfg) mode=winecfg; shift ;;
esac
# The menu's "Choose the game's folder" opens the window at its folder list.
FRONT_PICK=""
if [ "$mode" = pick-folder ] && [ "${DDGAME_FRONTEND:-1}" != 0 ]; then
  . "$RT/launcher/frontend.sh"
  front_ready && { mode=window; FRONT_PICK=1; }
fi

# DeskDroid's /tmp library in every x86 program, as deskdroid-steam does
# before Steam (it isn't done for --run-x86 on builds up to 1131).
if [ -d "$X86/rootfs/etc" ] && [ -d "$X86/bin/lib" ]; then
  pre="$X86/bin/\$LIB/deskdroid-tmp.so"
  [ "$(cat "$X86/rootfs/etc/ld.so.preload" 2>/dev/null)" = "$pre" ] || echo "$pre" >"$X86/rootfs/etc/ld.so.preload"
fi
[ -d "$X86/rootfs/var/lib/xkb" ] && chmod 555 "$X86/rootfs/var/lib/xkb" 2>/dev/null

export GAME_ID="$ID" GAME_PKG="$GP" WINE_RT="$RT" GAME_DATA="$DATA" GAME_CONF="$CONF" GAME_LOG="$LOG"

# game-x86.sh for something other than the game (Wine's settings, choosing
# the folder) from the window: its own log, appended.
front_x86() {
  echo "=== $(date) $1" >>"$LOG.tools"
  GAME_LOG="$LOG.tools" "$STEAM" --run-x86 /bin/bash "$RT/launcher/game-x86.sh" "$1" >>"$LOG.tools" 2>&1
}

if [ "$mode" = window ]; then
  . "$RT/launcher/frontend.sh"
  [ -f "$GP/front.sh" ] && . "$GP/front.sh"
  [ -f "$LOG.frontend" ] && tail -n 200 "$LOG.frontend" >"$LOG.frontend.new" 2>/dev/null && mv -f "$LOG.frontend.new" "$LOG.frontend"
  MODE=run
  front_loop
  case $? in
    0) mode="$MODE"
       # The window says what's wrong: no Wine message boxes or folder picker.
       export GAME_UI=window ;;
    1) exit 0 ;;
    *) mode=run ;;   # no window (no KDE runtime): as before, straight to the game
  esac
fi

# A long first start says so (the prefix takes minutes under FEX).
[ -f "$DATA/prefix/.deskdroid-ready" ] || note "Setting up $NAME's Wine prefix: the first start takes a few minutes."

# Keep the log from growing without end: the last two starts.
[ -f "$LOG" ] && mv -f "$LOG" "$LOG.1"
{
  echo "=== $(date) $NAME ($ID $(cat "$GP/../version.txt" 2>/dev/null)), runtime-wine $(cat "$RT/../version.txt" 2>/dev/null)"
  echo "=== $(uname -srm), FEX $(cat "$X86/fex/share/deskdroid-fex/version" 2>/dev/null)"
} >"$LOG"

"$STEAM" --run-x86 /bin/bash "$RT/launcher/game-x86.sh" "$mode" "$@"
status=$?
if [ $status -eq 0 ]; then echo ok >"$DATA/last-status"; exit 0; fi
echo crashed >"$DATA/last-status"

# The game didn't start or stopped with an error: Software's crash dialog,
# which saves the log where the person chooses.
c="$DATA/crash.log"
{
  echo "== $NAME stopped (exit $status)"
  cat "$LOG" 2>/dev/null | tail -n 400
  echo; echo "== x86 programs (apps.log, end)"; tail -n 60 "$X86/apps.log" 2>/dev/null
} >"$c"
if [ -x "$F/kwin/bin/software" ] || [ -L "$F/kwin/bin/software" ]; then
  "$F/kwin/bin/software" --crashed "$ID" "$NAME" "$c" </dev/null >/dev/null 2>&1 &
else
  note "$NAME stopped (exit $status). Log: $LOG"
fi
exit $status
