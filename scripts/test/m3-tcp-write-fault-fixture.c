#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <signal.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static int decode_hex(const char *text, unsigned char **bytes, size_t *length) {
    size_t text_length = strlen(text);
    if (text_length == 0 || text_length % 2 != 0) {
        return 0;
    }
    unsigned char *decoded = malloc(text_length / 2);
    if (decoded == NULL) {
        return 0;
    }
    for (size_t index = 0; index < text_length; index += 2) {
        char pair[3] = {text[index], text[index + 1], '\0'};
        char *end = NULL;
        long value = strtol(pair, &end, 16);
        if (end == pair || *end != '\0' || value < 0 || value > 255) {
            free(decoded);
            return 0;
        }
        decoded[index / 2] = (unsigned char)value;
    }
    *bytes = decoded;
    *length = text_length / 2;
    return 1;
}

static int write_all(int fd, const unsigned char *bytes, size_t length) {
    size_t cursor = 0;
    while (cursor < length) {
        ssize_t written = write(fd, bytes + cursor, length - cursor);
        if (written < 0 && errno == EINTR) {
            continue;
        }
        if (written < 0) {
            if (errno == EPIPE) {
                (void)dprintf(STDOUT_FILENO, "M3_TCP_FAULT_FIXTURE_EPIPE partial_sent=%zu\n", cursor);
            } else {
                (void)dprintf(STDOUT_FILENO, "M3_TCP_FAULT_FIXTURE_WRITE_ERROR errno=%d partial_sent=%zu\n",
                        errno, cursor);
            }
            return 0;
        }
        if (written == 0) {
            (void)dprintf(STDOUT_FILENO, "M3_TCP_FAULT_FIXTURE_ZERO_WRITE partial_sent=%zu\n", cursor);
            return 0;
        }
        cursor += (size_t)written;
    }
    (void)dprintf(STDOUT_FILENO, "M3_TCP_FAULT_FIXTURE_COMPLETE bytes=%zu\n", cursor);
    return 1;
}

int main(int argc, char **argv) {
    (void)signal(SIGPIPE, SIG_IGN);
    if (argc != 3) {
        return 2;
    }
    char *port_end = NULL;
    long port = strtol(argv[1], &port_end, 10);
    if (port_end == argv[1] || *port_end != '\0' || port < 1 || port > 65535) {
        return 2;
    }
    unsigned char *payload = NULL;
    size_t payload_length = 0;
    if (!decode_hex(argv[2], &payload, &payload_length)) {
        return 2;
    }

    int listener = socket(AF_INET, SOCK_STREAM, 0);
    if (listener < 0) {
        free(payload);
        return 3;
    }
    int reuse_address = 1;
    (void)setsockopt(listener, SOL_SOCKET, SO_REUSEADDR, &reuse_address, sizeof(reuse_address));
    struct sockaddr_in address = {
        .sin_family = AF_INET,
        .sin_port = htons((uint16_t)port),
        .sin_addr = {.s_addr = htonl(INADDR_LOOPBACK)},
    };
    if (bind(listener, (struct sockaddr *)&address, sizeof(address)) != 0 || listen(listener, 1) != 0) {
        free(payload);
        close(listener);
        return 4;
    }
    (void)dprintf(STDOUT_FILENO, "M3_TCP_FAULT_FIXTURE_READY port=%ld\n", port);
    int client = accept(listener, NULL, NULL);
    if (client < 0) {
        free(payload);
        close(listener);
        return 5;
    }
    int complete = write_all(client, payload, payload_length);
    close(client);
    close(listener);
    free(payload);
    return complete ? 0 : 6;
}
