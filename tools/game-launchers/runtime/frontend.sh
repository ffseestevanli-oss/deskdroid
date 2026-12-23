# DeskDroid game launchers: the launcher window (ddgame-frontend), for
# game-run.sh (Android's sh), which sources this. The window is a Qt Quick
# program on the KDE runtime package (runtime-kde-6.11), started the way
# tools/flathub-adpk's run.sh starts Flathub apps, with runtime-wine's
# frontend/ folder as its /app. Without that runtime the launcher starts the
# game directly, as before.
#
# front_loop: shows the window until the person presses Play (returns 0 with
# MODE set), closes it (returns 1), or the window can't start (returns 2).
#
# Uses from game-run.sh: ID GP RT F H DATA CONF LOG NAME X86 STEAM note().

FRONT_RTPKG=runtime-kde-6.11
FRONT_MESAPKG=runtime-mesa-25.08
FRONT_TRIPLE=aarch64-linux-gnu

# A JSON string.
js() { printf '"%s"' "$(printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g; s/	/\\t/g' | tr -d '\r' | tr '\n' ' ')"; }

# The game's settings: game.conf, then the person's file (same names).
front_settings() {
  # shellcheck disable=SC1090
  . "$GP/game.conf"
  [ -f "$CONF" ] && . "$CONF" 2>/dev/null
}

# A setting into the person's file, as game-x86.sh's save_setting does
# (single quotes here: the file is read by bash and by sh).
front_save() { # <NAME> <value>
  local tmp="$CONF.new" q
  q=$(printf '%s' "$2" | sed "s/'/'\\\\''/g")
  mkdir -p "${CONF%/*}"
  { grep -v "^$1=" "$CONF" 2>/dev/null; printf "%s='%s'\n" "$1" "$q"; } >"$tmp" && mv -f "$tmp" "$CONF"
}

# The phone's storage is drive D: in the prefix (game-x86.sh links it).
front_winpath() {
  case "$1" in
    /storage/emulated/0) echo 'D:\' ;;
    /storage/emulated/0/*) echo "D:${1#/storage/emulated/0}" | tr '/' '\\' ;;
    *) echo "Z:$1" | tr '/' '\\' ;;
  esac
}

# The game's program in <folder> (GAME_EXES, case as given), or nothing.
front_exe_in() {
  local e
  for e in $GAME_EXES; do
    [ -f "$1/$e" ] && { echo "$1/$e"; return 0; }
  done
  return 1
}

# Where game-x86.sh would find the game by itself (its search_game, the
# usual places only): the window can say so before the first start.
front_search() {
  local base name d
  for base in "$H/Games" /storage/emulated/0/Games /storage/emulated/0/Download /storage/emulated/0/Documents /storage/emulated/0 "$H/Downloads" "$H"; do
    [ -d "$base" ] || continue
    for d in "$base"/*; do
      [ -d "$d" ] || continue
      name="${d##*/}"
      echo "$GAME_SEARCH" | tr '|' '\n' | grep -qixF "$name" || continue
      front_exe_in "$d" >/dev/null && { echo "$d"; return 0; }
    done
  done
  return 1
}

# The game's folder for one the person chose in the window: it, one above it
# (they opened Game/Bin), or one or two below (the folder it's in).
front_game_root() {
  local d="$1" i c cc
  for i in 0 1 2 3; do
    front_exe_in "$d" >/dev/null && { echo "$d"; return 0; }
    [ "$d" = / ] && break
    d=$(dirname "$d")
  done
  for c in "$1"/*; do
    [ -d "$c" ] || continue
    front_exe_in "$c" >/dev/null && { echo "$c"; return 0; }
  done
  for c in "$1"/*/*; do
    [ -d "$c" ] || continue
    front_exe_in "$c" >/dev/null && { echo "$c"; return 0; }
  done
  return 1
}

