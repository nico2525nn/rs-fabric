/*
 * M3 live OS write-fault shim (LD_PRELOAD).
 *
 * Injects real libc-level failures for file operations whose path matches a
 * configured pattern, so the Java participant (FileChannel, Files.move) and the
 * Rust runtime can be driven through genuine ENOSPC / EIO / EACCES / SIGKILL
 * outcomes instead of the in-process "force failure" hooks.
 *
 * Interposed calls:
 *   open   -> open, open64, openat, openat64   (write-intent opens only)
 *   write  -> write, pwrite, pwrite64
 *   fsync  -> fsync, fdatasync
 *   rename -> rename, renameat, renameat2
 *
 * Configuration (environment, read once at load). The shim is inactive unless
 * RS_FABRIC_OS_FAULT_PATTERN is set. Invalid configuration aborts the process
 * (fail closed) with exit status 78 and a message on stderr.
 *
 *   RS_FABRIC_OS_FAULT_PATTERN  required. fnmatch(3) globs on the absolute path
 *                               (must start with '/' or '*'),
 *                               separated by ';' (no FNM_PATHNAME, so '*' also
 *                               matches '/').
 *   RS_FABRIC_OS_FAULT_OPS      optional comma list of open,write,fsync,rename or
 *                               all (default all).
 *   RS_FABRIC_OS_FAULT_NTH      1-based index of the matching call (default 1).
 *   RS_FABRIC_OS_FAULT_KIND     count | enospc | eio | eacces | sigkill
 *                               (default count: counts and traces, never faults).
 *   RS_FABRIC_OS_FAULT_SCOPE    once (default: only the Nth matching call fails)
 *                               or from (the Nth and every later matching call).
 *   RS_FABRIC_OS_FAULT_STATE    required when active. A small binary counter file
 *                               shared by every process of the run, so the Nth
 *                               matching call is counted across the Rust runtime
 *                               and its JVM children. Use a fresh file per case.
 *   RS_FABRIC_OS_FAULT_TRACE    optional append-only trace file. One line per
 *                               matching call: index, op, action, path. The same
 *                               line is always written to stderr, in order with the
 *                               harness log markers.
 *
 * The matching call's index is incremented under flock(2) on the state file
 * before the call proceeds, so the counter is exact across threads and processes.
 * For sigkill the process raises SIGKILL before the call is performed.
 */
#define _GNU_SOURCE

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <fnmatch.h>
#include <limits.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define SHIM_PATTERN_ENV "RS_FABRIC_OS_FAULT_PATTERN"
#define SHIM_OPS_ENV "RS_FABRIC_OS_FAULT_OPS"
#define SHIM_NTH_ENV "RS_FABRIC_OS_FAULT_NTH"
#define SHIM_KIND_ENV "RS_FABRIC_OS_FAULT_KIND"
#define SHIM_SCOPE_ENV "RS_FABRIC_OS_FAULT_SCOPE"
#define SHIM_STATE_ENV "RS_FABRIC_OS_FAULT_STATE"
#define SHIM_TRACE_ENV "RS_FABRIC_OS_FAULT_TRACE"

#define SHIM_MAX_PATTERNS 8
#define SHIM_PATH_BYTES 4096
#define SHIM_INVALID_EXIT 78
#define SHIM_STATE_FAILED_EXIT 79

enum shim_op {
    SHIM_OP_OPEN = 1u << 0,
    SHIM_OP_WRITE = 1u << 1,
    SHIM_OP_FSYNC = 1u << 2,
    SHIM_OP_RENAME = 1u << 3,
    SHIM_OP_ALL = SHIM_OP_OPEN | SHIM_OP_WRITE | SHIM_OP_FSYNC | SHIM_OP_RENAME
};

enum shim_kind { SHIM_KIND_COUNT, SHIM_KIND_ENOSPC, SHIM_KIND_EIO, SHIM_KIND_EACCES, SHIM_KIND_SIGKILL };
enum shim_scope { SHIM_SCOPE_ONCE, SHIM_SCOPE_FROM };

struct shim_config {
    int active;
    char *patterns[SHIM_MAX_PATTERNS];
    int pattern_count;
    unsigned ops;
    unsigned long long nth;
    enum shim_kind kind;
    enum shim_scope scope;
    char state_path[SHIM_PATH_BYTES];
    char trace_path[SHIM_PATH_BYTES];
    int has_trace;
};

static struct shim_config cfg;

