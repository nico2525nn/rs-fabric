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
#include <time.h>
#include <unistd.h>

#if !defined(__linux__) || !defined(__x86_64__)
#error "The M3 write-fault shim supports the verified 64-bit x86_64 Linux syscall ABI only."
#endif

_Static_assert(sizeof(void *) == 8, "The M3 write-fault shim requires a 64-bit process ABI.");

static int injected_count;

static unsigned long long monotonic_ns(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) {
        return 0;
    }
    return (unsigned long long)now.tv_sec * 1000000000ULL + (unsigned long long)now.tv_nsec;
}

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

static int read_region_file(const char *region_file, char *path, size_t path_capacity) {
    if (region_file == NULL || region_file[0] == '\0') {
        return 0;
    }
    int active_fd = (int)syscall(
            SYS_openat,
            AT_FDCWD,
            region_file,
            O_RDONLY | O_CLOEXEC | O_NOFOLLOW,
            0);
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

static int read_active_region(char *path, size_t path_capacity) {
    return read_region_file(
            getenv("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE"),
            path,
            path_capacity);
}

static void write_marker(const char *format, const char *api, unsigned long delay_ms, const char *path) {
    char message[PATH_MAX + 384];
    int message_length;
    unsigned long long timestamp = monotonic_ns();
    if (delay_ms == 0) {
        message_length = snprintf(message, sizeof(message), format, api, path, timestamp);
    } else {
        message_length = snprintf(message, sizeof(message), format, api, delay_ms, path, timestamp);
    }
    if (message_length > 0) {
        size_t bounded_length = (size_t)message_length < sizeof(message)
                ? (size_t)message_length
                : sizeof(message) - 1;
        (void)syscall(SYS_write, STDERR_FILENO, message, bounded_length);
    }
}

/* Returns 1 for an injected write failure, 2 for a completed delay, and 0 when untargeted. */
static int apply_region_write_probe(int fd, const char *api) {
    const char *failure_mode = getenv("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT");
    if (failure_mode == NULL
            || (strcmp(failure_mode, "once") != 0 && strcmp(failure_mode, "delay") != 0)) {
        return 0;
    }
    int maximum_injections = 1;
    if (strcmp(failure_mode, "delay") == 0) {
        const char *count_value = getenv("RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_COUNT");
        if (count_value != NULL && strcmp(count_value, "2") == 0) {
            maximum_injections = 2;
        } else if (count_value != NULL && strcmp(count_value, "1") != 0) {
            const char invalid[] = "RS_FABRIC_M3_REGION_WRITE_DELAY_REJECTED reason=invalid-delay-count\n";
            (void)syscall(SYS_write, STDERR_FILENO, invalid, sizeof(invalid) - 1);
            return 0;
        }
    }
    int attempt = __atomic_load_n(&injected_count, __ATOMIC_ACQUIRE);
    if (attempt >= maximum_injections) {
        return 0;
    }
    char actual_path[PATH_MAX];
    char target_path[PATH_MAX];
    if (!read_exact_path(fd, actual_path, sizeof(actual_path))
            || !read_active_region(target_path, sizeof(target_path))
            || strcmp(actual_path, target_path) != 0) {
        return 0;
    }
    if (attempt > 0) {
        char second_target_path[PATH_MAX];
        if (attempt != 1
                || maximum_injections != 2
                || !read_region_file(
                        getenv("RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_SECOND_ACTIVE_FILE"),
                        second_target_path,
                        sizeof(second_target_path))
                || strcmp(actual_path, second_target_path) != 0) {
            return 0;
        }
    }
    if (!__sync_bool_compare_and_swap(&injected_count, attempt, attempt + 1)) {
        return 0;
    }

    if (strcmp(failure_mode, "delay") == 0) {
        const char *delay_value = getenv("RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS");
        char *end = NULL;
        errno = 0;
        unsigned long delay_ms = delay_value == NULL ? 0 : strtoul(delay_value, &end, 10);
        if (errno != 0 || delay_value == NULL || end == delay_value || *end != '\0'
                || delay_ms == 0 || delay_ms > 120000) {
            const char invalid[] = "RS_FABRIC_M3_REGION_WRITE_DELAY_REJECTED reason=invalid-delay-ms\n";
            (void)syscall(SYS_write, STDERR_FILENO, invalid, sizeof(invalid) - 1);
            errno = EINVAL;
            return 1;
        }
        write_marker(
                "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=LD_PRELOAD interface=%s delay_ms=%lu target=%s monotonic_ns=%llu\n",
                api,
                delay_ms,
                actual_path);
        struct timespec remaining = {
            .tv_sec = (time_t)(delay_ms / 1000),
            .tv_nsec = (long)(delay_ms % 1000) * 1000000L,
        };
        int sleep_result = nanosleep(&remaining, &remaining);
        while (sleep_result != 0 && errno == EINTR) {
            sleep_result = nanosleep(&remaining, &remaining);
        }
        if (sleep_result != 0) {
            int sleep_error = errno;
            write_marker(
                    "RS_FABRIC_M3_REGION_WRITE_DELAY_INTERRUPTED source=LD_PRELOAD interface=%s delay_ms=%lu target=%s monotonic_ns=%llu\n",
                    api,
                    delay_ms,
                    actual_path);
            errno = sleep_error;
            return 1;
        }
        write_marker(
                "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=LD_PRELOAD interface=%s delay_ms=%lu target=%s monotonic_ns=%llu\n",
                api,
                delay_ms,
                actual_path);
        return 2;
    }

    write_marker(
            "RS_FABRIC_M3_REGION_WRITE_FAULT_INJECTED source=LD_PRELOAD interface=%s errno=ENOSPC target=%s monotonic_ns=%llu\n",
            api,
            0,
            actual_path);
    errno = ENOSPC;
    return 1;
}

ssize_t write(int fd, const void *buffer, size_t count) {
    if (apply_region_write_probe(fd, "write") == 1) {
        return -1;
    }
    return (ssize_t)syscall(SYS_write, fd, buffer, count);
}

ssize_t pwrite(int fd, const void *buffer, size_t count, off_t offset) {
    if (apply_region_write_probe(fd, "pwrite") == 1) {
        return -1;
    }
    return (ssize_t)syscall(SYS_pwrite64, fd, buffer, count, offset);
}

ssize_t pwrite64(int fd, const void *buffer, size_t count, off64_t offset) {
    if (apply_region_write_probe(fd, "pwrite64") == 1) {
        return -1;
    }
    return (ssize_t)syscall(SYS_pwrite64, fd, buffer, count, offset);
}

ssize_t writev(int fd, const struct iovec *vectors, int vector_count) {
    if (apply_region_write_probe(fd, "writev") == 1) {
        return -1;
    }
    return (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
}
