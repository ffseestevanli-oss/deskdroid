#!/usr/bin/env python3
"""Publish DeskDroid's own packages (.adpk) to Agora's catalog.

Agora reads index.json and the packages from the store-pr-31 release of
github.com/ffseestevanli-oss/deskdroid (Store.kt FALLBACK_URL). Run this
whenever a DD program (Etherium, ViPER FX, Sasha, DD Party, ...) gets a new
build:

    tools/store-publish.py apk/etherium-161.0.adpk apk/viperfx-0.7.adpk
    tools/store-publish.py --dry-run apk/sasha-0.1.12.adpk     # just show the change

For each package it reads app.json (id, name, summary, version, needs), takes
its 128 px icon, and replaces that id's catalog entry (file
<id-or-name>-<version>.adpk, so older files stay on the release). It refuses a
version that isn't newer than the catalog's, unless --force, so the store
never offers a downgrade. Packages are marked "source": "deskdroid" so they
stay in the DeskDroid Repo tab even when they need a Flatpak runtime.

GitHub release uploads don't go through this environment's proxy, so the
files go up the way they did on 2026-11-13 and 2026-11-20: pushed in 90 MiB
parts to a temporary orphan branch, store-upload-tmp, whose workflow
(tools/store-upload.yml) joins them, checks every sha256 against index.json,
uploads to the release and deletes the branch. Needs `gh` and git push
access to the GitHub repository.
"""
import argparse, hashlib, json, os, re, shutil, subprocess, sys, tempfile, zipfile

REPO = "ffseestevanli-oss/deskdroid"
RELEASE = "store-pr-31"
PART = 90 * 1024 * 1024
HERE = os.path.dirname(os.path.abspath(__file__))
# File names on the release, where the package id isn't the program's name.
FILE_NAMES = {"firefox": "etherium"}


def parts(v):
    return [int(n) if n else s for n, s in re.findall(r"(\d+)|([a-z]+)", v.split("+")[0].lower())]


def compare(a, b):
    """Same order as Agora (native/plasma/software/qml/Versions.js)."""
    if a == b: return 0
    x, y = parts(a), parts(b)
    for i in range(max(len(x), len(y))):
        p = x[i] if i < len(x) else None
        q = y[i] if i < len(y) else None
        if p is None: return -1 if isinstance(q, int) else 1
        if q is None: return 1 if isinstance(p, int) else -1
        if isinstance(p, int) != isinstance(q, int): return 1 if isinstance(p, int) else -1
        if p != q: return -1 if p < q else 1
    return 0


def gh(*args, binary=False):
    return subprocess.run(["gh", *args], check=True, capture_output=True, text=not binary).stdout


def live_index():
    assets = json.loads(gh("api", f"repos/{REPO}/releases/tags/{RELEASE}", "--jq", ".assets"))
    aid = next(a["id"] for a in assets if a["name"] == "index.json")
    return json.loads(gh("api", "-H", "Accept: application/octet-stream", f"repos/{REPO}/releases/assets/{aid}", binary=True))


def read_package(path):
    with zipfile.ZipFile(path) as z:
        meta = json.loads(z.read("app.json"))
        icons = {}
        for n in z.namelist():
            m = re.match(r"share/icons/hicolor/(\d+)x\d+/apps/.+\.png$", n)
            if m: icons[int(m.group(1))] = z.read(n)
        icon = icons[min(icons, key=lambda s: abs(s - 128))] if icons else None
    return meta, icon


def main():
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("adpk", nargs="+")
    ap.add_argument("--dry-run", action="store_true", help="show the catalog change, upload nothing")
    ap.add_argument("--force", action="store_true", help="publish even if it isn't newer than the catalog's")
    args = ap.parse_args()

    index = live_index()
    apps = {a["id"]: a for a in index["apps"]}
    work = tempfile.mkdtemp(prefix="store-publish-")
    out = os.path.join(work, "parts")
    os.makedirs(out)
    for path in args.adpk:
        meta, icon = read_package(path)
        pid, version = meta["id"], meta.get("version", "")
        old = apps.get(pid)
        if old and compare(version, old.get("version", "")) <= 0 and not args.force:
            sys.exit(f"{pid} {version} isn't newer than the catalog's {old['version']} (use --force to publish it anyway)")
        base = FILE_NAMES.get(pid, pid)
        data = open(path, "rb").read()
        entry = {"id": pid, "name": meta.get("name", pid), "summary": meta.get("summary", ""), "version": version,
                 "size": len(data), "sha256": hashlib.sha256(data).hexdigest(), "file": f"{base}-{version}.adpk",
                 "icon": "", "source": "deskdroid"}
        if meta.get("needs"): entry["needs"] = meta["needs"]
        if meta.get("kind"): entry["kind"] = meta["kind"]   # "runtime" lands in Dependencies
        if old and old.get("repo"): entry["repo"] = old["repo"]
        if icon:
            entry["icon"] = f"{base}-{version}.png"
            open(os.path.join(out, entry["icon"]), "wb").write(icon)
        elif old and old.get("icon"):
            entry["icon"] = old["icon"]
        for i in range(0, len(data), PART):
            open(os.path.join(out, f"{entry['file']}.part{i // PART:02d}"), "wb").write(data[i:i + PART])
        print(f"{pid}: {old['version'] if old else '(new)'} -> {version}  ({entry['file']}, {len(data)} bytes)")
        if old: old.clear(); old.update(entry)
        else: index["apps"].append(entry); apps[pid] = entry
    json.dump(index, open(os.path.join(out, "index.json"), "w"), indent=1)
    if args.dry_run:
        print("dry run: nothing uploaded; the files are in", work)
        return
    os.makedirs(os.path.join(work, ".github/workflows"))
    shutil.copy(os.path.join(HERE, "store-upload.yml"), os.path.join(work, ".github/workflows/store-upload.yml"))
    git = lambda *a: subprocess.run(["git", "-C", work, *a], check=True)
    git("init", "-q", "-b", "store-upload-tmp")
    git("add", "-A")
    git("-c", "user.name=DeskDroid store", "-c", "user.email=noreply@deskdroid.invalid", "commit", "-qm",
        "Store upload (temporary): " + ", ".join(os.path.basename(p) for p in args.adpk))
    git("push", "-f", f"https://github.com/{REPO}", "store-upload-tmp")
    print(f"Pushed. The 'Store upload (temporary)' workflow uploads to {RELEASE} and deletes the branch:")
    print(f"  gh api 'repos/{REPO}/actions/workflows/store-upload.yml/runs?per_page=1' --jq '.workflow_runs[0]|.status,.conclusion'")
    shutil.rmtree(work)


if __name__ == "__main__":
    main()
