#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>

#if !defined(__linux__) || !defined(__x86_64__)
#error "The M3 write-fault shim supports the verified 64-bit x86_64 Linux syscall ABI only."
#endif

_Static_assert(sizeof(void *) == 8, "The M3 write-fault shim requires a 64-bit process ABI.");

static int injected;

static int read_exact_path(int fd, char *path, size_t path_capacity) {
    char proc_path[64];
    int proc_length = snprintf(proc_path, sizeof(proc_path), "/proc/self/fd/%d", fd);
    if (proc_length <= 0 || (size_t)proc_length >= sizeof(proc_path)) {
        return 0;
    }
    ssize_t path_length = readlink(proc_path, path, path_capacity - 1);
    if (path_length <= 0 || (size_t)path_length >= path_capacity - 1) {
        return 0;
    }
    path[path_length] = '\0';
    return 1;
}

static int read_active_region(char *path, size_t path_capacity) {
    const char *active_file = getenv("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE");
    if (active_file == NULL || active_file[0] == '\0') {
        return 0;
    }
    int active_fd = (int)syscall(SYS_openat, AT_FDCWD, active_file, O_RDONLY | O_CLOEXEC, 0);
    if (active_fd < 0) {
        return 0;
    }
    ssize_t length = (ssize_t)syscall(SYS_read, active_fd, path, path_capacity - 1);
    (void)syscall(SYS_close, active_fd);
    if (length <= 1 || (size_t)length >= path_capacity - 1 || path[length - 1] != '\n') {
        return 0;
    }
    path[length - 1] = '\0';
    return 1;
}

static int inject_enospc_for_region(int fd, const char *api) {
    if (__atomic_load_n(&injected, __ATOMIC_ACQUIRE) != 0) {
        return 0;
    }
    const char *failure_mode = getenv("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT");
    if (failure_mode == NULL || strcmp(failure_mode, "once") != 0) {
        return 0;
    }
    char actual_path[PATH_MAX];
    char target_path[PATH_MAX];
    if (!read_exact_path(fd, actual_path, sizeof(actual_path))
            || !read_active_region(target_path, sizeof(target_path))
            || strcmp(actual_path, target_path) != 0
            || !__sync_bool_compare_and_swap(&injected, 0, 1)) {
        return 0;
    }

    char message[PATH_MAX + 256];
    int message_length = snprintf(
            message,
            sizeof(message),
            "RS_FABRIC_M3_REGION_WRITE_FAULT_INJECTED source=LD_PRELOAD interface=%s errno=ENOSPC target=%s\n",
            api,
            actual_path);
    if (message_length > 0) {
        size_t bounded_length = (size_t)message_length < sizeof(message)
                ? (size_t)message_length
                : sizeof(message) - 1;
        (void)syscall(SYS_write, STDERR_FILENO, message, bounded_length);
    }
    errno = ENOSPC;
    return 1;
}

ssize_t write(int fd, const void *buffer, size_t count) {
    if (inject_enospc_for_region(fd, "write")) {
        return -1;
    }
    return (ssize_t)syscall(SYS_write, fd, buffer, count);
}

ssize_t pwrite(int fd, const void *buffer, size_t count, off_t offset) {
    if (inject_enospc_for_region(fd, "pwrite")) {
        return -1;
    }
    return (ssize_t)syscall(SYS_pwrite64, fd, buffer, count, offset);
}

ssize_t pwrite64(int fd, const void *buffer, size_t count, off64_t offset) {
    if (inject_enospc_for_region(fd, "pwrite64")) {
        return -1;
    }
    return (ssize_t)syscall(SYS_pwrite64, fd, buffer, count, offset);
}

ssize_t writev(int fd, const struct iovec *vectors, int vector_count) {
    if (inject_enospc_for_region(fd, "writev")) {
        return -1;
    }
    return (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
}
