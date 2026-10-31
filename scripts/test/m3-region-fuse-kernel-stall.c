#define _GNU_SOURCE
#define _FILE_OFFSET_BITS 64
#define FUSE_USE_VERSION 31

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fuse.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <time.h>
#include <unistd.h>

#if !defined(__linux__) || !defined(__x86_64__)
#error "The M3 FUSE stall probe currently supports 64-bit x86_64 Linux only."
#endif

struct FuseState {
    int backing_fd;
    char backing_root[PATH_MAX];
    char mountpoint[PATH_MAX];
    char control_root[PATH_MAX];
    char active_file[PATH_MAX];
    char second_active_file[PATH_MAX];
    unsigned long delay_ms;
    unsigned long max_second_wait_ms;
    atomic_uint write_count;
    atomic_uint readdir_count;
};

struct OpenFile {
    int fd;
    char name[NAME_MAX + 1];
};

struct OpenDirectory {
    DIR *stream;
    pthread_mutex_t mutex;
};

static const char *single_component(const char *path) {
    if (path == NULL || path[0] != '/' || path[1] == '\0' || strchr(path + 1, '/') != NULL
            || strcmp(path + 1, ".") == 0 || strcmp(path + 1, "..") == 0) {
        return NULL;
    }
    return path + 1;
}

static unsigned long long monotonic_ns(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) {
        return 0;
    }
    return (unsigned long long)now.tv_sec * 1000000000ULL + (unsigned long long)now.tv_nsec;
}

static bool read_marker_path(const char *marker, char *path, size_t capacity) {
    if (marker == NULL || marker[0] == '\0' || capacity < 2) {
        return false;
    }
    int fd = open(marker, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        return false;
    }
    ssize_t length = read(fd, path, capacity - 1);
    int saved_errno = errno;
    close(fd);
    errno = saved_errno;
    if (length <= 1 || (size_t)length >= capacity - 1 || path[length - 1] != '\n') {
        return false;
    }
    path[length - 1] = '\0';
    return true;
}

static bool path_matches_marker(const struct FuseState *state, const char *name, const char *marker) {
    char expected[PATH_MAX];
    char actual[PATH_MAX];
    int length = snprintf(expected, sizeof(expected), "%s/%s", state->mountpoint, name);
    return length > 0 && (size_t)length < sizeof(expected)
        && read_marker_path(marker, actual, sizeof(actual))
        && strcmp(expected, actual) == 0;
}

static void emit_started(unsigned int request, const struct FuseState *state,
                         const struct OpenFile *file, size_t size, off_t offset,
                         unsigned long wait_limit_ms, pid_t caller_tid,
                         unsigned long long started_ns) {
    char target[PATH_MAX];
    int target_length = snprintf(target, sizeof(target), "%s/%s", state->mountpoint, file->name);
    if (target_length <= 0 || (size_t)target_length >= sizeof(target)) {
        memcpy(target, "invalid-target", sizeof("invalid-target"));
    }
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_KERNEL_WRITE_STARTED request=%u target=%s size=%zu offset=%lld wait_limit_ms=%lu caller_tid=%ld monotonic_ns=%llu\n",
            request, target, size, (long long)offset,
            wait_limit_ms, (long)caller_tid, started_ns);
}

static bool release_all_writes_requested(const struct FuseState *state) {
    char release_path[PATH_MAX];
    int path_length = snprintf(release_path, sizeof(release_path), "%s/release-all-writes", state->control_root);
    return path_length > 0 && (size_t)path_length < sizeof(release_path)
        && access(release_path, F_OK) == 0;
}

static void emit_forced_error(unsigned int request, const struct FuseState *state,
                              const struct OpenFile *file) {
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_KERNEL_WRITE_FORCED_ERROR request=%u target=%s/%s errno=EIO monotonic_ns=%llu\n",
            request, state->mountpoint, file->name, monotonic_ns());
}

static int wait_for_first_deadline(unsigned int request, const struct FuseState *state,
                                   const struct OpenFile *file, size_t size, off_t offset,
                                   unsigned long long started_ns) {
    unsigned long long deadline_ns = started_ns + (unsigned long long)state->delay_ms * 1000000ULL;
    const struct timespec pause = {.tv_sec = 0, .tv_nsec = 10000000L};
    while (monotonic_ns() < deadline_ns) {
        if (release_all_writes_requested(state)) {
            emit_forced_error(request, state, file);
            return -EIO;
        }
        if (fuse_interrupted()) {
            dprintf(STDERR_FILENO,
                    "RS_FABRIC_M3_FUSE_KERNEL_WRITE_CANCELLED request=%u target=%s size=%zu offset=%lld monotonic_ns=%llu reason=fuse_interrupt_before_first_write\n",
                    request, state->mountpoint, size, (long long)offset, monotonic_ns());
            return -EINTR;
        }
        nanosleep(&pause, NULL);
    }
    (void)file;
    return 0;
}

