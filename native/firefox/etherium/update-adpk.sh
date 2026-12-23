#!/usr/bin/env bash
# A new Etherium store package from a fresh Firefox build, without a whole
# APK build: the browser's files in an earlier Etherium .adpk are replaced
# by the build's (native/firefox/build.sh's tarball), and what
# native/nativedesk/build.sh does to them for the store is done again here
# (libraries renamed to the APK's libdd_*, policies path, settings, strip).
# The package's own files (FFmpeg's libavcodec.so.61, the libpulse.so.0
# stand-in, icons, menu entry) stay as they were.
#
#   update-adpk.sh <old .adpk> <firefox tarball> <new .adpk> <version> <ndk dir>
#
# The APK must already have every libdd_* library the new browser needs:
# the script lists any library it can't place and stops.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OLD="$(realpath "$1")"; TARBALL="$(realpath "$2")"; NEW="$(realpath -m "$3")"; VERSION="$4"; NDK="$5"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android"
API=29
PROGRAM_DIR=/data/data/io.deskdroid.app/files/store/apps/firefox/program
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT

unzip -q "$OLD" -d "$W/pkg"
P="$W/pkg/program"
# The libraries the old browser took from the APK: the new one may use those.
apk_libs="$(find "$P" -type f -name '*.so*' -exec "$BIN/llvm-readelf" -d {} \; 2>/dev/null |
  sed -n 's/.*Shared library: \[\(libdd_[^]]*\)\].*/\1/p' | sort -u)"
# Keep the package's own additions, replace everything else with the build.
mkdir -p "$W/keep"
for f in libavcodec.so.61 libpulse.so.0; do [ -e "$P/$f" ] && cp -a "$P/$f" "$W/keep/"; done
rm -rf "$P" && mkdir -p "$P" "$W/ff"
tar xf "$TARBALL" -C "$W/ff"
cp -a "$W/ff/$(ls "$W/ff" | head -1)/." "$P/"
cp -a "$W/keep/." "$P/"
[ -e "$P/distribution/policies.json" ] && sed -i \
  "s|/data/data/io.deskdroid.app/files/kwin/firefox/|$PROGRAM_DIR/|g" "$P/distribution/policies.json"
"$HERE/settings.sh" "$P" "$PROGRAM_DIR"

unversioned() { echo "${1%%.so*}.so"; }
missing=()
while IFS= read -r -d '' f; do
  [ "$(head -c 4 "$f" | od -An -c | tr -d ' ')" = '177ELF' ] || continue
  [ "$(basename "$f")" = libpulse.so.0 ] && continue
  args=()
  for lib in $("$BIN/llvm-readelf" -d "$f" | sed -n 's/.*Shared library: \[\([^]]*\)\].*/\1/p'); do
    [ -e "$SYSROOT/$API/$(unversioned "$lib")" ] || [ -e "$SYSROOT/$(unversioned "$lib")" ] && continue
    [ -e "$(dirname "$f")/$lib" ] && continue
    case "$lib" in libdd_*|libc++_shared.so) continue ;; esac
    name="libdd_$(unversioned "$lib" | sed 's/^lib//')"
    if grep -qx "$name" <<<"$apk_libs"; then args+=(--replace-needed "$lib" "$name")
    else missing+=("$lib (for ${f#$P/})"); fi
  done
  [ ${#args[@]} -gt 0 ] && patchelf --page-size 16384 "${args[@]}" "$f"
  "$BIN/llvm-strip" --strip-unneeded "$f"
done < <(find "$P" -type f -print0)
if [ ${#missing[@]} -gt 0 ]; then
  printf '   not in the old package'"'"'s APK libraries: %s\n' "${missing[@]}"
  exit 1
fi

python3 - "$W/pkg" "$VERSION" <<'EOF'
import json, pathlib, re, sys
pkg, version = pathlib.Path(sys.argv[1]), sys.argv[2]
app = json.loads((pkg / "app.json").read_text())
app["version"] = version
(pkg / "app.json").write_text(json.dumps(app))
for meta in (pkg / "share/metainfo").glob("*.xml"):
    meta.write_text(re.sub(r'<release version="[^"]*"/>', f'<release version="{version}"/>', meta.read_text()))
EOF
# Fixed order and times, as native/nativedesk/build.sh's storezip.
rm -f "$NEW"
(cd "$W/pkg" && find . -type f -exec touch -h -d @315532800 {} + && find . -type f | LC_ALL=C sort | zip -q -X "$NEW" -@)
echo "$OLD -> $NEW ($VERSION, Firefox $(sed -n 's/^Version=//p' "$P/application.ini" | head -1))"
