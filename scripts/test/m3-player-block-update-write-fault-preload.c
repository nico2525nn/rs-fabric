#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <limits.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/uio.h>
#include <unistd.h>

#if !defined(__linux__) || !defined(__x86_64__)
#error "The M3 TCP write-fault shim supports the verified 64-bit x86_64 Linux syscall ABI only."
#endif

_Static_assert(sizeof(void *) == 8, "The M3 TCP write-fault shim requires a 64-bit process ABI.");

#define M3_BLOCK_UPDATE_PACKET_ID 10U
#define M3_MAX_CAPTURE_BYTES (4U * 1024U * 1024U)

enum m3_injection_state {
    M3_INJECTION_IDLE = 0,
    M3_INJECTION_PENDING_EPIPE = 1,
    M3_INJECTION_EPIPE_SENT = 2,
    M3_INJECTION_IN_PROGRESS = 3,
};

enum m3_write_decision {
    M3_WRITE_PASS_THROUGH = 0,
    M3_WRITE_PARTIAL_FRAME = 1,
    M3_WRITE_AFTER_SOCKET_SHUTDOWN = 2,
    M3_WRITE_OBSERVE_FRAME = 3,
};

static int injected_fd = -1;
static int injection_state = M3_INJECTION_IDLE;
static int observation_state = 0;

struct fault_target {
    unsigned int port;
    int32_t x;
    int32_t y;
    int32_t z;
    uint32_t state_id;
};

struct target_frame {
    size_t partial_length;
    size_t frame_offset;
    size_t frame_length;
    char frame_hex[128];
};

static _Thread_local struct fault_target observed_target;
static _Thread_local struct target_frame observed_frame;

static int parse_bounded_integer(const char *name, long minimum, long maximum, long *value) {
    const char *text = getenv(name);
    if (text == NULL || text[0] == '\0') {
        return 0;
    }
    char *end = NULL;
    errno = 0;
    long parsed = strtol(text, &end, 10);
    if (errno != 0 || end == text || *end != '\0' || parsed < minimum || parsed > maximum) {
        return 0;
    }
    *value = parsed;
    return 1;
}

static int read_target(struct fault_target *target) {
    long port;
    long x;
    long y;
    long z;
    long state_id;
    if (!parse_bounded_integer("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_PORT", 1, 65535, &port)
            || !parse_bounded_integer("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_X", -33554432, 33554431, &x)
            || !parse_bounded_integer("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_Y", -2048, 2047, &y)
            || !parse_bounded_integer("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_Z", -33554432, 33554431, &z)
            || !parse_bounded_integer("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT_STATE_ID", 0, 1048575, &state_id)) {
        return 0;
    }
    target->port = (unsigned int)port;
    target->x = (int32_t)x;
    target->y = (int32_t)y;
    target->z = (int32_t)z;
    target->state_id = (uint32_t)state_id;
    return 1;
}

static unsigned int local_port(int fd) {
    struct sockaddr_storage address;
    socklen_t address_length = sizeof(address);
    if (syscall(SYS_getsockname, fd, &address, &address_length) != 0) {
        return 0;
    }
    if (address.ss_family == AF_INET && address_length >= sizeof(struct sockaddr_in)) {
        return ntohs(((struct sockaddr_in *)&address)->sin_port);
    }
    if (address.ss_family == AF_INET6 && address_length >= sizeof(struct sockaddr_in6)) {
        return ntohs(((struct sockaddr_in6 *)&address)->sin6_port);
    }
    return 0;
}

static int read_varint(const unsigned char *bytes, size_t available, uint32_t *value, size_t *length) {
    uint32_t result = 0;
    for (size_t index = 0; index < 5 && index < available; index++) {
        unsigned char byte = bytes[index];
        if (index == 4 && (byte & 0xf0U) != 0) {
            return 0;
        }
        result |= (uint32_t)(byte & 0x7fU) << (index * 7U);
        if ((byte & 0x80U) == 0) {
            *value = result;
            *length = index + 1;
            return 1;
        }
    }
    return 0;
}

static uint64_t packed_position(int32_t x, int32_t y, int32_t z) {
    return (((uint64_t)(int64_t)x & 0x3ffffffULL) << 38U)
            | (((uint64_t)(int64_t)z & 0x3ffffffULL) << 12U)
            | ((uint64_t)(int64_t)y & 0xfffULL);
}