static int wait_for_shutdown_cancel(unsigned int request, const struct FuseState *state,
                                    const struct OpenFile *file, size_t size, off_t offset,
                                    unsigned long long started_ns) {
    unsigned long long deadline_ns = started_ns + (unsigned long long)state->max_second_wait_ms * 1000000ULL;
    const struct timespec pause = {.tv_sec = 0, .tv_nsec = 10000000L};
    while (monotonic_ns() < deadline_ns) {
        if (release_all_writes_requested(state)) {
            emit_forced_error(request, state, file);
            return -EIO;
        }
        if (fuse_interrupted()) {
            dprintf(STDERR_FILENO,
                    "RS_FABRIC_M3_FUSE_KERNEL_WRITE_CANCELLED request=%u target=%s size=%zu offset=%lld monotonic_ns=%llu reason=fuse_interrupt_after_shutdown_kill\n",
                    request, state->mountpoint, size, (long long)offset, monotonic_ns());
            return -EINTR;
        }
        nanosleep(&pause, NULL);
    }
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_KERNEL_WRITE_TIMEOUT request=%u target=%s/%s wait_limit_ms=%lu monotonic_ns=%llu reason=release_not_requested\n",
            request, state->mountpoint, file->name, state->max_second_wait_ms, monotonic_ns());
    (void)file;
    return -ETIMEDOUT;
}

static int m3_getattr(const char *path, struct stat *attributes, struct fuse_file_info *info) {
    struct FuseState *state = fuse_get_context()->private_data;
    (void)info;
    if (strcmp(path, "/") == 0) {
        return fstat(state->backing_fd, attributes) == 0 ? 0 : -errno;
    }
    const char *name = single_component(path);
    if (name == NULL) {
        return -EACCES;
    }
    if (fstatat(state->backing_fd, name, attributes, AT_SYMLINK_NOFOLLOW) != 0) {
        return -errno;
    }
    return S_ISLNK(attributes->st_mode) ? -ELOOP : 0;
}

static int m3_readdir(const char *path, void *buffer, fuse_fill_dir_t fill,
                      off_t offset, struct fuse_file_info *info,
                      enum fuse_readdir_flags flags) {
    struct FuseState *state = fuse_get_context()->private_data;
    (void)flags;
    if (strcmp(path, "/") != 0) {
        return -ENOTDIR;
    }
    if (info == NULL || info->fh == 0) {
        return -EBADF;
    }
    if (offset < 0 || (uintmax_t)offset > LONG_MAX) {
        return -EINVAL;
    }
    struct OpenDirectory *directory = (struct OpenDirectory *)(uintptr_t)info->fh;
    int lock_error = pthread_mutex_lock(&directory->mutex);
    if (lock_error != 0) {
        return -lock_error;
    }
    seekdir(directory->stream, (long)offset);
    unsigned int batch = atomic_fetch_add(&state->readdir_count, 1) + 1;
    size_t entries = 0;
    int error = 0;
    struct dirent *entry;
    for (;;) {
        errno = 0;
        entry = readdir(directory->stream);
        if (entry == NULL) {
            error = errno;
            break;
        }
        long next_offset = telldir(directory->stream);
        if (next_offset < 0) {
            error = errno == 0 ? EIO : errno;
            break;
        }
        if (fill(buffer, entry->d_name, NULL, (off_t)next_offset, 0) != 0) {
            break;
        }
        entries++;
    }
    lock_error = pthread_mutex_unlock(&directory->mutex);
    if (error == 0 && lock_error != 0) {
        error = lock_error;
    }
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_READDIR batch=%u offset=%lld entries=%zu path=%s\n",
            batch, (long long)offset, entries, state->mountpoint);
    return error == 0 ? 0 : -error;
}