# The prefix's Documents folder (Wine links it to the desktop's).
front_documents() {
  local d
  for d in "$DATA"/prefix/drive_c/users/*/Documents; do
    case "$d" in */Public/*|*/Default/*|*'*'*) continue ;; esac
    [ -e "$d" ] && { readlink -f "$d" 2>/dev/null || echo "$d"; return 0; }
  done
  return 1
}

# What the desktop draws with (Display Settings; the app writes gpu.env).
front_graphics() {
  local r="${XDG_RUNTIME_DIR:-$F/runtime}" backend
  backend=$(sed -n 's/^DESKDROID_GPU_BACKEND=//p' "$r/gpu.env" 2>/dev/null | head -n 1)
  G_OK=false
  case "$RENDERER" in
    software) G_LONG="Software (your setting): slow, for testing"; G_SHORT="Software"; return ;;
  esac
  if [ -S "$r/venus.sock" ]; then
    if [ "$RENDERER" = wined3d ]; then G_LONG="WineD3D (your setting) on llvmpipe: DeskDroid HD Venus has no OpenGL server"; G_SHORT="Software"; return; fi
    G_LONG="DeskDroid HD Venus: DXVK on the phone's Vulkan driver (experimental)"; G_SHORT="DeskDroid HD Venus"; G_OK=true
  elif [ -S "$r/virgl.sock" ]; then
    if [ "$backend" = zink ]; then
      G_LONG="DeskDroid HD (dd-hd): WineD3D on Zink, the phone's Vulkan driver"; G_SHORT="DeskDroid HD"; G_OK=true
    else
      G_LONG="Android's GLES driver: WineD3D. Choose DeskDroid HD in Display Settings for better graphics."; G_SHORT="GLES"
    fi
  else
    G_LONG="Software (llvmpipe): the desktop's GPU server is off (Display Settings)"; G_SHORT="Software"
  fi
}

front_choice() { # <value> <label> [<short>]
  printf '{"value":%s,"label":%s%s}' "$(js "$1")" "$(js "$2")" "${3:+,\"short\":$(js "$3")}"
}

front_info() { # > info.json
  front_settings
  local exe="" found=false docs="" packs="" d pk sep="" icon=""
  if [ -z "${GAME_DIR:-}" ] || ! front_exe_in "$GAME_DIR" >/dev/null; then
    d=$(front_search) && { GAME_DIR="$d"; front_save GAME_DIR "$d"; }
  fi
  exe=$(front_exe_in "${GAME_DIR:-/nonexistent}") && found=true
  front_graphics
  for icon in "$GP/icon.png" "$H/.local/share/icons/hicolor/128x128/apps/$ID.png"; do [ -f "$icon" ] && break; icon=""; done
  if $found && [ -n "${FRONT_PACKS_GLOB:-}" ]; then
    for d in "$(dirname "$GAME_DIR")"/*; do
      # shellcheck disable=SC2254
      case "${d##*/}" in $FRONT_PACKS_GLOB) ;; *) continue ;; esac
      [ -d "$d" ] && [ "$d" != "$GAME_DIR" ] && [ -e "$d/${FRONT_PACKS_HAS:-.}" ] || continue
      pk="${d##*/}"; pk="${pk#"${FRONT_PACKS_PREFIX:-}"}"
      packs="$packs$sep{\"name\":$(js "$pk")}"; sep=","
    done
  fi
  docs=$(front_documents) && [ -n "${FRONT_DOCS:-}" ] && docs="$docs/$FRONT_DOCS"
  local last=""
  [ -f "$DATA/last-status" ] && last=$(cat "$DATA/last-status")
  printf "{\n"
  printf '%s\n' " \"id\":$(js "$ID"),\"name\":$(js "$NAME"),\"desktopId\":$(js "$ID"),\"icon\":$(js "$icon"),"
  printf '%s\n' " \"tagline\":$(js "${GAME_TAGLINE:-Windows game, played with Wine on DeskDroid}"),"
  printf '%s\n' " \"found\":$found,\"gameDir\":$(js "${GAME_DIR:-}"),\"gameDirShown\":$(js "$( [ -n "${GAME_DIR:-}" ] && front_winpath "$GAME_DIR")"),"
  printf '%s\n' " \"exeShown\":$(js "${exe##*/}"),"
  printf '%s\n' " \"firstStart\":$([ -f "$DATA/prefix/.deskdroid-ready" ] && echo false || echo true),\"lastRun\":$(js "$last"),"
  printf '%s\n' " \"graphics\":$(js "$G_LONG"),\"graphicsShort\":$(js "$G_SHORT"),\"graphicsOk\":$G_OK,"
  printf '%s\n' " \"graphicsNote\":$(js "Display Settings (Graphics) chooses what the desktop draws with; DeskDroid HD is the one for games."),"
  printf '%s\n' " \"wine\":$(js "Wine $(cat "$RT/wine/version" 2>/dev/null || echo "")"),\"runtime\":$(js "$(cat "$RT/../version.txt" 2>/dev/null)"),"
  if [ -n "${FRONT_PACKS_GLOB:-}" ]; then
    printf '%s\n' " \"packsLabel\":$(js "${FRONT_PACKS_LABEL:-Packs}"),\"packsHint\":$(js "${FRONT_PACKS_HINT:-}"),\"packs\":[$packs],"
  fi
  if [ -n "${FRONT_DOCS:-}" ]; then
    printf '%s\n' " \"docsLabel\":$(js "${FRONT_DOCS_LABEL:-Saves}"),\"docsHint\":$(js "${FRONT_DOCS_HINT:-}"),\"docs\":$(js "$docs"),"
    printf '%s\n' " \"docsExists\":$([ -n "$docs" ] && [ -d "$docs" ] && echo true || echo false),"
    if command -v front_mods_ready >/dev/null 2>&1; then
      printf '%s\n' " \"modsSupported\":true,\"modsReady\":$(front_mods_ready "$docs" && echo true || echo false),\"mods\":$(js "$docs/${FRONT_MODS_DIR:-Mods}"),"
    fi
  fi
  # Choosing the folder: where to start, the shortcuts, what went wrong.
  local start roots="" rs=""
  start="${GAME_DIR:-}"; [ -n "$start" ] && [ -d "$start" ] || start=""
  for d in /storage/emulated/0 "$H"; do [ -z "$start" ] && [ -d "$d" ] && start="$d"; done
  for d in "Phone storage|/storage/emulated/0" "Games|/storage/emulated/0/Games" "Download|/storage/emulated/0/Download" \
           "Documents|/storage/emulated/0/Documents" "Home|$H" "Home Games|$H/Games"; do
    [ -d "${d#*|}" ] || continue
    roots="$roots$rs{\"label\":$(js "${d%%|*}"),\"path\":$(js "${d#*|}")}"; rs=","
  done
  printf '%s\n' " \"pick\":$([ -n "${FRONT_PICK:-}" ] && echo true || echo false),\"pickError\":$(js "${FRONT_PICK_ERROR:-}"),\"pickStart\":$(js "${start:-/}"),\"roots\":[$roots],"
  printf '%s\n' " \"settings\":["
  printf '  {"key":"RENDERER","label":"Graphics","value":%s,"note":%s,"choices":[%s,%s,%s,%s]},\n' "$(js "$RENDERER")" \
    "$(js "Automatic follows Display Settings: DXVK on DeskDroid HD Venus, WineD3D on DeskDroid HD.")" \
    "$(front_choice auto Automatic)" "$(front_choice wined3d "WineD3D (OpenGL)")" "$(front_choice dxvk "DXVK (Vulkan)")" "$(front_choice software Software software)"
  printf '  {"key":"RESOLUTION","label":"Window size","value":%s,"note":%s,"choices":[%s,%s,%s,%s,%s]},\n' "$(js "$RESOLUTION")" \
    "$(js "A size runs the game in a Wine desktop window of that size; full screen runs it on its own. Smaller is faster.")" \
    "$(front_choice native "Full screen, no Wine desktop" "full screen")" "$(front_choice 1024x768 "1024 x 768" "1024 x 768")" "$(front_choice 1280x720 "1280 x 720" "1280 x 720")" \
    "$(front_choice 1600x900 "1600 x 900" "1600 x 900")" "$(front_choice 1920x1080 "1920 x 1080" "1920 x 1080")"
  printf '  {"key":"FPS_LIMIT","label":"Frame rate limit","value":%s,"note":%s,"choices":[%s,%s,%s,%s]}\n' "$(js "$FPS_LIMIT")" \
    "$(js "With DXVK. Lower keeps the phone cooler and the battery going longer.")" \
    "$(front_choice 30 30 "30 FPS")" "$(front_choice 45 45 "45 FPS")" "$(front_choice 60 60 "60 FPS")" "$(front_choice 0 None)"
  printf '%s\n' " ],"
  # Game toggles (game.conf): FRONT_TOGGLES="NAME|label|short|note" lines.
  printf '%s\n' " \"toggles\":["
  sep=""
  printf '%s\n' "${FRONT_TOGGLES:-}" | while IFS='|' read -r k label short tnote; do
    [ -n "$k" ] || continue
    eval "v=\${$k:-0}"
    printf '%s  {"key":%s,"label":%s,"short":%s,"note":%s,"value":%s}\n' "$sep" "$(js "$k")" "$(js "$label")" "$(js "$short")" "$(js "$tnote")" \
      "$([ "$v" = 1 ] && echo true || echo false)"
    sep=","
  done
  printf '%s\n' " ]"
  printf '%s\n' "}"
}

# Whether the window can start: the KDE runtime and Mesa packages, the APK's
# glibc loader. Sets FRONT_L (the APK's library folder).
front_ready() {
  [ "${DDGAME_FRONTEND:-1}" = 0 ] && return 1
  [ -n "${DDGAME_FRONTEND_CMD:-}" ] && return 0     # tests
  local S="$F/store/apps" l p
  [ -x "$RT/frontend/bin/ddgame-frontend" ] || [ -f "$RT/frontend/bin/ddgame-frontend" ] || return 1
  [ -e "$S/$FRONT_RTPKG/app.txt" ] && [ -e "$S/$FRONT_MESAPKG/app.txt" ] || return 1
  [ -e "$F/glibc/lib/libc.so.6" ] || return 1
  FRONT_L="${DESKDROID_LIBS:-}"
  if [ -z "$FRONT_L" ]; then
    l="$(readlink -f "$F/kwin/bin/$ID" 2>/dev/null)"; FRONT_L="${l%/*}"
  fi
  if [ ! -e "$FRONT_L/libdd_ld-glibc.so" ]; then
    for p in $(echo "${LD_PRELOAD:-}" | tr ':' ' '); do
      case "$p" in */libddmask.so) FRONT_L="${p%/*}" ;; esac
    done
  fi
  [ -e "$FRONT_L/libdd_ld-glibc.so" ]
}

