/*
 * deskdroid-tmp.so: a /tmp for x86 programs on DeskDroid's native desktop
 * (Steam and what it starts, run by FEX-Emu; steam-x86.sh preloads it with
 * LD_PRELOAD=".../$LIB/deskdroid-tmp.so", so each program gets its own
 * build). The app ships it built, as app/src/main/assets/x86/lib/<triple>/
 * deskdroid-tmp.so, from (on x86-64 Linux with gcc-multilib):
 *   fex/xtmp.sh
 *
 * Android has no /tmp, and FEX's x86 system can't make one: FEX looks for a
 * path in the x86 system first, but makes new folders (mkdir), removes and
 * renames files on Android's side, where / is read-only. Steam stops at its
 * first step ("Steam cannot run. Please delete some /tmp/dumps* directories"),
 * and keeps sockets and locks in /tmp later.
 *
 * Every path that is /tmp or under it (and /var/tmp) is taken to
 * $DESKDROID_TMP instead (steam-x86.sh: the app's own temporary folder), in
 * the C library calls that take a path, and in Unix socket addresses.
 * /dev/shm, where shm_open and sem_open keep shared memory and named
 * semaphores, isn't there either: it's $DESKDROID_TMP/shm, and shm_open,
 * shm_unlink, sem_open, sem_close and sem_unlink use it (the C library's own
 * open them inside itself, where the calls above don't reach; Steam stops at
 * "semaphore creation failed"). System V shared memory and semaphores, which
 * Android blocks, are emulated with files there too (see the end). Nothing
 * else changes. Programs that make
 * system calls themselves, not through these, still miss /tmp.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <semaphore.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <unistd.h>
#include <utime.h>

#define EXPORT __attribute__((visibility("default")))

static const char *under(const char *path, const char *prefix) {
    size_t n = strlen(prefix);
    if (strncmp(path, prefix, n) != 0) return NULL;
    if (path[n] == '\0' || path[n] == '/') return path + n;
    return NULL;
}

/*
 * The folder /tmp stands for: $DESKDROID_TMP, else (a program started with
 * an emptied environment, as Steam starts its web helper; /etc/ld.so.preload
 * still loads this library there) the one steam-x86.sh names, found from
 * where this library is: files/x86/bin/lib/<triple>/ -> files/.cache/deskdroid-x86-tmp.
 */
static const char *tmp_dir(void) {
    const char *t = getenv("DESKDROID_TMP");
    if (t && *t) return t;
    static char found[PATH_MAX];
    static int done;
    if (!done) {
        Dl_info info;
        done = 1;
        if (dladdr((void *)tmp_dir, &info) && info.dli_fname && info.dli_fname[0] == '/') {
            snprintf(found, sizeof found, "%s", info.dli_fname);
            for (int up = 0; up < 5; up++) { char *sl = strrchr(found, '/'); if (!sl) { found[0] = 0; break; } *sl = 0; }
            if (found[0]) strncat(found, "/.cache/deskdroid-x86-tmp", sizeof found - strlen(found) - 1);
            struct stat st;
            if (found[0] && stat(found, &st) != 0) found[0] = 0;
        }
    }
    return found[0] ? found : NULL;
}

/*
 * Steam's own programs (steam, steamwebhelper...) note what they do with
 * shared memory, semaphores and Unix sockets in <tmp>/deskdroid-tmp-steam.log,
 * which DeskDroid's Save log shows: how Steam's client and its web helper
 * find each other is otherwise invisible under FEX (no strace).
 */
static int trace_on;
static long trace_start;
/* The last paths Steam's programs asked for and how each went, kept in memory
 * and written out only if the program ends on a signal (below). */
static struct { char what[10]; char path[140]; int err; } ring[64];
static unsigned ring_n;
/* What Steam's programs look at in /proc, other than their own: once per
 * kind (numbers aside), with how it went. Steam's client decides from there
 * whether a connection is its own web helper's. */
static void tlog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void proc_note(const char *what, const char *p, int err) {
    static char seen[40][64];
    static unsigned n;
    char k[64];
    size_t j = 0;
    for (const char *c = p; *c && j < sizeof k - 1; c++) {
        if (*c >= '0' && *c <= '9') { if (!j || k[j - 1] != '#') k[j++] = '#'; }
        else k[j++] = *c;
    }
    k[j] = 0;
    unsigned have = n < 40 ? n : 40;
    for (unsigned i = 0; i < have; i++) if (!strcmp(seen[i], k)) return;
    if (n >= 40) return;
    unsigned at = __sync_fetch_and_add(&n, 1);
    if (at >= 40) return;
    strcpy(seen[at], k);
    tlog("%s %s: %s (the first like it)", what, p, err > 0 ? strerror(err) : err ? "failed" : "ok");
}
static void ring_note(const char *what, const char *p, int failed) {
    if (!trace_on) return;
    int e = errno;
    if (p && !strncmp(p, "/proc/", 6) && strncmp(p, "/proc/self/", 11)) { proc_note(what, p, failed ? (e ? e : -1) : 0); errno = e; }
    unsigned i = __sync_fetch_and_add(&ring_n, 1) % 64;
    snprintf(ring[i].what, sizeof ring[i].what, "%s", what);
    snprintf(ring[i].path, sizeof ring[i].path, "%s", p ? p : "(null)");
    ring[i].err = failed ? (e ? e : -1) : 0;
    errno = e;
}
static void tlog(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void tlog(const char *fmt, ...) {
    if (!trace_on) return;
    int e = errno;
    const char *t = tmp_dir();
    char p[PATH_MAX], line[1024];
    if (!t) return;
    snprintf(p, sizeof p, "%s/deskdroid-tmp-steam.log", t);
    struct timeval tv;
    gettimeofday(&tv, NULL);
    int n = snprintf(line, sizeof line, "%ld.%03d pid %d: ", (long)tv.tv_sec, (int)(tv.tv_usec / 1000), (int)getpid());
    va_list ap;
    va_start(ap, fmt);
    n += vsnprintf(line + n, sizeof line - n - 1, fmt, ap);
    va_end(ap);
    if (n > (int)sizeof line - 2) n = sizeof line - 2;
    line[n++] = '\n';
    static int (*ropen)(const char *, int, ...);
    if (!ropen) ropen = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = ropen ? ropen(p, O_WRONLY | O_APPEND | O_CREAT | O_CLOEXEC, 0600) : -1;
    if (fd >= 0) { if (write(fd, line, n) < 0) {} close(fd); }
    errno = e;
}
#define ERRSTR(failed) ((failed) ? strerror(errno) : "ok")

/* path, or the same path under $DESKDROID_TMP (written into buf). */
static const char *map(const char *path, char *buf) {
    const char *rest, *tmp, *sub = "";
    if (!path || path[0] != '/') return path;
    if ((rest = under(path, "/dev/shm"))) sub = "/shm";
    else if (!(rest = under(path, "/tmp")) && !(rest = under(path, "/var/tmp"))) return path;
    tmp = tmp_dir();
    if (!tmp || !*tmp) return path;
    int n = snprintf(buf, PATH_MAX, "%s%s%s", tmp, sub, rest);
    return n > 0 && n < PATH_MAX ? buf : path;
}

#define REAL(ret, name, ...) \
    static ret (*real)(__VA_ARGS__); \
    if (!real) real = (ret (*)(__VA_ARGS__))dlsym(RTLD_NEXT, #name); \
    if (!real) { errno = ENOSYS; return (ret)-1; }

/* One path argument; the rest are passed on. */
#define P1(ret, name, params, args, ...) \
    EXPORT ret name params { char b[PATH_MAX]; REAL(ret, name, __VA_ARGS__); return real args; }

/*
 * /proc/net/tcp. Steam's client takes its interface's connection (a
 * websocket to 127.0.0.1) only from its own web helper, and looks the
 * connection up to see whose it is; on Windows that is the table of TCP
 * connections with their owners, here it is /proc/net/tcp (the socket's
 * inode) and /proc/<pid>/fd. Android lets no app read /proc/net/tcp, so
 * every connection was turned away: "WebUITransport: Connection rejected",
 * then "Unexpected Transport Error (0x3008)".
 *
 * So the programs under this library keep the table themselves: each one
 * notes its TCP connections to this device ($DESKDROID_TMP/tcp-own/<port>:
 * pid, inode, ports), and a Steam program that may not read /proc/net/tcp
 * gets those, in the kernel's layout.
 */
#include <arpa/inet.h>
#include <signal.h>
#include <netinet/in.h>
static int real_open_(const char *p, int f, mode_t m) {
    static int (*ropen)(const char *, int, ...);
    if (!ropen) ropen = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    return ropen ? ropen(p, f, m) : -1;
}
static void tcp_record(int s, const struct sockaddr *to, int taken) {
    const char *t = tmp_dir();
    int e = errno, v6 = to->sa_family == AF_INET6;
    unsigned rport;
    if (!t) return;
    if (!v6) {
        const struct sockaddr_in *a = (const struct sockaddr_in *)to;
        if ((ntohl(a->sin_addr.s_addr) >> 24) != 127) return;
        rport = ntohs(a->sin_port);
    } else {
        const struct sockaddr_in6 *a = (const struct sockaddr_in6 *)to;
        static const unsigned char mapped[12] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff };
        if (!IN6_IS_ADDR_LOOPBACK(&a->sin6_addr) && !(memcmp(&a->sin6_addr, mapped, 12) == 0 && a->sin6_addr.s6_addr[12] == 127)) return;
        rport = ntohs(a->sin6_port);
    }
    struct sockaddr_storage me;
    socklen_t ml = sizeof me;
    struct stat st;
    int type = 0;
    socklen_t tl = sizeof type;
    if (getsockopt(s, SOL_SOCKET, SO_TYPE, &type, &tl) != 0 || type != SOCK_STREAM
        || getsockname(s, (struct sockaddr *)&me, &ml) != 0 || fstat(s, &st) != 0) { errno = e; return; }
    unsigned lport = ntohs(me.ss_family == AF_INET6 ? ((struct sockaddr_in6 *)&me)->sin6_port : ((struct sockaddr_in *)&me)->sin_port);
    char p[PATH_MAX], line[96];
    snprintf(p, sizeof p, "%s/tcp-own", t);
    mkdir(p, 0700);
    snprintf(p, sizeof p, "%s/tcp-own/%u-%u", t, lport, rport);
    int fd = real_open_(p, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd >= 0) {
        /* pid, inode, ports, family; then for the lsof stand-in: the descriptor, the user, which end. */
        int n = snprintf(line, sizeof line, "%d %lu %u %u %d %d %u %s\n", (int)getpid(), (unsigned long)st.st_ino, lport, rport, v6 ? 6 : 4, s, (unsigned)getuid(), taken ? "taken" : "made");
        static int said;
        if (said < 6) { said++; tlog("tcp: noted a connection this program %s, port %u to %u on this device (inode %lu)", taken ? "took" : "made", lport, rport, (unsigned long)st.st_ino); }
        if (write(fd, line, n) < 0) {}
        close(fd);
    }
    errno = e;
}
static int is_proc_tcp(const char *p) {
    if (!p || strncmp(p, "/proc/", 6) != 0) return 0;
    const char *q = strstr(p + 5, "/net/tcp");
    if (!q || (q[8] && strcmp(q + 8, "6") != 0)) return 0;
    if (q != p + 5 && strncmp(p + 6, "self/", 5) != 0 && strncmp(p + 6, "thread-self/", 12) != 0) {
        for (const char *c = p + 6; c < q; c++) if (*c < '0' || *c > '9') return 0;
    }
    return q[8] ? 6 : 4;
}
/* The table as a file: an unnamed one in $DESKDROID_TMP. -1 if it can't be made. */
static int tcp_table(int v) {
    const char *t = tmp_dir();
    char p[PATH_MAX], line[256];
    if (!t) return -1;
    snprintf(p, sizeof p, "%s/tcp-tableXXXXXX", t);
    static int (*mk)(char *);
    if (!mk) mk = (int (*)(char *))dlsym(RTLD_NEXT, "mkstemp");
    int out = mk ? mk(p) : -1;
    if (out < 0) return -1;
    unlink(p);
    int n = v == 4
        ? snprintf(line, sizeof line, "%-149s\n", "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode")
        : snprintf(line, sizeof line, "%s\n", "  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode");
    if (write(out, line, n) < 0) {}
    snprintf(p, sizeof p, "%s/tcp-own", t);
    static DIR *(*rod)(const char *);
    if (!rod) rod = (DIR *(*)(const char *))dlsym(RTLD_NEXT, "opendir");
    DIR *d = rod ? rod(p) : NULL;
    struct dirent *de;
    int row = 0;
    while (d && (de = readdir(d))) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        char f[PATH_MAX], rec[96];
        snprintf(f, sizeof f, "%s/%s", p, de->d_name);
        int fd = real_open_(f, O_RDONLY | O_CLOEXEC, 0);
        if (fd < 0) continue;
        ssize_t k = read(fd, rec, sizeof rec - 1);
        close(fd);
        int pid = 0, fam = 0;
        unsigned long ino = 0;
        unsigned lport = 0, rport = 0;
        rec[k > 0 ? k : 0] = 0;
        if (sscanf(rec, "%d %lu %u %u %d", &pid, &ino, &lport, &rport, &fam) != 5) continue;
        if (kill(pid, 0) != 0 && errno == ESRCH) { unlink(f); continue; }   /* its program has gone */
        if (fam != v) continue;
        char row_[200];
        if (v == 4)
            snprintf(row_, sizeof row_, "%4d: 0100007F:%04X 0100007F:%04X 01 00000000:00000000 00:00000000 00000000 %5u        0 %lu 1 0000000000000000 20 4 30 10 -1",
                     row++, lport, rport, (unsigned)getuid(), ino);
        else
            snprintf(row_, sizeof row_, "%4d: 0000000000000000FFFF00000100007F:%04X 0000000000000000FFFF00000100007F:%04X 01 00000000:00000000 00:00000000 00000000 %5u        0 %lu 1 0000000000000000 20 4 30 10 -1",
                     row++, lport, rport, (unsigned)getuid(), ino);
        n = v == 4 ? snprintf(line, sizeof line, "%-149s\n", row_) : snprintf(line, sizeof line, "%s\n", row_);
        if (write(out, line, n) < 0) {}
    }
    if (d) closedir(d);
    lseek(out, 0, SEEK_SET);
    static int said;
    if (!said) { said = 1; tlog("/proc/net/tcp%s: Android refuses it; given the %d connection(s) these programs noted", v == 6 ? "6" : "", row); }
    return out;
}
/* For open and fopen: the real one failed on /proc/net/tcp in one of Steam's programs. */
static int tcp_instead(const char *p) {
    int v = trace_on ? is_proc_tcp(p) : 0;
    return v ? tcp_table(v) : -1;
}

