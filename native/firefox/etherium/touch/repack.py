#!/usr/bin/env python3
"""Etherium's touch gestures (this folder) put into a browser that is already
built, without building Firefox again: the actor's modules go into
browser/omni.ja, its entry into the registry in omni.ja.

    repack.py <etherium .adpk> <new .adpk> <new version>   a new store package
    repack.py --dir <firefox folder>                       a browser's folder, in place

A build from source gets the same from native/firefox/deskdroid.py. Firefox
keeps compiled copies of its scripts in each profile, which a browser with
the same build ID would go on using: a .purgecaches file next to the program
has it throw them away once.
"""
import io
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import zipfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import actor  # noqa: E402

REGISTRY = "moz-src/browser/components/DesktopActorRegistry.sys.mjs"


def rewrite_zip(path, change):
    """Rewrites the zip at path: change(name, data) returns the new data (or
    None to keep it); extra files come from change.extra (name -> data).
    Firefox's own jars (omni.ja) put their index first, which Python's
    zipfile can't read: unzip unpacks them (warning about the layout), and
    they are written back as an ordinary zip, which Firefox reads as well."""
    names = subprocess.run(["unzip", "-Z1", str(path)], capture_output=True, text=True).stdout.splitlines()
    if not names:
        sys.exit(f"{path}: can't list it")
    with tempfile.TemporaryDirectory() as tmp:
        r = subprocess.run(["unzip", "-q", "-o", str(path), "-d", tmp], capture_output=True, text=True)
        if r.returncode not in (0, 1, 2):
            sys.exit(f"{path}: unzip failed: {r.stderr}")
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as out:
            for name in names:
                zi = zipfile.ZipInfo(name, date_time=(2010, 1, 1, 0, 0, 0))
                if name.endswith("/"):
                    out.writestr(zi, b"")
                    continue
                data = pathlib.Path(tmp, name).read_bytes()
                new = change(name, data)
                zi.compress_type = zipfile.ZIP_DEFLATED
                out.writestr(zi, data if new is None else new)
            for name, data in getattr(change, "extra", {}).items():
                if name not in names:
                    zi = zipfile.ZipInfo(name, date_time=(2010, 1, 1, 0, 0, 0))
                    zi.compress_type = zipfile.ZIP_DEFLATED
                    out.writestr(zi, data)
    pathlib.Path(path).write_bytes(buf.getvalue())


def patch_program(program):
    program = pathlib.Path(program)
    files = {f"actors/{f}": (actor.HERE / f).read_bytes() for f in actor.FILES}

    def browser_omni(name, data):
        return files.get(name)
    browser_omni.extra = files
    rewrite_zip(program / "browser/omni.ja", browser_omni)

    found = []

    def gre_omni(name, data):
        if name != REGISTRY:
            return None
        found.append(name)
        return actor.patch_registry(data.decode()).encode()
    rewrite_zip(program / "omni.ja", gre_omni)
    if not found:
        sys.exit(f"omni.ja: no {REGISTRY}")
    for d in (program, program / "browser"):
        (d / ".purgecaches").write_bytes(b"")
    print(f"touch gestures: added to {program}")


def repack(adpk, out, version):
    with tempfile.TemporaryDirectory() as tmp:
        tmp = pathlib.Path(tmp)
        with zipfile.ZipFile(adpk) as z:
            infos = z.infolist()
            z.extractall(tmp)
        for info in infos:  # keep the programs and libraries executable
            mode = info.external_attr >> 16
            if mode:
                (tmp / info.filename).chmod(mode & 0o7777 or 0o644)
        patch_program(tmp / "program")
        app = json.loads((tmp / "app.json").read_text())
        old = app["version"]
        app["version"] = version
        (tmp / "app.json").write_text(json.dumps(app))
        for meta in (tmp / "share/metainfo").glob("*.xml"):
            meta.write_text(re.sub(r'<release version="[^"]*"/>', f'<release version="{version}"/>', meta.read_text()))
        # Same order and the same kind of entries as the package had, plus the new files.
        names = [i.filename for i in infos]
        extra = ["program/.purgecaches", "program/browser/.purgecaches"]
        with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
            for name in names + extra:
                p = tmp / name
                zi = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
                if name.endswith("/"):
                    zi.external_attr = (0o40755 << 16) | 0x10
                    z.writestr(zi, b"")
                    continue
                zi.external_attr = (p.stat().st_mode & 0o777 | 0o100000) << 16
                zi.compress_type = zipfile.ZIP_DEFLATED
                with open(p, "rb") as f:
                    z.writestr(zi, f.read())
        print(f"{adpk} ({old}) -> {out} ({version})")


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--dir":
        patch_program(sys.argv[2])
    elif len(sys.argv) == 4:
        repack(*sys.argv[1:])
    else:
        sys.exit(__doc__)