/* Locate an uncompressed Protocol 763 clientbound Block Update in this write. */
static int find_target_update(
        const unsigned char *bytes,
        size_t length,
        const struct fault_target *target,
        struct target_frame *found) {
    size_t cursor = 0;
    uint64_t expected_position = packed_position(target->x, target->y, target->z);
    while (cursor < length) {
        uint32_t frame_length;
        size_t frame_prefix_length;
        if (!read_varint(bytes + cursor, length - cursor, &frame_length, &frame_prefix_length)
                || frame_length == 0) {
            return 0;
        }
        size_t frame_start = cursor + frame_prefix_length;
        if ((size_t)frame_length > length - frame_start) {
            return 0;
        }
        size_t frame_end = frame_start + (size_t)frame_length;
        uint32_t packet_id;
        size_t packet_id_length;
        if (!read_varint(bytes + frame_start, frame_end - frame_start, &packet_id, &packet_id_length)) {
            return 0;
        }
        if (packet_id == M3_BLOCK_UPDATE_PACKET_ID
                && frame_end - frame_start >= packet_id_length + sizeof(uint64_t) + 1U) {
            const unsigned char *position_bytes = bytes + frame_start + packet_id_length;
            uint64_t position = 0;
            for (size_t index = 0; index < sizeof(position); index++) {
                position = (position << 8U) | position_bytes[index];
            }
            uint32_t state_id;
            size_t state_length;
            size_t state_offset = packet_id_length + sizeof(position);
            if (position == expected_position
                    && read_varint(bytes + frame_start + state_offset,
                            frame_end - frame_start - state_offset, &state_id, &state_length)
                    && state_id == target->state_id
                    && frame_start + state_offset + state_length == frame_end) {
                found->partial_length = frame_start + packet_id_length;
                found->frame_offset = cursor;
                found->frame_length = frame_end - cursor;
                if (found->frame_length * 2U + 1U > sizeof(found->frame_hex)) {
                    return 0;
                }
                static const char hex[] = "0123456789abcdef";
                for (size_t index = 0; index < found->frame_length; index++) {
                    unsigned char byte = bytes[cursor + index];
                    found->frame_hex[index * 2U] = hex[byte >> 4U];
                    found->frame_hex[index * 2U + 1U] = hex[byte & 0x0fU];
                }
                found->frame_hex[found->frame_length * 2U] = '\0';
                return 1;
            }
        }
        cursor = frame_end;
    }
    return 0;
}

static int observation_mode_enabled(void) {
    const char *mode = getenv("RS_FABRIC_M3_TEST_TCP_WRITE_OBSERVE");
    return mode != NULL && strcmp(mode, "once") == 0;
}

static int fault_mode_enabled(void) {
    const char *mode = getenv("RS_FABRIC_M3_TEST_TCP_WRITE_FAULT");
    return mode != NULL && strcmp(mode, "once") == 0;
}

static void write_marker(const char *kind, int fd, unsigned int port, size_t expected, ssize_t actual) {
    char marker[256];
    struct fault_target target = {0};
    (void)read_target(&target);
    int length = snprintf(marker, sizeof(marker),
            "RS_FABRIC_M3_TCP_WRITE_FAULT_%s source=LD_PRELOAD fd=%d local_port=%u "
            "position=%d,%d,%d state_id=%u partial_bytes=%zu actual_bytes=%zd packet_id=%u\n",
            kind, fd, port, target.x, target.y, target.z, target.state_id,
            expected, actual, M3_BLOCK_UPDATE_PACKET_ID);
    if (length > 0) {
        size_t bounded = (size_t)length < sizeof(marker) ? (size_t)length : sizeof(marker) - 1U;
        (void)syscall(SYS_write, STDERR_FILENO, marker, bounded);
    }
}

static void write_observation_marker(
        int fd,
        unsigned int port,
        const struct fault_target *target,
        const struct target_frame *frame,
        ssize_t actual) {
    char marker[768];
    int frame_fully_written = actual >= 0
            && (size_t)actual >= frame->frame_offset + frame->frame_length;
    int length = snprintf(marker, sizeof(marker),
            "RS_FABRIC_M3_TCP_WRITE_OBSERVED source=LD_PRELOAD fd=%d local_port=%u "
            "position=%d,%d,%d state_id=%u packet_id=%u frame_offset=%zu frame_bytes=%zu "
            "actual_bytes=%zd frame_fully_written=%s frame_hex=%s\n",
            fd, port, target->x, target->y, target->z, target->state_id, M3_BLOCK_UPDATE_PACKET_ID,
            frame->frame_offset, frame->frame_length, actual,
            frame_fully_written ? "true" : "false", frame->frame_hex);
    if (length > 0) {
        size_t bounded = (size_t)length < sizeof(marker) ? (size_t)length : sizeof(marker) - 1U;
        (void)syscall(SYS_write, STDERR_FILENO, marker, bounded);
    }
}

