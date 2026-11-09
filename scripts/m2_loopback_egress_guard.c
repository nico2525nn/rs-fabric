#define _GNU_SOURCE

#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <netinet/in.h>
#include <netdb.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

static pthread_once_t symbol_load_once = PTHREAD_ONCE_INIT;
static int (*next_connect)(int, const struct sockaddr *, socklen_t);
static int (*next_bind)(int, const struct sockaddr *, socklen_t);
static int (*next_listen)(int, int);
static int (*next_getsockname)(int, struct sockaddr *, socklen_t *);
static int (*next_socket)(int, int, int);
static int (*next_getaddrinfo)(const char *, const char *, const struct addrinfo *, struct addrinfo **);
static ssize_t (*next_sendto)(int, const void *, size_t, int, const struct sockaddr *, socklen_t);
static ssize_t (*next_sendmsg)(int, const struct msghdr *, int);
static int (*next_sendmmsg)(int, struct mmsghdr *, unsigned int, int);

static void load_symbols(void) {
    next_connect = dlsym(RTLD_NEXT, "connect");
    next_bind = dlsym(RTLD_NEXT, "bind");
    next_listen = dlsym(RTLD_NEXT, "listen");
    next_getsockname = dlsym(RTLD_NEXT, "getsockname");
    next_socket = dlsym(RTLD_NEXT, "socket");
    next_getaddrinfo = dlsym(RTLD_NEXT, "getaddrinfo");
    next_sendto = dlsym(RTLD_NEXT, "sendto");
    next_sendmsg = dlsym(RTLD_NEXT, "sendmsg");
    next_sendmmsg = dlsym(RTLD_NEXT, "sendmmsg");
}

__attribute__((constructor)) static void initialize_guard(void) {
    pthread_once(&symbol_load_once, load_symbols);
    char active[128];
    int bytes = snprintf(
        active,
        sizeof(active),
        "M2_LOOPBACK_EGRESS_GUARD_ACTIVE pid=%ld version=1\n",
        (long)getpid()
    );
    if (bytes <= 0 || (size_t)bytes >= sizeof(active)) {
        return;
    }
    ssize_t written = write(STDERR_FILENO, active, (size_t)bytes);
    if (written != (ssize_t)bytes) {
        return;
    }
}

static void record_block(const char *operation, int family, const struct sockaddr *address, socklen_t length) {
    char ip[INET6_ADDRSTRLEN] = "unknown";
    unsigned int port = 0;
    int reason_dns = 0;

    if (address != NULL && family == AF_INET && length >= sizeof(struct sockaddr_in)) {
        const struct sockaddr_in *ipv4 = (const struct sockaddr_in *)address;
        inet_ntop(AF_INET, &ipv4->sin_addr, ip, sizeof(ip));
        port = ntohs(ipv4->sin_port);
        reason_dns = port == 53;
    } else if (address != NULL && family == AF_INET6 && length >= sizeof(struct sockaddr_in6)) {
        const struct sockaddr_in6 *ipv6 = (const struct sockaddr_in6 *)address;
        inet_ntop(AF_INET6, &ipv6->sin6_addr, ip, sizeof(ip));
        port = ntohs(ipv6->sin6_port);
        reason_dns = port == 53;
    }

    char line[320];
    int bytes = snprintf(
        line,
        sizeof(line),
        "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=%ld operation=%s family=%d "
        "destination=%s port=%u reason=%s\n",
        (long)getpid(),
        operation,
        family,
        ip,
        port,
        reason_dns ? "dns-disabled" : "non-loopback"
    );
    if (bytes > 0) {
        size_t count = (size_t)bytes < sizeof(line) ? (size_t)bytes : sizeof(line) - 1;
        ssize_t written = write(STDERR_FILENO, line, count);
        if (written < 0) {
            return;
        }
    }
}

static void record_resolution_block(void) {
    char event[192];
    int bytes = snprintf(
        event,
        sizeof(event),
        "M2_LOOPBACK_EGRESS_GUARD_BLOCKED pid=%ld operation=resolve family=0 "
        "destination=hostname port=0 "
        "reason=dns-disabled\n",
        (long)getpid()
    );
    if (bytes <= 0 || (size_t)bytes >= sizeof(event)) {
        return;
    }
    ssize_t written = write(STDERR_FILENO, event, (size_t)bytes);
    if (written < 0) {
        return;
    }
}

static int is_numeric_host(const char *node) {
    if (node == NULL || node[0] == '\0') {
        return 1;
    }
    struct in_addr ipv4;
    if (inet_pton(AF_INET, node, &ipv4) == 1) {
        return 1;
    }
    struct in6_addr ipv6;
    return inet_pton(AF_INET6, node, &ipv6) == 1;
}

int getaddrinfo(const char *node, const char *service,
                const struct addrinfo *hints, struct addrinfo **result) {
    pthread_once(&symbol_load_once, load_symbols);
    if (!is_numeric_host(node)) {
        record_resolution_block();
        return EAI_NONAME;
    }
    if (next_getaddrinfo == NULL) {
        return EAI_FAIL;
    }
    struct addrinfo numeric_hints;
    if (hints == NULL) {
        memset(&numeric_hints, 0, sizeof(numeric_hints));
    } else {
        numeric_hints = *hints;
    }
    numeric_hints.ai_flags |= AI_NUMERICHOST;
    return next_getaddrinfo(node, service, &numeric_hints, result);
}