#define MODE(flags) mode_t mode = 0; \
    if ((flags) & (O_CREAT | O_TMPFILE)) { va_list ap; va_start(ap, flags); mode = va_arg(ap, mode_t); va_end(ap); }

EXPORT int open(const char *p, int f, ...) { MODE(f); char b[PATH_MAX]; REAL(int, open, const char *, int, mode_t); __typeof__(real(map(p, b), f, mode)) r = real(map(p, b), f, mode); ring_note("open", p, r < 0); if (r < 0) { int e = errno, t = tcp_instead(p); if (t >= 0) return t; errno = e; } return r; }
EXPORT int open64(const char *p, int f, ...) { MODE(f); char b[PATH_MAX]; REAL(int, open64, const char *, int, mode_t); __typeof__(real(map(p, b), f, mode)) r = real(map(p, b), f, mode); ring_note("open64", p, r < 0); if (r < 0) { int e = errno, t = tcp_instead(p); if (t >= 0) return t; errno = e; } return r; }
EXPORT int openat(int d, const char *p, int f, ...) { MODE(f); char b[PATH_MAX]; REAL(int, openat, int, const char *, int, mode_t); __typeof__(real(d, map(p, b), f, mode)) r = real(d, map(p, b), f, mode); ring_note("openat", p, r < 0); if (r < 0) { int e = errno, t = tcp_instead(p); if (t >= 0) return t; errno = e; } return r; }
EXPORT int openat64(int d, const char *p, int f, ...) { MODE(f); char b[PATH_MAX]; REAL(int, openat64, int, const char *, int, mode_t); __typeof__(real(d, map(p, b), f, mode)) r = real(d, map(p, b), f, mode); ring_note("openat64", p, r < 0); if (r < 0) { int e = errno, t = tcp_instead(p); if (t >= 0) return t; errno = e; } return r; }
P1(int, __open_2, (const char *p, int f), (map(p, b), f), const char *, int)
P1(int, __open64_2, (const char *p, int f), (map(p, b), f), const char *, int)
EXPORT int __openat_2(int d, const char *p, int f) { char b[PATH_MAX]; REAL(int, __openat_2, int, const char *, int); return real(d, map(p, b), f); }
EXPORT int __openat64_2(int d, const char *p, int f) { char b[PATH_MAX]; REAL(int, __openat64_2, int, const char *, int); return real(d, map(p, b), f); }
P1(int, creat, (const char *p, mode_t m), (map(p, b), m), const char *, mode_t)
P1(int, creat64, (const char *p, mode_t m), (map(p, b), m), const char *, mode_t)

EXPORT FILE *fopen(const char *p, const char *m) { char b[PATH_MAX]; static FILE *(*real)(const char *, const char *); if (!real) real = dlsym(RTLD_NEXT, "fopen"); __typeof__(real(map(p, b), m)) r = real(map(p, b), m); ring_note("fopen", p, !r); if (!r) { int e = errno, t = tcp_instead(p); if (t >= 0) return fdopen(t, "r"); errno = e; } return r; }
EXPORT FILE *fopen64(const char *p, const char *m) { char b[PATH_MAX]; static FILE *(*real)(const char *, const char *); if (!real) real = dlsym(RTLD_NEXT, "fopen64"); __typeof__(real(map(p, b), m)) r = real(map(p, b), m); ring_note("fopen64", p, !r); if (!r) { int e = errno, t = tcp_instead(p); if (t >= 0) return fdopen(t, "r"); errno = e; } return r; }
EXPORT FILE *freopen(const char *p, const char *m, FILE *s) { char b[PATH_MAX]; static FILE *(*real)(const char *, const char *, FILE *); if (!real) real = dlsym(RTLD_NEXT, "freopen"); return real(map(p, b), m, s); }
EXPORT FILE *freopen64(const char *p, const char *m, FILE *s) { char b[PATH_MAX]; static FILE *(*real)(const char *, const char *, FILE *); if (!real) real = dlsym(RTLD_NEXT, "freopen64"); return real(map(p, b), m, s); }
EXPORT DIR *opendir(const char *p) { char b[PATH_MAX]; static DIR *(*real)(const char *); if (!real) real = dlsym(RTLD_NEXT, "opendir"); DIR *r = real(map(p, b)); ring_note("opendir", p, !r); return r; }

/* stat and friends: the plain names (glibc 2.33 and later) and the older
 * __xstat ones that programs built against older glibc call. */
EXPORT int stat(const char *p, struct stat *s) { char b[PATH_MAX]; REAL(int, stat, const char *, struct stat *); int r = real(map(p, b), s); ring_note("stat", p, r < 0); return r; }
EXPORT int stat64(const char *p, struct stat64 *s) { char b[PATH_MAX]; REAL(int, stat64, const char *, struct stat64 *); int r = real(map(p, b), s); ring_note("stat64", p, r < 0); return r; }
P1(int, lstat, (const char *p, struct stat *s), (map(p, b), s), const char *, struct stat *)
P1(int, lstat64, (const char *p, struct stat64 *s), (map(p, b), s), const char *, struct stat64 *)
EXPORT int fstatat(int d, const char *p, struct stat *s, int f) { char b[PATH_MAX]; REAL(int, fstatat, int, const char *, struct stat *, int); __typeof__(real(d, map(p, b), s, f)) r = real(d, map(p, b), s, f); ring_note("fstatat", p, r < 0); return r; }
EXPORT int fstatat64(int d, const char *p, struct stat64 *s, int f) { char b[PATH_MAX]; REAL(int, fstatat64, int, const char *, struct stat64 *, int); __typeof__(real(d, map(p, b), s, f)) r = real(d, map(p, b), s, f); ring_note("fstatat64", p, r < 0); return r; }
EXPORT int __xstat(int v, const char *p, struct stat *s) { char b[PATH_MAX]; REAL(int, __xstat, int, const char *, struct stat *); return real(v, map(p, b), s); }
EXPORT int __xstat64(int v, const char *p, struct stat64 *s) { char b[PATH_MAX]; REAL(int, __xstat64, int, const char *, struct stat64 *); return real(v, map(p, b), s); }
EXPORT int __lxstat(int v, const char *p, struct stat *s) { char b[PATH_MAX]; REAL(int, __lxstat, int, const char *, struct stat *); return real(v, map(p, b), s); }
EXPORT int __lxstat64(int v, const char *p, struct stat64 *s) { char b[PATH_MAX]; REAL(int, __lxstat64, int, const char *, struct stat64 *); return real(v, map(p, b), s); }
EXPORT int __fxstatat(int v, int d, const char *p, struct stat *s, int f) { char b[PATH_MAX]; REAL(int, __fxstatat, int, int, const char *, struct stat *, int); return real(v, d, map(p, b), s, f); }
EXPORT int __fxstatat64(int v, int d, const char *p, struct stat64 *s, int f) { char b[PATH_MAX]; REAL(int, __fxstatat64, int, int, const char *, struct stat64 *, int); return real(v, d, map(p, b), s, f); }
EXPORT int statx(int d, const char *p, int f, unsigned int m, struct statx *s) { char b[PATH_MAX]; REAL(int, statx, int, const char *, int, unsigned int, struct statx *); __typeof__(real(d, map(p, b), f, m, s)) r = real(d, map(p, b), f, m, s); ring_note("statx", p, r < 0); return r; }
P1(int, statfs, (const char *p, struct statfs *s), (map(p, b), s), const char *, struct statfs *)
P1(int, statfs64, (const char *p, struct statfs64 *s), (map(p, b), s), const char *, struct statfs64 *)
P1(int, statvfs, (const char *p, struct statvfs *s), (map(p, b), s), const char *, struct statvfs *)
P1(int, statvfs64, (const char *p, struct statvfs64 *s), (map(p, b), s), const char *, struct statvfs64 *)

