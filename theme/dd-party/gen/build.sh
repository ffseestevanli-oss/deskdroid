#!/usr/bin/env bash
# Regenerates the whole theme into ../out. Needs python3 with numpy + Pillow,
# and a copy of Kvantum's KvArcDark (from qt-style-kvantum-themes) as the base
# for the widget style's arrows and minor elements.
set -euo pipefail
cd "$(dirname "$0")"
OUT=${1:-../out}
KVARC=${KVARC:-/usr/share/Kvantum/KvArcDark}
rm -rf "$OUT"; mkdir -p "$OUT"
# Shared by every variant: the colour scheme, editor colours and icons.
python3 colors.py "$OUT"
rm -f "$OUT"/konsole/DDParty.*
python3 editor.py "$OUT"
python3 icons.py "$OUT" ../assets/deskdroid-logo-256.png
# DD Party Glass (palette.py's glass() values), the only variant since 1.5:
# the flat DD Party is discontinued.
for g in colors.py wallpaper.py plasma.py aurorae.py lookandfeel.py; do
  case "$g" in lookandfeel.py) DDP_VARIANT=glass python3 "$g" "$OUT" ../assets/deskdroid-logo.png ;;
                *) DDP_VARIANT=glass python3 "$g" "$OUT" ;; esac
done
DDP_VARIANT=glass python3 kvantum.py "$OUT" "$KVARC"
mkdir -p "$OUT/fonts/DDParty"
cp ../assets/fonts/* "$OUT/fonts/DDParty/"
cp ../install.sh ../uninstall.sh ../README.md "$OUT/" 2>/dev/null || true
echo "built into $OUT"
