#!/usr/bin/env bash
# DeskDroid Sober's look for DeskDroid's native Plasma: DD Party Glass's shapes,
# blur, Orbitron and Windows 7 style buttons in Graphite's greys with one
# steel-blue accent and no rainbow (palette.py, DDP_FLAVOR=sober). The phone
# app's welcome screen picks Party or Sober (Flavor.kt); both ship in the APK.
#   native/plasma/shell/sober/          colours, icons (DD-Sober), Konsole colours,
#                                       Plasma style, global theme, window borders
#   native/plasma/shell/images/SoberGlass/  its wallpaper, 4K and phone size
# Usage: theme/dd-party/gen/sober.sh   (from anywhere in the repository)
set -euo pipefail
cd "$(dirname "$0")"
REPO="$(git rev-parse --show-toplevel)"
DEST="$REPO/native/plasma/shell/sober"
IMAGES="$REPO/native/plasma/shell/images"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

export DDP_NATIVE=1 DDP_FLAVOR=sober DDP_VARIANT=glass
python3 colors.py "$TMP"
python3 icons.py "$TMP" ../assets/deskdroid-logo-256.png
python3 plasma.py "$TMP"
python3 aurorae.py "$TMP"
python3 lookandfeel.py "$TMP" ../assets/deskdroid-logo.png
python3 wallpaper.py "$TMP"
python3 sober_remap.py "$TMP"

rm -rf "$DEST" "$IMAGES/SoberGlass"
mkdir -p "$DEST/plasma/desktoptheme" "$DEST/plasma/look-and-feel" "$DEST/aurorae/themes" "$IMAGES/SoberGlass/contents/images"
cp -a "$TMP/color-schemes" "$TMP/icons" "$TMP/konsole" "$DEST/"
cp -a "$TMP/plasma/desktoptheme/sober-glass" "$DEST/plasma/desktoptheme/"
cp -a "$TMP/plasma/look-and-feel/org.deskdroid.sober.glass" "$DEST/plasma/look-and-feel/"
cp -a "$TMP/aurorae/themes/SoberGlass" "$DEST/aurorae/themes/"
cp "$TMP/wallpapers/SoberGlass/metadata.json" "$IMAGES/SoberGlass/"
for size in 3840x2160 1080x2400; do
  python3 -c "import sys; from PIL import Image; Image.open(sys.argv[1]).convert('RGB').save(sys.argv[2], quality=88, optimize=True)" \
    "$TMP/wallpapers/SoberGlass/contents/images/$size.jpg" "$IMAGES/SoberGlass/contents/images/$size.jpg"
done
# Party's rainbow must not show up anywhere in Sober's files.
! grep -rIl -i -E "#(FF3B5C|FFE14D|3DFF8B|2EC5FF|8B5CFF|FF4FD8|990045)" "$DEST" || { echo "rainbow colours left"; exit 1; }
echo "DeskDroid Sober for native Plasma: $(du -sh "$DEST" | cut -f1) + wallpaper $(du -sh "$IMAGES/SoberGlass" | cut -f1)"