EXPORT int access(const char *p, int m) { char b[PATH_MAX]; REAL(int, access, const char *, int); int r = real(map(p, b), m); ring_note("access", p, r < 0); return r; }
EXPORT int faccessat(int d, const char *p, int m, int f) { char b[PATH_MAX]; REAL(int, faccessat, int, const char *, int, int); __typeof__(real(d, map(p, b), m, f)) r = real(d, map(p, b), m, f); ring_note("faccessat", p, r < 0); return r; }
P1(int, mkdir, (const char *p, mode_t m), (map(p, b), m), const char *, mode_t)
EXPORT int mkdirat(int d, const char *p, mode_t m) { char b[PATH_MAX]; REAL(int, mkdirat, int, const char *, mode_t); return real(d, map(p, b), m); }
P1(int, rmdir, (const char *p), (map(p, b)), const char *)
/* Wine's server and each Windows program change into /tmp/.wine-<uid>/server-...
 * (which mkdir above made under $DESKDROID_TMP) and use its socket and lock
 * by their short names: without this, "wineserver: chdir /tmp/.wine-.../
 * server-...: No such file or directory", and no Proton game starts. */
P1(int, chdir, (const char *p), (map(p, b)), const char *)
/* A program kept in /tmp (an installer's unpacked helper). */
P1(int, execve, (const char *p, char *const a[], char *const e[]), (map(p, b), a, e), const char *, char *const *, char *const *)
P1(int, execv, (const char *p, char *const a[]), (map(p, b), a), const char *, char *const *)

/*
 * Code made runnable after it was changed. Wine maps a Windows library from
 * its file, writes into the copy (relocations, patches), and then asks for
 * the pages to be executable. Android refuses that for a file in an app's
 * data ("execmod"; EACCES), Wine says "failed to set ... protection ...,
 * noexec filesystem?", and the program dies at its first instruction. Memory
 * that belongs to no file may be made executable, so the pages are replaced
 * by such memory with the same contents, and asked for again.
 */
EXPORT int mprotect(void *addr, size_t len, int prot) {
    REAL(int, mprotect, void *, size_t, int);
    int r = real(addr, len, prot);
    if (r == 0 || !(prot & PROT_EXEC) || (errno != EACCES && errno != EPERM) || !len) return r;
    int e = errno;
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0 || ((uintptr_t)addr & (ps - 1))) { errno = e; return r; }
    len = (len + ps - 1) & ~(size_t)(ps - 1);
    /* Only private mappings: a copy of a shared one would no longer be shared. */
    FILE *(*fo)(const char *, const char *) = (FILE *(*)(const char *, const char *))dlsym(RTLD_NEXT, "fopen");
    FILE *f = fo ? fo("/proc/self/maps", "r") : NULL;
    if (f) {
        char line[512]; uintptr_t at = (uintptr_t)addr, end = at + len; int ok = 1;
        while (fgets(line, sizeof line, f)) {
            unsigned long long a, b; char perm[8];
            if (sscanf(line, "%llx-%llx %7s", &a, &b, perm) != 3) continue;
            if (b <= at || a >= end) continue;
            if (perm[3] != 'p') ok = 0;
            if (a <= at) at = b < end ? b : end; else ok = 0;   /* a hole */
        }
        fclose(f);
        if (!ok || at < end) { errno = e; return r; }
    }
    if (real(addr, len, PROT_READ) != 0) { errno = e; return r; }
    void *copy = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (copy == MAP_FAILED) { errno = e; return r; }
    memcpy(copy, addr, len);
    if (mmap(addr, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == MAP_FAILED) {
        munmap(copy, len); errno = e; return r;
    }
    memcpy(addr, copy, len);
    munmap(copy, len);
    r = real(addr, len, prot);
    e = errno;
    static int said;
    if (!said) { said = 1; tlog("mprotect %p+%zu prot %d refused for a file's pages; copied to plain memory: %s (the first like it)", addr, len, prot, r ? strerror(e) : "ok"); }
    errno = e;
    return r;
}
P1(int, unlink, (const char *p), (map(p, b)), const char *)
EXPORT int unlinkat(int d, const char *p, int f) { char b[PATH_MAX]; REAL(int, unlinkat, int, const char *, int); return real(d, map(p, b), f); }
P1(int, chmod, (const char *p, mode_t m), (map(p, b), m), const char *, mode_t)
EXPORT int fchmodat(int d, const char *p, mode_t m, int f) { char b[PATH_MAX]; REAL(int, fchmodat, int, const char *, mode_t, int); return real(d, map(p, b), m, f); }
P1(int, chown, (const char *p, uid_t u, gid_t g), (map(p, b), u, g), const char *, uid_t, gid_t)
P1(int, lchown, (const char *p, uid_t u, gid_t g), (map(p, b), u, g), const char *, uid_t, gid_t)
EXPORT int fchownat(int d, const char *p, uid_t u, gid_t g, int f) { char b[PATH_MAX]; REAL(int, fchownat, int, const char *, uid_t, gid_t, int); return real(d, map(p, b), u, g, f); }
P1(int, truncate, (const char *p, off_t l), (map(p, b), l), const char *, off_t)
P1(int, truncate64, (const char *p, off64_t l), (map(p, b), l), const char *, off64_t)
P1(int, mkfifo, (const char *p, mode_t m), (map(p, b), m), const char *, mode_t)
P1(int, mknod, (const char *p, mode_t m, dev_t v), (map(p, b), m, v), const char *, mode_t, dev_t)
P1(int, utime, (const char *p, const struct utimbuf *t), (map(p, b), t), const char *, const struct utimbuf *)
P1(int, utimes, (const char *p, const struct timeval t[2]), (map(p, b), t), const char *, const struct timeval *)
EXPORT int utimensat(int d, const char *p, const struct timespec t[2], int f) { char b[PATH_MAX]; REAL(int, utimensat, int, const char *, const struct timespec *, int); return real(d, map(p, b), t, f); }
/*
 * /proc/self/exe. Linux gives a program's own path with every ".." and
 * symlink resolved; FEX gives it as the program was started, so Steam's web
 * helper, started as ../steamrt64/steamwebhelper, read
 * .../ubuntu12_64/../steamrt64/steamwebhelper. Chromium won't open a file
 * whose path has a ".." in it (base::File), so nothing next to the helper
 * loaded and it stopped at a CHECK (SIGTRAP) within a second. The answer is
 * resolved here, as the kernel would have.
 */
static int is_own_exe(const char *p) {
    if (!p || strncmp(p, "/proc/", 6) != 0) return 0;
    const char *q = p + 6;
    if (!strncmp(q, "self/", 5)) q += 5;
    else if (!strncmp(q, "thread-self/", 12)) q += 12;
    else {
        char *end;
        long pid = strtol(q, &end, 10);
        if (end == q || *end != '/' || pid != (long)getpid()) return 0;
        q = end + 1;
    }
    return strcmp(q, "exe") == 0;
}
static ssize_t own_exe(ssize_t r, char *o, size_t n) {
    static char *(*rreal)(const char *, char *);
    char in[PATH_MAX], out[PATH_MAX];
    if (r <= 0 || (size_t)r >= sizeof in || o[0] != '/') return r;
    memcpy(in, o, r);
    in[r] = 0;
    if (!strstr(in, "/../") && !strstr(in, "/./") && !strstr(in, "//")) return r;
    if (!rreal) rreal = (char *(*)(const char *, char *))dlsym(RTLD_NEXT, "realpath");
    int e = errno;
    if (!rreal || !rreal(in, out)) { errno = e; return r; }
    errno = e;
    size_t k = strlen(out);
    if (k > n) k = n;
    memcpy(o, out, k);
    return (ssize_t)k;
}
EXPORT ssize_t readlink(const char *p, char *o, size_t n) {
    char b[PATH_MAX];
    REAL(ssize_t, readlink, const char *, char *, size_t);
    ssize_t r = real(map(p, b), o, n);
    ring_note("readlink", p, r < 0);
    return is_own_exe(p) ? own_exe(r, o, n) : r;
}
EXPORT ssize_t readlinkat(int d, const char *p, char *o, size_t n) {
    char b[PATH_MAX];
    REAL(ssize_t, readlinkat, int, const char *, char *, size_t);
    ssize_t r = real(d, map(p, b), o, n);
    ring_note("readlink", p, r < 0);
    return is_own_exe(p) ? own_exe(r, o, n) : r;
}
EXPORT char *realpath(const char *p, char *o) { char b[PATH_MAX]; static char *(*real)(const char *, char *); if (!real) real = dlsym(RTLD_NEXT, "realpath"); return real(map(p, b), o); }

/* Two paths. */
EXPORT int rename(const char *a, const char *z) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, rename, const char *, const char *); return real(map(a, b), map(z, c)); }
EXPORT int renameat(int da, const char *a, int dz, const char *z) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, renameat, int, const char *, int, const char *); return real(da, map(a, b), dz, map(z, c)); }
EXPORT int renameat2(int da, const char *a, int dz, const char *z, unsigned int f) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, renameat2, int, const char *, int, const char *, unsigned int); return real(da, map(a, b), dz, map(z, c), f); }
EXPORT int link(const char *a, const char *z) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, link, const char *, const char *); return real(map(a, b), map(z, c)); }
EXPORT int linkat(int da, const char *a, int dz, const char *z, int f) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, linkat, int, const char *, int, const char *, int); return real(da, map(a, b), dz, map(z, c), f); }
/* A link's target is text it keeps: only an absolute /tmp target moves. */
EXPORT int symlink(const char *a, const char *z) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, symlink, const char *, const char *); return real(map(a, b), map(z, c)); }
EXPORT int symlinkat(const char *a, int d, const char *z) { char b[PATH_MAX], c[PATH_MAX]; REAL(int, symlinkat, const char *, int, const char *); return real(map(a, b), d, map(z, c)); }