static int address_is_allowed(const struct sockaddr *address, socklen_t length, const char *operation) {
    if (address == NULL) {
        return 1;
    }

    if (address->sa_family == AF_INET) {
        if (length < sizeof(struct sockaddr_in)) {
            errno = EINVAL;
            return 0;
        }
        const struct sockaddr_in *ipv4 = (const struct sockaddr_in *)address;
        unsigned int port = ntohs(ipv4->sin_port);
        unsigned int host = ntohl(ipv4->sin_addr.s_addr);
        if (port == 53 || (host & 0xff000000U) != 0x7f000000U) {
            record_block(operation, AF_INET, address, length);
            errno = EACCES;
            return 0;
        }
        return 1;
    }

    if (address->sa_family == AF_INET6) {
        if (length < sizeof(struct sockaddr_in6)) {
            errno = EINVAL;
            return 0;
        }
        const struct sockaddr_in6 *ipv6 = (const struct sockaddr_in6 *)address;
        unsigned int port = ntohs(ipv6->sin6_port);
        int loopback = IN6_IS_ADDR_LOOPBACK(&ipv6->sin6_addr);
        if (IN6_IS_ADDR_V4MAPPED(&ipv6->sin6_addr)) {
            const unsigned char *mapped = &ipv6->sin6_addr.s6_addr[12];
            loopback = mapped[0] == 127;
        }
        if (port == 53 || !loopback) {
            record_block(operation, AF_INET6, address, length);
            errno = EACCES;
            return 0;
        }
        return 1;
    }

    return 1;
}

int socket(int domain, int type, int protocol) {
    pthread_once(&symbol_load_once, load_symbols);
    if ((domain != AF_UNIX && domain != AF_INET && domain != AF_INET6) ||
        ((domain == AF_INET || domain == AF_INET6) && (type & SOCK_RAW) == SOCK_RAW)) {
        record_block("socket", domain, NULL, 0);
        errno = EACCES;
        return -1;
    }
    if (next_socket == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_socket(domain, type, protocol);
}

int connect(int descriptor, const struct sockaddr *address, socklen_t length) {
    pthread_once(&symbol_load_once, load_symbols);
    if (!address_is_allowed(address, length, "connect")) {
        return -1;
    }
    if (next_connect == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_connect(descriptor, address, length);
}

int bind(int descriptor, const struct sockaddr *address, socklen_t length) {
    pthread_once(&symbol_load_once, load_symbols);
    if (address != NULL && address->sa_family != AF_UNIX &&
        !address_is_allowed(address, length, "bind")) {
        return -1;
    }
    if (address != NULL && address->sa_family != AF_UNIX &&
        address->sa_family != AF_INET && address->sa_family != AF_INET6) {
        record_block("bind", address->sa_family, address, length);
        errno = EACCES;
        return -1;
    }
    if (next_bind == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_bind(descriptor, address, length);
}

int listen(int descriptor, int backlog) {
    pthread_once(&symbol_load_once, load_symbols);
    struct sockaddr_storage address;
    socklen_t length = sizeof(address);
    if (next_getsockname == NULL || next_getsockname(descriptor, (struct sockaddr *)&address, &length) != 0) {
        errno = EACCES;
        return -1;
    }
    if (address.ss_family != AF_UNIX &&
        !address_is_allowed((const struct sockaddr *)&address, length, "listen")) {
        return -1;
    }
    if (address.ss_family != AF_UNIX &&
        address.ss_family != AF_INET && address.ss_family != AF_INET6) {
        record_block("listen", address.ss_family, (const struct sockaddr *)&address, length);
        errno = EACCES;
        return -1;
    }
    if (next_listen == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_listen(descriptor, backlog);
}

ssize_t sendto(int descriptor, const void *buffer, size_t length, int flags,
               const struct sockaddr *destination, socklen_t destination_length) {
    pthread_once(&symbol_load_once, load_symbols);
    if (!address_is_allowed(destination, destination_length, "sendto")) {
        return -1;
    }
    if (next_sendto == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_sendto(descriptor, buffer, length, flags, destination, destination_length);
}

ssize_t sendmsg(int descriptor, const struct msghdr *message, int flags) {
    pthread_once(&symbol_load_once, load_symbols);
    if (message != NULL && !address_is_allowed(
            (const struct sockaddr *)message->msg_name,
            (socklen_t)message->msg_namelen,
            "sendmsg")) {
        return -1;
    }
    if (next_sendmsg == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_sendmsg(descriptor, message, flags);
}

int sendmmsg(int descriptor, struct mmsghdr *messages, unsigned int count, int flags) {
    pthread_once(&symbol_load_once, load_symbols);
    if (messages != NULL) {
        for (unsigned int index = 0; index < count; index++) {
            struct msghdr *message = &messages[index].msg_hdr;
            if (message->msg_name != NULL && !address_is_allowed(
                    (const struct sockaddr *)message->msg_name,
                    (socklen_t)message->msg_namelen,
                    "sendmmsg")) {
                return -1;
            }
        }
    }
    if (next_sendmmsg == NULL) {
        errno = ENOSYS;
        return -1;
    }
    return next_sendmmsg(descriptor, messages, count, flags);
}
