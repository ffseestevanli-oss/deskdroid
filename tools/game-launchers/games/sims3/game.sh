# The Sims 3: what game-x86.sh (runtime-wine) runs before each start, in the
# x86 system's bash, after the prefix and the game's folder are known.
# Uses: GAME_DIR, GAME_EXE, GAME_CWD, WINE, WINEPREFIX, GAME_DATA, say.

# A folder is The Sims 3's when Game/Bin has TS3W.exe (GAME_EXES); nothing more.

# Windows path of a Unix one (Z:\...).
sims3_win() { "$WINE" winepath -w "$1" 2>/dev/null | tr -d '\r'; }

# "Value"="data" for a .reg file: backslashes and quotes escaped.
sims3_reg_str() { printf '"%s"="%s"\n' "$1" "$(printf '%s' "$2" | sed 's/\\/\\\\/g; s/"/\\"/g')"; }

# Registry keys an installed game has, which a copied folder lacks: the game
# (and its expansion packs, which find the base game this way) read their
# folders from HKLM\SOFTWARE\Sims\<name> (32-bit view: Wow6432Node).
sims3_registry() {
  local locale="${SIMS3_LOCALE:-}"
  if [ -z "$locale" ]; then
    locale="${LANG:-en_US}"; locale="${locale%%.*}"; locale="$(echo "$locale" | tr '_' '-')"
    case "$locale" in C|POSIX|C-*|'') locale=en-US ;; esac
  fi
  local reg="$GAME_DATA/sims3.reg" packs="" d
  {
    echo "REGEDIT4"
    echo
    sims3_key "The Sims 3" "$GAME_DIR" "$GAME_EXE" "$locale"
    # Expansion and stuff packs copied next to the base game, each in a
    # folder named like its installer names it ("The Sims 3 World Adventures").
    for d in "$(dirname "$GAME_DIR")"/*; do
      [ -d "$d" ] && [ "$d" != "$GAME_DIR" ] || continue
      case "${d##*/}" in "The Sims 3 "*|"The Sims 3: "*) ;; *) continue ;; esac
      local exe
      exe=$(find "$d/Game/Bin" -maxdepth 1 -iname 'TS3*.exe' 2>/dev/null | head -n 1)
      [ -n "$exe" ] || continue
      sims3_key "${d##*/}" "$d" "$exe" "$locale"
      packs="$packs, ${d##*/}"
    done
  } >"$reg"
  "$WINE" regedit /S "$(sims3_win "$reg")" >/dev/null 2>&1 || say "regedit failed for $reg"
  say "registry: The Sims 3 in $(sims3_win "$GAME_DIR"), locale $locale${packs:+, packs:${packs#,}}"
}

sims3_key() { # <name> <folder> <exe> <locale>
  local view
  for view in 'SOFTWARE\Wow6432Node' 'SOFTWARE'; do
    echo "[HKEY_LOCAL_MACHINE\\$view\\Sims\\$1]"
    sims3_reg_str "Install Dir" "$(sims3_win "$2")"
    sims3_reg_str "ExePath" "$(sims3_win "$3")"
    sims3_reg_str "Locale" "$4"
    sims3_reg_str "DisplayName" "$1"
    echo
  done
}

# Whether a Windows program may use 4 GB (IMAGE_FILE_LARGE_ADDRESS_AWARE).
sims3_pe_flags_at() { # <exe>: the offset of its Characteristics field
  local pe
  pe=$(od -An -t u4 -j 60 -N 4 "$1" 2>/dev/null | tr -d ' ')
  [ -n "$pe" ] && [ "$(od -An -c -j "$pe" -N 2 "$1" | tr -d ' ')" = PE ] || return 1
  echo $((pe + 22))
}
sims3_is_laa() {
  local at flags
  at=$(sims3_pe_flags_at "$1") || return 1
  flags=$(od -An -t u2 -j "$at" -N 2 "$1" | tr -d ' ')
  [ $((flags & 32)) -ne 0 ]
}

# The 4 GB copy of TS3W.exe (SIMS3_LAA=1). Made again when the original
# changes (a patch). Next to the original, so the game finds its files.
sims3_laa() {
  [ "${SIMS3_LAA:-1}" = 1 ] || return 0
  sims3_is_laa "$GAME_EXE" && { say "$(basename "$GAME_EXE") already uses 4 GB"; return 0; }
  local copy="${GAME_EXE%.*}-4GB.exe" at flags
  if [ ! -f "$copy" ] || [ "$GAME_EXE" -nt "$copy" ]; then
    at=$(sims3_pe_flags_at "$GAME_EXE") || { say "$(basename "$GAME_EXE") isn't a Windows program?"; return 0; }
    if ! cp -f "$GAME_EXE" "$copy.new" 2>/dev/null; then
      say "can't write next to $GAME_EXE (read-only folder?): no 4 GB patch"
      return 0
    fi
    flags=$(od -An -t u2 -j "$at" -N 2 "$copy.new" | tr -d ' ')
    flags=$((flags | 32))
    printf "$(printf '\\%03o\\%03o' $((flags & 255)) $((flags >> 8)))" |
      dd of="$copy.new" bs=1 seek="$at" conv=notrunc status=none &&
      sims3_is_laa "$copy.new" && mv -f "$copy.new" "$copy" || { rm -f "$copy.new"; say "4 GB patch failed"; return 0; }
    say "4 GB patch: $(basename "$copy") made from $(basename "$GAME_EXE")"
  fi
  GAME_EXE="$copy"
}

game_prepare() {
  sims3_registry
  sims3_laa
  # Saves, mods and Options.ini: Documents\Electronic Arts\The Sims 3 in the
  # prefix, which Wine links to the desktop's Documents folder.
  local docs
  docs=$(readlink -f "$WINEPREFIX/drive_c/users/$USER/Documents" 2>/dev/null)
  [ -n "$docs" ] && say "saves and mods: $docs/Electronic Arts/The Sims 3"
  return 0
}
