#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L

#include <jni.h>
#include <jvmti.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

static jvmtiEnv *agent_jvmti;
static int readiness_descriptor = -1;
static int config_descriptor = -1;
static int hook_record_sent;
static int redirect_record_sent;
static int properties_record_sent;
static int bind_record_sent;
static int server_ready_record_sent;
static int startup_stop_record_sent;
static jclass trusted_phase8_server_readiness_bridge;
static jobject trusted_knot_class_loader;
static char expected_properties_digest[65];

static int require_authenticated_readiness_caller(
        JNIEnv *environment,
        jclass owner,
        const char *native_method,
        const char *native_descriptor,
        const char *wrapper_method,
        const char *wrapper_descriptor);

static jint fail_agent_load(const char *reason, int error_number) {
    if (error_number == 0) {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=%s\n", reason);
    } else {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=%s errno=%d\n",
                reason, error_number);
    }
    return JNI_ERR;
}

static int parse_descriptor(const char *value, int *descriptor) {
    if (value == NULL || value[0] == '\0') {
        return -1;
    }
    for (const unsigned char *character = (const unsigned char *)value;
         *character != '\0'; character++) {
        if (*character < '0' || *character > '9') {
            return -1;
        }
    }
    errno = 0;
    char *end = NULL;
    unsigned long parsed = strtoul(value, &end, 10);
    if (errno != 0 || end == value || *end != '\0' || parsed < 3 || parsed > INT_MAX) {
        return -1;
    }
    *descriptor = (int)parsed;
    return 0;
}

static int is_lowercase_sha256(const char *value) {
    if (value == NULL || strlen(value) != 64) {
        return 0;
    }
    for (size_t index = 0; index < 64; index++) {
        unsigned char character = (unsigned char)value[index];
        if (!((character >= '0' && character <= '9') || (character >= 'a' && character <= 'f'))) {
            return 0;
        }
    }
    return 1;
}

static int readiness_property_matches(JNIEnv *environment, jstring value, const char *expected) {
    if (value == NULL || expected == NULL) {
        return 0;
    }
    jsize length = (*environment)->GetStringUTFLength(environment, value);
    if (length != 64) {
        return 0;
    }
    const char *actual = (*environment)->GetStringUTFChars(environment, value, NULL);
    if (actual == NULL) {
        return 0;
    }
    int matches = memcmp(actual, expected, 64) == 0;
    (*environment)->ReleaseStringUTFChars(environment, value, actual);
    return matches;
}

static int set_close_on_exec(int descriptor, const char *label) {
    int descriptor_flags = fcntl(descriptor, F_GETFD);
    if (descriptor_flags == -1) {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=cannot read %s flags errno=%d\n",
                label, errno);
        return -1;
    }
    if ((descriptor_flags & FD_CLOEXEC) == 0
            && fcntl(descriptor, F_SETFD, descriptor_flags | FD_CLOEXEC) == -1) {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=cannot set %s flags errno=%d\n",
                label, errno);
        return -1;
    }
    descriptor_flags = fcntl(descriptor, F_GETFD);
    if (descriptor_flags == -1 || (descriptor_flags & FD_CLOEXEC) == 0) {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=%s close-on-exec was not retained errno=%d\n",
                label, errno);
        return -1;
    }
    return 0;
}

static void throw_io_failure(JNIEnv *environment, const char *message) {
    jclass exception_class = (*environment)->FindClass(environment, "java/lang/IllegalStateException");
    if (exception_class != NULL) {
        (*environment)->ThrowNew(environment, exception_class, message);
    }
}

static void write_readiness_record(JNIEnv *environment, char record, int *already_sent) {
    if (__atomic_exchange_n(already_sent, 1, __ATOMIC_SEQ_CST) != 0) {
        return;
    }
    ssize_t written;
    do {
        written = write(readiness_descriptor, &record, 1);
    } while (written == -1 && errno == EINTR);
    if (written != 1) {
        *already_sent = 0;
        throw_io_failure(environment, "cannot report world authority readiness to the supervisor");
    }
}

