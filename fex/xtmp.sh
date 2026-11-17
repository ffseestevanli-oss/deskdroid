#!/bin/sh
# Builds deskdroid-tmp.so (fex/xtmp.c) for 32- and 64-bit x86 programs into
# app/src/main/assets/x86/lib/<triple>/, the folders glibc's $LIB names on
# Ubuntu, the x86 system's distribution. Needs x86-64 Linux with gcc-multilib
# and a glibc no newer than the x86 system's (Ubuntu 24.04: 2.39).
set -e
cd "$(dirname "$0")/.."
OUT=app/src/main/assets/x86/lib
FLAGS="-shared -fPIC -O2 -s -fvisibility=hidden -Wall -Wno-format-truncation -Wl,--hash-style=both -Wl,-z,noexecstack"
mkdir -p "$OUT/x86_64-linux-gnu" "$OUT/i386-linux-gnu"
gcc $FLAGS -o "$OUT/x86_64-linux-gnu/deskdroid-tmp.so" fex/xtmp.c -ldl
gcc -m32 $FLAGS -o "$OUT/i386-linux-gnu/deskdroid-tmp.so" fex/xtmp.c -ldl
ls -l "$OUT"/*/deskdroid-tmp.so
