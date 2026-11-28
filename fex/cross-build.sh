#!/usr/bin/env bash
# fex/build.sh without an ARM64 machine: builds FEX-Emu on x86-64 with
# clang targeting aarch64, against a sysroot of Debian trixie's arm64 C and
# C++ libraries (the same ones fex/build.sh's debian:trixie container has),
# and packs the same .tar.zst. Used for FEX-2611.1, when the GitHub ARM runner
# fex.yml used was gone.
#   fex/cross-build.sh [outdir]
# Needs clang, lld, llvm (19), cmake, ninja, git, curl, xz, zstd, dpkg-deb.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$(mkdir -p "${1:-$HERE/out}" && cd "${1:-$HERE/out}" && pwd)"
TAG="$(cat "$HERE/VERSION")"
NAME=deskdroid-fex-arm64
LLVM="${LLVM_SUFFIX:--19}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# The sysroot: glibc, the kernel headers, libstdc++ and libgcc from trixie.
SYSROOT="$WORK/sysroot"
MIRROR=https://deb.debian.org/debian
curl -sSfL "$MIRROR/dists/trixie/main/binary-arm64/Packages.xz" | xz -d > "$WORK/Packages"
for p in libc6 libc6-dev linux-libc-dev libstdc++-14-dev libstdc++6 libgcc-14-dev libgcc-s1 libatomic1; do
  f="$(awk -v P="$p" '$1=="Package:"{pk=$2} $1=="Filename:" && pk==P {print $2}' "$WORK/Packages" | sort -V | tail -1)"
  curl -sSfL -o "$WORK/p.deb" "$MIRROR/$f"
  dpkg-deb -x "$WORK/p.deb" "$SYSROOT"
done
# Merged /usr: glibc's linker scripts name /lib/...
for d in lib bin sbin; do [ -e "$SYSROOT/$d" ] || ln -s "usr/$d" "$SYSROOT/$d"; done

cat > "$WORK/aarch64.cmake" <<EOF
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR aarch64)
set(CMAKE_SYSROOT $SYSROOT)
set(CMAKE_C_COMPILER clang$LLVM)
set(CMAKE_CXX_COMPILER clang++$LLVM)
set(CMAKE_C_COMPILER_TARGET aarch64-linux-gnu)
set(CMAKE_CXX_COMPILER_TARGET aarch64-linux-gnu)
set(CMAKE_AR llvm-ar$LLVM)
set(CMAKE_RANLIB llvm-ranlib$LLVM)
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE ONLY)
EOF
# FEX's build asks for "lld" by name.
mkdir -p "$WORK/bin" && ln -s "$(command -v ld.lld$LLVM)" "$WORK/bin/ld.lld" && ln -s "$(command -v lld$LLVM)" "$WORK/bin/lld"
export PATH="$WORK/bin:$PATH"

git clone -q --depth 1 -b "$TAG" https://github.com/FEX-Emu/FEX.git "$WORK/src"
git -C "$WORK/src" submodule update -q --init --depth 1
for p in "$HERE"/patches/*.patch; do git -C "$WORK/src" apply --verbose "$p"; done

# The same options as fex/build.sh, plus the cross toolchain and lld.
cmake -S "$WORK/src" -B "$WORK/build" -G Ninja -DCMAKE_TOOLCHAIN_FILE="$WORK/aarch64.cmake" \
  -DCMAKE_BUILD_TYPE=Release -DUSE_LINKER=lld \
  -DCMAKE_INSTALL_PREFIX=/usr/local -DCMAKE_INSTALL_LIBDIR=lib \
  -DTUNE_CPU=none -DCMAKE_CXX_SCAN_FOR_MODULES=OFF \
  -DENABLE_LTO=True -DENABLE_ASSERTIONS=False -DENABLE_CCACHE=False \
  -DBUILD_TESTING=False -DBUILD_THUNKS=False -DBUILD_FEXCONFIG=False \
  -DCMAKE_EXE_LINKER_FLAGS="-fuse-ld=lld -Wl,--disable-new-dtags" -DCMAKE_SHARED_LINKER_FLAGS="-fuse-ld=lld -Wl,--disable-new-dtags" \
  -DCMAKE_INSTALL_RPATH='$ORIGIN/../lib:$ORIGIN/../lib/fex-deps:$ORIGIN:$ORIGIN/fex-deps' \
  -DCMAKE_BUILD_WITH_INSTALL_RPATH=True
cmake --build "$WORK/build"
R="$WORK/root"
DESTDIR="$R" cmake --install "$WORK/build"

rm -rf "$R/usr/local/share/binfmts" "$R/usr/local/lib/binfmt.d" "$R/usr/local/share/man" "$R/usr/local/include"
[ -e "$R/usr/local/bin/FEXInterpreter" ] || ln -s FEX "$R/usr/local/bin/FEXInterpreter"
# What FEX needs beyond glibc: libstdc++ and libgcc_s, from the sysroot.
mkdir -p "$R/usr/local/lib/fex-deps" "$R/usr/local/share/deskdroid-fex"
needed="$(find "$R" -type f -exec sh -c 'file -b "$1" | grep -q "^ELF"' _ {} \; -print |
  xargs -r -n 1 llvm-readelf$LLVM -d | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' | sort -u)"
for lib in $needed; do
  case "$lib" in
    ld-linux-*|libc.so.*|libm.so.*|libdl.so.*|libpthread.so.*|librt.so.*|libresolv.so.*|libutil.so.*|libanl.so.*|libnss_*|libmvec.so.*|libFEXCore*) ;;
    *) cp -L "$SYSROOT/usr/lib/aarch64-linux-gnu/$lib" "$R/usr/local/lib/fex-deps/" && echo "bundled $lib" ;;
  esac
done
echo "$TAG" > "$R/usr/local/share/deskdroid-fex/version"
find "$R" -not -type d | sort

tar -C "$R" --owner=0 --group=0 -cf - usr | zstd -T0 -19 -q -f -o "$OUT/$NAME.tar.zst"
( cd "$OUT" && sha256sum "$NAME.tar.zst" > "$NAME.tar.zst.sha256" && echo "$TAG" > "$NAME.version" )
ls -lh "$OUT"