# The KDE runtime's links and execute bits, once (ddapp, as run.sh does).
front_setup_pkg() {
  [ -e "$1/.ddsetup-done" ] && return 0
  DDAPP_SETUP="$1/layout.txt" DDAPP_ROOT="$1" /system/bin/linker64 "$GP/bin/ddapp" || return 1
  : >"$1/.ddsetup-done"
}

# Runs the window: <info.json> <result file>. Its exit status.
front_window() {
  if [ -n "${DDGAME_FRONTEND_CMD:-}" ]; then
    $DDGAME_FRONTEND_CMD "$RT/frontend/share/ddgame-frontend/Main.qml" "$1" "$2"
    return
  fi
  (
    S="$F/store/apps"; APP="$RT/frontend"; RTF="$S/$FRONT_RTPKG/program/files"
    GL="$S/$FRONT_MESAPKG/program/gl"; L="$FRONT_L"
    front_setup_pkg "$S/$FRONT_RTPKG/program" && front_setup_pkg "$S/$FRONT_MESAPKG/program" || exit 90
    G=""
    case ":${LD_PRELOAD:-}:" in *libddmask.so*) ;; *) G="$L/libdd_ld-glibc.so" ;; esac
    mkdir -p "$F/flatpak-tmp"
    export DDMASK_GLIBC_LD_PRELOAD="$L/libddflatpak.so:$L/libddmask_glibc.so"
    export DDFLATPAK_TMP="$F/flatpak-tmp" TMPDIR="$F/flatpak-tmp"
    export DDFLATPAK_APP="$APP" DDFLATPAK_RUNTIME="$RTF"
    export DDFLATPAK_MOUNTS="/usr/lib/$FRONT_TRIPLE/GL/default=$GL;/usr/lib/$FRONT_TRIPLE/GL=$GL;/dev/shm=$F/flatpak-tmp"
    rpaths=""
    if [ -f "$S/$FRONT_RTPKG/program/libdirs.txt" ]; then
      while IFS= read -r d; do
        case "$d" in RT:*) rpaths="$rpaths:$RTF/${d#RT:}" ;; esac
      done <"$S/$FRONT_RTPKG/program/libdirs.txt"
    fi
    export DDMASK_GLIBC_LD_LIBRARY_PATH="$F/glibc/lib:$APP/lib$rpaths:$RTF/lib/$FRONT_TRIPLE:$RTF/lib:$GL/lib"
    export DDFLATPAK_LIBPATH="$DDMASK_GLIBC_LD_LIBRARY_PATH"
    unset QT_PLUGIN_PATH QML2_IMPORT_PATH QML_IMPORT_PATH QT_QPA_PLATFORMTHEME QT_STYLE_OVERRIDE \
      QT_QUICK_CONTROLS_STYLE KDEDIRS LD_LIBRARY_PATH
    export PATH=/app/bin:/usr/bin
    export XDG_DATA_DIRS=/app/share:/usr/share:/usr/share/runtime/share XDG_CONFIG_DIRS=/app/etc/xdg:/etc/xdg
    h="$H/.var/app/org.deskdroid.$ID"
    export XDG_DATA_HOME="$h/data" XDG_CONFIG_HOME="$h/config" XDG_CACHE_HOME="$h/cache" XDG_STATE_HOME="$h/.local/state"
    mkdir -p "$XDG_DATA_HOME" "$XDG_CONFIG_HOME" "$XDG_CACHE_HOME" "$XDG_STATE_HOME"
    export LOCPATH="$RTF/lib/locale" LANG="${LANG:-C.UTF-8}"
    # Qt Quick's own software renderer: the window needs no GPU (Shapes
    # included), so it opens the same whatever Display Settings says.
    export QT_QUICK_BACKEND=software
    # The runtime's [Environment] (QT_PLUGIN_PATH=/app/lib/plugins...).
    m="$S/$FRONT_RTPKG/program/metadata"
    if [ -f "$m" ]; then
      sed -n '/^\[Environment\]/,/^\[/{s/^\([A-Za-z_][A-Za-z0-9_]*\) *= */\1=/p}' "$m" >"$F/flatpak-tmp/$ID-env.$$"
      while IFS= read -r kv; do
        case "${kv%%=*}" in LD_LIBRARY_PATH|LD_PRELOAD|PATH) ;; *) export "$kv" ;; esac
      done <"$F/flatpak-tmp/$ID-env.$$"
      rm -f "$F/flatpak-tmp/$ID-env.$$"
    fi
    exec $G "$RTF/bin/sh" -c 'exec "$0" "$@"' /app/bin/ddgame-frontend \
      /app/share/ddgame-frontend/Main.qml "$1" "$2"
  )
}

