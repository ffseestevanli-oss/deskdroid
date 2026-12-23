#!/system/bin/sh
# DeskDroid game launcher package (tools/game-launchers): its program/run.sh,
# which ddapp starts. Everything else is in runtime-wine's launcher/game-run.sh,
# so fixes there reach every game without rebuilding the game packages.
P="${DDAPP_PROGRAM:-$(cd "$(dirname "$0")" && pwd)}"
P="${P%/}"
ID="${P%/program}"; ID="${ID##*/}"
F="${DESKDROID_FILES:-${P%/store/apps/*}}"
RT="$F/store/apps/runtime-wine/program"
if [ ! -e "$F/store/apps/runtime-wine/app.txt" ] || [ ! -f "$RT/launcher/game-run.sh" ]; then
  msg="needs runtime-wine (Wine for games) installed first: Software, Dependencies"
  echo "$ID: $msg" >&2
  command -v notify-send >/dev/null 2>&1 && notify-send "$ID" "$msg"
  # Software, where it can go in (NativeDesk.kt's deskdroid:store request).
  mkdir -p "$F/open-requests" && echo "deskdroid:store" >"$F/open-requests/.$ID-$$" &&
    mv "$F/open-requests/.$ID-$$" "$F/open-requests/$ID-$$.req"
  exit 1
fi
GAME_ID="$ID" GAME_PKG="$P" exec /system/bin/sh "$RT/launcher/game-run.sh" "$@"