static int (*real_openat)(int, const char *, int, ...);
static ssize_t (*real_write)(int, const void *, size_t);
static ssize_t (*real_pwrite)(int, const void *, size_t, off_t);
static int (*real_fsync)(int);
static int (*real_fdatasync)(int);
static int (*real_rename)(const char *, const char *);
static int (*real_renameat)(int, const char *, int, const char *);
static int (*real_renameat2)(int, const char *, int, const char *, unsigned int);

static void shim_die(int code, const char *message) {
    size_t length = strlen(message);
    /* Best effort: the diagnostic is for the harness log only. */
    if (real_write != NULL) {
        (void)real_write(STDERR_FILENO, message, length);
    } else {
        (void)!write(STDERR_FILENO, message, length);
    }
    _exit(code);
}

static void load_symbol(void **slot, const char *name) {
    *slot = dlsym(RTLD_NEXT, name);
    if (*slot == NULL) {
        shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_SYMBOL_MISSING\n");
    }
}

static int parse_uint(const char *text, unsigned long long *value) {
    char *end = NULL;
    unsigned long long parsed;
    if (text == NULL || text[0] == '\0' || text[0] < '0' || text[0] > '9') {
        return 0;
    }
    errno = 0;
    parsed = strtoull(text, &end, 10);
    if (errno != 0 || end == NULL || *end != '\0' || parsed == 0) {
        return 0;
    }
    *value = parsed;
    return 1;
}

static void parse_ops(const char *text) {
    char copy[256];
    char *token;
    char *saveptr = NULL;
    size_t length = strlen(text);
    if (length == 0 || length >= sizeof(copy)) {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID ops\n");
    }
    memcpy(copy, text, length + 1);
    cfg.ops = 0;
    for (token = strtok_r(copy, ",", &saveptr); token != NULL; token = strtok_r(NULL, ",", &saveptr)) {
        if (strcmp(token, "all") == 0) {
            cfg.ops |= SHIM_OP_ALL;
        } else if (strcmp(token, "open") == 0) {
            cfg.ops |= SHIM_OP_OPEN;
        } else if (strcmp(token, "write") == 0) {
            cfg.ops |= SHIM_OP_WRITE;
        } else if (strcmp(token, "fsync") == 0) {
            cfg.ops |= SHIM_OP_FSYNC;
        } else if (strcmp(token, "rename") == 0) {
            cfg.ops |= SHIM_OP_RENAME;
        } else {
            shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID ops\n");
        }
    }
    if (cfg.ops == 0) {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID ops\n");
    }
}

static void parse_patterns(const char *text) {
    char *copy;
    char *token;
    char *saveptr = NULL;
    size_t length = strlen(text);
    if (length == 0) {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID pattern\n");
    }
    copy = malloc(length + 1);
    if (copy == NULL) {
        shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_ALLOCATION_FAILED\n");
    }
    memcpy(copy, text, length + 1);
    for (token = strtok_r(copy, ";", &saveptr); token != NULL; token = strtok_r(NULL, ";", &saveptr)) {
        if (cfg.pattern_count >= SHIM_MAX_PATTERNS || (token[0] != '/' && token[0] != '*')) {
            shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID pattern\n");
        }
        cfg.patterns[cfg.pattern_count] = strdup(token);
        if (cfg.patterns[cfg.pattern_count] == NULL) {
            shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_ALLOCATION_FAILED\n");
        }
        cfg.pattern_count++;
    }
    free(copy);
    if (cfg.pattern_count == 0) {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID pattern\n");
    }
}

static void copy_env_path(const char *name, char *out, size_t size) {
    const char *value = getenv(name);
    size_t length;
    if (value == NULL || value[0] != '/') {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID path\n");
    }
    length = strlen(value);
    if (length >= size) {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID path\n");
    }
    memcpy(out, value, length + 1);
}