# Folders and files the window asks to open: the desktop's file manager or editor.
front_open() {
  local x
  for x in dolphin xdg-open kate; do
    command -v $x >/dev/null 2>&1 && { setsid $x "$1" </dev/null >/dev/null 2>&1 & return 0; }
  done
  note "$1"
}

front_loop() {
  front_ready || return 2
  local info="$DATA/frontend-info.json" res="$DATA/frontend-result.txt" rc action path line k v
  while :; do
    front_info >"$info" 2>>"$LOG.frontend" || { echo "frontend: couldn't describe the game" >>"$LOG.frontend"; return 2; }
    rm -f "$res"
    front_window "$info" "$res" 2>>"$LOG.frontend"
    rc=$?
    if [ $rc -ne 0 ] || [ ! -f "$res" ]; then
      echo "=== $(date) the launcher window stopped ($rc): starting the game directly" >>"$LOG.frontend"
      return 2
    fi
    action=""; path=""
    while IFS= read -r line; do
      case "$line" in
        action=*) action="${line#action=}" ;;
        path=*) path="${line#path=}" ;;
        set:*=*) line="${line#set:}"; k="${line%%=*}"; v="${line#*=}"
          case "$k" in *[!A-Za-z0-9_]*|'') continue ;; esac
          front_save "$k" "$v" ;;
      esac
    done <"$res"
    case "$action" in
      play) MODE=run; return 0 ;;
      set-folder)
        FRONT_PICK=""; FRONT_PICK_ERROR=""
        if d=$(front_game_root "$path"); then
          front_save GAME_DIR "$d"
        else
          FRONT_PICK=1
          FRONT_PICK_ERROR="$NAME isn't in $path: no $(echo "$GAME_EXES" | sed 's/ / or /g') in it or near it. Open the folder that has the game's files."
        fi ;;
      winecfg) FRONT_PICK=""; front_x86 winecfg ;;
      log) front_open "$LOG" ;;
      open) [ -n "$path" ] && front_open "$path" ;;
      setup-mods)
        command -v front_setup_mods >/dev/null 2>&1 && d=$(front_documents) && front_setup_mods "$d/${FRONT_DOCS:-}" ;;
      *) return 1 ;;
    esac
  done
}
