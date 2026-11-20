/*
 * ddgame-tmp.so: the rest of /tmp for Wine on DeskDroid (x86-64 only: in
 * Wine's WoW64 mode every Unix-side program is 64-bit).
 *
 * deskdroid-tmp.so (fex/xtmp.c, preloaded for every x86 program through the
 * x86 system's /etc/ld.so.preload) takes /tmp to $DESKDROID_TMP in open,
 * openat, fstatat, mkdirat, bind, connect and friends. Wine finds its
 * server's folder (/tmp/.wine-<uid>/server-<dev>-<ino>) with mkdir, lstat
 * and chdir, which glibc exports as functions of their own, so they reach
 * Android's / (no /tmp) and wineserver can't start. This library maps those
 * the same way. Built by tools/game-launchers/build.sh into the Wine runtime
 * package; game-x86.sh preloads it for Wine only.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

/* path, or the same path under $DESKDROID_TMP when it's /tmp or under it. */
static const char *map(const char *path, char *buf) {
    const char *t = getenv("DESKDROID_TMP");
    if (!path || !t || !*t || strncmp(path, "/tmp", 4) != 0) return path;
    if (path[4] != '\0' && path[4] != '/') return path;
    int n = snprintf(buf, PATH_MAX, "%s%s", t, path + 4);
    return n > 0 && n < PATH_MAX ? buf : path;
}

#define REAL(ret, name, ...) \
    static ret (*real)(__VA_ARGS__); \
    if (!real) real = (ret (*)(__VA_ARGS__))dlsym(RTLD_NEXT, #name); \
    if (!real) { errno = ENOSYS; return (ret)-1; }

EXPORT int mkdir(const char *p, mode_t m) { char b[PATH_MAX]; REAL(int, mkdir, const char *, mode_t) return real(map(p, b), m); }
EXPORT int rmdir(const char *p) { char b[PATH_MAX]; REAL(int, rmdir, const char *) return real(map(p, b)); }
EXPORT int chdir(const char *p) { char b[PATH_MAX]; REAL(int, chdir, const char *) return real(map(p, b)); }
EXPORT int unlink(const char *p) { char b[PATH_MAX]; REAL(int, unlink, const char *) return real(map(p, b)); }
EXPORT int access(const char *p, int m) { char b[PATH_MAX]; REAL(int, access, const char *, int) return real(map(p, b), m); }
EXPORT int stat(const char *p, struct stat *s) { char b[PATH_MAX]; REAL(int, stat, const char *, struct stat *) return real(map(p, b), s); }
EXPORT int lstat(const char *p, struct stat *s) { char b[PATH_MAX]; REAL(int, lstat, const char *, struct stat *) return real(map(p, b), s); }
EXPORT int stat64(const char *p, struct stat64 *s) { char b[PATH_MAX]; REAL(int, stat64, const char *, struct stat64 *) return real(map(p, b), s); }
EXPORT int lstat64(const char *p, struct stat64 *s) { char b[PATH_MAX]; REAL(int, lstat64, const char *, struct stat64 *) return real(map(p, b), s); }
