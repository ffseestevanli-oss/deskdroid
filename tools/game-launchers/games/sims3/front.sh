# The Sims 3: the launcher window's mods setup (runtime-wine's frontend.sh
# sources this, in Android's sh). Mods go in Mods/Packages, read through
# Mods/Resource.cfg, the file every Sims 3 mod guide has you make.
FRONT_MODS_DIR=Mods

front_mods_ready() { [ -f "$1/Mods/Resource.cfg" ]; }

front_setup_mods() { # <the game's Documents folder>
  mkdir -p "$1/Mods/Packages" || return 1
  [ -f "$1/Mods/Resource.cfg" ] && return 0
  cat >"$1/Mods/Resource.cfg" <<'CFG'
Priority 500
PackedFile DCCache/*.dbc
PackedFile Packages/*.package
PackedFile Packages/*/*.package
PackedFile Packages/*/*/*.package
PackedFile Packages/*/*/*/*.package
PackedFile Packages/*/*/*/*/*.package
CFG
}