/* Unix sockets named by a path under /tmp (not abstract ones). */
static const struct sockaddr *map_addr(const struct sockaddr *a, socklen_t *len, struct sockaddr_un *out) {
    const struct sockaddr_un *u = (const struct sockaddr_un *)a;
    char path[sizeof u->sun_path + 1], b[PATH_MAX];
    if (!a || a->sa_family != AF_UNIX || *len <= offsetof(struct sockaddr_un, sun_path) || !u->sun_path[0]) return a;
    size_t n = *len - offsetof(struct sockaddr_un, sun_path);
    if (n > sizeof u->sun_path) n = sizeof u->sun_path;
    memcpy(path, u->sun_path, n);
    path[n] = '\0';
    const char *m = map(path, b);
    if (m == path || strlen(m) >= sizeof out->sun_path) return a;
    memset(out, 0, sizeof *out);
    out->sun_family = AF_UNIX;
    strcpy(out->sun_path, m);
    *len = offsetof(struct sockaddr_un, sun_path) + strlen(m) + 1;
    return (const struct sockaddr *)out;
}

static void tlog_addr(const char *what, const struct sockaddr *a, socklen_t l, int r);
static int diag_peer(int fd);
EXPORT int bind(int s, const struct sockaddr *a, socklen_t l) { struct sockaddr_un o; REAL(int, bind, int, const struct sockaddr *, socklen_t); if (a && a->sa_family == AF_NETLINK && diag_peer(s) >= 0) return 0; a = map_addr(a, &l, &o); int r = real(s, a, l); tlog_addr("bind", a, l, r); return r; }
/* A TCP connection taken from this device: noted as the ones made are, for
 * the lsof stand-in (Steam's client asks lsof for both ends). */
static void tcp_taken(int s) {
    struct sockaddr_storage peer;
    socklen_t pl = sizeof peer;
    int e = errno;
    static int (*rpeer)(int, struct sockaddr *, socklen_t *);
    if (!rpeer) rpeer = (int (*)(int, struct sockaddr *, socklen_t *))dlsym(RTLD_NEXT, "getpeername");
    if (rpeer && rpeer(s, (struct sockaddr *)&peer, &pl) == 0 && (peer.ss_family == AF_INET || peer.ss_family == AF_INET6))
        tcp_record(s, (struct sockaddr *)&peer, 1);
    errno = e;
}
/* accept is one of the calls Android blocks (accept4 isn't): asked for as
 * accept4, with the first few noted for Steam's programs. */
EXPORT int accept(int s, struct sockaddr *a, socklen_t *l) {
    REAL(int, accept4, int, struct sockaddr *, socklen_t *, int);
    static int noted;
    int r = real(s, a, l, 0);
    if (noted < 6 && (r >= 0 || errno != EAGAIN)) { noted++; tlog("accept on %d: %s", s, r < 0 ? strerror(errno) : "ok"); }
    if (r >= 0) tcp_taken(r);
    return r;
}
EXPORT int accept4(int s, struct sockaddr *a, socklen_t *l, int f) {
    REAL(int, accept4, int, struct sockaddr *, socklen_t *, int);
    int r = real(s, a, l, f);
    if (r >= 0) tcp_taken(r);
    return r;
}
static void tlog_addr(const char *what, const struct sockaddr *a, socklen_t l, int r) {
    if (!trace_on || !a || a->sa_family != AF_UNIX || l <= offsetof(struct sockaddr_un, sun_path)) return;
    const struct sockaddr_un *u = (const struct sockaddr_un *)a;
    int n = (int)(l - offsetof(struct sockaddr_un, sun_path));
    if (u->sun_path[0]) tlog("%s %.*s: %s", what, n, u->sun_path, ERRSTR(r != 0 && errno != EINPROGRESS));
    else tlog("%s @%.*s: %s", what, n - 1, u->sun_path + 1, ERRSTR(r != 0 && errno != EINPROGRESS));
}
/*
 * sock_diag. Build 1138's log shows Steam's client never opening
 * /proc/net/tcp before it turns its interface's connection away: the other
 * way a Linux program finds out whose a TCP connection is, is to ask the
 * kernel over a netlink socket (NETLINK_SOCK_DIAG, inet_diag), and Android
 * lets no app make one. So for Steam's programs that socket is one end of a
 * socket pair here, and what is sent to it is answered from the table these
 * programs keep (tcp-own, above): one connection by its ports, or all of them.
 */
#include <linux/inet_diag.h>
#include <linux/netlink.h>
#include <linux/sock_diag.h>
struct tcp_rec { int pid, fam; unsigned long ino; unsigned lport, rport; };
static int tcp_load(struct tcp_rec *o, int max) {
    const char *t = tmp_dir();
    char p[PATH_MAX];
    int n = 0;
    if (!t) return 0;
    snprintf(p, sizeof p, "%s/tcp-own", t);
    static DIR *(*rod)(const char *);
    if (!rod) rod = (DIR *(*)(const char *))dlsym(RTLD_NEXT, "opendir");
    DIR *d = rod ? rod(p) : NULL;
    struct dirent *de;
    while (d && n < max && (de = readdir(d))) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        char f[PATH_MAX], rec[96];
        snprintf(f, sizeof f, "%s/%s", p, de->d_name);
        int fd = real_open_(f, O_RDONLY | O_CLOEXEC, 0);
        if (fd < 0) continue;
        ssize_t k = read(fd, rec, sizeof rec - 1);
        close(fd);
        rec[k > 0 ? k : 0] = 0;
        if (sscanf(rec, "%d %lu %u %u %d", &o[n].pid, &o[n].ino, &o[n].lport, &o[n].rport, &o[n].fam) != 5) continue;
        if (kill(o[n].pid, 0) != 0 && errno == ESRCH) { unlink(f); continue; }
        n++;
    }
    if (d) closedir(d);
    return n;
}
static struct { int fd, peer; } diag[8];
static int diag_n;
static pthread_mutex_t diag_lock = PTHREAD_MUTEX_INITIALIZER;
static int diag_peer(int fd) {
    if (!diag_n || fd < 0) return -1;
    int r = -1;
    pthread_mutex_lock(&diag_lock);
    for (int i = 0; i < 8; i++) if (diag[i].peer >= 0 && diag[i].fd == fd && diag[i].peer != 0) r = diag[i].peer;
    pthread_mutex_unlock(&diag_lock);
    return r;
}
static int diag_put(struct nlmsghdr *h, const struct nlmsghdr *q, const struct tcp_rec *r, const struct inet_diag_req_v2 *req, int multi) {
    struct inet_diag_msg *m = NLMSG_DATA(h);
    memset(h, 0, NLMSG_SPACE(sizeof *m));
    h->nlmsg_len = NLMSG_LENGTH(sizeof *m);
    h->nlmsg_type = SOCK_DIAG_BY_FAMILY;
    h->nlmsg_flags = multi ? NLM_F_MULTI : 0;
    h->nlmsg_seq = q->nlmsg_seq;
    h->nlmsg_pid = q->nlmsg_pid;
    m->idiag_family = req->sdiag_family == AF_INET6 ? AF_INET6 : AF_INET;
    m->idiag_state = 1;   /* established */
    m->id.idiag_sport = htons(r->lport);
    m->id.idiag_dport = htons(r->rport);
    if (m->idiag_family == AF_INET6) {
        m->id.idiag_src[2] = m->id.idiag_dst[2] = htonl(0xffff);
        m->id.idiag_src[3] = m->id.idiag_dst[3] = htonl(0x7f000001);
    } else m->id.idiag_src[0] = m->id.idiag_dst[0] = htonl(0x7f000001);
    m->id.idiag_cookie[0] = (unsigned)r->ino;
    m->idiag_uid = getuid();
    m->idiag_inode = (unsigned)r->ino;
    return NLMSG_SPACE(sizeof *m);
}
static void diag_answer(int peer, const void *buf, size_t len) {
    static ssize_t (*rsend)(int, const void *, size_t, int);
    if (!rsend) rsend = (ssize_t (*)(int, const void *, size_t, int))dlsym(RTLD_NEXT, "send");
    const struct nlmsghdr *q = buf;
    static int said;
    if (!rsend || len < sizeof *q) return;
    char out[8192];
    int n = 0;
    struct tcp_rec rec[48];
    if (q->nlmsg_type != SOCK_DIAG_BY_FAMILY || q->nlmsg_len < NLMSG_LENGTH(sizeof(struct inet_diag_req_v2)) || q->nlmsg_len > len) {
        struct nlmsghdr *h = (struct nlmsghdr *)out;
        struct nlmsgerr *e = NLMSG_DATA(h);
        memset(out, 0, NLMSG_SPACE(sizeof *e));
        h->nlmsg_len = NLMSG_LENGTH(sizeof *e);
        h->nlmsg_type = NLMSG_ERROR;
        h->nlmsg_seq = q->nlmsg_seq;
        e->error = -EOPNOTSUPP;
        e->msg = *q;
        if (said < 16) { said++; tlog("sock_diag: a request of type %d, %u bytes: not one this answers", q->nlmsg_type, (unsigned)len); }
        rsend(peer, out, h->nlmsg_len, MSG_DONTWAIT | MSG_NOSIGNAL);
        return;
    }
    const struct inet_diag_req_v2 *req = NLMSG_DATA(q);
    unsigned sport = ntohs(req->id.idiag_sport), dport = ntohs(req->id.idiag_dport);
    int have = tcp_load(rec, 48), dump = (q->nlmsg_flags & NLM_F_DUMP) != 0, sent = 0;
    for (int i = 0; i < have && n < (int)sizeof out - 256; i++) {
        if (!dump) {
            int same = rec[i].lport == sport && (!dport || rec[i].rport == dport);
            int other = rec[i].lport == dport && rec[i].rport == sport;   /* asked from the accepting end */
            if (!same && !other) continue;
        }
        n += diag_put((struct nlmsghdr *)(out + n), q, &rec[i], req, dump);
        sent++;
        if (said < 16) tlog("sock_diag: answered with port %u to %u, inode %lu, of process %d", rec[i].lport, rec[i].rport, rec[i].ino, rec[i].pid);
        if (!dump) break;
    }
    if (dump) {
        struct nlmsghdr *h = (struct nlmsghdr *)(out + n);
        memset(h, 0, NLMSG_SPACE(sizeof(int)));
        h->nlmsg_len = NLMSG_LENGTH(sizeof(int));
        h->nlmsg_type = NLMSG_DONE;
        h->nlmsg_flags = NLM_F_MULTI;
        h->nlmsg_seq = q->nlmsg_seq;
        h->nlmsg_pid = q->nlmsg_pid;
        n += NLMSG_SPACE(sizeof(int));
    } else if (!sent) {
        struct nlmsghdr *h = (struct nlmsghdr *)out;
        struct nlmsgerr *e = NLMSG_DATA(h);
        memset(out, 0, NLMSG_SPACE(sizeof *e));
        h->nlmsg_len = NLMSG_LENGTH(sizeof *e);
        h->nlmsg_type = NLMSG_ERROR;
        h->nlmsg_seq = q->nlmsg_seq;
        h->nlmsg_pid = q->nlmsg_pid;
        e->error = -ENOENT;
        e->msg = *q;
        n = h->nlmsg_len;
    }
    if (said < 16) {
        said++;
        tlog("sock_diag: asked%s for family %d, protocol %d, states %#x, extensions %#x, port %u to %u, addresses %08x to %08x, flags %#x: %d of %d noted connection(s)",
             dump ? " for all" : "", req->sdiag_family, req->sdiag_protocol, req->idiag_states, req->idiag_ext, sport, dport,
             (unsigned)ntohl(req->id.idiag_src[0]), (unsigned)ntohl(req->id.idiag_dst[0]), q->nlmsg_flags, sent, have);
    }
    rsend(peer, out, n, MSG_DONTWAIT | MSG_NOSIGNAL);
}
EXPORT ssize_t send(int s, const void *b, size_t n, int f) {
    int p = diag_peer(s);
    if (p >= 0) { diag_answer(p, b, n); return (ssize_t)n; }
    REAL(ssize_t, send, int, const void *, size_t, int);
    return real(s, b, n, f);
}
EXPORT ssize_t sendto(int s, const void *b, size_t n, int f, const struct sockaddr *a, socklen_t l) {
    int p = diag_peer(s);
    if (p >= 0) { diag_answer(p, b, n); return (ssize_t)n; }
    REAL(ssize_t, sendto, int, const void *, size_t, int, const struct sockaddr *, socklen_t);
    return real(s, b, n, f, a, l);
}
EXPORT ssize_t sendmsg(int s, const struct msghdr *m, int f) {
    int p = diag_peer(s);
    if (p >= 0 && m) {
        char buf[4096];
        size_t n = 0;
        for (size_t i = 0; i < m->msg_iovlen && n < sizeof buf; i++) {
            size_t k = m->msg_iov[i].iov_len < sizeof buf - n ? m->msg_iov[i].iov_len : sizeof buf - n;
            memcpy(buf + n, m->msg_iov[i].iov_base, k);
            n += k;
        }
        diag_answer(p, buf, n);
        return (ssize_t)n;
    }
    REAL(ssize_t, sendmsg, int, const struct msghdr *, int);
    return real(s, m, f);
}
EXPORT ssize_t recvmsg(int s, struct msghdr *m, int f) {
    REAL(ssize_t, recvmsg, int, struct msghdr *, int);
    void *name = m ? m->msg_name : NULL;
    socklen_t cap = m ? m->msg_namelen : 0;
    ssize_t r = real(s, m, f);
    if (r >= 0 && name && cap >= sizeof(struct sockaddr_nl) && diag_peer(s) >= 0) {
        struct sockaddr_nl nl;
        memset(&nl, 0, sizeof nl);
        nl.nl_family = AF_NETLINK;
        memcpy(name, &nl, sizeof nl);
        m->msg_namelen = sizeof nl;
    }
    return r;
}
EXPORT ssize_t recvfrom(int s, void *b, size_t n, int f, struct sockaddr *a, socklen_t *l) {
    REAL(ssize_t, recvfrom, int, void *, size_t, int, struct sockaddr *, socklen_t *);
    socklen_t cap = a && l ? *l : 0;
    ssize_t r = real(s, b, n, f, a, l);
    if (r >= 0 && cap >= sizeof(struct sockaddr_nl) && diag_peer(s) >= 0) {
        struct sockaddr_nl nl;
        memset(&nl, 0, sizeof nl);
        nl.nl_family = AF_NETLINK;
        memcpy(a, &nl, sizeof nl);
        *l = sizeof nl;
    }
    return r;
}
EXPORT int getsockname(int s, struct sockaddr *a, socklen_t *l) {
    if (a && l && *l >= sizeof(struct sockaddr_nl) && diag_peer(s) >= 0) {
        struct sockaddr_nl nl;
        memset(&nl, 0, sizeof nl);
        nl.nl_family = AF_NETLINK;
        nl.nl_pid = (unsigned)getpid();
        memcpy(a, &nl, sizeof nl);
        *l = sizeof nl;
        return 0;
    }
    REAL(int, getsockname, int, struct sockaddr *, socklen_t *);
    return real(s, a, l);
}
EXPORT int setsockopt(int s, int lv, int o, const void *v, socklen_t l) {
    REAL(int, setsockopt, int, int, int, const void *, socklen_t);
    int r = real(s, lv, o, v, l);
    if (r != 0 && diag_peer(s) >= 0) return 0;   /* netlink's own options */
    return r;
}
EXPORT int close(int fd) {
    REAL(int, close, int);
    if (diag_n) {
        int peer = -1;
        pthread_mutex_lock(&diag_lock);
        for (int i = 0; i < 8; i++) if (diag[i].peer > 0 && diag[i].fd == fd) { peer = diag[i].peer; diag[i].peer = 0; diag[i].fd = -1; diag_n--; }
        pthread_mutex_unlock(&diag_lock);
        if (peer >= 0) real(peer);
    }
    return real(fd);
}
EXPORT int socket(int d, int t, int pr) {
    REAL(int, socket, int, int, int);
    if (d == AF_NETLINK && pr == NETLINK_SOCK_DIAG && trace_on) {
        static int (*rpair)(int, int, int, int[2]);
        if (!rpair) rpair = (int (*)(int, int, int, int[2]))dlsym(RTLD_NEXT, "socketpair");
        int sv[2], slot = -1;
        if (rpair && rpair(AF_UNIX, SOCK_DGRAM | (t & (SOCK_CLOEXEC | SOCK_NONBLOCK)), 0, sv) == 0) {
            pthread_mutex_lock(&diag_lock);
            for (int i = 0; i < 8 && slot < 0; i++) if (diag[i].peer <= 0) slot = i;
            if (slot >= 0) { diag[slot].fd = sv[0]; diag[slot].peer = sv[1]; diag_n++; }
            pthread_mutex_unlock(&diag_lock);
            static int said;
            if (said < 6) { said++; tlog("socket: netlink sock_diag: Android has none for apps; answered here (%d)", slot); }
            if (slot >= 0) return sv[0];
            close(sv[0]);
            close(sv[1]);
        }
    }
    int r = real(d, t, pr);
    if (d == AF_NETLINK) { static unsigned said; if (pr >= 0 && pr < 32 && !(said & (1u << pr))) { said |= 1u << pr; tlog("socket: netlink, protocol %d: %s", pr, r < 0 ? strerror(errno) : "ok"); } }
    return r;
}
EXPORT int connect(int s, const struct sockaddr *a, socklen_t l) { struct sockaddr_un o; REAL(int, connect, int, const struct sockaddr *, socklen_t); a = map_addr(a, &l, &o); int r = real(s, a, l); tlog_addr("connect", a, l, r); if (a && (a->sa_family == AF_INET || a->sa_family == AF_INET6) && (r == 0 || errno == EINPROGRESS)) tcp_record(s, a, 0); return r; }

