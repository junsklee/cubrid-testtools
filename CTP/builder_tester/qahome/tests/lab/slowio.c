/*
 * A disk that stands still, for processes started with LD_PRELOAD=slowio.so (lab.sh, check_faults.sh slowio). Whatever they
 * and their children do with a file below SLOWIO_DIR, but not below SLOWIO_NOT, waits as long as the disk stands still: until
 * the time (ms since 1970) that the first 8 bytes of the file SLOWIO_CTL say. Needs no root and touches nobody else.
 * glibc 2.28 and older have stat() as __xstat(), later ones as itself: both are here.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

static volatile int64_t *until;
static const char *dir, *not;

__attribute__((constructor)) static void start(void)
{
    const char *ctl = getenv("SLOWIO_CTL");
    int fd = ctl ? syscall(SYS_openat, AT_FDCWD, ctl, O_RDONLY | O_CLOEXEC) : -1;
    dir = getenv("SLOWIO_DIR");
    not = getenv("SLOWIO_NOT");
    if (fd < 0) return;
    void *at = mmap(NULL, 8, PROT_READ, MAP_SHARED, fd, 0);
    if (at != MAP_FAILED && dir && *dir) until = at;
    syscall(SYS_close, fd);
}

static void hold(void)
{
    int e = errno;
    struct timespec t, nap = {0, 20 * 1000 * 1000};
    while (clock_gettime(CLOCK_REALTIME, &t) == 0 && t.tv_sec * 1000LL + t.tv_nsec / 1000000 < *until) nanosleep(&nap, NULL);
    errno = e;
}

static int below(const char *path, const char *top)
{
    size_t n = top ? strlen(top) : 0;
    return n && !strncmp(path, top, n) && (path[n] == '/' || !path[n]);
}

static void path_(int at, const char *path)
{
    char full[4096];
    if (!until || !path) return;
    if (path[0] != '/') {
        char link[64];
        ssize_t n;
        if (at == AT_FDCWD) strcpy(link, "/proc/self/cwd"); else snprintf(link, sizeof link, "/proc/self/fd/%d", at);
        n = syscall(SYS_readlinkat, AT_FDCWD, link, full, sizeof full - 1);
        if (n <= 0) return;
        full[n] = 0;
        path = full;
    }
    if (below(path, dir) && !below(path, not)) hold();
}

/* A pipe or a socket has no path that begins with a slash */
static void fd_(int fd)
{
    char link[64], full[4096];
    ssize_t n;
    if (!until) return;
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    n = syscall(SYS_readlinkat, AT_FDCWD, link, full, sizeof full - 1);
    if (n <= 0 || full[0] != '/') return;
    full[n] = 0;
    if (below(full, dir) && !below(full, not)) hold();
}

#define REAL(name) static __typeof__(name) *real; if (!real) real = (__typeof__(name) *) dlsym(RTLD_NEXT, #name)
#define MODE(flags) mode_t mode = 0; if ((flags) & (O_CREAT | O_TMPFILE)) { va_list a; va_start(a, flags); mode = va_arg(a, mode_t); va_end(a); }