static void write_server_properties_record(
        JNIEnv *environment, jstring loaded_properties_digest, jstring raw_sha256) {
    int expected = 0;
    if (!__atomic_compare_exchange_n(
                &properties_record_sent, &expected, 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        throw_io_failure(environment, "Minecraft server.properties readiness receipt was duplicated");
        return;
    }
    if (loaded_properties_digest == NULL
            || raw_sha256 == NULL
            || (*environment)->GetStringUTFLength(environment, loaded_properties_digest) != 64
            || (*environment)->GetStringUTFLength(environment, raw_sha256) != 64) {
        __atomic_store_n(&properties_record_sent, 0, __ATOMIC_RELEASE);
        throw_io_failure(environment, "Minecraft server.properties readiness digest has an invalid length");
        return;
    }
    const char *loaded = (*environment)->GetStringUTFChars(environment, loaded_properties_digest, NULL);
    const char *raw = (*environment)->GetStringUTFChars(environment, raw_sha256, NULL);
    if (loaded == NULL || raw == NULL) {
        if (loaded != NULL) {
            (*environment)->ReleaseStringUTFChars(environment, loaded_properties_digest, loaded);
        }
        if (raw != NULL) {
            (*environment)->ReleaseStringUTFChars(environment, raw_sha256, raw);
        }
        __atomic_store_n(&properties_record_sent, 0, __ATOMIC_RELEASE);
        return;
    }

    char frame[129];
    frame[0] = 'C';
    for (size_t index = 0; index < 64; index++) {
        unsigned char loaded_character = (unsigned char)loaded[index];
        unsigned char raw_character = (unsigned char)raw[index];
        int loaded_hex = (loaded_character >= '0' && loaded_character <= '9')
                || (loaded_character >= 'a' && loaded_character <= 'f');
        int raw_hex = (raw_character >= '0' && raw_character <= '9')
                || (raw_character >= 'a' && raw_character <= 'f');
        if (!loaded_hex || !raw_hex) {
            (*environment)->ReleaseStringUTFChars(environment, raw_sha256, raw);
            (*environment)->ReleaseStringUTFChars(environment, loaded_properties_digest, loaded);
            __atomic_store_n(&properties_record_sent, 0, __ATOMIC_RELEASE);
            throw_io_failure(environment, "Minecraft server.properties readiness digest is not lowercase SHA-256");
            return;
        }
        frame[index + 1] = (char)loaded_character;
        frame[index + 65] = (char)raw_character;
    }
    (*environment)->ReleaseStringUTFChars(environment, raw_sha256, raw);
    (*environment)->ReleaseStringUTFChars(environment, loaded_properties_digest, loaded);

    ssize_t written;
    do {
        written = write(readiness_descriptor, frame, sizeof(frame));
    } while (written == -1 && errno == EINTR);
    if (written != (ssize_t)sizeof(frame)) {
        __atomic_store_n(&properties_record_sent, 0, __ATOMIC_RELEASE);
        throw_io_failure(environment, "cannot report loaded server.properties to the supervisor");
        return;
    }
    __atomic_store_n(&properties_record_sent, 2, __ATOMIC_RELEASE);
}

static int java_object_has_class_name(JNIEnv *environment, jobject value, const char *expected_name) {
    if (value == NULL) {
        return 0;
    }
    jclass value_class = (*environment)->GetObjectClass(environment, value);
    jclass class_class = (*environment)->FindClass(environment, "java/lang/Class");
    if (value_class == NULL || class_class == NULL) {
        if (value_class != NULL) {
            (*environment)->DeleteLocalRef(environment, value_class);
        }
        if (class_class != NULL) {
            (*environment)->DeleteLocalRef(environment, class_class);
        }
        return 0;
    }
    jmethodID get_name = (*environment)->GetMethodID(
            environment, class_class, "getName", "()Ljava/lang/String;");
    jstring actual_name = get_name == NULL
            ? NULL
            : (jstring)(*environment)->CallObjectMethod(environment, value_class, get_name);
    int matches = 0;
    if (actual_name != NULL && !(*environment)->ExceptionCheck(environment)) {
        const char *actual = (*environment)->GetStringUTFChars(environment, actual_name, NULL);
        if (actual != NULL) {
            matches = strcmp(actual, expected_name) == 0;
            (*environment)->ReleaseStringUTFChars(environment, actual_name, actual);
        }
    }
    if (actual_name != NULL) {
        (*environment)->DeleteLocalRef(environment, actual_name);
    }
    (*environment)->DeleteLocalRef(environment, class_class);
    (*environment)->DeleteLocalRef(environment, value_class);
    return matches;
}

static int netty_server_channel_descriptor(JNIEnv *environment, jobject channel) {
    jclass channel_class = (*environment)->GetObjectClass(environment, channel);
    if (channel_class == NULL) {
        return -1;
    }
    int descriptor = -1;
    if (java_object_has_class_name(
                environment, channel, "io.netty.channel.socket.nio.NioServerSocketChannel")) {
        jfieldID java_channel_field = (*environment)->GetFieldID(
                environment,
                channel_class,
                "ch",
                "Ljava/nio/channels/SelectableChannel;");
        jobject java_channel = java_channel_field == NULL
                ? NULL
                : (*environment)->GetObjectField(environment, channel, java_channel_field);
        if (java_channel != NULL
                && java_object_has_class_name(environment, java_channel, "sun.nio.ch.ServerSocketChannelImpl")) {
            jclass java_channel_class = (*environment)->GetObjectClass(environment, java_channel);
            jfieldID descriptor_field = java_channel_class == NULL
                    ? NULL
                    : (*environment)->GetFieldID(environment, java_channel_class, "fdVal", "I");
            jfieldID file_descriptor_field = java_channel_class == NULL
                    ? NULL
                    : (*environment)->GetFieldID(
                            environment, java_channel_class, "fd", "Ljava/io/FileDescriptor;");
            jobject file_descriptor = file_descriptor_field == NULL
                    ? NULL
                    : (*environment)->GetObjectField(environment, java_channel, file_descriptor_field);
            jclass file_descriptor_class = file_descriptor == NULL
                    ? NULL
                    : (*environment)->GetObjectClass(environment, file_descriptor);
            jfieldID file_descriptor_value_field = file_descriptor_class == NULL
                    ? NULL
                    : (*environment)->GetFieldID(environment, file_descriptor_class, "fd", "I");
            if (descriptor_field != NULL
                    && file_descriptor_value_field != NULL
                    && file_descriptor != NULL) {
                jint channel_descriptor = (*environment)->GetIntField(
                        environment, java_channel, descriptor_field);
                jint file_descriptor_value = (*environment)->GetIntField(
                        environment, file_descriptor, file_descriptor_value_field);
                if (channel_descriptor >= 0 && channel_descriptor == file_descriptor_value) {
                    descriptor = channel_descriptor;
                }
            }
            if (file_descriptor_class != NULL) {
                (*environment)->DeleteLocalRef(environment, file_descriptor_class);
            }
            if (file_descriptor != NULL) {
                (*environment)->DeleteLocalRef(environment, file_descriptor);
            }
            if (java_channel_class != NULL) {
                (*environment)->DeleteLocalRef(environment, java_channel_class);
            }
        }
        if (java_channel != NULL) {
            (*environment)->DeleteLocalRef(environment, java_channel);
        }
    } else if (java_object_has_class_name(
                       environment, channel, "io.netty.channel.epoll.EpollServerSocketChannel")) {
        jfieldID socket_field = (*environment)->GetFieldID(
                environment,
                channel_class,
                "socket",
                "Lio/netty/channel/epoll/LinuxSocket;");
        jobject socket = socket_field == NULL
                ? NULL
                : (*environment)->GetObjectField(environment, channel, socket_field);
        jclass socket_class = socket == NULL ? NULL : (*environment)->GetObjectClass(environment, socket);
        jfieldID descriptor_field = socket_class == NULL
                ? NULL
                : (*environment)->GetFieldID(environment, socket_class, "fd", "I");
        if (descriptor_field != NULL && socket != NULL) {
            jint socket_descriptor = (*environment)->GetIntField(environment, socket, descriptor_field);
            if (socket_descriptor >= 0) {
                descriptor = socket_descriptor;
            }
        }
        if (socket_class != NULL) {
            (*environment)->DeleteLocalRef(environment, socket_class);
        }
        if (socket != NULL) {
            (*environment)->DeleteLocalRef(environment, socket);
        }
    }
    (*environment)->DeleteLocalRef(environment, channel_class);
    return descriptor;
}

static int verify_kernel_server_channel(
        JNIEnv *environment,
        jobject channel,
        jobject requested_address,
        jint requested_port,
        unsigned char *frame,
        const char **failure_detail) {
    if (requested_port < 0 || requested_port > 65535) {
        *failure_detail = "requested port is outside the TCP range";
        return -1;
    }
    unsigned char requested_bytes[16] = {0};
    jsize requested_length = 0;
    if (requested_address != NULL) {
        jclass address_class = (*environment)->FindClass(environment, "java/net/InetAddress");
        jmethodID get_address = address_class == NULL
                ? NULL
                : (*environment)->GetMethodID(environment, address_class, "getAddress", "()[B");
        jbyteArray bytes = get_address == NULL
                ? NULL
                : (jbyteArray)(*environment)->CallObjectMethod(environment, requested_address, get_address);
        if (bytes == NULL) {
            if (address_class != NULL) {
                (*environment)->DeleteLocalRef(environment, address_class);
            }
            *failure_detail = "could not read Minecraft's requested InetAddress";
            return -1;
        }
        requested_length = (*environment)->GetArrayLength(environment, bytes);
        if (requested_length != 4 && requested_length != 16) {
            (*environment)->DeleteLocalRef(environment, bytes);
            (*environment)->DeleteLocalRef(environment, address_class);
            *failure_detail = "Minecraft's requested InetAddress has an unsupported address length";
            return -1;
        }
        (*environment)->GetByteArrayRegion(environment, bytes, 0, requested_length, (jbyte *)requested_bytes);
        (*environment)->DeleteLocalRef(environment, bytes);
        (*environment)->DeleteLocalRef(environment, address_class);
        if ((*environment)->ExceptionCheck(environment)) {
            *failure_detail = "could not copy Minecraft's requested InetAddress bytes";
            return -1;
        }
    }

    int channel_descriptor = netty_server_channel_descriptor(environment, channel);
    if (channel_descriptor < 0) {
        *failure_detail = "pinned Netty channel descriptor fields were unavailable";
        return -1;
    }
    int descriptor = fcntl(channel_descriptor, F_DUPFD_CLOEXEC, 3);
    if (descriptor == -1) {
        *failure_detail = "could not duplicate the Netty channel descriptor";
        return -1;
    }

    int socket_type = 0;
    socklen_t socket_type_length = sizeof(socket_type);
    int accepting_connections = 0;
    socklen_t accepting_length = sizeof(accepting_connections);
    struct stat socket_status;
    struct sockaddr_storage local_address = {0};
    socklen_t local_address_length = sizeof(local_address);
    int verified = fstat(descriptor, &socket_status) == 0;
    if (!verified) {
        *failure_detail = "fstat failed for the Netty channel descriptor";
    } else if (!S_ISSOCK(socket_status.st_mode) || socket_status.st_ino == 0) {
        verified = 0;
        *failure_detail = "Netty channel descriptor is not an inode-backed socket";
    }
    if (verified && getsockopt(descriptor, SOL_SOCKET, SO_TYPE, &socket_type, &socket_type_length) != 0) {
        verified = 0;
        *failure_detail = "SO_TYPE failed for the Netty channel descriptor";
    } else if (verified && socket_type != SOCK_STREAM) {
        verified = 0;
        *failure_detail = "Netty channel descriptor is not a TCP stream socket";
    }
    if (verified && getsockopt(
                    descriptor, SOL_SOCKET, SO_ACCEPTCONN, &accepting_connections, &accepting_length) != 0) {
        verified = 0;
        *failure_detail = "SO_ACCEPTCONN failed for the Netty channel descriptor";
    } else if (verified && accepting_connections != 1) {
        verified = 0;
        *failure_detail = "Netty channel descriptor is not listening";
    }
    if (verified && getsockname(descriptor, (struct sockaddr *)&local_address, &local_address_length) != 0) {
        verified = 0;
        *failure_detail = "getsockname failed for the Netty channel descriptor";
    }
    if (verified && local_address.ss_family == AF_INET
            && local_address_length >= sizeof(struct sockaddr_in)) {
        const struct sockaddr_in *ipv4 = (const struct sockaddr_in *)&local_address;
        const unsigned char *actual_bytes = (const unsigned char *)&ipv4->sin_addr;
        unsigned int actual_port = ntohs(ipv4->sin_port);
        verified = actual_port > 0
                && (requested_port == 0 || actual_port == (unsigned int)requested_port)
                && (requested_length == 0
                    ? ipv4->sin_addr.s_addr == htonl(INADDR_ANY)
                    : requested_length == 4 && memcmp(requested_bytes, actual_bytes, 4) == 0);
        if (verified) {
            frame[1] = 4;
            frame[2] = (unsigned char)(actual_port >> 8);
            frame[3] = (unsigned char)actual_port;
            memcpy(&frame[4], actual_bytes, 4);
        } else {
            *failure_detail = "listening IPv4 socket endpoint differs from Minecraft's requested endpoint";
        }
    } else if (verified && local_address.ss_family == AF_INET6
            && local_address_length >= sizeof(struct sockaddr_in6)) {
        const struct sockaddr_in6 *ipv6 = (const struct sockaddr_in6 *)&local_address;
        const unsigned char *actual_bytes = ipv6->sin6_addr.s6_addr;
        unsigned int actual_port = ntohs(ipv6->sin6_port);
        unsigned char unspecified[16] = {0};
        static const unsigned char ipv4_mapped_prefix[12] = {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff,
        };
        int exact_ipv6_endpoint = requested_length == 16
                && memcmp(requested_bytes, actual_bytes, 16) == 0;
        int exact_ipv4_mapped_endpoint = requested_length == 4
                && memcmp(actual_bytes, ipv4_mapped_prefix, sizeof(ipv4_mapped_prefix)) == 0
                && memcmp(requested_bytes, actual_bytes + sizeof(ipv4_mapped_prefix), 4) == 0;
        if (exact_ipv4_mapped_endpoint) {
            int ipv6_only = 1;
            socklen_t ipv6_only_length = (socklen_t)sizeof(ipv6_only);
            if (getsockopt(descriptor, IPPROTO_IPV6, IPV6_V6ONLY, &ipv6_only, &ipv6_only_length) != 0) {
                verified = 0;
                *failure_detail = "IPV6_V6ONLY failed for the IPv4-mapped Netty listener";
            } else if (ipv6_only != 0) {
                verified = 0;
                *failure_detail = "IPv4-mapped Netty listener is IPv6-only";
            }
        }
        verified = actual_port > 0
                && verified
                && (requested_port == 0 || actual_port == (unsigned int)requested_port)
                && (requested_length == 0
                    ? memcmp(actual_bytes, unspecified, sizeof(unspecified)) == 0
                    : exact_ipv6_endpoint || exact_ipv4_mapped_endpoint);
        if (verified) {
            frame[1] = 6;
            frame[2] = (unsigned char)(actual_port >> 8);
            frame[3] = (unsigned char)actual_port;
            memcpy(&frame[4], actual_bytes, 16);
        } else {
            *failure_detail = "listening IPv6 socket endpoint differs from Minecraft's requested endpoint";
        }
    } else if (verified) {
        verified = 0;
        *failure_detail = "Netty listener uses an unsupported or inconsistent socket address family";
    }
    if (verified) {
        uint64_t inode = (uint64_t)socket_status.st_ino;
        for (size_t index = 0; index < sizeof(inode); index++) {
            frame[20 + index] = (unsigned char)(inode >> (56 - (index * 8)));
        }
    }
    int saved_error = errno;
    (void)close(descriptor);
    errno = saved_error;
    if (!verified) {
        fprintf(stderr,
                "RS_FABRIC_PHASE8_BIND_KERNEL_REJECTED detail=%s requested_family=%d requested_port=%d "
                "actual_family=%d actual_port=%u socket_type=%d accepting=%d errno=%d\n",
                *failure_detail == NULL ? "unknown" : *failure_detail,
                requested_length == 4 ? 4 : requested_length == 16 ? 6 : 0,
                (int)requested_port,
                (int)local_address.ss_family,
                local_address.ss_family == AF_INET && local_address_length >= sizeof(struct sockaddr_in)
                        ? (unsigned int)ntohs(((struct sockaddr_in *)&local_address)->sin_port)
                        : local_address.ss_family == AF_INET6
                                        && local_address_length >= sizeof(struct sockaddr_in6)
                                ? (unsigned int)ntohs(((struct sockaddr_in6 *)&local_address)->sin6_port)
                                : 0,
                socket_type,
                accepting_connections,
                errno);
    }
    return verified ? 0 : -1;
}

static void JNICALL report_server_network_bind_completed(
        JNIEnv *environment, jclass owner, jobject channel, jobject requested_address, jint requested_port) {
    if (require_authenticated_readiness_caller(
                environment,
                owner,
                "onServerNetworkBindCompleted",
                "(Ljava/lang/Object;Ljava/net/InetAddress;I)V",
                "assertServerNetworkBindCompleted",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/net/InetAddress;I)V")
            != 0) {
        return;
    }
    if (__atomic_load_n(&hook_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&redirect_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&properties_record_sent, __ATOMIC_ACQUIRE) != 2) {
        throw_io_failure(environment, "Minecraft bind endpoint arrived before its authenticated startup receipts");
        return;
    }
    /* B frame: family, network-order port, 16-byte address, and network-order socket inode. */
    unsigned char frame[28] = {0};
    const char *failure_detail = "unknown kernel bind validation failure";
    frame[0] = 'B';
    if ((*environment)->ExceptionCheck(environment)) {
        (*environment)->ExceptionClear(environment);
        throw_io_failure(environment, "cannot inspect the actual Minecraft Netty server socket");
        return;
    }
    if (verify_kernel_server_channel(
                environment, channel, requested_address, requested_port, frame, &failure_detail) != 0) {
        if ((*environment)->ExceptionCheck(environment)) {
            (*environment)->ExceptionClear(environment);
        }
        throw_io_failure(
                environment,
                failure_detail);
        return;
    }
    int expected = 0;
    if (!__atomic_compare_exchange_n(
                &bind_record_sent, &expected, 2, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
        throw_io_failure(environment, "Minecraft completed more than one authenticated TCP bind");
        return;
    }
    ssize_t written;
    do {
        written = write(readiness_descriptor, frame, sizeof(frame));
    } while (written == -1 && errno == EINTR);
    if (written != (ssize_t)sizeof(frame)) {
        __atomic_store_n(&bind_record_sent, 3, __ATOMIC_RELEASE);
        throw_io_failure(environment, "cannot report Minecraft's completed bind endpoint to the supervisor");
        return;
    }
    __atomic_store_n(&bind_record_sent, 1, __ATOMIC_RELEASE);
}

static jobject system_class_loader(JNIEnv *environment) {
    jclass class_loader = (*environment)->FindClass(environment, "java/lang/ClassLoader");
    if (class_loader == NULL) {
        return NULL;
    }
    jmethodID method = (*environment)->GetStaticMethodID(
            environment, class_loader, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    jobject loader = method == NULL
            ? NULL
            : (*environment)->CallStaticObjectMethod(environment, class_loader, method);
    (*environment)->DeleteLocalRef(environment, class_loader);
    if ((*environment)->ExceptionCheck(environment)) {
        (*environment)->ExceptionClear(environment);
        return NULL;
    }
    return loader;
}

static int class_is_defined_by_system_loader(JNIEnv *environment, jclass type) {
    jclass class_class = (*environment)->FindClass(environment, "java/lang/Class");
    if (class_class == NULL) {
        (*environment)->ExceptionClear(environment);
        return 0;
    }
    jmethodID get_class_loader = (*environment)->GetMethodID(
            environment, class_class, "getClassLoader", "()Ljava/lang/ClassLoader;");
    jobject defining_loader = get_class_loader == NULL
            ? NULL
            : (*environment)->CallObjectMethod(environment, type, get_class_loader);
    jobject expected_loader = system_class_loader(environment);
    int matches = defining_loader != NULL
            && expected_loader != NULL
            && (*environment)->IsSameObject(environment, defining_loader, expected_loader);
    if ((*environment)->ExceptionCheck(environment)) {
        (*environment)->ExceptionClear(environment);
        matches = 0;
    }
    if (defining_loader != NULL) (*environment)->DeleteLocalRef(environment, defining_loader);
    if (expected_loader != NULL) (*environment)->DeleteLocalRef(environment, expected_loader);
    (*environment)->DeleteLocalRef(environment, class_class);
    return matches;
}

static jclass pin_readiness_bridge(JNIEnv *environment, jclass type) {
    jclass pinned = __atomic_load_n(&trusted_phase8_server_readiness_bridge, __ATOMIC_ACQUIRE);
    if (pinned != NULL) {
        return (*environment)->IsSameObject(environment, pinned, type) ? pinned : NULL;
    }
    jclass global = (jclass)(*environment)->NewGlobalRef(environment, type);
    if (global == NULL) {
        return NULL;
    }
    jclass expected = NULL;
    if (!__atomic_compare_exchange_n(
                &trusted_phase8_server_readiness_bridge,
                &expected,
                global,
                0,
                __ATOMIC_RELEASE,
                __ATOMIC_ACQUIRE)) {
        (*environment)->DeleteGlobalRef(environment, global);
        pinned = expected;
    } else {
        pinned = global;
    }
    return (*environment)->IsSameObject(environment, pinned, type) ? pinned : NULL;
}

static jint register_readiness_natives(
        JNIEnv *environment, jclass type, const JNINativeMethod *methods, jint count) {
    jint result = (*environment)->RegisterNatives(environment, type, (JNINativeMethod *)methods, count);
    if (result != JNI_OK || (*environment)->ExceptionCheck(environment)) {
        fprintf(stderr, "RS_FABRIC_PHASE8_READINESS_NATIVE_REGISTRATION_FAILED result=%d\n", (int)result);
        if ((*environment)->ExceptionCheck(environment)) (*environment)->ExceptionClear(environment);
        return JNI_ERR;
    }
    return JNI_OK;
}

static int require_authenticated_readiness_caller(
        JNIEnv *environment,
        jclass owner,
        const char *native_method,
        const char *native_descriptor,
        const char *wrapper_method,
        const char *wrapper_descriptor) {
    jclass pinned = __atomic_load_n(&trusted_phase8_server_readiness_bridge, __ATOMIC_ACQUIRE);
    if (pinned == NULL || !(*environment)->IsSameObject(environment, pinned, owner)) {
        throw_io_failure(environment, "Phase 8 readiness callback owner is not the pinned system bridge");
        return -1;
    }
    jmethodID authenticate = (*environment)->GetStaticMethodID(
            environment,
            pinned,
            "requireAuthenticatedNativeCallback",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (authenticate == NULL) {
        if (!(*environment)->ExceptionCheck(environment)) {
            throw_io_failure(environment, "Phase 8 readiness callback authenticator is unavailable");
        }
        return -1;
    }
    jstring native_name = (*environment)->NewStringUTF(environment, native_method);
    jstring native_signature = (*environment)->NewStringUTF(environment, native_descriptor);
    jstring wrapper_name = (*environment)->NewStringUTF(environment, wrapper_method);
    jstring wrapper_signature = (*environment)->NewStringUTF(environment, wrapper_descriptor);
    if (native_name == NULL || native_signature == NULL || wrapper_name == NULL || wrapper_signature == NULL) {
        return -1;
    }
    (*environment)->CallStaticVoidMethod(
            environment, pinned, authenticate, native_name, native_signature, wrapper_name, wrapper_signature);
    return (*environment)->ExceptionCheck(environment) ? -1 : 0;
}

static int pin_knot_class_loader(JNIEnv *environment, jobject loader) {
    if (loader == NULL) {
        return 0;
    }
    jobject pinned = __atomic_load_n(&trusted_knot_class_loader, __ATOMIC_ACQUIRE);
    if (pinned != NULL) {
        return (*environment)->IsSameObject(environment, pinned, loader);
    }
    jobject global = (*environment)->NewGlobalRef(environment, loader);
    if (global == NULL) {
        return 0;
    }
    jobject expected = NULL;
    if (!__atomic_compare_exchange_n(
                &trusted_knot_class_loader,
                &expected,
                global,
                0,
                __ATOMIC_RELEASE,
                __ATOMIC_ACQUIRE)) {
        (*environment)->DeleteGlobalRef(environment, global);
        pinned = expected;
    } else {
        pinned = global;
    }
    return (*environment)->IsSameObject(environment, pinned, loader);
}

static int prepared_class_uses_pinned_knot_loader(
        jvmtiEnv *jvmti, JNIEnv *environment, jclass prepared_class) {
    jobject pinned = __atomic_load_n(&trusted_knot_class_loader, __ATOMIC_ACQUIRE);
    if (pinned == NULL) {
        return 0;
    }
    jobject defining_loader = NULL;
    jvmtiError status = (*jvmti)->GetClassLoader(jvmti, prepared_class, &defining_loader);
    if (status != JVMTI_ERROR_NONE || defining_loader == NULL) {
        if (defining_loader != NULL) (*environment)->DeleteLocalRef(environment, defining_loader);
        return 0;
    }
    int matches = (*environment)->IsSameObject(environment, pinned, defining_loader);
    (*environment)->DeleteLocalRef(environment, defining_loader);
    return matches;
}

static void JNICALL report_server_properties_loaded(
        JNIEnv *environment, jclass owner, jstring loaded_digest, jstring raw_digest) {
    if (require_authenticated_readiness_caller(
                environment,
                owner,
                "onServerPropertiesLoaded",
                "(Ljava/lang/String;Ljava/lang/String;)V",
                "reportPropertiesLoaded",
                "(Ljava/lang/Object;)V")
            != 0) {
        return;
    }
    if (__atomic_load_n(&hook_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&redirect_record_sent, __ATOMIC_ACQUIRE) != 1) {
        throw_io_failure(environment, "Minecraft properties were loaded before its authenticated world Session");
        return;
    }
    if (!readiness_property_matches(environment, loaded_digest, expected_properties_digest)) {
        throw_io_failure(environment, "Minecraft loaded server.properties differs from the immutable Rust preflight map");
        return;
    }
    write_server_properties_record(environment, loaded_digest, raw_digest);
}

static void JNICALL report_server_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_readiness_caller(
                environment,
                owner,
                "onServerReady",
                "()V",
                "reportServerDoneAndStopOnFailure",
                "()V")
            != 0) {
        return;
    }
    if (__atomic_load_n(&hook_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&redirect_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&properties_record_sent, __ATOMIC_ACQUIRE) != 2
            || __atomic_load_n(&bind_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&startup_stop_record_sent, __ATOMIC_ACQUIRE) != 0) {
        throw_io_failure(environment, "Minecraft server became ready before its authenticated startup receipts");
        return;
    }
    write_readiness_record(environment, 'D', &server_ready_record_sent);
}

static void JNICALL report_server_startup_rejected(JNIEnv *environment, jclass owner) {
    if (require_authenticated_readiness_caller(
                environment,
                owner,
                "onServerStartupRejected",
                "()V",
                "reportServerDoneAndStopOnFailure",
                "()V")
            != 0) {
        return;
    }
    if (__atomic_load_n(&hook_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&redirect_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&properties_record_sent, __ATOMIC_ACQUIRE) != 2
            || __atomic_load_n(&bind_record_sent, __ATOMIC_ACQUIRE) != 1
            || __atomic_load_n(&server_ready_record_sent, __ATOMIC_ACQUIRE) != 0) {
        throw_io_failure(environment, "Minecraft rejected startup before its authenticated properties receipt");
        return;
    }
    write_readiness_record(environment, 'S', &startup_stop_record_sent);
}

static void JNICALL report_verified_knot_loader(JNIEnv *environment, jclass owner, jobject loader) {
    if (require_authenticated_readiness_caller(
                environment,
                owner,
                "onVerifiedKnotLoader",
                "(Ljava/lang/ClassLoader;)V",
                "registerVerifiedKnotLoader",
                "(Ljava/lang/ClassLoader;)V")
            != 0) {
        return;
    }
    if (!pin_knot_class_loader(environment, loader)) {
        throw_io_failure(environment, "Phase 8 attempted to change the verified Knot ClassLoader identity");
    }
}

static void JNICALL report_verified_redirect_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_readiness_caller(
                environment,
                owner,
                "onSessionRedirected",
                "()V",
                "reportVerifiedRedirectReady",
                "(Ljava/lang/Object;)V")
            != 0) {
        return;
    }
    if (__atomic_load_n(&hook_record_sent, __ATOMIC_ACQUIRE) != 1) {
        throw_io_failure(environment, "Minecraft created its Session before the authenticated ClassPrepare hook");
        return;
    }
    write_readiness_record(environment, 'R', &redirect_record_sent);
}

