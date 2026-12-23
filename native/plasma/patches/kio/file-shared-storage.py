#!/usr/bin/env python3
"""Moving and copying files on the phone's shared storage.

Android's shared storage (/storage/emulated/N) is a FUSE file system run by
the MediaProvider app, which decides every rename and every new file itself.
It sometimes refuses a rename into another folder (EACCES or EPERM) that it
allows a little later, notably right after the target folder was made, while
making a new file there works. The file worker then reported "Access denied"
and the move stopped.

On shared storage, the worker now:
- retries a refused rename or a refused new file for a moment;
- if the rename is still refused, reports it as unsupported, so the copy job
  moves the file by copying it and deleting the original (as it does between
  drives);
- logs each refusal with its error, so DeskDroid's log shows what Android did.
And Dolphin no longer refuses a drop, Paste or move into a folder there
on its own (see the second part, at the end).
"""
import sys

HELPERS = r"""// DeskDroid: see native/plasma/patches/kio/file-shared-storage.py.
static bool deskdroidOnSharedStorage(const QByteArray &path)
{
    return path.startsWith("/storage/") || path.startsWith("/sdcard/");
}

// Calls op() until it succeeds or fails with something other than EACCES or
// EPERM, for about 1.5 s on shared storage (once elsewhere). Returns op()'s
// last result, with errno as op() left it.
template<typename Op>
static int deskdroidRetryRefused(const char *what, const QByteArray &path, bool shared, Op op)
{
    int r = op();
    if (r != -1 || !shared) {
        return r;
    }
    int err = errno;
    int tries = 1;
    while ((err == EACCES || err == EPERM) && tries < 16) {
        QThread::msleep(100);
        ++tries;
        r = op();
        if (r != -1) {
            qCWarning(KIO_FILE) << "deskdroid: Android allowed" << what << path << "after" << tries << "tries";
            return r;
        }
        err = errno;
    }
    qCWarning(KIO_FILE) << "deskdroid: Android refused" << what << path << "after" << tries << "tries:" << strerror(err);
    errno = err;
    return r;
}

"""

def add_helpers(t, anchor):
    assert t.count(anchor) >= 1, anchor
    i = t.index(anchor)
    t = t[:i] + HELPERS + t[i:]
    for inc in ("#include <QThread>\n", "#include <cstring>\n"):
        if inc not in t:
            first = t.index("#include ")
            t = t[:first] + inc + t[first:]
    return t

# KF 6.32: copy() is in file_unix_copy.cpp and opens the new file with openat()
# relative to a folder; a folder on Android's FUSE shared storage counts.
p = sys.argv[1] + "/src/kioworkers/file/file_unix_copy.cpp"
t = open(p).read()
t = add_helpers(t, "PreserveFn makePreserveFn(")
old = "    int destFd = ::openat(destDirFd, outName.constData(), oflags, createMode);\n"
assert t.count(old) == 1, "copy dest open"
t = t.replace(old, """    bool deskdroidShared = destDirFd == AT_FDCWD ? deskdroidOnSharedStorage(outName) : false;
    if (destDirFd != AT_FDCWD) {
        struct statfs deskdroidFs;
        deskdroidShared = fstatfs(destDirFd, &deskdroidFs) == 0 && deskdroidFs.f_type == 0x65735546; // FUSE
    }
    int destFd = deskdroidRetryRefused("making", outName, deskdroidShared, [&] {
        return ::openat(destDirFd, outName.constData(), oflags, createMode);
    });
""")
if "#include <sys/vfs.h>\n" not in t:
    t = t.replace("#include <sys/stat.h>\n", "#include <sys/stat.h>\n#include <sys/vfs.h>\n", 1)
assert "#include <sys/vfs.h>" in t
open(p, "w").write(t)

