#!/usr/bin/env python3
"""Moving files to the Trash on Android.

Every "Move to Trash" failed with "Access denied", so the Trash looked
read-only. Two things in KIO's trash worker (kioworkers/trash/trashimpl.cpp)
don't hold on Android:

- Before trashing a file it checks that the file is writable with
  faccessat(..., W_OK, AT_SYMLINK_NOFOLLOW). Bionic refuses any flags there
  (EINVAL, see bionic's faccessat.cpp), so the check failed for every file.
  Now: no flags. A symlink is skipped, as glibc passes it (a link's own mode
  is always 0777). On the phone's shared storage (/storage/..., /sdcard/...)
  the mode bits say nothing reliable about what Android allows (see
  file-shared-storage.py), so there the move itself decides.
- A file on another file system than $HOME goes to that file system's own
  trash ($topdir/.Trash-$uid), and since KF 6.2x there's no fallback when
  that can't be made (upstream's "TODO Add fallback to home trash"). Shared
  storage is a FUSE mount KIO counts as a pseudo file system, and Android
  doesn't let the app make folders at its top, so those files had no trash.
  Now they go to the home trash (~/.local/share/Trash), as KIO did before:
  the move copies them there and deletes the original.
"""
import sys

p = sys.argv[1] + "/src/kioworkers/trash/trashimpl.cpp"
t = open(p).read()


def edit(old, new, count=1):
    global t
    if t.count(old) != count:
        sys.exit(f"trash-android.py: expected {count} of '{old.strip()[:70]}', found {t.count(old)}")
    t = t.replace(old, new)


edit("""    if (::faccessat(AT_FDCWD, origPath_c.constData(), W_OK, AT_SYMLINK_NOFOLLOW) == -1) {
        error(KIO::ERR_ACCESS_DENIED, origPath);
        return false;
    }
""", """    // DeskDroid: see native/plasma/patches/kio/trash-android.py.
    const bool deskdroidShared = origPath_c.startsWith("/storage/") || origPath_c.startsWith("/sdcard/");
    if (!S_ISLNK(buff_src.st_mode) && !deskdroidShared && ::faccessat(AT_FDCWD, origPath_c.constData(), W_OK, 0) == -1) {
        error(KIO::ERR_ACCESS_DENIED, origPath);
        return false;
    }
""")

# Every "no trash on that file system" in findTrashDirectory: the home trash.
start = t.index("std::optional<quint64> TrashImpl::findTrashDirectory(const QString &origPath)\n{")
end = t.index("\n}\n", start)
body = t[start:end]
n = body.count("        return {};\n")
if n != 4:
    sys.exit(f"trash-android.py: expected 4 'return {{}};' in findTrashDirectory, found {n}")
body = body.replace("        return {};\n",
                    "        return {0}; // DeskDroid: the home trash (trash-android.py)\n")
t = t[:start] + body + t[end:]

open(p, "w").write(t)