static int open_backing_file(struct FuseState *state, const char *path,
                             struct fuse_file_info *info, int create, mode_t mode) {
    const char *name = single_component(path);
    if (name == NULL || strlen(name) > NAME_MAX) {
        return -EACCES;
    }
    struct OpenFile *open_file = calloc(1, sizeof(*open_file));
    if (open_file == NULL) {
        return -ENOMEM;
    }
    int flags = info->flags | O_CLOEXEC | O_NOFOLLOW;
    int fd = create
        ? openat(state->backing_fd, name, flags, mode)
        : openat(state->backing_fd, name, flags);
    if (fd < 0) {
        int error = errno;
        free(open_file);
        return -error;
    }
    open_file->fd = fd;
    memcpy(open_file->name, name, strlen(name) + 1);
    info->fh = (uint64_t)(uintptr_t)open_file;
    info->direct_io = 1;
    info->keep_cache = 0;
    return 0;
}

static struct OpenFile *file_handle(struct fuse_file_info *info) {
    return (struct OpenFile *)(uintptr_t)info->fh;
}

static int m3_open(const char *path, struct fuse_file_info *info) {
    return open_backing_file(fuse_get_context()->private_data, path, info, 0, 0);
}

static int m3_create(const char *path, mode_t mode, struct fuse_file_info *info) {
    return open_backing_file(fuse_get_context()->private_data, path, info, 1, mode);
}

static int m3_opendir(const char *path, struct fuse_file_info *info) {
    struct FuseState *state = fuse_get_context()->private_data;
    if (strcmp(path, "/") != 0 || info == NULL) {
        return -ENOTDIR;
    }
    int fd = openat(state->backing_fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        return -errno;
    }
    DIR *stream = fdopendir(fd);
    if (stream == NULL) {
        int error = errno;
        close(fd);
        return -error;
    }
    struct OpenDirectory *directory = calloc(1, sizeof(*directory));
    if (directory == NULL) {
        closedir(stream);
        return -ENOMEM;
    }
    int lock_error = pthread_mutex_init(&directory->mutex, NULL);
    if (lock_error != 0) {
        closedir(stream);
        free(directory);
        return -lock_error;
    }
    directory->stream = stream;
    info->fh = (uint64_t)(uintptr_t)directory;
    return 0;
}

static int m3_read(const char *path, char *buffer, size_t size, off_t offset,
                   struct fuse_file_info *info) {
    (void)path;
    struct OpenFile *open_file = file_handle(info);
    ssize_t count = pread(open_file->fd, buffer, size, offset);
    return count < 0 ? -errno : (int)count;
}

static int m3_write(const char *path, const char *buffer, size_t size, off_t offset,
                    struct fuse_file_info *info) {
    struct fuse_context *context = fuse_get_context();
    if (context == NULL) {
        return -EIO;
    }
    struct FuseState *state = context->private_data;
    struct OpenFile *open_file = file_handle(info);
    unsigned int request = 0;
    bool first_target = path_matches_marker(state, open_file->name, state->active_file);
    bool second_target = path_matches_marker(state, open_file->name, state->second_active_file);
    unsigned int seen = atomic_load_explicit(&state->write_count, memory_order_relaxed);
    if (seen == 0 && first_target) {
        unsigned int expected = 0;
        if (atomic_compare_exchange_strong_explicit(&state->write_count, &expected, 1,
                                                    memory_order_relaxed, memory_order_relaxed)) {
            request = 1;
        }
    } else if (seen == 1 && second_target) {
        unsigned int expected = 1;
        if (atomic_compare_exchange_strong_explicit(&state->write_count, &expected, 2,
                                                    memory_order_relaxed, memory_order_relaxed)) {
            request = 2;
        }
    }
    if (request != 0) {
        if (context->pid <= 0) {
            return -EIO;
        }
        unsigned long long started_ns = monotonic_ns();
        unsigned long wait_limit_ms = request == 1 ? state->delay_ms : state->max_second_wait_ms;
        emit_started(request, state, open_file, size, offset, wait_limit_ms,
                     context->pid, started_ns);
        int wait_result = request == 1
            ? wait_for_first_deadline(request, state, open_file, size, offset, started_ns)
            : wait_for_shutdown_cancel(request, state, open_file, size, offset, started_ns);
        if (wait_result != 0) {
            return wait_result;
        }
    }
    ssize_t count = pwrite(open_file->fd, buffer, size, offset);
    if (count < 0) {
        return -errno;
    }
    if (request != 0) {
        char target[PATH_MAX];
        int target_length = snprintf(target, sizeof(target), "%s/%s", state->mountpoint, open_file->name);
        if (target_length <= 0 || (size_t)target_length >= sizeof(target)) {
            memcpy(target, "invalid-target", sizeof("invalid-target"));
        }
        dprintf(STDERR_FILENO,
                "RS_FABRIC_M3_FUSE_KERNEL_WRITE_COMPLETED request=%u target=%s bytes=%zd monotonic_ns=%llu\n",
                request, target, count, monotonic_ns());
    }
    (void)path;
    return (int)count;
}

