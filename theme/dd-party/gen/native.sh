#!/usr/bin/env bash
# Regenerates DD Party's files for DeskDroid's native Plasma (the Android app).
# DeskDroid's look is DD Party Glass (the flat DD Party, once a separate
# download in Software, is discontinued since 1.5).
#   native/plasma/shell/ddparty/  in the APK: colours, icons, Kate/KWrite and
#                                 Konsole colours, and Glass's Plasma style,
#                                 global theme and window borders (as share/)
#   native/plasma/shell/images/DDPartyGlass/  Glass's wallpaper, 4K and phone size
# native/nativedesk/build.sh ships them. Native Plasma has no Kvantum, so apps
# there are Breeze in DD Party's colours; window borders are Aurorae
# (build-deps.sh builds it). Needs python3 with numpy and Pillow.
# Usage: theme/dd-party/gen/native.sh   (from anywhere in the repository)
set -euo pipefail
cd "$(dirname "$0")"
REPO="$(git rev-parse --show-toplevel)"
DEST="$REPO/native/plasma/shell/ddparty"
IMAGES="$REPO/native/plasma/shell/images"
STORE="$REPO/native/store/themes/dd-party"   # the flat DD Party's old store package, removed
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

export DDP_NATIVE=1
python3 colors.py "$TMP"
rm -f "$TMP"/konsole/DDParty.*
python3 editor.py "$TMP"
python3 icons.py "$TMP" ../assets/deskdroid-logo-256.png
export DDP_VARIANT=glass
python3 colors.py "$TMP"
python3 plasma.py "$TMP"
DDP_NATIVE=1 python3 aurorae.py "$TMP"
DDP_NATIVE=1 python3 lookandfeel.py "$TMP" ../assets/deskdroid-logo.png
python3 wallpaper.py "$TMP"

# 4K and phone size of a wallpaper, as JPEG.
wallpaper() {
  mkdir -p "$2/contents/images"
  cp "$TMP/wallpapers/$1/metadata.json" "$2/"
  python3 - "$TMP/wallpapers/$1/contents/images" "$2/contents/images" <<'EOF'
import sys, glob
from PIL import Image
src, dst = sys.argv[1:]
for size in ("3840x2160", "1080x2400"):
    f = glob.glob(f"{src}/{size}.*")[0]
    Image.open(f).convert("RGB").save(f"{dst}/{size}.jpg", quality=88, optimize=True)
EOF
}

rm -rf "$DEST" "$IMAGES/DDParty" "$IMAGES/DDPartyGlass" "$STORE"
mkdir -p "$DEST/plasma/desktoptheme" "$DEST/plasma/look-and-feel" "$DEST/aurorae/themes"
cp -a "$TMP/color-schemes" "$TMP/icons" "$TMP/konsole" "$TMP/org.kde.syntax-highlighting" "$DEST/"
cp -a "$TMP/plasma/desktoptheme/dd-party-glass" "$DEST/plasma/desktoptheme/"
cp -a "$TMP/plasma/look-and-feel/org.deskdroid.ddparty.glass" "$DEST/plasma/look-and-feel/"
cp -a "$TMP/aurorae/themes/DDPartyGlass" "$DEST/aurorae/themes/"
wallpaper DDPartyGlass "$IMAGES/DDPartyGlass"
# Orbitron for window titles (Aurorae asks for it by name: build-deps.sh's
# patches/aurorae/dd-party-title-font.py), with its licence.
mkdir -p "$DEST/fonts"
cp ../assets/fonts/Orbitron.ttf ../assets/fonts/Orbitron-OFL.txt "$DEST/fonts/"

echo "DD Party for native Plasma: $(du -sh "$DEST" | cut -f1) + wallpaper $(du -sh "$IMAGES/DDPartyGlass" | cut -f1)"
