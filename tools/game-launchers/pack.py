#!/usr/bin/env python3
"""Packs a folder laid out like an .adpk (app.json, program/, share/...) into
an .adpk (a zip, as Store.installZip reads it). Files keep their modes; the
store marks ELF files executable itself.

    pack.py <folder> <out.adpk>
"""
import json
import os
import stat
import sys
import zipfile


def main(src, out):
    with open(os.path.join(src, "app.json")) as f:
        meta = json.load(f)
    names = []
    for root, dirs, files in os.walk(src):
        dirs.sort()
        for n in sorted(files):
            p = os.path.join(root, n)
            if os.path.islink(p):
                sys.exit(f"{p}: a symbolic link (the store can't carry them)")
            names.append(os.path.relpath(p, src))
    # The launcher first, as tools/flathub-adpk does.
    names.sort(key=lambda n: (n not in ("app.txt", "app.json", "program.txt", "program.env"), n))
    tmp = out + ".part"
    with zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED, compresslevel=9, allowZip64=True) as z:
        for n in names:
            p = os.path.join(src, n)
            zi = zipfile.ZipInfo(n, (1980, 1, 1, 0, 0, 0))
            zi.compress_type = zipfile.ZIP_DEFLATED
            zi.external_attr = (stat.S_IFREG | (os.stat(p).st_mode & 0o777)) << 16
            with open(p, "rb") as s, z.open(zi, "w", force_zip64=os.path.getsize(p) > 0x7FFFFFFF) as d:
                while True:
                    b = s.read(1 << 20)
                    if not b:
                        break
                    d.write(b)
    os.replace(tmp, out)
    print(f"{out}: {meta['id']} {meta.get('version', '')}, {os.path.getsize(out) / 1e6:.1f} MB, {len(names)} files")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