static void record_observed_write(int fd, ssize_t actual) {
    int write_error = errno;
    write_observation_marker(fd, local_port(fd), &observed_target, &observed_frame, actual);
    errno = write_error;
}

static void shutdown_after_partial_write(int fd, size_t partial_length) {
    int shutdown_result = (int)syscall(SYS_shutdown, fd, SHUT_RDWR);
    write_marker("SHUTDOWN", fd, local_port(fd), partial_length, shutdown_result);
}

/* Returns a decision to emit the exact partial frame, observe the kernel's EPIPE, or pass through. */
static int inspect_write(int fd, const unsigned char *bytes, size_t length, size_t *partial_length) {
    int state = __atomic_load_n(&injection_state, __ATOMIC_ACQUIRE);
    if (state == M3_INJECTION_PENDING_EPIPE
            && fd == __atomic_load_n(&injected_fd, __ATOMIC_ACQUIRE)) {
        if (__sync_bool_compare_and_swap(
                    &injection_state, M3_INJECTION_PENDING_EPIPE, M3_INJECTION_EPIPE_SENT)) {
            return M3_WRITE_AFTER_SOCKET_SHUTDOWN;
        }
    }
    if (state != M3_INJECTION_IDLE) {
        return 0;
    }
    struct fault_target target;
    struct target_frame frame = {0};
    if (!read_target(&target) || local_port(fd) != target.port
            || !find_target_update(bytes, length, &target, &frame)) {
        return 0;
    }
    if (observation_mode_enabled()) {
        if (!__sync_bool_compare_and_swap(&observation_state, 0, 1)) {
            return 0;
        }
        observed_target = target;
        observed_frame = frame;
        return M3_WRITE_OBSERVE_FRAME;
    }
    if (!fault_mode_enabled()) {
        return 0;
    }
    *partial_length = frame.partial_length;
    if (!__sync_bool_compare_and_swap(
                &injection_state, M3_INJECTION_IDLE, M3_INJECTION_IN_PROGRESS)) {
        return 0;
    }
    __atomic_store_n(&injected_fd, fd, __ATOMIC_RELEASE);
    __atomic_store_n(&injection_state, M3_INJECTION_PENDING_EPIPE, __ATOMIC_RELEASE);
    return M3_WRITE_PARTIAL_FRAME;
}

static ssize_t record_closed_socket_write(int fd, ssize_t result) {
    int write_error = errno;
    const char *kind = result < 0 && write_error == EPIPE ? "KERNEL_EPIPE" : "FAILURE";
    write_marker(kind, fd, local_port(fd), 0, result);
    errno = write_error;
    return result;
}

ssize_t write(int fd, const void *buffer, size_t count) {
    if (buffer == NULL && count != 0) {
        return (ssize_t)syscall(SYS_write, fd, buffer, count);
    }
    size_t partial_length = 0;
    int decision = inspect_write(fd, buffer, count, &partial_length);
    if (decision == M3_WRITE_AFTER_SOCKET_SHUTDOWN) {
        return record_closed_socket_write(fd, (ssize_t)syscall(SYS_write, fd, buffer, count));
    }
    if (decision == M3_WRITE_OBSERVE_FRAME) {
        ssize_t written = (ssize_t)syscall(SYS_write, fd, buffer, count);
        record_observed_write(fd, written);
        return written;
    }
    if (decision == M3_WRITE_PARTIAL_FRAME) {
        ssize_t written = (ssize_t)syscall(SYS_write, fd, buffer, partial_length);
        write_marker("PARTIAL", fd, local_port(fd), partial_length, written);
        shutdown_after_partial_write(fd, partial_length);
        return written;
    }
    return (ssize_t)syscall(SYS_write, fd, buffer, count);
}