# rename(): retry, then let the copy job copy and delete instead.
p = sys.argv[1] + "/src/kioworkers/file/file_unix.cpp"
t = open(p).read()
t = add_helpers(t, "WorkerResult FileProtocol::rename(")
old = """    if (rename_errno == 0 || rename_errno == EINVAL || rename_errno == ENOSYS) {
        if (::rename(_src.data(), _dest.data()) == 0) {
            return WorkerResult::pass();
        }
        rename_errno = errno;
    }
"""
assert t.count(old) == 1, "rename"
t = t.replace(old, """    const bool deskdroidShared = deskdroidOnSharedStorage(_src) || deskdroidOnSharedStorage(_dest);
    if (rename_errno == 0 || rename_errno == EINVAL || rename_errno == ENOSYS
        || (deskdroidShared && (rename_errno == EACCES || rename_errno == EPERM))) {
        if (deskdroidRetryRefused("moving to", _dest, deskdroidShared, [&] {
                return ::rename(_src.data(), _dest.data());
            }) == 0) {
            return WorkerResult::pass();
        }
        rename_errno = errno;
    }
    if (deskdroidShared && (rename_errno == EACCES || rename_errno == EPERM)) {
        qCWarning(KIO_FILE) << "deskdroid: moving" << _src << "by copying it and deleting the original";
        return WorkerResult::fail(KIO::ERR_UNSUPPORTED_ACTION, QStringLiteral("rename"));
    }
""")
open(p, "w").write(t)

# Dolphin checks writability itself before it asks the worker: the drop
# (KIO::DropJob), Paste and the copy job's look at the target folder all go
# by KFileItem::isWritable() or the folder's mode bits. On shared storage
# those come from Android's file system and say nothing reliable about what
# MediaProvider will allow, so there the operation itself decides.
src = sys.argv[1] + "/src/core/kfileitem.cpp"
t = open(src).read()
old = """bool KFileItem::isWritable() const
{
    if (!d) {
        return false;
    }

    d->ensureInitialized();
"""
assert t.count(old) == 1, "isWritable"
t = t.replace(old, old + """
    // DeskDroid: see native/plasma/patches/kio/file-shared-storage.py.
    if (d->m_bIsLocalUrl && d->m_url.toLocalFile().startsWith(QLatin1String("/storage/emulated/"))) {
        return QFileInfo::exists(d->m_url.toLocalFile());
    }
""")
open(src, "w").write(t)

src = sys.argv[1] + "/src/core/copyjob.cpp"
t = open(src).read()
old = "                const bool isWritable = (permissions & S_IWUSR);\n"
assert t.count(old) == 1, "copyjob writable"
t = t.replace(old, """                const bool isWritable = (permissions & S_IWUSR)
                    || (m_dest.isLocalFile() && m_dest.toLocalFile().startsWith(QLatin1String("/storage/emulated/"))); // DeskDroid
""")
open(src, "w").write(t)

# Third part: the listed folder's own entry. Android's shared storage doesn't
# return "." when a folder is read, so the worker never listed the folder
# itself. KIO makes up a default one only when the folder has something in
# it; for an empty folder (one just made, like "folder 2") Dolphin had no
# entry for the folder it shows, took it as read-only, and refused to paste
# or drop there until a new file in it made the folder non-empty. List the
# folder's own entry, from a real stat, whenever "." didn't come up.
src = sys.argv[1] + "/src/kioworkers/file/file_unix.cpp"
t = open(src).read()
old = """    QT_DIRENT *ep;
    while ((ep = QT_READDIR(dp)) != nullptr) {
        if (wasKilled()) {
            closedir(dp);
            return WorkerResult::pass();
        }

        entry.clear();

        const QString filename = QFile::decodeName(ep->d_name);
"""
assert t.count(old) == 1, "listDir loop"
t = t.replace(old, """    QT_DIRENT *ep;
    bool deskdroidSawDot = false;
    while ((ep = QT_READDIR(dp)) != nullptr) {
        if (wasKilled()) {
            closedir(dp);
            return WorkerResult::pass();
        }

        entry.clear();

        const QString filename = QFile::decodeName(ep->d_name);
        if (filename == QLatin1String(".")) {
            deskdroidSawDot = true;
        }
""")
old = """    closedir(dp);

    return WorkerResult::pass();
}
"""
# The first closedir+pass after listDir's loop.
i = t.index("WorkerResult FileProtocol::listDir(")
j = t.index(old, i)
t = t[:j] + """    closedir(dp);

    // DeskDroid: see native/plasma/patches/kio/file-shared-storage.py.
    if (!deskdroidSawDot) {
        entry.clear();
        if (createUDSEntry(QStringLiteral("."), AT_FDCWD, _path, _path, entry, details | KIO::StatBasic | KIO::StatUser | KIO::StatTime, path)) {
            listEntry(entry);
        }
    }

    return WorkerResult::pass();
}
""" + t[j + len(old):]
open(src, "w").write(t)
