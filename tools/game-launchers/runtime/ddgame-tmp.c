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
 *
 * It also lets Wine make its DLLs' code executable. Android (SELinux) refuses
 * PROT_EXEC on mappings of an app's own files, and Wine maps each .dll/.exe
 * from the prefix, then mprotects its .text executable: that fails ("failed
 * to set 60000020 protection ... noexec filesystem?") and nothing starts
 * ("could not load kernel32.dll"). Anonymous memory may be executable, so
 * when mprotect or mmap is refused for PROT_EXEC, the range is moved into
 * anonymous memory holding the same bytes and the protection set there.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <stdint.h>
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

/* --- executable code from the app's files (see the top) ------------------ */

static long page_size(void) { static long ps; if (!ps) ps = sysconf(_SC_PAGESIZE); return ps > 0 ? ps : 4096; }

static int (*real_mprotect)(void *, size_t, int);
static void *(*real_mmap)(void *, size_t, int, int, int, off_t);

static int resolve(void) {
    if (!real_mprotect) real_mprotect = (int (*)(void *, size_t, int))dlsym(RTLD_NEXT, "mprotect");
    if (!real_mmap) real_mmap = (void *(*)(void *, size_t, int, int, int, off_t))dlsym(RTLD_NEXT, "mmap");
    return real_mprotect && real_mmap;
}

/* The pages [a, a+len) as private anonymous memory with the same bytes, in
 * place (mremap moves the copy over them at once, so no thread sees a gap),
 * then prot. 0 or -1 with errno. */
static int to_anon(void *a, size_t len, int prot) {
    if (real_mprotect(a, len, PROT_READ) != 0) return -1;   /* readable to copy; no exec asked */
    void *c = real_mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (c == MAP_FAILED) return -1;
    memcpy(c, a, len);
    if (real_mprotect(c, len, prot) != 0) { int e = errno; munmap(c, len); errno = e; return -1; }
    if (mremap(c, len, len, MREMAP_MAYMOVE | MREMAP_FIXED, a) == a) return 0;
    /* No mremap (emulator?): map over the pages and copy back. */
    void *m = real_mmap(a, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
    if (m != a) { munmap(c, len); errno = EACCES; return -1; }
    memcpy(a, c, len);
    munmap(c, len);
    return real_mprotect(a, len, prot);
}

EXPORT int mprotect(void *a, size_t len, int prot) {
    if (!resolve()) { errno = ENOSYS; return -1; }
    int r = real_mprotect(a, len, prot);
    if (r == 0 || !(prot & PROT_EXEC) || (errno != EACCES && errno != EPERM)) return r;
    int e = errno;
    long ps = page_size();
    char *s = (char *)((uintptr_t)a & ~(uintptr_t)(ps - 1));
    size_t n = ((char *)a + len - s + ps - 1) & ~(size_t)(ps - 1);
    if (to_anon(s, n, prot) == 0) return 0;
    errno = e;
    return -1;
}

static void *map_exec(void *a, size_t len, int prot, int fl, int fd, off_t off) {
    void *r = real_mmap(a, len, prot, fl, fd, off);
    if (r != MAP_FAILED || fd < 0 || (fl & MAP_ANONYMOUS) || !(prot & PROT_EXEC) ||
        (errno != EACCES && errno != EPERM)) return r;
    /* A shared, writable file mapping can't be copied: its writes would be lost. */
    if ((fl & MAP_TYPE) != MAP_PRIVATE && (prot & PROT_WRITE)) return r;
    int e = errno;
    int keep = fl & (MAP_FIXED | MAP_FIXED_NOREPLACE | MAP_32BIT | MAP_NORESERVE | MAP_POPULATE);
    void *m = real_mmap(a, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | keep, -1, 0);
    if (m == MAP_FAILED) { errno = e; return MAP_FAILED; }
    size_t got = 0;
    while (got < len) {
        ssize_t k = pread(fd, (char *)m + got, len - got, off + (off_t)got);
        if (k < 0 && errno == EINTR) continue;
        if (k <= 0) break;          /* past the end: zeros, as a file mapping */
        got += (size_t)k;
    }
    if (real_mprotect(m, len, prot) != 0) { munmap(m, len); errno = e; return MAP_FAILED; }
    return m;
}

EXPORT void *mmap(void *a, size_t len, int prot, int fl, int fd, off_t off) {
    if (!resolve()) { errno = ENOSYS; return MAP_FAILED; }
    return map_exec(a, len, prot, fl, fd, off);
}
EXPORT void *mmap64(void *a, size_t len, int prot, int fl, int fd, off_t off) {
    if (!resolve()) { errno = ENOSYS; return MAP_FAILED; }
    return map_exec(a, len, prot, fl, fd, off);
}