ssize_t send(int fd, const void *buffer, size_t length, int flags) {
    if (buffer == NULL && length != 0) {
        return (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags, NULL, 0);
    }
    size_t partial_length = 0;
    int decision = inspect_write(fd, buffer, length, &partial_length);
    if (decision == M3_WRITE_AFTER_SOCKET_SHUTDOWN) {
        return record_closed_socket_write(fd,
                (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags, NULL, 0));
    }
    if (decision == M3_WRITE_OBSERVE_FRAME) {
        ssize_t sent = (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags, NULL, 0);
        record_observed_write(fd, sent);
        return sent;
    }
    if (decision == M3_WRITE_PARTIAL_FRAME) {
        ssize_t written = (ssize_t)syscall(SYS_sendto, fd, buffer, partial_length, flags, NULL, 0);
        write_marker("PARTIAL", fd, local_port(fd), partial_length, written);
        shutdown_after_partial_write(fd, partial_length);
        return written;
    }
    return (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags, NULL, 0);
}

ssize_t sendto(int fd, const void *buffer, size_t length, int flags,
        const struct sockaddr *destination, socklen_t destination_length) {
    if (buffer == NULL && length != 0) {
        return (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags,
                destination, destination_length);
    }
    size_t partial_length = 0;
    int decision = inspect_write(fd, buffer, length, &partial_length);
    if (decision == M3_WRITE_AFTER_SOCKET_SHUTDOWN) {
        return record_closed_socket_write(fd,
                (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags,
                        destination, destination_length));
    }
    if (decision == M3_WRITE_OBSERVE_FRAME) {
        ssize_t sent = (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags,
                destination, destination_length);
        record_observed_write(fd, sent);
        return sent;
    }
    if (decision == M3_WRITE_PARTIAL_FRAME) {
        ssize_t written = (ssize_t)syscall(SYS_sendto, fd, buffer, partial_length, flags,
                destination, destination_length);
        write_marker("PARTIAL", fd, local_port(fd), partial_length, written);
        shutdown_after_partial_write(fd, partial_length);
        return written;
    }
    return (ssize_t)syscall(SYS_sendto, fd, buffer, length, flags, destination, destination_length);
}

ssize_t writev(int fd, const struct iovec *vectors, int vector_count) {
    if (vectors == NULL || vector_count <= 0 || vector_count > IOV_MAX) {
        return (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
    }
    size_t total = 0;
    for (int index = 0; index < vector_count; index++) {
        if ((vectors[index].iov_base == NULL && vectors[index].iov_len != 0)
                || vectors[index].iov_len > M3_MAX_CAPTURE_BYTES - total) {
            return (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
        }
        total += vectors[index].iov_len;
    }
    unsigned char *flattened = malloc(total == 0 ? 1 : total);
    struct iovec *partial_vectors = malloc((size_t)vector_count * sizeof(*partial_vectors));
    if (flattened == NULL || partial_vectors == NULL) {
        free(flattened);
        free(partial_vectors);
        return (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
    }
    size_t cursor = 0;
    for (int index = 0; index < vector_count; index++) {
        if (vectors[index].iov_len != 0) {
            memcpy(flattened + cursor, vectors[index].iov_base, vectors[index].iov_len);
        }
        cursor += vectors[index].iov_len;
    }
    size_t partial_length = 0;
    int decision = inspect_write(fd, flattened, total, &partial_length);
    free(flattened);
    if (decision == M3_WRITE_AFTER_SOCKET_SHUTDOWN) {
        ssize_t result = (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
        free(partial_vectors);
        return record_closed_socket_write(fd, result);
    }
    if (decision == M3_WRITE_OBSERVE_FRAME) {
        ssize_t written = (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
        record_observed_write(fd, written);
        free(partial_vectors);
        return written;
    }
    if (decision == M3_WRITE_PASS_THROUGH) {
        free(partial_vectors);
        return (ssize_t)syscall(SYS_writev, fd, vectors, vector_count);
    }
    size_t remaining = partial_length;
    int partial_count = 0;
    for (int index = 0; index < vector_count && remaining > 0; index++) {
        size_t bounded = vectors[index].iov_len < remaining ? vectors[index].iov_len : remaining;
        partial_vectors[partial_count].iov_base = vectors[index].iov_base;
        partial_vectors[partial_count].iov_len = bounded;
        partial_count++;
        remaining -= bounded;
    }
    ssize_t written = (ssize_t)syscall(SYS_writev, fd, partial_vectors, partial_count);
    write_marker("PARTIAL", fd, local_port(fd), partial_length, written);
    shutdown_after_partial_write(fd, partial_length);
    free(partial_vectors);
    return written;
}