static int m3_release(const char *path, struct fuse_file_info *info) {
    (void)path;
    struct OpenFile *open_file = file_handle(info);
    if (open_file != NULL) {
        close(open_file->fd);
        free(open_file);
    }
    return 0;
}

static int m3_fsync(const char *path, int data_only, struct fuse_file_info *info) {
    (void)path;
    struct OpenFile *open_file = file_handle(info);
    int result = data_only ? fdatasync(open_file->fd) : fsync(open_file->fd);
    return result == 0 ? 0 : -errno;
}

static int m3_fsyncdir(const char *path, int data_only, struct fuse_file_info *info) {
    struct FuseState *state = fuse_get_context()->private_data;
    if (strcmp(path, "/") != 0) {
        return -ENOTDIR;
    }
    int fd = state->backing_fd;
    if (info != NULL) {
        if (info->fh == 0) {
            return -EBADF;
        }
        struct OpenDirectory *directory = (struct OpenDirectory *)(uintptr_t)info->fh;
        fd = dirfd(directory->stream);
        if (fd < 0) {
            return -errno;
        }
    }
    (void)data_only;
    if (fsync(fd) != 0) {
        return -errno;
    }
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_DIRECTORY_FSYNC path=%s datasync=%d monotonic_ns=%llu\n",
            state->mountpoint, data_only, monotonic_ns());
    return 0;
}

static int m3_releasedir(const char *path, struct fuse_file_info *info) {
    (void)path;
    if (info == NULL || info->fh == 0) {
        return -EBADF;
    }
    struct OpenDirectory *directory = (struct OpenDirectory *)(uintptr_t)info->fh;
    info->fh = 0;
    int result = closedir(directory->stream);
    int error = errno;
    int lock_error = pthread_mutex_destroy(&directory->mutex);
    free(directory);
    if (result != 0) {
        return -error;
    }
    return lock_error == 0 ? 0 : -lock_error;
}

static int m3_truncate(const char *path, off_t length, struct fuse_file_info *info) {
    struct FuseState *state = fuse_get_context()->private_data;
    if (info != NULL) {
        struct OpenFile *open_file = file_handle(info);
        return ftruncate(open_file->fd, length) == 0 ? 0 : -errno;
    }
    const char *name = single_component(path);
    if (name == NULL) {
        return -EACCES;
    }
    int fd = openat(state->backing_fd, name, O_WRONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) {
        return -errno;
    }
    int result = ftruncate(fd, length);
    int error = errno;
    close(fd);
    return result == 0 ? 0 : -error;
}

static int m3_unlink(const char *path) {
    struct FuseState *state = fuse_get_context()->private_data;
    const char *name = single_component(path);
    if (name == NULL) {
        return -EACCES;
    }
    return unlinkat(state->backing_fd, name, 0) == 0 ? 0 : -errno;
}

static int m3_rename(const char *old_path, const char *new_path, unsigned int flags) {
    struct FuseState *state = fuse_get_context()->private_data;
    const char *old_name = single_component(old_path);
    const char *new_name = single_component(new_path);
    if (old_name == NULL || new_name == NULL || flags != 0) {
        return -EOPNOTSUPP;
    }
    return renameat(state->backing_fd, old_name, state->backing_fd, new_name) == 0 ? 0 : -errno;
}

static int m3_mkdir(const char *path, mode_t mode) {
    struct FuseState *state = fuse_get_context()->private_data;
    const char *name = single_component(path);
    if (name == NULL) {
        return -EACCES;
    }
    return mkdirat(state->backing_fd, name, mode) == 0 ? 0 : -errno;
}

static int m3_rmdir(const char *path) {
    struct FuseState *state = fuse_get_context()->private_data;
    const char *name = single_component(path);
    if (name == NULL) {
        return -EACCES;
    }
    return unlinkat(state->backing_fd, name, AT_REMOVEDIR) == 0 ? 0 : -errno;
}

static int m3_statfs(const char *path, struct statvfs *statistics) {
    struct FuseState *state = fuse_get_context()->private_data;
    (void)path;
    return fstatvfs(state->backing_fd, statistics) == 0 ? 0 : -errno;
}