/* POSIX shared memory and named semaphores: files in $DESKDROID_TMP/shm, as
 * the C library keeps them in /dev/shm ("sem." before a semaphore's name). */
static int shm_path(const char *name, const char *prefix, char *out) {
    const char *tmp = tmp_dir();
    char dir[PATH_MAX];
    while (name && *name == '/') name++;
    if (!name || !*name || strchr(name, '/') || !tmp || !*tmp) { errno = EINVAL; return -1; }
    snprintf(dir, sizeof dir, "%s/shm", tmp);
    mkdir(dir, 01777);
    int n = snprintf(out, PATH_MAX, "%s/%s%s", dir, prefix, name);
    if (n <= 0 || n >= PATH_MAX) { errno = ENAMETOOLONG; return -1; }
    return 0;
}

EXPORT int shm_open(const char *name, int flags, mode_t mode) {
    char p[PATH_MAX];
    if (shm_path(name, "", p)) { tlog("shm_open %s: %s", name ? name : "(null)", strerror(errno)); return -1; }
    int fd = open(p, flags | O_NOFOLLOW | O_CLOEXEC, mode);
    tlog("shm_open %s flags %#x: %s", name, flags, ERRSTR(fd < 0));
    return fd;
}

EXPORT int shm_unlink(const char *name) {
    char p[PATH_MAX];
    if (shm_path(name, "", p)) return -1;
    return unlink(p);
}

/* A named semaphore is a sem_t in a shared mapping of its file. The one that
 * makes the file sets its value (sem_init, shared between processes); until
 * then it reads as a semaphore at 0. */