__attribute__((constructor)) static void shim_init(void) {
    const char *pattern = getenv(SHIM_PATTERN_ENV);
    const char *text;
    unsigned long long nth = 1;
    char banner[512];
    int written;

    load_symbol((void **)&real_openat, "openat");
    load_symbol((void **)&real_write, "write");
    load_symbol((void **)&real_pwrite, "pwrite");
    load_symbol((void **)&real_fsync, "fsync");
    load_symbol((void **)&real_fdatasync, "fdatasync");
    load_symbol((void **)&real_rename, "rename");
    load_symbol((void **)&real_renameat, "renameat");
    load_symbol((void **)&real_renameat2, "renameat2");

    if (pattern == NULL) {
        return;
    }
    cfg.active = 1;
    parse_patterns(pattern);

    text = getenv(SHIM_OPS_ENV);
    if (text == NULL || strcmp(text, "all") == 0) {
        cfg.ops = SHIM_OP_ALL;
    } else {
        parse_ops(text);
    }

    text = getenv(SHIM_NTH_ENV);
    if (text != NULL && !parse_uint(text, &nth)) {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID nth\n");
    }
    cfg.nth = nth;

    text = getenv(SHIM_KIND_ENV);
    if (text == NULL || strcmp(text, "count") == 0) {
        cfg.kind = SHIM_KIND_COUNT;
    } else if (strcmp(text, "enospc") == 0) {
        cfg.kind = SHIM_KIND_ENOSPC;
    } else if (strcmp(text, "eio") == 0) {
        cfg.kind = SHIM_KIND_EIO;
    } else if (strcmp(text, "eacces") == 0) {
        cfg.kind = SHIM_KIND_EACCES;
    } else if (strcmp(text, "sigkill") == 0) {
        cfg.kind = SHIM_KIND_SIGKILL;
    } else {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID kind\n");
    }

    text = getenv(SHIM_SCOPE_ENV);
    if (text == NULL || strcmp(text, "once") == 0) {
        cfg.scope = SHIM_SCOPE_ONCE;
    } else if (strcmp(text, "from") == 0) {
        cfg.scope = SHIM_SCOPE_FROM;
    } else {
        shim_die(SHIM_INVALID_EXIT, "RS_FABRIC_OS_FAULT_SHIM_CONFIG_INVALID scope\n");
    }

    copy_env_path(SHIM_STATE_ENV, cfg.state_path, sizeof(cfg.state_path));
    if (getenv(SHIM_TRACE_ENV) != NULL) {
        copy_env_path(SHIM_TRACE_ENV, cfg.trace_path, sizeof(cfg.trace_path));
        cfg.has_trace = 1;
    }

    written = snprintf(
        banner,
        sizeof(banner),
        "RS_FABRIC_OS_FAULT_SHIM_ACTIVE pid=%ld kind=%s scope=%s nth=%llu patterns=%d\n",
        (long)getpid(),
        cfg.kind == SHIM_KIND_COUNT ? "count"
            : cfg.kind == SHIM_KIND_ENOSPC ? "enospc"
            : cfg.kind == SHIM_KIND_EIO ? "eio"
            : cfg.kind == SHIM_KIND_EACCES ? "eacces"
            : "sigkill",
        cfg.scope == SHIM_SCOPE_ONCE ? "once" : "from",
        cfg.nth,
        cfg.pattern_count);
    if (written > 0 && (size_t)written < sizeof(banner)) {
        (void)real_write(STDERR_FILENO, banner, (size_t)written);
    }
}

static int fd_path(int fd, char *out, size_t size) {
    char link[64];
    ssize_t length;
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    length = readlink(link, out, size - 1);
    if (length <= 0) {
        return 0;
    }
    out[length] = '\0';
    return out[0] == '/';
}

static int resolve_at(int dirfd, const char *path, char *out, size_t size) {
    char base[SHIM_PATH_BYTES];
    int written;
    if (path == NULL) {
        return 0;
    }
    if (path[0] == '/') {
        if (strlen(path) >= size) {
            return 0;
        }
        memcpy(out, path, strlen(path) + 1);
        return 1;
    }
    if (dirfd == AT_FDCWD) {
        if (getcwd(base, sizeof(base)) == NULL) {
            return 0;
        }
    } else if (!fd_path(dirfd, base, sizeof(base))) {
        return 0;
    }
    written = snprintf(out, size, "%s/%s", base, path);
    return written > 0 && (size_t)written < size;
}

static int path_matches(const char *path) {
    int index;
    for (index = 0; index < cfg.pattern_count; index++) {
        if (fnmatch(cfg.patterns[index], path, 0) == 0) {
            return 1;
        }
    }
    return 0;
}

static const char *kind_name(enum shim_kind kind) {
    switch (kind) {
    case SHIM_KIND_ENOSPC:
        return "enospc";
    case SHIM_KIND_EIO:
        return "eio";
    case SHIM_KIND_EACCES:
        return "eacces";
    case SHIM_KIND_SIGKILL:
        return "sigkill";
    default:
        return "count";
    }
}

static const char *op_name(unsigned op) {
    switch (op) {
    case SHIM_OP_OPEN:
        return "open";
    case SHIM_OP_WRITE:
        return "write";
    case SHIM_OP_FSYNC:
        return "fsync";
    default:
        return "rename";
    }
}