static void *m3_init(struct fuse_conn_info *connection, struct fuse_config *config) {
    (void)connection;
    config->kernel_cache = 0;
    config->use_ino = 1;
    return fuse_get_context()->private_data;
}

static const struct fuse_operations operations = {
    .getattr = m3_getattr,
    .readdir = m3_readdir,
    .open = m3_open,
    .create = m3_create,
    .opendir = m3_opendir,
    .read = m3_read,
    .write = m3_write,
    .release = m3_release,
    .fsync = m3_fsync,
    .fsyncdir = m3_fsyncdir,
    .releasedir = m3_releasedir,
    .truncate = m3_truncate,
    .unlink = m3_unlink,
    .rename = m3_rename,
    .mkdir = m3_mkdir,
    .rmdir = m3_rmdir,
    .statfs = m3_statfs,
    .init = m3_init,
};

static bool copy_environment_path(char *destination, size_t capacity, const char *name) {
    const char *value = getenv(name);
    if (value == NULL || (value[0] != '\0' && strlen(value) >= capacity)) {
        fprintf(stderr, "RS_FABRIC_M3_FUSE_INVALID_CONFIG name=%s\n", name);
        return false;
    }
    if (value[0] == '\0') {
        fprintf(stderr, "RS_FABRIC_M3_FUSE_INVALID_CONFIG name=%s reason=empty\n", name);
        return false;
    }
    memcpy(destination, value, strlen(value) + 1);
    return true;
}

static bool parse_delay(unsigned long *value, const char *name, unsigned long minimum,
                        unsigned long maximum) {
    const char *text = getenv(name);
    if (text == NULL || text[0] == '\0') {
        fprintf(stderr, "RS_FABRIC_M3_FUSE_INVALID_CONFIG name=%s reason=empty\n", name);
        return false;
    }
    char *end = NULL;
    errno = 0;
    unsigned long parsed = strtoul(text, &end, 10);
    if (errno != 0 || end == text || *end != '\0' || parsed < minimum || parsed > maximum) {
        fprintf(stderr, "RS_FABRIC_M3_FUSE_INVALID_CONFIG name=%s reason=out-of-range\n", name);
        return false;
    }
    *value = parsed;
    return true;
}

int main(int argc, char **argv) {
    if (argc != 2) {
        fprintf(stderr, "usage: m3-region-fuse-kernel-stall MOUNTPOINT\n");
        return 2;
    }
    struct FuseState state = {.backing_fd = -1};
    if (!copy_environment_path(state.backing_root, sizeof(state.backing_root),
                               "RS_FABRIC_M3_FUSE_BACKING_ROOT")
            || !copy_environment_path(state.mountpoint, sizeof(state.mountpoint),
                                      "RS_FABRIC_M3_FUSE_MOUNTPOINT")
            || !copy_environment_path(state.control_root, sizeof(state.control_root),
                                      "RS_FABRIC_M3_FUSE_CONTROL_ROOT")
            || !copy_environment_path(state.active_file, sizeof(state.active_file),
                                      "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE")
            || !copy_environment_path(state.second_active_file, sizeof(state.second_active_file),
                                      "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_SECOND_ACTIVE_FILE")
            || !parse_delay(&state.delay_ms, "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS", 1, 120000)
            || !parse_delay(&state.max_second_wait_ms, "RS_FABRIC_M3_FUSE_SECOND_WAIT_MS", 30000, 180000)) {
        return 2;
    }
    if (strcmp(argv[1], state.mountpoint) != 0) {
        fprintf(stderr, "RS_FABRIC_M3_FUSE_INVALID_CONFIG name=mountpoint reason=argument_mismatch\n");
        return 2;
    }
    state.backing_fd = open(state.backing_root, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (state.backing_fd < 0) {
        perror("open FUSE backing directory");
        return 2;
    }

    char *fuse_argv[] = {
        argv[0],
        "-f",
        "-o",
        "default_permissions",
        argv[1],
        NULL,
    };
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_MOUNT_START backing=%s mountpoint=%s monotonic_ns=%llu\n",
            state.backing_root, state.mountpoint, monotonic_ns());
    int result = fuse_main(5, fuse_argv, &operations, &state);
    close(state.backing_fd);
    dprintf(STDERR_FILENO,
            "RS_FABRIC_M3_FUSE_MOUNT_STOP result=%d mountpoint=%s monotonic_ns=%llu\n",
            result, state.mountpoint, monotonic_ns());
    return result;
}