int open(const char *p, int flags, ...) { REAL(open); MODE(flags); path_(AT_FDCWD, p); return real(p, flags, mode); }
int open64(const char *p, int flags, ...) { REAL(open64); MODE(flags); path_(AT_FDCWD, p); return real(p, flags, mode); }
int openat(int at, const char *p, int flags, ...) { REAL(openat); MODE(flags); path_(at, p); return real(at, p, flags, mode); }
int openat64(int at, const char *p, int flags, ...) { REAL(openat64); MODE(flags); path_(at, p); return real(at, p, flags, mode); }
FILE *fopen(const char *p, const char *m) { REAL(fopen); path_(AT_FDCWD, p); return real(p, m); }
FILE *fopen64(const char *p, const char *m) { REAL(fopen64); path_(AT_FDCWD, p); return real(p, m); }
ssize_t read(int fd, void *b, size_t n) { REAL(read); fd_(fd); return real(fd, b, n); }
ssize_t write(int fd, const void *b, size_t n) { REAL(write); fd_(fd); return real(fd, b, n); }
ssize_t pread64(int fd, void *b, size_t n, off64_t o) { REAL(pread64); fd_(fd); return real(fd, b, n, o); }
ssize_t pwrite64(int fd, const void *b, size_t n, off64_t o) { REAL(pwrite64); fd_(fd); return real(fd, b, n, o); }
int fsync(int fd) { REAL(fsync); fd_(fd); return real(fd); }
int fdatasync(int fd) { REAL(fdatasync); fd_(fd); return real(fd); }
int ftruncate(int fd, off_t n) { REAL(ftruncate); fd_(fd); return real(fd, n); }
int ftruncate64(int fd, off64_t n) { REAL(ftruncate64); fd_(fd); return real(fd, n); }
int unlink(const char *p) { REAL(unlink); path_(AT_FDCWD, p); return real(p); }
int unlinkat(int at, const char *p, int f) { REAL(unlinkat); path_(at, p); return real(at, p, f); }
int remove(const char *p) { REAL(remove); path_(AT_FDCWD, p); return real(p); }
int rmdir(const char *p) { REAL(rmdir); path_(AT_FDCWD, p); return real(p); }
int mkdir(const char *p, mode_t m) { REAL(mkdir); path_(AT_FDCWD, p); return real(p, m); }
int rename(const char *a, const char *b) { REAL(rename); path_(AT_FDCWD, b); return real(a, b); }
int link(const char *a, const char *b) { REAL(link); path_(AT_FDCWD, b); return real(a, b); }
int symlink(const char *a, const char *b) { REAL(symlink); path_(AT_FDCWD, b); return real(a, b); }
int access(const char *p, int m) { REAL(access); path_(AT_FDCWD, p); return real(p, m); }
int chmod(const char *p, mode_t m) { REAL(chmod); path_(AT_FDCWD, p); return real(p, m); }
int utimes(const char *p, const struct timeval t[2]) { REAL(utimes); path_(AT_FDCWD, p); return real(p, t); }
int statvfs64(const char *p, struct statvfs64 *s) { REAL(statvfs64); path_(AT_FDCWD, p); return real(p, s); }
DIR *opendir(const char *p) { REAL(opendir); path_(AT_FDCWD, p); return real(p); }

int __xstat(int v, const char *p, struct stat *s);
int __lxstat(int v, const char *p, struct stat *s);
int __xstat64(int v, const char *p, struct stat64 *s);
int __lxstat64(int v, const char *p, struct stat64 *s);
int __fxstatat64(int v, int at, const char *p, struct stat64 *s, int f);
int __xstat(int v, const char *p, struct stat *s) { REAL(__xstat); path_(AT_FDCWD, p); return real(v, p, s); }
int __lxstat(int v, const char *p, struct stat *s) { REAL(__lxstat); path_(AT_FDCWD, p); return real(v, p, s); }
int __xstat64(int v, const char *p, struct stat64 *s) { REAL(__xstat64); path_(AT_FDCWD, p); return real(v, p, s); }
int __lxstat64(int v, const char *p, struct stat64 *s) { REAL(__lxstat64); path_(AT_FDCWD, p); return real(v, p, s); }
int __fxstatat64(int v, int at, const char *p, struct stat64 *s, int f) { REAL(__fxstatat64); path_(at, p); return real(v, at, p, s, f); }
#if __GLIBC_PREREQ(2, 33)
int stat64(const char *p, struct stat64 *s) { REAL(stat64); path_(AT_FDCWD, p); return real(p, s); }
int lstat64(const char *p, struct stat64 *s) { REAL(lstat64); path_(AT_FDCWD, p); return real(p, s); }
#endif