static void JNICALL on_class_prepare(
        jvmtiEnv *jvmti,
        JNIEnv *environment,
        jthread thread,
        jclass prepared_class) {
    (void)thread;
    char *signature = NULL;
    char *generic_signature = NULL;
    if ((*jvmti)->GetClassSignature(jvmti, prepared_class, &signature, &generic_signature)
            != JVMTI_ERROR_NONE
            || signature == NULL) {
        return;
    }

    JNINativeMethod readiness_methods[] = {
        {
            .name = "onVerifiedKnotLoader",
            .signature = "(Ljava/lang/ClassLoader;)V",
            .fnPtr = (void *)report_verified_knot_loader,
        },
        {
            .name = "onSessionRedirected",
            .signature = "()V",
            .fnPtr = (void *)report_verified_redirect_ready,
        },
        {
            .name = "onServerPropertiesLoaded",
            .signature = "(Ljava/lang/String;Ljava/lang/String;)V",
            .fnPtr = (void *)report_server_properties_loaded,
        },
        {
            .name = "onServerNetworkBindCompleted",
            .signature = "(Ljava/lang/Object;Ljava/net/InetAddress;I)V",
            .fnPtr = (void *)report_server_network_bind_completed,
        },
        {
            .name = "onServerReady",
            .signature = "()V",
            .fnPtr = (void *)report_server_ready,
        },
        {
            .name = "onServerStartupRejected",
            .signature = "()V",
            .fnPtr = (void *)report_server_startup_rejected,
        },
    };
    if (strcmp(signature, "Ldev/rsfabric/bridge/Phase8ServerReadinessBridge;") == 0
            && class_is_defined_by_system_loader(environment, prepared_class)
            && pin_readiness_bridge(environment, prepared_class) != NULL) {
        (void)register_readiness_natives(
                environment,
                prepared_class,
                readiness_methods,
                (jint)(sizeof(readiness_methods) / sizeof(readiness_methods[0])));
    } else if (strcmp(signature, "Lnet/minecraft/world/level/storage/LevelStorage;") == 0
            && prepared_class_uses_pinned_knot_loader(jvmti, environment, prepared_class)) {
        write_readiness_record(environment, 'H', &hook_record_sent);
    }

    if (signature != NULL) {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)signature);
    }
    if (generic_signature != NULL) {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)generic_signature);
    }
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *vm, char *options, void *reserved) {
    (void)reserved;
    if (options == NULL || options[0] == '\0') {
        return fail_agent_load("missing inherited authority/readiness/config descriptor tuple", 0);
    }
    char *first_separator = strchr(options, ',');
    char *second_separator = first_separator == NULL ? NULL : strchr(first_separator + 1, ',');
    char *third_separator = second_separator == NULL ? NULL : strchr(second_separator + 1, ',');
    if (first_separator == NULL || second_separator == NULL || third_separator == NULL
            || strchr(third_separator + 1, ',') != NULL) {
        return fail_agent_load(
                "expected authority_fd,readiness_fd,config_fd,properties_digest tuple", 0);
    }
    *first_separator = '\0';
    *second_separator = '\0';
    *third_separator = '\0';
    int authority_descriptor;
    int parsed_readiness_descriptor;
    int parsed_config_descriptor;
    if (parse_descriptor(options, &authority_descriptor) != 0
            || parse_descriptor(first_separator + 1, &parsed_readiness_descriptor) != 0
            || parse_descriptor(second_separator + 1, &parsed_config_descriptor) != 0) {
        return fail_agent_load("descriptor tuple must contain unsigned decimal values", 0);
    }
    const char *parsed_expected_properties_digest = third_separator + 1;
    if (!is_lowercase_sha256(parsed_expected_properties_digest)) {
        return fail_agent_load("server.properties effective-settings digest is invalid", 0);
    }
    memcpy(expected_properties_digest, parsed_expected_properties_digest, 65);
    if (authority_descriptor == parsed_readiness_descriptor
            || authority_descriptor == parsed_config_descriptor
            || parsed_readiness_descriptor == parsed_config_descriptor) {
        return fail_agent_load("authority, readiness and config descriptors must be distinct", 0);
    }

    struct stat authority_metadata;
    if (fstat(authority_descriptor, &authority_metadata) == -1) {
        return fail_agent_load("cannot inspect inherited authority descriptor", errno);
    }
    if (!S_ISDIR(authority_metadata.st_mode)) {
        return fail_agent_load("inherited authority descriptor is not a directory", 0);
    }

    struct stat readiness_metadata;
    if (fstat(parsed_readiness_descriptor, &readiness_metadata) == -1) {
        return fail_agent_load("cannot inspect inherited readiness descriptor", errno);
    }
    if (!S_ISFIFO(readiness_metadata.st_mode)) {
        return fail_agent_load("inherited readiness descriptor is not a pipe", 0);
    }
    int readiness_flags = fcntl(parsed_readiness_descriptor, F_GETFL);
    if (readiness_flags == -1 || (readiness_flags & O_ACCMODE) != O_WRONLY) {
        return fail_agent_load("inherited readiness descriptor is not write-only", errno);
    }

    struct stat config_metadata;
    if (fstat(parsed_config_descriptor, &config_metadata) == -1) {
        return fail_agent_load("cannot inspect inherited config descriptor", errno);
    }
    if (!S_ISREG(config_metadata.st_mode)) {
        return fail_agent_load("inherited Loom config descriptor is not a regular file", 0);
    }
    const int required_config_seals = F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL;
    int config_seals = fcntl(parsed_config_descriptor, F_GET_SEALS);
    if (config_seals == -1 || (config_seals & required_config_seals) != required_config_seals) {
        return fail_agent_load("inherited Loom config descriptor is not immutably sealed", errno);
    }

    if (set_close_on_exec(authority_descriptor, "authority descriptor") != 0
            || set_close_on_exec(parsed_readiness_descriptor, "readiness descriptor") != 0
            || set_close_on_exec(parsed_config_descriptor, "Loom config descriptor") != 0) {
        return JNI_ERR;
    }
    readiness_descriptor = parsed_readiness_descriptor;
    config_descriptor = parsed_config_descriptor;

    jint status = (*vm)->GetEnv(vm, (void **)&agent_jvmti, JVMTI_VERSION_1_2);
    if (status != JNI_OK || agent_jvmti == NULL) {
        return fail_agent_load("cannot acquire the Java 17 JVMTI environment", 0);
    }
    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.ClassPrepare = on_class_prepare;
    jvmtiError jvmti_status = (*agent_jvmti)->SetEventCallbacks(
            agent_jvmti, &callbacks, (jint)sizeof(callbacks));
    if (jvmti_status != JVMTI_ERROR_NONE) {
        return fail_agent_load("cannot register class preparation callback", (int)jvmti_status);
    }
    jvmti_status = (*agent_jvmti)->SetEventNotificationMode(
            agent_jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, NULL);
    if (jvmti_status != JVMTI_ERROR_NONE) {
        return fail_agent_load("cannot enable class preparation callback", (int)jvmti_status);
    }

    fprintf(stderr,
            "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_SET fd=%d readiness_fd=%d config_fd=%d\n",
            authority_descriptor,
            parsed_readiness_descriptor,
            config_descriptor);
#ifdef RS_FABRIC_PHASE8_TEST_MALFORMED_READINESS
    const char malformed_readiness = 'X';
    ssize_t malformed_written;
    do {
        malformed_written = write(readiness_descriptor, &malformed_readiness, 1);
    } while (malformed_written == -1 && errno == EINTR);
    if (malformed_written != 1) {
        return fail_agent_load("cannot emit the compiled malformed-readiness smoke record", errno);
    }
    fprintf(stderr, "RS_FABRIC_PHASE8_TEST_MALFORMED_READINESS_WRITTEN\n");
#endif
    return JNI_OK;
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *vm) {
    JNIEnv *environment = NULL;
    if ((*vm)->GetEnv(vm, (void **)&environment, JNI_VERSION_1_6) != JNI_OK || environment == NULL) {
        return;
    }
    jclass bridge = __atomic_exchange_n(
            &trusted_phase8_server_readiness_bridge, NULL, __ATOMIC_ACQ_REL);
    if (bridge != NULL) {
        (*environment)->DeleteGlobalRef(environment, bridge);
    }
    jobject loader = __atomic_exchange_n(&trusted_knot_class_loader, NULL, __ATOMIC_ACQ_REL);
    if (loader != NULL) {
        (*environment)->DeleteGlobalRef(environment, loader);
    }
}