static sem_t *sem_open_(const char *name, int flags, mode_t mode, unsigned int value);
EXPORT sem_t *sem_open(const char *name, int flags, ...) {
    mode_t mode = 0;
    unsigned int value = 0;
    if (flags & O_CREAT) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, mode_t);
        value = va_arg(ap, unsigned int);
        va_end(ap);
    }
    sem_t *r = sem_open_(name, flags, mode, value);
    tlog("sem_open %s flags %#x value %u: %s", name, flags, value, ERRSTR(r == SEM_FAILED));
    return r;
}
static sem_t *sem_open_(const char *name, int flags, mode_t mode, unsigned int value) {
    char p[PATH_MAX];
    int fd = -1, made = 0;
    if ((flags & O_CREAT) && value > SEM_VALUE_MAX) { errno = EINVAL; return SEM_FAILED; }
    if (shm_path(name, "sem.", p)) return SEM_FAILED;
    for (int tries = 0; fd < 0 && tries < 10; tries++) {
        fd = open(p, O_RDWR | O_NOFOLLOW | O_CLOEXEC);
        if (fd >= 0) {
            if ((flags & (O_CREAT | O_EXCL)) == (O_CREAT | O_EXCL)) { close(fd); errno = EEXIST; return SEM_FAILED; }
            break;
        }
        if (errno != ENOENT || !(flags & O_CREAT)) return SEM_FAILED;
        fd = open(p, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, mode);
        if (fd >= 0) made = 1;
        else if (errno != EEXIST) return SEM_FAILED;
    }
    if (fd < 0) return SEM_FAILED;
    if (made && ftruncate(fd, sizeof(sem_t)) != 0) { int e = errno; close(fd); unlink(p); errno = e; return SEM_FAILED; }
    sem_t *s = mmap(NULL, sizeof(sem_t), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    int e = errno;
    close(fd);
    if (s == MAP_FAILED) { if (made) unlink(p); errno = e; return SEM_FAILED; }
    if (made) sem_init(s, 1, value);
    return s;
}

EXPORT int sem_close(sem_t *s) { return munmap(s, sizeof(sem_t)); }

EXPORT int sem_unlink(const char *name) {
    char p[PATH_MAX];
    if (shm_path(name, "sem.", p)) return -1;
    return unlink(p);
}

/*
 * Temporary names: mkstemp and the like make the file inside the C library,
 * where the calls above don't reach (Steam: "RunCommandGetOutput: mkstemp
 * /tmp/cmd-stdout.XXXXXX: errno Permission denied"). The template is taken
 * to $DESKDROID_TMP, and the name that was made is copied back into the
 * caller's template, whose /tmp spelling stays as it was.
 */
static void unmap_name(char *tmpl, const char *mapped) {
    /* map() only changes the prefix: the end, with the X's, is the same length. */
    size_t tl = strlen(tmpl), ml = strlen(mapped), n = 0;
    while (n < tl && n < ml && tmpl[tl - 1 - n] != '/') n++;
    memcpy(tmpl + tl - n, mapped + ml - n, n);
}

#define TEMPNAME(ret, name, fail, params, args, ...) \
    EXPORT ret name params { \
        char b[PATH_MAX]; \
        static ret (*real)(__VA_ARGS__); \
        if (!real) real = (ret (*)(__VA_ARGS__))dlsym(RTLD_NEXT, #name); \
        if (!real) { errno = ENOSYS; return fail; } \
        const char *m = map(t, b); \
        if (m == t) return real args; \
        char *orig = t; t = b; \
        ret r = real args; \
        if (r != fail) unmap_name(orig, b); \
        return r; \
    }

TEMPNAME(int, mkstemp, -1, (char *t), (t), char *)
TEMPNAME(int, mkstemp64, -1, (char *t), (t), char *)
TEMPNAME(int, mkstemps, -1, (char *t, int s), (t, s), char *, int)
TEMPNAME(int, mkstemps64, -1, (char *t, int s), (t, s), char *, int)
TEMPNAME(int, mkostemp, -1, (char *t, int f), (t, f), char *, int)
TEMPNAME(int, mkostemp64, -1, (char *t, int f), (t, f), char *, int)
TEMPNAME(int, mkostemps, -1, (char *t, int s, int f), (t, s, f), char *, int, int)
TEMPNAME(int, mkostemps64, -1, (char *t, int s, int f), (t, s, f), char *, int, int)
EXPORT char *mkdtemp(char *t) {
    char b[PATH_MAX];
    static char *(*real)(char *);
    if (!real) real = (char *(*)(char *))dlsym(RTLD_NEXT, "mkdtemp");
    if (!real) { errno = ENOSYS; return NULL; }
    if (map(t, b) == t) return real(t);
    if (!real(b)) return NULL;
    unmap_name(t, b);
    return t;
}

/* tmpfile: an unnamed file in $DESKDROID_TMP (the C library's own uses /tmp). */
static FILE *tmpfile_(void) {
    const char *tmp = tmp_dir();
    char p[PATH_MAX];
    if (!tmp || !*tmp) {
        static FILE *(*real)(void);
        if (!real) real = (FILE *(*)(void))dlsym(RTLD_NEXT, "tmpfile");
        return real ? real() : NULL;
    }
    snprintf(p, sizeof p, "%s/tmpfXXXXXX", tmp);
    static int (*mk)(char *);
    if (!mk) mk = (int (*)(char *))dlsym(RTLD_NEXT, "mkstemp");
    int fd = mk ? mk(p) : -1;
    if (fd < 0) return NULL;
    unlink(p);
    FILE *f = fdopen(fd, "w+");
    if (!f) close(fd);
    return f;
}
EXPORT FILE *tmpfile(void) { return tmpfile_(); }
EXPORT FILE *tmpfile64(void) { return tmpfile_(); }

/*
 * System V shared memory and semaphores (shmget, shmat, semget, semop...).
 * Android's seccomp filter blocks those system calls for apps, and FEX passes
 * them straight through, so they fail with "Function not implemented". Steam
 * makes its named locks with them ("semaphore creation failed", "Thread
 * synchronization object is unuseable"). ddmask's emulation for Linux
 * programs on the desktop (native/ddmask/sysv-ipc.c) serves here too: each
 * segment or set is a file in $DESKDROID_TMP/shm/sysv, shared by every x86
 * process.
 */
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <sys/syscall.h>
#include <time.h>

static const char *shm_fallback(char *buf, size_t size) {
    const char *tmp = tmp_dir();
    if (!tmp || !*tmp) tmp = getenv("TMPDIR");
    snprintf(buf, size, "%s/shm", tmp && *tmp ? tmp : "/tmp");
    mkdir(buf, 01777);
    return buf;
}

#include <sys/ipc.h>
#include <sys/sem.h>
#include <sys/shm.h>
/* The emulation under other names, with the traced calls around it. */
#define shmget sysv_shmget
#define shmat sysv_shmat
#define shmdt sysv_shmdt
#define shmctl sysv_shmctl
#define semget sysv_semget
#define semop sysv_semop
#define semtimedop sysv_semtimedop
#define semctl sysv_semctl
#undef EXPORT
#define EXPORT static
#include "../native/ddmask/sysv-ipc.c"
#undef EXPORT
#define EXPORT __attribute__((visibility("default")))
#undef shmget
#undef shmat
#undef shmdt
#undef shmctl
#undef semget
#undef semop
#undef semtimedop
#undef semctl

EXPORT int shmget(key_t key, size_t size, int flg) {
    int r = sysv_shmget(key, size, flg);
    tlog("shmget key %#x size %lu flags %#o: %d %s", (unsigned)key, (unsigned long)size, flg, r, ERRSTR(r < 0));
    return r;
}
EXPORT void *shmat(int id, const void *addr, int flg) {
    void *r = sysv_shmat(id, addr, flg);
    if (r == (void *)-1) tlog("shmat %d: %s", id, strerror(errno));
    return r;
}
EXPORT int shmdt(const void *addr) { return sysv_shmdt(addr); }
EXPORT int shmctl(int id, int cmd, struct shmid_ds *buf) {
    int r = sysv_shmctl(id, cmd, buf);
    if (r < 0) tlog("shmctl %d cmd %d: %s", id, cmd, strerror(errno));
    return r;
}
EXPORT int semget(key_t key, int nsems, int flg) {
    int r = sysv_semget(key, nsems, flg);
    tlog("semget key %#x nsems %d flags %#o: %d %s", (unsigned)key, nsems, flg, r, ERRSTR(r < 0));
    return r;
}
/* Waits that fail, or that take over two seconds, are worth a line. */
EXPORT int semtimedop(int id, struct sembuf *sops, size_t nsops, const struct timespec *timeout) {
    time_t t0 = trace_on ? time(NULL) : 0;
    int r = sysv_semtimedop(id, sops, nsops, timeout);
    if (trace_on && ((r < 0 && errno != EAGAIN && errno != EINTR) || time(NULL) - t0 > 2))
        tlog("semop %d (op %d on %d%s): %s after %lds", id, nsops ? sops[0].sem_op : 0, nsops ? sops[0].sem_num : 0,
             timeout ? ", timed" : "", ERRSTR(r < 0), (long)(time(NULL) - t0));
    return r;
}
EXPORT int semop(int id, struct sembuf *sops, size_t nsops) { (void)sysv_semop; return semtimedop(id, sops, nsops, NULL); }
EXPORT int semctl(int id, int num, int cmd, ...) {
    union ddmask_semun arg = { 0 };
    va_list ap;
    va_start(ap, cmd);
    arg = va_arg(ap, union ddmask_semun);
    va_end(ap);
    int r = sysv_semctl(id, num, cmd, arg);
    if (r < 0) tlog("semctl %d num %d cmd %d: %s", id, num, cmd, strerror(errno));
    return r;
}

/*
 * get_robust_list. Android blocks set_robust_list and get_robust_list for
 * apps, and FEX passes them through, so the C library's own set fails
 * (harmlessly: robust mutexes just aren't cleaned up by the kernel) and a
 * program that asks for the list back gets nothing. Steam's web helper does,
 * and stops: "Fatal error: futex robust_list not initialized by pthreads".
 * syscall(SYS_get_robust_list) for the calling thread answers with the list
 * the C library keeps in the thread's descriptor: found there as the word
 * that points at itself (an empty list) followed by the futex offset.
 */
#include <linux/futex.h>

static struct robust_list_head *own_robust_head(void) {
    static __thread struct robust_list_head *found;
    static __thread struct robust_list_head spare;
    if (found) return found;
    uintptr_t *w = (uintptr_t *)pthread_self();
    long off = -(long)(sizeof(void *) == 8 ? 32 : 20);   /* __lock - __list.__next in pthread_mutex_t */
    for (int i = 0; i < 256; i++) {
        if (w[i] == (uintptr_t)&w[i] && (long)w[i + 1] == off && w[i + 2] == 0) { found = (struct robust_list_head *)&w[i]; return found; }
    }
    spare.list.next = &spare.list;
    spare.futex_offset = off;
    found = &spare;
    return found;
}

static int stacks_on;
static void stack_here(const char *what);
EXPORT long syscall(long n, ...) {
    static long (*real)(long, ...);
    if (!real) real = (long (*)(long, ...))dlsym(RTLD_NEXT, "syscall");
    va_list ap;
    va_start(ap, n);
    long a = va_arg(ap, long), b = va_arg(ap, long), c = va_arg(ap, long);
    long d = va_arg(ap, long), e = va_arg(ap, long), f = va_arg(ap, long);
    va_end(ap);
    if (n == SYS_get_robust_list) {
        struct robust_list_head **head = (struct robust_list_head **)b;
        size_t *len = (size_t *)c;
        long r = getenv("DESKDROID_TMP_NO_ROBUST") ? -1 : real(n, a, b, c);
        int mine = a == 0 || a == (long)real(SYS_gettid);
        if (mine && head && len && (r != 0 || !*head)) {
            static int said;
            *head = own_robust_head();
            *len = sizeof(struct robust_list_head);
            if (!said) { said = 1; tlog("get_robust_list: answered with the C library's list (%p)", (void *)*head); }
            return 0;
        }
        return r;
    }
#ifdef SYS_accept
    if (n == SYS_accept) return real(SYS_accept4, a, b, c, 0L);
#endif
#ifdef SYS_readlink
    if (n == SYS_readlink && is_own_exe((const char *)a)) return readlink((const char *)a, (char *)b, (size_t)c);
#endif
    if (n == SYS_readlinkat && is_own_exe((const char *)b)) return readlinkat((int)a, (const char *)b, (char *)c, (size_t)d);
    if (n == SYS_set_robust_list) {
        /* Chromium's zygote sets the list again in each process it forks and
         * stops the child when that fails. The list is still the C library's;
         * only the kernel's clean-up of robust mutexes is lost. */
        long r = getenv("DESKDROID_TMP_NO_ROBUST") ? -1 : real(n, a, b);
        if (r != 0) {
            static int said;
            if (!said) { said = 1; tlog("set_robust_list: refused (%s), reported as done", ERRSTR(1)); }
            return 0;
        }
        return r;
    }
    if (n == SYS_exit_group && stacks_on) { char w[40]; snprintf(w, sizeof w, "exit_group(%ld)", a); stack_here(w); }
    return real(n, a, b, c, d, e, f);
}

/* Steam's own programs start their notes (tlog) here; DESKDROID_TMP_VERBOSE=1
 * names every program on stderr. */
/*
 * Where Steam's web helper is waiting. It starts, then says nothing until
 * Steam gives up on it after 10 s, and there is no debugger for a program
 * under FEX on a phone. With DESKDROID_STEAM_STACKS set (the entry point
 * stand-in does), each steamwebhelper process notes, 6 s in, where each of
 * its threads is: its name, the function it was in, and the calls above it,
 * as library+offset (name of the nearest exported function). A timer and
 * signals rather than a thread: Chromium's zygote has to stay single-threaded.
 */
#include <execinfo.h>
#include <ucontext.h>
#define STACK_ASK (SIGRTMIN + 11)
#define STACK_SAY (SIGRTMIN + 12)

static void stack_where(char *out, size_t cap, void *pc) {
    Dl_info d;
    if (dladdr(pc, &d) && d.dli_fname) {
        const char *b = strrchr(d.dli_fname, '/');
        snprintf(out, cap, "%s+0x%lx%s%s%s", b ? b + 1 : d.dli_fname, (unsigned long)((char *)pc - (char *)d.dli_fbase),
                 d.dli_sname ? "(" : "", d.dli_sname ? d.dli_sname : "", d.dli_sname ? ")" : "");
    } else snprintf(out, cap, "%p", pc);
}

static void stack_say(int sig, siginfo_t *si, void *ctx) {
    (void)sig; (void)si;
    int e = errno;
    ucontext_t *uc = ctx;
#if defined(__x86_64__)
    void *pc = (void *)uc->uc_mcontext.gregs[REG_RIP];
#elif defined(__i386__)
    void *pc = (void *)uc->uc_mcontext.gregs[REG_EIP];
#else
    void *pc = NULL; (void)uc;
#endif
    char name[32] = "?", path[64], line[900], one[160];
    int tid = (int)syscall(SYS_gettid);
    snprintf(path, sizeof path, "/proc/self/task/%d/comm", tid);
    static int (*ropen)(const char *, int, ...);
    if (!ropen) ropen = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = ropen ? ropen(path, O_RDONLY | O_CLOEXEC) : -1;
    if (fd >= 0) { ssize_t k = read(fd, name, sizeof name - 1); close(fd); if (k > 0) { name[k] = 0; if (name[k - 1] == '\n') name[k - 1] = 0; } }
    stack_where(one, sizeof one, pc);
    int n = snprintf(line, sizeof line, "thread %d %s: in %s;", tid, name, one);
    void *bt[20];
    int k = backtrace(bt, 20);
    for (int i = 2; i < k && n < (int)sizeof line - 170; i++) {   /* 0, 1: this handler and the signal's frame */
        stack_where(one, sizeof one, bt[i]);
        n += snprintf(line + n, sizeof line - n, " %s", one);
    }
    tlog("%s", line);
    errno = e;
}

static void stack_ask(int sig) {
    (void)sig;
    int e = errno, me = (int)syscall(SYS_gettid), pid = (int)getpid(), n = 0;
    static int (*ropen)(const char *, int, ...);
    if (!ropen) ropen = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = ropen ? ropen("/proc/self/task", O_RDONLY | O_DIRECTORY | O_CLOEXEC) : -1;
    tlog("6 s in: where each thread is");
    if (fd >= 0) {
        char buf[4096];
        long got;
        while ((got = syscall(SYS_getdents64, fd, buf, sizeof buf)) > 0)
            for (long o = 0; o < got;) {
                struct { uint64_t ino; int64_t off; unsigned short len; unsigned char type; char name[]; } *de = (void *)(buf + o);
                int tid = atoi(de->name);
                if (tid > 0 && tid != me && n++ < 80) syscall(SYS_tgkill, pid, tid, STACK_SAY);
                o += de->len;
            }
        close(fd);
    }
    syscall(SYS_tgkill, pid, me, STACK_SAY);
    errno = e;
}

/*
 * How the helper ends. Build 1131's log has its main process dead within a
 * second (a zombie Steam never collects, so Steam waits its 10 s out), with
 * no line from it: not a plain exit, which the destructor notes. So, for the
 * same processes: a note with the callers for _exit, _Exit, quick_exit,
 * abort and exit_group, and for each signal that ends a program. The
 * program's own handlers (Chromium's crash reporter) still run, after the note.
 */
static void stack_here(const char *what) {
    char line[900], one[160];
    void *bt[20];
    int n = snprintf(line, sizeof line, "%s, from", what), k = backtrace(bt, 20);
    for (int i = 2; i < k && n < (int)sizeof line - 170; i++) {
        stack_where(one, sizeof one, bt[i]);
        n += snprintf(line + n, sizeof line - n, " %s", one);
    }
    tlog("%s", line);
}
EXPORT void _exit(int c) {
    if (stacks_on) { char w[40]; snprintf(w, sizeof w, "_exit(%d)", c); stack_here(w); stacks_on = 0; }
    for (;;) syscall(SYS_exit_group, c);
}
EXPORT void _Exit(int c) {
    if (stacks_on) { char w[40]; snprintf(w, sizeof w, "_Exit(%d)", c); stack_here(w); stacks_on = 0; }
    for (;;) syscall(SYS_exit_group, c);
}
EXPORT void quick_exit(int c) {
    if (stacks_on) { char w[40]; snprintf(w, sizeof w, "quick_exit(%d)", c); stack_here(w); }
    void (*real)(int) = (void (*)(int))dlsym(RTLD_NEXT, "quick_exit");
    if (real) real(c);
    for (;;) syscall(SYS_exit_group, c);
}
EXPORT void abort(void) {
    if (stacks_on) stack_here("abort()");
    void (*real)(void) = (void (*)(void))dlsym(RTLD_NEXT, "abort");
    if (real) real();
    for (;;) syscall(SYS_exit_group, 134);
}

static const int fatal_sigs[] = { SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGABRT, SIGTRAP, SIGSYS, SIGPIPE, SIGTERM, SIGHUP, SIGINT, SIGQUIT, SIGALRM, SIGUSR1, SIGUSR2 };
static struct sigaction fatal_prog[65];   /* what the program asked for */
static unsigned char fatal_watch[65];
static int (*real_sigaction)(int, const struct sigaction *, struct sigaction *);

/*
 * What a crash was about. Steam's web helper ends on a CHECK inside libcef.so
 * (SIGTRAP), which Chromium's release builds make without a word, and there
 * is no copy of that library to look the address up in. So, once, at the
 * signal: the registers, the code around it, the return addresses on the
 * stack that fall in the same library, the text each of those places refers
 * to (file names, messages: they say which function it is), and the last
 * paths asked for.
 */
#if defined(__x86_64__)
#include <link.h>
struct crash_mod { uintptr_t pc, base; struct { uintptr_t a, b; int x; } seg[16]; int n; char name[48]; };
static int crash_find(struct dl_phdr_info *i, size_t size, void *data) {
    (void)size;
    struct crash_mod *m = data;
    for (int k = 0; k < i->dlpi_phnum; k++) {
        const ElfW(Phdr) *h = &i->dlpi_phdr[k];
        if (h->p_type != PT_LOAD || m->pc < i->dlpi_addr + h->p_vaddr || m->pc >= i->dlpi_addr + h->p_vaddr + h->p_memsz) continue;
        m->base = i->dlpi_addr;
        const char *b = i->dlpi_name ? strrchr(i->dlpi_name, '/') : NULL;
        snprintf(m->name, sizeof m->name, "%s", b ? b + 1 : i->dlpi_name && *i->dlpi_name ? i->dlpi_name : "program");
        for (int j = 0; j < i->dlpi_phnum && m->n < 16; j++) {
            const ElfW(Phdr) *l = &i->dlpi_phdr[j];
            if (l->p_type != PT_LOAD) continue;
            m->seg[m->n].a = i->dlpi_addr + l->p_vaddr;
            m->seg[m->n].b = i->dlpi_addr + l->p_vaddr + l->p_filesz;
            m->seg[m->n].x = (l->p_flags & PF_X) != 0;
            m->n++;
        }
        return 1;
    }
    return 0;
}
/* 1: in the library's code; 2: in its other loaded parts; 0: neither. */
static int crash_in(const struct crash_mod *m, uintptr_t a, size_t len) {
    for (int k = 0; k < m->n; k++) if (a >= m->seg[k].a && a + len <= m->seg[k].b && a + len >= a) return m->seg[k].x ? 1 : 2;
    return 0;
}
static void crash_text(const struct crash_mod *m, uintptr_t at) {
    char line[900];
    int n = snprintf(line, sizeof line, "near %s+0x%lx:", m->name, (unsigned long)(at - m->base)), found = 0;
    uintptr_t last = 0;
    for (uintptr_t j = at - 900; j < at + 200 && found < 12; j++) {
        if (crash_in(m, j, 7) != 1) continue;
        const unsigned char *c = (const unsigned char *)j;
        if ((c[0] != 0x48 && c[0] != 0x4c) || c[1] != 0x8d || (c[2] & 0xc7) != 0x05) continue;   /* lea x(%rip), reg */
        int32_t disp;
        memcpy(&disp, c + 3, 4);
        uintptr_t t = j + 7 + (intptr_t)disp;
        if (t == last || crash_in(m, t, 8) != 2) continue;
        const char *str = (const char *)t;
        int len = 0;
        while (len < 120 && crash_in(m, t + len, 1) == 2 && ((str[len] >= 0x20 && str[len] < 0x7f) || str[len] == '\n' || str[len] == '\t')) len++;
        if (len < 6 || len >= 120 || crash_in(m, t + len, 1) != 2 || str[len] != 0) continue;
        last = t;
        found++;
        if (n < (int)sizeof line - 140) n += snprintf(line + n, sizeof line - n, " %s\"%.110s\"", j > at ? "(after) " : "", str);
        for (char *q = line; *q; q++) if (*q == '\n' || *q == '\t') *q = ' ';
    }
    if (!found) n += snprintf(line + n, sizeof line - n, " no text");
    tlog("%s", line);
}
static void crash_dump(ucontext_t *uc) {
    static int done;
    if (done || !stacks_on) return;
    done = 1;
    greg_t *g = uc->uc_mcontext.gregs;
    struct crash_mod m;
    memset(&m, 0, sizeof m);
    m.pc = (uintptr_t)g[REG_RIP];
    tlog("registers: rax %llx rbx %llx rcx %llx rdx %llx rsi %llx rdi %llx rbp %llx rsp %llx r8 %llx r9 %llx r10 %llx r11 %llx r12 %llx r13 %llx r14 %llx r15 %llx",
         g[REG_RAX], g[REG_RBX], g[REG_RCX], g[REG_RDX], g[REG_RSI], g[REG_RDI], g[REG_RBP], g[REG_RSP], g[REG_R8], g[REG_R9], g[REG_R10], g[REG_R11], g[REG_R12], g[REG_R13], g[REG_R14], g[REG_R15]);
    char line[900];
    int n = 0;
    for (unsigned i = 0; i < 40; i++) {   /* newest last */
        unsigned at = ring_n - 40 + i;
        if ((int)at < 0 && ring_n < 64) continue;
        n += snprintf(line + n, sizeof line - n, " %s %s%s%s;", ring[at % 64].what, ring[at % 64].path, ring[at % 64].err ? ": " : "", ring[at % 64].err > 0 ? strerror(ring[at % 64].err) : ring[at % 64].err ? "failed" : "");
        if (n > 700 || i == 39) { tlog("paths asked for:%s", line); n = 0; }
    }
    if (!dl_iterate_phdr(crash_find, &m)) { tlog("the signal's address is in no loaded library"); return; }
    if (crash_in(&m, m.pc - 64, 80) == 1) {
        n = snprintf(line, sizeof line, "code at %s+0x%lx, from 64 bytes before:", m.name, (unsigned long)(m.pc - m.base));
        for (int i = -64; i < 16; i++) n += snprintf(line + n, sizeof line - n, "%s%02x", i == 0 ? " | " : " ", ((const unsigned char *)m.pc)[i]);
        tlog("%s", line);
    }
    crash_text(&m, m.pc);
    /* Return addresses: words on the stack that point into the library's code.
     * A write() of each page tells a readable one from the end of the stack. */
    int pfd[2], shown = 0;
    if (pipe(pfd) != 0) return;
    uintptr_t sp = (uintptr_t)g[REG_RSP] & ~(uintptr_t)7, page = 0, ret[10];
    n = snprintf(line, sizeof line, "stack, addresses in %s:", m.name);
    for (int i = 0; i < 3000 && shown < 40; i++) {
        uintptr_t a = sp + (uintptr_t)i * 8;
        if (((a + 7) & ~(uintptr_t)4095) != page) {
            char c;
            page = (a + 7) & ~(uintptr_t)4095;
            if (write(pfd[1], (const void *)a, 8) != 8) break;
            for (int k = 0; k < 8; k++) if (read(pfd[0], &c, 1) != 1) break;
        }
        uintptr_t w = *(const uintptr_t *)a;
        if (crash_in(&m, w, 1) != 1) continue;
        if (shown < 10) ret[shown] = w;
        shown++;
        n += snprintf(line + n, sizeof line - n, " +0x%lx", (unsigned long)(w - m.base));
        if (n > 800) { tlog("%s", line); n = snprintf(line, sizeof line, "stack, more:"); }
    }
    tlog("%s", line);
    close(pfd[0]);
    close(pfd[1]);
    for (int i = 0; i < shown && i < 10; i++) crash_text(&m, ret[i]);
}
#else
static void crash_dump(ucontext_t *uc) { (void)uc; }
#endif

static void fatal_note(int sig, siginfo_t *si, void *ctx) {
    int e = errno;
    ucontext_t *uc = ctx;
#if defined(__x86_64__)
    void *pc = (void *)uc->uc_mcontext.gregs[REG_RIP];
#elif defined(__i386__)
    void *pc = (void *)uc->uc_mcontext.gregs[REG_EIP];
#else
    void *pc = NULL; (void)uc;
#endif
    struct sigaction prog = fatal_prog[sig];
    static int notes;
    if (notes < 12) {
        notes++;
        char w[300], one[160];
        stack_where(one, sizeof one, pc);
        snprintf(w, sizeof w, "signal %d (%s), code %d, address %p, sent by %d, thread %d, the program %s; in %s", sig, strsignal(sig),
                 si ? si->si_code : 0, si ? si->si_addr : NULL, si && si->si_code <= 0 ? (int)si->si_pid : 0, (int)syscall(SYS_gettid),
                 prog.sa_handler == SIG_IGN ? "ignores it" : prog.sa_handler == SIG_DFL ? "has no handler: it ends here" : "has a handler", one);
        stack_here(w);
        if (sig == SIGTRAP || sig == SIGSEGV || sig == SIGILL || sig == SIGBUS || sig == SIGFPE || sig == SIGABRT) crash_dump(uc);
    }
    errno = e;
    if (prog.sa_handler == SIG_IGN) return;
    if (prog.sa_handler == SIG_DFL) {
        /* SIGCHLD-like signals aren't watched: for these the default is to end. */
        struct sigaction dfl;
        memset(&dfl, 0, sizeof dfl);
        dfl.sa_handler = SIG_DFL;
        real_sigaction(sig, &dfl, NULL);
        syscall(SYS_tgkill, (long)getpid(), (long)syscall(SYS_gettid), (long)sig);
        return;   /* delivered as this handler returns */
    }
    if (prog.sa_flags & SA_RESETHAND) fatal_prog[sig].sa_handler = SIG_DFL;
    if (prog.sa_flags & SA_SIGINFO) prog.sa_sigaction(sig, si, ctx);
    else prog.sa_handler(sig);
}

static int fatal_install(int sig) {
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = fatal_note;
    sa.sa_mask = fatal_prog[sig].sa_mask;
    sa.sa_flags = SA_SIGINFO | (fatal_prog[sig].sa_flags & (SA_ONSTACK | SA_RESTART | SA_NODEFER));
    return real_sigaction(sig, &sa, NULL);
}

EXPORT int sigaction(int sig, const struct sigaction *act, struct sigaction *old) {
    if (!real_sigaction) real_sigaction = (int (*)(int, const struct sigaction *, struct sigaction *))dlsym(RTLD_NEXT, "sigaction");
    if (!real_sigaction) { errno = ENOSYS; return -1; }
    if (sig <= 0 || sig > 64 || !fatal_watch[sig]) return real_sigaction(sig, act, old);
    struct sigaction was = fatal_prog[sig];
    if (act) { fatal_prog[sig] = *act; fatal_install(sig); }
    if (old) *old = was;
    return 0;
}
EXPORT sighandler_t signal(int sig, sighandler_t h) {
    struct sigaction sa, old;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = h;
    sa.sa_flags = SA_RESTART;
    if (sigaction(sig, &sa, &old) != 0) return SIG_ERR;
    return old.sa_handler;
}

static void fatal_arm(void) {
    if (!real_sigaction) real_sigaction = (int (*)(int, const struct sigaction *, struct sigaction *))dlsym(RTLD_NEXT, "sigaction");
    if (!real_sigaction) return;
    for (size_t i = 0; i < sizeof fatal_sigs / sizeof *fatal_sigs; i++) {
        int sig = fatal_sigs[i];
        if (real_sigaction(sig, NULL, &fatal_prog[sig]) != 0) continue;
        if (fatal_prog[sig].sa_handler == SIG_IGN) continue;   /* inherited as ignored: stays so until the program says otherwise */
        fatal_watch[sig] = 1;
        fatal_install(sig);
    }
    /* Ignored ones too, once the program sets them. */
    for (size_t i = 0; i < sizeof fatal_sigs / sizeof *fatal_sigs; i++) fatal_watch[fatal_sigs[i]] = 1;
}

static void stack_arm(int timer) {
    void *warm[2];
    backtrace(warm, 2);   /* loads the unwinder now, not in the signal handler */
    stacks_on = 1;
    fatal_arm();
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_sigaction = stack_say;
    sa.sa_flags = SA_SIGINFO | SA_RESTART;
    sigaction(STACK_SAY, &sa, NULL);
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = stack_ask;
    sa.sa_flags = SA_RESTART;
    sigaction(STACK_ASK, &sa, NULL);
    if (!timer) return;
    struct sigevent ev;
    memset(&ev, 0, sizeof ev);
    ev.sigev_notify = SIGEV_SIGNAL;
    ev.sigev_signo = STACK_ASK;
    timer_t t;
    struct itimerspec its = { { 0, 0 }, { 6, 0 } };
    if (timer_create(CLOCK_MONOTONIC, &ev, &t) != 0 || timer_settime(t, 0, &its, NULL) != 0)
        tlog("stacks: no timer: %s", strerror(errno));
}

__attribute__((constructor)) static void xtmp_hello(void) {
    char exe[PATH_MAX];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
    exe[n > 0 ? n : 0] = 0;
    const char *base = strrchr(exe, '/');
    base = base ? base + 1 : exe;
    const char *t = tmp_dir();
    const char *v = getenv("DESKDROID_TMP_VERBOSE");
    if (v && *v == '1')
        fprintf(stderr, "deskdroid-tmp: in %s (%d-bit), /tmp is %s\n", exe, (int)sizeof(void *) * 8, t ? t : "(not found)");
    if (t && strncmp(base, "steam", 5) == 0 && strncmp(base, "steam-runtime", 13) != 0) {
        trace_on = 1;
        trace_start = (long)time(NULL);
        const char *type = "";
        char cmd[512] = "";
        FILE *f = fopen("/proc/self/cmdline", "r");
        if (f) {
            size_t k = fread(cmd, 1, sizeof cmd - 1, f);
            fclose(f);
            for (size_t i = 0; i + 7 < k; i++) if (i == 0 || !cmd[i - 1]) if (!strncmp(cmd + i, "--type=", 7)) type = cmd + i;
        }
        tlog("start %d-bit %s %s%s", (int)sizeof(void *) * 8, exe, type, getenv("DESKDROID_TMP") ? "" : " (environment without DESKDROID_TMP)");
        if (getenv("DESKDROID_STEAM_STACKS") && strcmp(base, "steamwebhelper") == 0) stack_arm(1);
    } else if (t && getenv("DESKDROID_GAME_STACKS") && strcmp(base, "FEXInterpreter") != 0) {
        /* A Linux game (the entry point stand-in sets this for games that
         * aren't Proton's: Wine has its own use for these signals). Garry's
         * Mod ended half a minute in with "pure virtual method called" and
         * nothing about where. The same notes as for Steam's web helper on how
         * the program ends (abort, _exit, a fatal signal: the callers, as
         * library+offset), without the look at every thread 6 s in. Only the
         * game's own programs, not the shells and tools that start it. */
        static const char *const skip[] = { "sh", "dash", "bash", "env", "sed", "grep", "cat", "ls", "tail", "head", "sleep", "timeout", "uname", "dirname", "basename", "readlink", "ldd", "glxinfo", "xwininfo", "python3", "date", "tr", "wc", "mkdir", "mv", "rm", "cp", "ln", "id", "which", "getconf", "cut", "sort", "awk", "find", "xdg-user-dir", "steam-runtime-launcher-interface-0", NULL };
        int tool = 0;
        for (int i = 0; skip[i]; i++) if (!strcmp(base, skip[i])) tool = 1;
        if (!tool) {
            trace_on = 1;
            trace_start = (long)time(NULL);
            tlog("start %d-bit game program %s", (int)sizeof(void *) * 8, exe);
            stack_arm(0);
        }
    }
}

/* Left by itself (exit, or main returning); a killed program leaves no line. */
__attribute__((destructor)) static void xtmp_bye(void) {
    if (trace_on) tlog("exit after %lds", (long)time(NULL) - trace_start);
}