/*
 * One line per matching call. It goes to stderr, so it interleaves in order with
 * the harness log markers, and to RS_FABRIC_OS_FAULT_TRACE when that is set.
 */
static void append_trace(unsigned long long index, unsigned op, const char *action, const char *path) {
    char line[SHIM_PATH_BYTES + 256];
    int length;
    int fd;
    length = snprintf(
        line,
        sizeof(line),
        "RS_FABRIC_OS_FAULT_TRACE pid=%ld index=%llu op=%s action=%s path=%s\n",
        (long)getpid(),
        index,
        op_name(op),
        action,
        path);
    if (length <= 0 || (size_t)length >= sizeof(line)) {
        return;
    }
    (void)real_write(STDERR_FILENO, line, (size_t)length);
    if (!cfg.has_trace) {
        return;
    }
    fd = real_openat(AT_FDCWD, cfg.trace_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (fd < 0) {
        shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_TRACE_UNAVAILABLE\n");
    }
    (void)real_write(fd, line, (size_t)length);
    close(fd);
}

/* Returns 1 when the matching call must fail with *fault_errno, 0 to proceed. */
static int fault_decision(unsigned op, const char *path, int *fault_errno) {
    int fd;
    unsigned char state[8];
    unsigned long long count = 0;
    ssize_t read_bytes;
    int fire;
    const char *action = "pass";

    if (!cfg.active || (cfg.ops & op) == 0 || !path_matches(path)) {
        return 0;
    }
    fd = real_openat(AT_FDCWD, cfg.state_path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
    if (fd < 0 || flock(fd, LOCK_EX) != 0) {
        shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_STATE_UNAVAILABLE\n");
    }
    read_bytes = pread(fd, state, sizeof(state), 0);
    if (read_bytes == (ssize_t)sizeof(state)) {
        for (int byte = 7; byte >= 0; byte--) {
            count = (count << 8) | state[byte];
        }
    } else if (read_bytes != 0) {
        shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_STATE_CORRUPT\n");
    }
    count++;
    for (int byte = 0; byte < 8; byte++) {
        state[byte] = (unsigned char)(count >> (8 * byte));
    }
    if (real_pwrite(fd, state, sizeof(state), 0) != (ssize_t)sizeof(state)) {
        shim_die(SHIM_STATE_FAILED_EXIT, "RS_FABRIC_OS_FAULT_SHIM_STATE_WRITE_FAILED\n");
    }

    fire = cfg.scope == SHIM_SCOPE_ONCE ? count == cfg.nth : count >= cfg.nth;
    if (fire && cfg.kind != SHIM_KIND_COUNT) {
        action = kind_name(cfg.kind);
    }
    append_trace(count, op, action, path);
    flock(fd, LOCK_UN);
    close(fd);

    if (!fire || cfg.kind == SHIM_KIND_COUNT) {
        return 0;
    }
    if (cfg.kind == SHIM_KIND_SIGKILL) {
        static const char crash_line[] = "RS_FABRIC_OS_FAULT_SHIM_SIGKILL\n";
        (void)real_write(STDERR_FILENO, crash_line, strlen(crash_line));
        kill(getpid(), SIGKILL);
        _exit(137);
    }
    *fault_errno = cfg.kind == SHIM_KIND_ENOSPC ? ENOSPC
        : cfg.kind == SHIM_KIND_EIO ? EIO
        : EACCES;
    {
        static const char fault_line[] = "RS_FABRIC_OS_FAULT_SHIM_INJECTED\n";
        (void)real_write(STDERR_FILENO, fault_line, strlen(fault_line));
    }
    return 1;
}

static int is_write_intent(int flags) {
    return (flags & (O_WRONLY | O_RDWR | O_CREAT | O_TRUNC | O_APPEND)) != 0;
}

static int open_common(int dirfd, const char *path, int flags, mode_t mode) {
    char resolved[SHIM_PATH_BYTES];
    int fault_errno = 0;
    if (cfg.active && is_write_intent(flags) && resolve_at(dirfd, path, resolved, sizeof(resolved))
            && fault_decision(SHIM_OP_OPEN, resolved, &fault_errno)) {
        errno = fault_errno;
        return -1;
    }
    return real_openat(dirfd, path, flags, mode);
}

int open(const char *path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list arguments;
        va_start(arguments, flags);
        mode = (mode_t)va_arg(arguments, int);
        va_end(arguments);
    }
    return open_common(AT_FDCWD, path, flags, mode);
}

int open64(const char *path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list arguments;
        va_start(arguments, flags);
        mode = (mode_t)va_arg(arguments, int);
        va_end(arguments);
    }
    return open_common(AT_FDCWD, path, flags, mode);
}

int openat(int dirfd, const char *path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list arguments;
        va_start(arguments, flags);
        mode = (mode_t)va_arg(arguments, int);
        va_end(arguments);
    }
    return open_common(dirfd, path, flags, mode);
}

int openat64(int dirfd, const char *path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) {
        va_list arguments;
        va_start(arguments, flags);
        mode = (mode_t)va_arg(arguments, int);
        va_end(arguments);
    }
    return open_common(dirfd, path, flags, mode);
}

static int write_fault(int fd) {
    char path[SHIM_PATH_BYTES];
    int fault_errno = 0;
    if (!cfg.active || (cfg.ops & SHIM_OP_WRITE) == 0 || !fd_path(fd, path, sizeof(path))) {
        return 0;
    }
    if (fault_decision(SHIM_OP_WRITE, path, &fault_errno)) {
        errno = fault_errno;
        return 1;
    }
    return 0;
}

ssize_t write(int fd, const void *buffer, size_t count) {
    if (write_fault(fd)) {
        return -1;
    }
    return real_write(fd, buffer, count);
}

ssize_t pwrite(int fd, const void *buffer, size_t count, off_t offset) {
    if (write_fault(fd)) {
        return -1;
    }
    return real_pwrite(fd, buffer, count, offset);
}

ssize_t pwrite64(int fd, const void *buffer, size_t count, off_t offset) {
    if (write_fault(fd)) {
        return -1;
    }
    return real_pwrite(fd, buffer, count, offset);
}

static int force_fault(int fd) {
    char path[SHIM_PATH_BYTES];
    int fault_errno = 0;
    if (!cfg.active || (cfg.ops & SHIM_OP_FSYNC) == 0 || !fd_path(fd, path, sizeof(path))) {
        return 0;
    }
    if (fault_decision(SHIM_OP_FSYNC, path, &fault_errno)) {
        errno = fault_errno;
        return 1;
    }
    return 0;
}

int fsync(int fd) {
    if (force_fault(fd)) {
        return -1;
    }
    return real_fsync(fd);
}

int fdatasync(int fd) {
    if (force_fault(fd)) {
        return -1;
    }
    return real_fdatasync(fd);
}

static int rename_fault(int old_dirfd, const char *old_path, int new_dirfd, const char *new_path) {
    char old_resolved[SHIM_PATH_BYTES];
    char new_resolved[SHIM_PATH_BYTES];
    int fault_errno = 0;
    int old_ok;
    int new_ok;
    if (!cfg.active || (cfg.ops & SHIM_OP_RENAME) == 0) {
        return 0;
    }
    old_ok = resolve_at(old_dirfd, old_path, old_resolved, sizeof(old_resolved));
    new_ok = resolve_at(new_dirfd, new_path, new_resolved, sizeof(new_resolved));
    /*
     * One rename is one matching call. It matches when either endpoint is in the
     * pattern (for example staging -> canonical). The source endpoint is traced
     * first when both match, so the index never counts one rename twice.
     */
    if (old_ok && path_matches(old_resolved)) {
        if (fault_decision(SHIM_OP_RENAME, old_resolved, &fault_errno)) {
            errno = fault_errno;
            return 1;
        }
        return 0;
    }
    if (new_ok && path_matches(new_resolved)) {
        if (fault_decision(SHIM_OP_RENAME, new_resolved, &fault_errno)) {
            errno = fault_errno;
            return 1;
        }
    }
    return 0;
}

int rename(const char *old_path, const char *new_path) {
    if (rename_fault(AT_FDCWD, old_path, AT_FDCWD, new_path)) {
        return -1;
    }
    return real_rename(old_path, new_path);
}

int renameat(int old_dirfd, const char *old_path, int new_dirfd, const char *new_path) {
    if (rename_fault(old_dirfd, old_path, new_dirfd, new_path)) {
        return -1;
    }
    return real_renameat(old_dirfd, old_path, new_dirfd, new_path);
}

int renameat2(int old_dirfd, const char *old_path, int new_dirfd, const char *new_path, unsigned int flags) {
    if (rename_fault(old_dirfd, old_path, new_dirfd, new_path)) {
        return -1;
    }
    return real_renameat2(old_dirfd, old_path, new_dirfd, new_path, flags);
}
