#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L

#include <jni.h>
#include <jvmti.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <pthread.h>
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
static int lifecycle_evidence_descriptor = -1;
static pthread_mutex_t readiness_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t lifecycle_evidence_mutex = PTHREAD_MUTEX_INITIALIZER;
static int readiness_protocol = -1;
static int readiness_magic_sent;
static int readiness_failed;
static int hook_record_sent;
static int redirect_record_sent;
static int effective_properties_record_sent;
static int bind_record_sent;
static int server_setup_record_sent;
static int restored_world_record_sent;
static int restored_player_record_sent;
static int world_authority_descriptor = -1;
static int server_properties_evidence_enabled;
static char expected_server_properties_input_sha256[65];
static int server_properties_evidence_input_verified;
static jobject expected_knot_loader;
static jclass observer_agent_class;
static jmethodID verify_constructed_session_path_method;
static jclass trusted_server_properties_evidence_bridge;
static jclass trusted_readiness_evidence_sink_class;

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
    if ((*environment)->ExceptionCheck(environment)) {
        return;
    }
    jclass exception_class = (*environment)->FindClass(environment, "java/lang/IllegalStateException");
    if (exception_class != NULL) {
        (*environment)->ThrowNew(environment, exception_class, message);
    }
}

static int require_authenticated_server_properties_evidence_caller(
        JNIEnv *environment,
        jclass owner,
        const char *native_method_name,
        const char *native_method_descriptor,
        const char *wrapper_method_name,
        const char *wrapper_method_descriptor) {
    jclass bridge = __atomic_load_n(&trusted_server_properties_evidence_bridge, __ATOMIC_ACQUIRE);
    if (bridge == NULL || !(*environment)->IsSameObject(environment, bridge, owner)) {
        throw_io_failure(environment, "server-properties evidence JNI owner is not the pinned bridge");
        return -1;
    }
    jmethodID authenticate = (*environment)->GetStaticMethodID(
            environment,
            bridge,
            "requireAuthenticatedNativeCallback",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (authenticate == NULL) {
        throw_io_failure(environment, "server-properties evidence JNI caller verifier is unavailable");
        return -1;
    }
    jstring native_method = (*environment)->NewStringUTF(
            environment, native_method_name);
    jstring native_descriptor = (*environment)->NewStringUTF(
            environment, native_method_descriptor);
    jstring wrapper_method = (*environment)->NewStringUTF(
            environment, wrapper_method_name);
    jstring wrapper_descriptor = (*environment)->NewStringUTF(
            environment, wrapper_method_descriptor);
    if (native_method == NULL || native_descriptor == NULL
            || wrapper_method == NULL || wrapper_descriptor == NULL) {
        return -1;
    }
    (*environment)->CallStaticVoidMethod(
            environment, bridge, authenticate,
            native_method, native_descriptor, wrapper_method, wrapper_descriptor);
    return (*environment)->ExceptionCheck(environment) ? -1 : 0;
}

static int require_authenticated_readiness_sink_caller(
        JNIEnv *environment,
        jclass owner,
        const char *native_method_name,
        const char *native_method_descriptor,
        const char *wrapper_method_name,
        const char *wrapper_method_descriptor) {
    jclass pinned = __atomic_load_n(&trusted_readiness_evidence_sink_class, __ATOMIC_ACQUIRE);
    if (pinned == NULL || !(*environment)->IsSameObject(environment, pinned, owner)) {
        throw_io_failure(environment, "readiness evidence JNI owner is not the pinned system sink");
        return -1;
    }
    jmethodID authenticate = (*environment)->GetStaticMethodID(
            environment,
            pinned,
            "requireAuthenticatedNativeCallback",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (authenticate == NULL) {
        throw_io_failure(environment, "readiness sink callback verifier is unavailable");
        return -1;
    }
    jstring native_method = (*environment)->NewStringUTF(environment, native_method_name);
    jstring native_descriptor = (*environment)->NewStringUTF(environment, native_method_descriptor);
    jstring wrapper_method = (*environment)->NewStringUTF(environment, wrapper_method_name);
    jstring wrapper_descriptor = (*environment)->NewStringUTF(environment, wrapper_method_descriptor);
    if (native_method == NULL || native_descriptor == NULL
            || wrapper_method == NULL || wrapper_descriptor == NULL) {
        return -1;
    }
    (*environment)->CallStaticVoidMethod(
            environment, pinned, authenticate,
            native_method, native_descriptor, wrapper_method, wrapper_descriptor);
    return (*environment)->ExceptionCheck(environment) ? -1 : 0;
}

static int hex_digit_value(unsigned char character) {
    if (character >= '0' && character <= '9') return character - '0';
    if (character >= 'a' && character <= 'f') return character - 'a' + 10;
    return -1;
}

static int class_has_signature(jvmtiEnv *jvmti, jclass type, const char *expected_signature) {
    if (type == NULL) {
        return 0;
    }
    char *signature = NULL;
    char *generic_signature = NULL;
    if ((*jvmti)->GetClassSignature(jvmti, type, &signature, &generic_signature) != JVMTI_ERROR_NONE
            || signature == NULL) {
        return 0;
    }
    int matches = strcmp(signature, expected_signature) == 0;
    (*jvmti)->Deallocate(jvmti, (unsigned char *)signature);
    if (generic_signature != NULL) {
        (*jvmti)->Deallocate(jvmti, (unsigned char *)generic_signature);
    }
    return matches;
}

static jobject system_class_loader(JNIEnv *environment) {
    jclass class_loader_class = (*environment)->FindClass(environment, "java/lang/ClassLoader");
    if (class_loader_class == NULL) {
        return NULL;
    }
    jmethodID get_system_loader = (*environment)->GetStaticMethodID(
            environment, class_loader_class, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    if (get_system_loader == NULL) {
        return NULL;
    }
    return (*environment)->CallStaticObjectMethod(environment, class_loader_class, get_system_loader);
}

static int class_is_system_defined(jvmtiEnv *jvmti, JNIEnv *environment, jclass type) {
    jobject defining_loader = NULL;
    if ((*jvmti)->GetClassLoader(jvmti, type, &defining_loader) != JVMTI_ERROR_NONE) {
        return 0;
    }
    jobject system_loader = system_class_loader(environment);
    if (system_loader == NULL || (*environment)->ExceptionCheck(environment)) {
        return 0;
    }
    return (*environment)->IsSameObject(environment, defining_loader, system_loader) == JNI_TRUE;
}

static int loader_is_system_defined_knot(jvmtiEnv *jvmti, JNIEnv *environment, jobject loader) {
    if (loader == NULL) {
        return 0;
    }
    jclass loader_class = (*environment)->GetObjectClass(environment, loader);
    if (!class_has_signature(
                jvmti, loader_class, "Lnet/fabricmc/loader/impl/launch/knot/KnotClassLoader;")) {
        return 0;
    }
    jobject defining_loader = NULL;
    if ((*jvmti)->GetClassLoader(jvmti, loader_class, &defining_loader) != JVMTI_ERROR_NONE) {
        return 0;
    }
    jobject system_loader = system_class_loader(environment);
    if (system_loader == NULL || (*environment)->ExceptionCheck(environment)) {
        return 0;
    }
    return (*environment)->IsSameObject(environment, defining_loader, system_loader) == JNI_TRUE;
}

static void configure_expected_knot_loader(
        JNIEnv *environment, jclass owner, jobject loader) {
    (void)owner;
    if (!loader_is_system_defined_knot(agent_jvmti, environment, loader)) {
        throw_io_failure(environment, "readiness verifier received an untrusted Knot class loader");
        return;
    }
    jobject candidate = (*environment)->NewGlobalRef(environment, loader);
    if (candidate == NULL) {
        throw_io_failure(environment, "cannot retain the verified Knot class loader");
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        (*environment)->DeleteGlobalRef(environment, candidate);
        throw_io_failure(environment, "cannot lock the verified Knot class loader state");
        return;
    }
    if (expected_knot_loader == NULL) {
        expected_knot_loader = candidate;
        candidate = NULL;
    } else if ((*environment)->IsSameObject(environment, expected_knot_loader, loader) != JNI_TRUE) {
        (void)pthread_mutex_unlock(&readiness_mutex);
        (*environment)->DeleteGlobalRef(environment, candidate);
        throw_io_failure(environment, "the verified Knot class loader changed during launch");
        return;
    }
    (void)pthread_mutex_unlock(&readiness_mutex);
    if (candidate != NULL) {
        (*environment)->DeleteGlobalRef(environment, candidate);
    }
}

static int write_all(int descriptor, const unsigned char *bytes, size_t length) {
    size_t offset = 0;
    while (offset < length) {
        ssize_t written = write(descriptor, bytes + offset, length - offset);
        if (written == -1 && errno == EINTR) {
            continue;
        }
        if (written <= 0) {
            return -1;
        }
        offset += (size_t)written;
    }
    return 0;
}

static int lifecycle_uuid_valid(const char *value) {
    if (value == NULL || strlen(value) != 36) return 0;
    int has_nonzero = 0;
    for (size_t index = 0; index < 36; index++) {
        if (index == 8 || index == 13 || index == 18 || index == 23) {
            if (value[index] != '-') return 0;
            continue;
        }
        unsigned char character = (unsigned char)value[index];
        if (!((character >= '0' && character <= '9')
                    || (character >= 'a' && character <= 'f'))) return 0;
        if (character != '0') has_nonzero = 1;
    }
    return has_nonzero;
}

static int lifecycle_sha256_valid(const char *value) {
    if (value == NULL || strlen(value) != 64) return 0;
    for (size_t index = 0; index < 64; index++) {
        unsigned char character = (unsigned char)value[index];
        if (!((character >= '0' && character <= '9')
                    || (character >= 'a' && character <= 'f'))) return 0;
    }
    return 1;
}

static int lifecycle_marker_valid(const char *value) {
    if (value == NULL) return 0;
    size_t length = strlen(value);
    if (length == 0 || length > 128) return 0;
    for (size_t index = 0; index < length; index++) {
        unsigned char character = (unsigned char)value[index];
        if (!((character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9')
                    || character == '-' || character == ':')) return 0;
    }
    return 1;
}

static int copy_jstring_ascii(
        JNIEnv *environment, jstring value, char *buffer, size_t capacity) {
    if (value == NULL || buffer == NULL || capacity == 0) return -1;
    const char *characters = (*environment)->GetStringUTFChars(environment, value, NULL);
    if (characters == NULL) return -1;
    size_t length = strlen(characters);
    int valid = length < capacity;
    if (valid) {
        for (size_t index = 0; index < length; index++) {
            if ((unsigned char)characters[index] > 0x7f) {
                valid = 0;
                break;
            }
        }
    }
    if (valid) {
        memcpy(buffer, characters, length);
        buffer[length] = '\0';
    }
    (*environment)->ReleaseStringUTFChars(environment, value, characters);
    return valid ? 0 : -1;
}

static void write_phase8_lifecycle_record(
        JNIEnv *environment,
        char type,
        const char *world_id,
        const char *profile_sha256,
        uint64_t sequence,
        const char *mod_state,
        const char *player_uuid,
        jint diamond_count) {
    if (lifecycle_evidence_descriptor < 0
            || !lifecycle_uuid_valid(world_id)
            || !lifecycle_sha256_valid(profile_sha256)
            || (type == 'W' && (sequence == 0 || !lifecycle_marker_valid(mod_state)))
            || (type == 'P' && (!lifecycle_uuid_valid(player_uuid)
                    || diamond_count < 0 || diamond_count > 4096))) {
        throw_io_failure(environment, "Phase 8 lifecycle evidence fields are invalid");
        return;
    }
    char record[320];
    int length = type == 'W'
            ? snprintf(record, sizeof(record), "RSF8L1\tW\t%s\t%s\t%llu\t%s\n",
                    world_id, profile_sha256, (unsigned long long)sequence, mod_state)
            : snprintf(record, sizeof(record), "RSF8L1\tP\t%s\t%s\t%s\t%d\n",
                    world_id, profile_sha256, player_uuid, diamond_count);
    if (length <= 0 || (size_t)length >= sizeof(record)) {
        throw_io_failure(environment, "Phase 8 lifecycle evidence record exceeds its bound");
        return;
    }
    if (pthread_mutex_lock(&lifecycle_evidence_mutex) != 0) {
        throw_io_failure(environment, "cannot lock Phase 8 lifecycle evidence writer");
        return;
    }
    int *already_sent = type == 'W' ? &restored_world_record_sent : &restored_player_record_sent;
    if (*already_sent) {
        (void)pthread_mutex_unlock(&lifecycle_evidence_mutex);
        throw_io_failure(environment, "Phase 8 lifecycle evidence record was duplicated");
        return;
    }
    *already_sent = 1;
    if (write_all(lifecycle_evidence_descriptor, (const unsigned char *)record, (size_t)length) != 0) {
        (void)pthread_mutex_unlock(&lifecycle_evidence_mutex);
        throw_io_failure(environment, "cannot write Phase 8 lifecycle evidence to supervisor");
        return;
    }
    if (pthread_mutex_unlock(&lifecycle_evidence_mutex) != 0) {
        throw_io_failure(environment, "cannot unlock Phase 8 lifecycle evidence writer");
    }
}

static void JNICALL report_phase8_promotion_world_state_restored(
        JNIEnv *environment,
        jclass owner,
        jstring world_id_value,
        jstring profile_sha256_value,
        jlong sequence,
        jstring mod_state_value) {
    (void)owner;
    char world_id[37];
    char profile_sha256[65];
    char mod_state[129];
    if (sequence < 1
            || copy_jstring_ascii(environment, world_id_value, world_id, sizeof(world_id)) != 0
            || copy_jstring_ascii(environment, profile_sha256_value, profile_sha256, sizeof(profile_sha256)) != 0
            || copy_jstring_ascii(environment, mod_state_value, mod_state, sizeof(mod_state)) != 0) {
        throw_io_failure(environment, "Phase 8 restored world JNI fields are invalid");
        return;
    }
    write_phase8_lifecycle_record(
            environment, 'W', world_id, profile_sha256, (uint64_t)sequence, mod_state, NULL, -1);
}

static void JNICALL report_phase8_promotion_player_restored(
        JNIEnv *environment,
        jclass owner,
        jstring world_id_value,
        jstring profile_sha256_value,
        jstring player_uuid_value,
        jint diamond_count) {
    (void)owner;
    char world_id[37];
    char profile_sha256[65];
    char player_uuid[37];
    if (copy_jstring_ascii(environment, world_id_value, world_id, sizeof(world_id)) != 0
            || copy_jstring_ascii(environment, profile_sha256_value, profile_sha256, sizeof(profile_sha256)) != 0
            || copy_jstring_ascii(environment, player_uuid_value, player_uuid, sizeof(player_uuid)) != 0) {
        throw_io_failure(environment, "Phase 8 restored player JNI fields are invalid");
        return;
    }
    write_phase8_lifecycle_record(
            environment, 'P', world_id, profile_sha256, 0, NULL, player_uuid, diamond_count);
}

static int netty_server_channel_descriptor(JNIEnv *environment, jobject channel) {
    jclass channel_class = (*environment)->GetObjectClass(environment, channel);
    if (channel_class == NULL) return -1;
    int descriptor = -1;
    if (class_has_signature(
                agent_jvmti, channel_class,
                "Lio/netty/channel/socket/nio/NioServerSocketChannel;")) {
        jfieldID java_channel_field = (*environment)->GetFieldID(
                environment, channel_class, "ch", "Ljava/nio/channels/SelectableChannel;");
        jobject java_channel = java_channel_field == NULL
                ? NULL : (*environment)->GetObjectField(environment, channel, java_channel_field);
        jclass java_channel_class = java_channel == NULL
                ? NULL : (*environment)->GetObjectClass(environment, java_channel);
        jfieldID descriptor_field = java_channel_class == NULL
                ? NULL : (*environment)->GetFieldID(environment, java_channel_class, "fdVal", "I");
        jfieldID file_descriptor_field = java_channel_class == NULL
                ? NULL : (*environment)->GetFieldID(
                        environment, java_channel_class, "fd", "Ljava/io/FileDescriptor;");
        jobject file_descriptor = file_descriptor_field == NULL || java_channel == NULL
                ? NULL : (*environment)->GetObjectField(environment, java_channel, file_descriptor_field);
        jclass file_descriptor_class = file_descriptor == NULL
                ? NULL : (*environment)->GetObjectClass(environment, file_descriptor);
        jfieldID file_descriptor_value_field = file_descriptor_class == NULL
                ? NULL : (*environment)->GetFieldID(environment, file_descriptor_class, "fd", "I");
        if (descriptor_field != NULL && file_descriptor_value_field != NULL
                && java_channel != NULL && file_descriptor != NULL) {
            jint channel_descriptor = (*environment)->GetIntField(environment, java_channel, descriptor_field);
            jint file_descriptor_value = (*environment)->GetIntField(
                    environment, file_descriptor, file_descriptor_value_field);
            if (channel_descriptor >= 0 && channel_descriptor == file_descriptor_value) {
                descriptor = channel_descriptor;
            }
        }
        if (file_descriptor_class != NULL) (*environment)->DeleteLocalRef(environment, file_descriptor_class);
        if (file_descriptor != NULL) (*environment)->DeleteLocalRef(environment, file_descriptor);
        if (java_channel_class != NULL) (*environment)->DeleteLocalRef(environment, java_channel_class);
        if (java_channel != NULL) (*environment)->DeleteLocalRef(environment, java_channel);
    } else if (class_has_signature(
                       agent_jvmti, channel_class,
                       "Lio/netty/channel/epoll/EpollServerSocketChannel;")) {
        jfieldID socket_field = (*environment)->GetFieldID(
                environment, channel_class, "socket", "Lio/netty/channel/epoll/LinuxSocket;");
        jobject socket = socket_field == NULL
                ? NULL : (*environment)->GetObjectField(environment, channel, socket_field);
        jclass socket_class = socket == NULL ? NULL : (*environment)->GetObjectClass(environment, socket);
        jfieldID descriptor_field = socket_class == NULL
                ? NULL : (*environment)->GetFieldID(environment, socket_class, "fd", "I");
        if (descriptor_field != NULL && socket != NULL
                && class_has_signature(agent_jvmti, socket_class, "Lio/netty/channel/epoll/LinuxSocket;")) {
            jint socket_descriptor = (*environment)->GetIntField(environment, socket, descriptor_field);
            if (socket_descriptor >= 0) descriptor = socket_descriptor;
        }
        if (socket_class != NULL) (*environment)->DeleteLocalRef(environment, socket_class);
        if (socket != NULL) (*environment)->DeleteLocalRef(environment, socket);
    }
    (*environment)->DeleteLocalRef(environment, channel_class);
    return descriptor;
}

static int verify_kernel_server_channel(
        JNIEnv *environment,
        jobject channel,
        jobject requested_address,
        jint requested_port,
        unsigned char frame[28]) {
    if (requested_port < 0 || requested_port > 65535) return -1;
    unsigned char requested_bytes[16] = {0};
    jsize requested_length = 0;
    if (requested_address != NULL) {
        jclass address_class = (*environment)->FindClass(environment, "java/net/InetAddress");
        jmethodID get_address = address_class == NULL
                ? NULL : (*environment)->GetMethodID(environment, address_class, "getAddress", "()[B");
        jbyteArray bytes = get_address == NULL
                ? NULL : (jbyteArray)(*environment)->CallObjectMethod(environment, requested_address, get_address);
        if (bytes == NULL) {
            if (address_class != NULL) (*environment)->DeleteLocalRef(environment, address_class);
            return -1;
        }
        requested_length = (*environment)->GetArrayLength(environment, bytes);
        if (requested_length != 4 && requested_length != 16) {
            (*environment)->DeleteLocalRef(environment, bytes);
            (*environment)->DeleteLocalRef(environment, address_class);
            return -1;
        }
        (*environment)->GetByteArrayRegion(
                environment, bytes, 0, requested_length, (jbyte *)requested_bytes);
        (*environment)->DeleteLocalRef(environment, bytes);
        (*environment)->DeleteLocalRef(environment, address_class);
        if ((*environment)->ExceptionCheck(environment)) return -1;
    }

    int channel_descriptor = netty_server_channel_descriptor(environment, channel);
    if (channel_descriptor < 0 || (*environment)->ExceptionCheck(environment)) return -1;
    int descriptor = fcntl(channel_descriptor, F_DUPFD_CLOEXEC, 3);
    if (descriptor == -1) return -1;

    int verified = 0;
    struct stat socket_status;
    int socket_type = 0;
    int accepting_connections = 0;
    socklen_t option_length = sizeof(int);
    struct sockaddr_storage local_address;
    memset(&local_address, 0, sizeof(local_address));
    socklen_t local_address_length = sizeof(local_address);
    if (fstat(descriptor, &socket_status) == 0
            && S_ISSOCK(socket_status.st_mode)
            && socket_status.st_ino != 0
            && getsockopt(descriptor, SOL_SOCKET, SO_TYPE, &socket_type, &option_length) == 0
            && socket_type == SOCK_STREAM) {
        option_length = sizeof(int);
        if (getsockopt(descriptor, SOL_SOCKET, SO_ACCEPTCONN, &accepting_connections, &option_length) == 0
                && accepting_connections == 1
                && getsockname(descriptor, (struct sockaddr *)&local_address, &local_address_length) == 0) {
            if (local_address.ss_family == AF_INET
                    && local_address_length >= sizeof(struct sockaddr_in)
                    && (requested_length == 0 || requested_length == 4)) {
                const struct sockaddr_in *ipv4 = (const struct sockaddr_in *)&local_address;
                const unsigned char *address = (const unsigned char *)&ipv4->sin_addr;
                unsigned int port = ntohs(ipv4->sin_port);
                verified = port != 0
                        && (requested_port == 0 || port == (unsigned int)requested_port)
                        && (requested_length == 0
                                ? ipv4->sin_addr.s_addr == htonl(INADDR_ANY)
                                : memcmp(requested_bytes, address, 4) == 0);
                if (verified) {
                    frame[1] = 4;
                    frame[2] = (unsigned char)(port >> 8);
                    frame[3] = (unsigned char)port;
                    memcpy(&frame[4], address, 4);
                }
            } else if (local_address.ss_family == AF_INET6
                    && local_address_length >= sizeof(struct sockaddr_in6)
                    && (requested_length == 0 || requested_length == 4 || requested_length == 16)) {
                const struct sockaddr_in6 *ipv6 = (const struct sockaddr_in6 *)&local_address;
                const unsigned char *address = (const unsigned char *)&ipv6->sin6_addr;
                unsigned int port = ntohs(ipv6->sin6_port);
                int requested_address_matches = requested_length == 0
                        ? IN6_IS_ADDR_UNSPECIFIED(&ipv6->sin6_addr)
                        : requested_length == 16
                                ? memcmp(requested_bytes, address, 16) == 0
                                : IN6_IS_ADDR_V4MAPPED(&ipv6->sin6_addr)
                                        && memcmp(requested_bytes, address + 12, 4) == 0;
                verified = port != 0
                        && ipv6->sin6_scope_id == 0
                        && (requested_port == 0 || port == (unsigned int)requested_port)
                        && requested_address_matches;
                if (verified) {
                    frame[1] = 6;
                    frame[2] = (unsigned char)(port >> 8);
                    frame[3] = (unsigned char)port;
                    memcpy(&frame[4], address, 16);
                }
            }
            if (verified) {
                uint64_t inode = (uint64_t)socket_status.st_ino;
                for (unsigned int index = 0; index < 8; index++) {
                    frame[20 + index] = (unsigned char)(inode >> (56 - index * 8));
                }
            }
        }
    }
    int saved_errno = errno;
    (void)close(descriptor);
    errno = saved_errno;
    return verified ? 0 : -1;
}

static void JNICALL report_authenticated_bind_v2(
        JNIEnv *environment, jclass owner, jobject channel, jobject requested_address, jint requested_port) {
    if (!server_properties_evidence_enabled
            || require_authenticated_readiness_sink_caller(
                    environment, owner,
                    "reportAuthenticatedBindV2", "(Ljava/lang/Object;Ljava/net/InetAddress;I)V",
                    "authenticatedBind", "(Ljava/lang/Object;Ljava/net/InetAddress;I)V") != 0) {
        return;
    }
    if (channel == NULL) {
        throw_io_failure(environment, "authenticated-bind channel is absent");
        return;
    }
    unsigned char frame[28] = {0};
    frame[0] = 'B';
    if (verify_kernel_server_channel(
                environment, channel, requested_address, requested_port, frame) != 0) {
        throw_io_failure(environment, "Minecraft channel is not the requested live kernel TCP listener");
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock authenticated-v2 readiness writer");
        return;
    }
    if (readiness_protocol != 1 || readiness_failed || !hook_record_sent || !redirect_record_sent
            || !effective_properties_record_sent || !server_properties_evidence_input_verified
            || bind_record_sent || !readiness_magic_sent) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "authenticated-bind record is uninitialized, out of order, or duplicated");
        return;
    }
    bind_record_sent = 1;
    if (write_all(readiness_descriptor, frame, sizeof(frame)) != 0) {
        bind_record_sent = 3;
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "cannot write authenticated-bind evidence to the supervisor");
        return;
    }
    if (pthread_mutex_unlock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot release authenticated-v2 readiness writer");
    }
}

static void JNICALL report_server_setup_v2(JNIEnv *environment, jclass owner, jboolean started) {
    if (!server_properties_evidence_enabled
            || require_authenticated_readiness_sink_caller(
                    environment, owner,
                    "reportServerSetupV2", "(Z)V",
                    "serverSetup", "(Z)V") != 0) {
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock terminal authenticated-v2 readiness writer");
        return;
    }
    if (readiness_protocol != 1 || readiness_failed || !hook_record_sent || !redirect_record_sent
            || !effective_properties_record_sent || !server_properties_evidence_input_verified
            || !bind_record_sent || bind_record_sent != 1 || server_setup_record_sent
            || !readiness_magic_sent || readiness_descriptor < 0) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "server-setup terminal record is uninitialized, out of order, or duplicated");
        return;
    }
    const unsigned char terminal = started == JNI_TRUE ? 'D' : 'S';
    if (write_all(readiness_descriptor, &terminal, 1) != 0) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "cannot write authenticated-v2 terminal readiness record");
        return;
    }
    server_setup_record_sent = 1;
    int terminal_descriptor = readiness_descriptor;
    readiness_descriptor = -1;
    if (close(terminal_descriptor) != 0) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "cannot close authenticated-v2 readiness pipe after its terminal record");
        return;
    }
    if (pthread_mutex_unlock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot release terminal authenticated-v2 readiness writer");
    }
}

static void JNICALL report_effective_properties_v2(
        JNIEnv *environment, jclass owner, jbyteArray payload) {
    if (!server_properties_evidence_enabled
            || require_authenticated_readiness_sink_caller(
                    environment, owner,
                    "reportEffectivePropertiesV2", "([B)V",
                    "flushStagedEffectiveProperties", "()V") != 0) {
        return;
    }
    if (payload == NULL || (*environment)->GetArrayLength(environment, payload) != 128) {
        throw_io_failure(environment, "authenticated-v2 effective-properties payload must contain 128 bytes");
        return;
    }
    unsigned char bytes[128];
    (*environment)->GetByteArrayRegion(environment, payload, 0, 128, (jbyte *)bytes);
    if ((*environment)->ExceptionCheck(environment)) return;
    for (size_t index = 0; index < sizeof(bytes); index++) {
        if (hex_digit_value(bytes[index]) < 0) {
            throw_io_failure(environment, "authenticated-v2 properties payload must be lowercase ASCII hexadecimal");
            return;
        }
    }
    for (size_t index = 0; index < 64; index++) {
        if (bytes[64 + index] != (unsigned char)expected_server_properties_input_sha256[index]) {
            throw_io_failure(environment,
                    "authenticated-v2 properties C record does not match the authorized raw input digest");
            return;
        }
    }

    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock authenticated-v2 readiness writer");
        return;
    }
    if (readiness_protocol != 1 || readiness_failed || !hook_record_sent || !redirect_record_sent
            || !server_properties_evidence_input_verified || effective_properties_record_sent
            || !readiness_magic_sent) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment,
                "authenticated-v2 C record requires verified input and the existing H then R records");
        return;
    }
    effective_properties_record_sent = 1;
    const unsigned char marker = 'C';
    if (write_all(readiness_descriptor, &marker, 1) != 0
            || write_all(readiness_descriptor, bytes, sizeof(bytes)) != 0) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "cannot write authenticated-v2 effective-properties record");
        return;
    }
    if (pthread_mutex_unlock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot release authenticated-v2 readiness writer");
    }
}

static void JNICALL verify_authorized_server_properties_input(
        JNIEnv *environment, jclass owner, jstring raw_input_sha256) {
    if (!server_properties_evidence_enabled || readiness_protocol != 1
            || require_authenticated_server_properties_evidence_caller(
                    environment, owner,
                    "verifyAuthorizedServerPropertiesInput",
                    "(Ljava/lang/String;)V",
                    "verifyCapturedServerPropertiesInput",
                    "(Ljava/lang/String;)V") != 0) {
        return;
    }
    if (raw_input_sha256 == NULL
            || (*environment)->GetStringUTFLength(environment, raw_input_sha256) != 64) {
        throw_io_failure(environment, "server-properties raw input SHA-256 is malformed");
        return;
    }
    const char *value = (*environment)->GetStringUTFChars(environment, raw_input_sha256, NULL);
    if (value == NULL) return;
    int valid = 1;
    for (size_t index = 0; index < 64; index++) {
        if (hex_digit_value((unsigned char)value[index]) < 0) {
            valid = 0;
            break;
        }
    }
    if (!valid || strcmp(value, expected_server_properties_input_sha256) != 0) valid = 0;
    (*environment)->ReleaseStringUTFChars(environment, raw_input_sha256, value);
    if (!valid) {
        throw_io_failure(environment,
                "Minecraft server.properties input differs from the supervisor-authorized snapshot");
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock verified server-properties input state");
        return;
    }
    server_properties_evidence_input_verified = 1;
    if (pthread_mutex_unlock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot release verified server-properties input state");
    }
}

static void initialize_readiness_protocol(JNIEnv *environment, jclass owner, jstring version) {
    (void)owner;
    if (version == NULL) {
        throw_io_failure(environment, "readiness protocol version is required");
        return;
    }
    const char *value = (*environment)->GetStringUTFChars(environment, version, NULL);
    if (value == NULL) {
        throw_io_failure(environment, "cannot read readiness protocol version");
        return;
    }
    int parsed_protocol = -1;
    if (strcmp(value, "legacy-v1") == 0) {
        parsed_protocol = 0;
    } else if (strcmp(value, "authenticated-v2") == 0) {
        parsed_protocol = 1;
    }
    (*environment)->ReleaseStringUTFChars(environment, version, value);
    if (parsed_protocol == -1) {
        throw_io_failure(environment, "unknown readiness protocol version");
        return;
    }
    if ((parsed_protocol == 1) != (server_properties_evidence_enabled != 0)) {
        throw_io_failure(environment,
                "authenticated-v2 alone carries the authorized properties digest; legacy-v1 has no C evidence state");
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock readiness protocol state");
        return;
    }
    if (readiness_protocol != -1 || readiness_magic_sent || readiness_failed
            || hook_record_sent || redirect_record_sent || effective_properties_record_sent
            || bind_record_sent || server_setup_record_sent) {
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "readiness protocol was initialized more than once or after evidence");
        return;
    }
    readiness_protocol = parsed_protocol;
    (void)pthread_mutex_unlock(&readiness_mutex);
}

static void write_readiness_record(JNIEnv *environment, char record, int *already_sent) {
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock readiness evidence writer");
        return;
    }
    if (readiness_protocol == -1 || readiness_failed || readiness_descriptor < 0 || *already_sent != 0) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "readiness evidence is uninitialized, duplicated, or already failed");
        return;
    }
    *already_sent = 1;
    if (readiness_protocol == 1 && !readiness_magic_sent) {
        static const unsigned char authenticated_v2_magic[] = {'R', 'S', 'F', 'R', 2};
        if (write_all(readiness_descriptor, authenticated_v2_magic, sizeof(authenticated_v2_magic)) != 0) {
            readiness_failed = 1;
            (void)pthread_mutex_unlock(&readiness_mutex);
            throw_io_failure(environment, "cannot write authenticated-v2 readiness magic to supervisor");
            return;
        }
        readiness_magic_sent = 1;
    }
    const unsigned char wire_record = (unsigned char)record;
    if (write_all(readiness_descriptor, &wire_record, 1) != 0) {
        readiness_failed = 1;
        (void)pthread_mutex_unlock(&readiness_mutex);
        throw_io_failure(environment, "cannot write readiness evidence to supervisor");
        return;
    }
    if (pthread_mutex_unlock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot report world authority readiness to the supervisor");
    }
}

static void JNICALL report_verified_hook_ready(JNIEnv *environment, jclass owner) {
    (void)owner;
    write_readiness_record(environment, 'H', &hook_record_sent);
}

static void JNICALL report_verified_redirect_ready(JNIEnv *environment, jclass owner) {
    (void)owner;
    write_readiness_record(environment, 'R', &redirect_record_sent);
}

static void JNICALL verify_constructed_session_path(
        JNIEnv *environment,
        jclass owner,
        jobject session,
        jint descriptor,
        jclass level_storage_class,
        jboolean verified_knot_loader) {
    if (verified_knot_loader != JNI_TRUE) {
        return;
    }
    if (session == NULL || level_storage_class == NULL || descriptor != world_authority_descriptor
            || (*environment)->IsSameObject(environment, owner, level_storage_class) != JNI_TRUE) {
        throw_io_failure(environment, "constructed Session verification has invalid arguments");
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock the verified Knot class loader state");
        return;
    }
    jobject trusted_loader = expected_knot_loader == NULL
            ? NULL
            : (*environment)->NewLocalRef(environment, expected_knot_loader);
    (void)pthread_mutex_unlock(&readiness_mutex);
    if (trusted_loader == NULL) {
        throw_io_failure(environment, "the verified Knot class loader is unavailable");
        return;
    }
    const char *expected_session_signature = NULL;
    if (class_has_signature(
                agent_jvmti, owner, "Lnet/minecraft/world/level/storage/LevelStorage;")) {
        expected_session_signature = "Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    } else if (class_has_signature(agent_jvmti, owner, "Lnet/minecraft/class_32;")) {
        expected_session_signature = "Lnet/minecraft/class_32$class_5143;";
    } else {
        throw_io_failure(environment, "constructed Session verification came from an unexpected class");
        return;
    }
    jobject storage_loader = NULL;
    if ((*agent_jvmti)->GetClassLoader(agent_jvmti, owner, &storage_loader) != JVMTI_ERROR_NONE
            || (*environment)->IsSameObject(environment, storage_loader, trusted_loader) != JNI_TRUE) {
        throw_io_failure(environment, "constructed Session class was not defined by the verified Knot loader");
        return;
    }
    jclass session_class = (*environment)->GetObjectClass(environment, session);
    if (!class_has_signature(agent_jvmti, session_class, expected_session_signature)) {
        throw_io_failure(environment, "Minecraft returned an unexpected world Session object");
        return;
    }
    jobject session_loader = NULL;
    if ((*agent_jvmti)->GetClassLoader(agent_jvmti, session_class, &session_loader) != JVMTI_ERROR_NONE
            || (*environment)->IsSameObject(environment, session_loader, storage_loader) != JNI_TRUE) {
        throw_io_failure(environment, "world Session was not constructed by the verified Knot loader");
        return;
    }
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock the trusted Session verification callback");
        return;
    }
    jclass callback_class = observer_agent_class == NULL
            ? NULL
            : (jclass)(*environment)->NewLocalRef(environment, observer_agent_class);
    jmethodID callback_method = verify_constructed_session_path_method;
    (void)pthread_mutex_unlock(&readiness_mutex);
    if (callback_class == NULL || callback_method == NULL) {
        throw_io_failure(environment, "the trusted Session verification callback is unavailable");
        return;
    }
    (*environment)->CallStaticVoidMethod(
            environment,
            callback_class,
            callback_method,
            session,
            descriptor,
            level_storage_class);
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
            .name = "initializeProtocol",
            .signature = "(Ljava/lang/String;)V",
            .fnPtr = (void *)initialize_readiness_protocol,
        },
        {
            .name = "configureExpectedKnotLoaderNative",
            .signature = "(Ljava/lang/ClassLoader;)V",
            .fnPtr = (void *)configure_expected_knot_loader,
        },
        {
            .name = "reportSessionHookInstalled",
            .signature = "()V",
            .fnPtr = (void *)report_verified_hook_ready,
        },
        {
            .name = "reportSessionPathRedirected",
            .signature = "()V",
            .fnPtr = (void *)report_verified_redirect_ready,
        },
        {
            .name = "reportEffectivePropertiesV2",
            .signature = "([B)V",
            .fnPtr = (void *)report_effective_properties_v2,
        },
        {
            .name = "reportAuthenticatedBindV2",
            .signature = "(Ljava/lang/Object;Ljava/net/InetAddress;I)V",
            .fnPtr = (void *)report_authenticated_bind_v2,
        },
        {
            .name = "reportServerSetupV2",
            .signature = "(Z)V",
            .fnPtr = (void *)report_server_setup_v2,
        },
    };
    if (strcmp(signature, "Ldev/rsfabric/frontend/observer/NativeReadinessEvidenceSink;") == 0
            && class_is_system_defined(jvmti, environment, prepared_class)) {
        jclass candidate = (jclass)(*environment)->NewGlobalRef(environment, prepared_class);
        if (candidate == NULL) {
            throw_io_failure(environment, "cannot pin the system readiness evidence sink");
        } else if (pthread_mutex_lock(&readiness_mutex) != 0) {
            (*environment)->DeleteGlobalRef(environment, candidate);
            throw_io_failure(environment, "cannot lock the readiness evidence sink state");
        } else {
            if (trusted_readiness_evidence_sink_class == NULL) {
                __atomic_store_n(&trusted_readiness_evidence_sink_class, candidate, __ATOMIC_RELEASE);
                candidate = NULL;
            } else if ((*environment)->IsSameObject(
                               environment, trusted_readiness_evidence_sink_class, prepared_class) != JNI_TRUE) {
                throw_io_failure(environment, "a second system readiness evidence sink was prepared");
            }
            (void)pthread_mutex_unlock(&readiness_mutex);
            if (candidate != NULL) (*environment)->DeleteGlobalRef(environment, candidate);
            if (!(*environment)->ExceptionCheck(environment)
                    && (*environment)->RegisterNatives(
                            environment, prepared_class, readiness_methods,
                            server_properties_evidence_enabled
                                    ? (jint)(sizeof(readiness_methods) / sizeof(readiness_methods[0]))
                                    : (jint)(sizeof(readiness_methods) / sizeof(readiness_methods[0]) - 2))
                            != JNI_OK) {
                throw_io_failure(environment, "cannot register native readiness evidence sink");
            }
        }
    }

    if (strcmp(signature, "Ldev/rsfabric/frontend/observer/PostMixinObserverAgent;") == 0) {
        jmethodID callback = class_is_system_defined(jvmti, environment, prepared_class)
                ? (*environment)->GetStaticMethodID(
                        environment,
                        prepared_class,
                        "verifyAndReportConstructedSessionPath",
                        "(Ljava/lang/Object;ILjava/lang/Class;)V")
                : NULL;
        jobject retained_class = callback == NULL ? NULL : (*environment)->NewGlobalRef(environment, prepared_class);
        if (callback == NULL || retained_class == NULL) {
            throw_io_failure(environment, "cannot retain the trusted Session verification callback");
        } else {
            if (pthread_mutex_lock(&readiness_mutex) != 0) {
                (*environment)->DeleteGlobalRef(environment, retained_class);
                throw_io_failure(environment, "cannot lock the trusted Session verification callback");
            } else {
                if (observer_agent_class == NULL) {
                    observer_agent_class = (jclass)retained_class;
                    verify_constructed_session_path_method = callback;
                    retained_class = NULL;
                }
                (void)pthread_mutex_unlock(&readiness_mutex);
                if (retained_class != NULL) {
                    (*environment)->DeleteGlobalRef(environment, retained_class);
                }
            }
        }
    }

    if (strcmp(signature, "Ldev/rsfabric/bridge/ServerPropertiesEvidence;") == 0
            && class_is_system_defined(jvmti, environment, prepared_class)
            && server_properties_evidence_enabled) {
        jclass candidate = (jclass)(*environment)->NewGlobalRef(environment, prepared_class);
        if (candidate == NULL) {
            throw_io_failure(environment, "cannot pin the system-loader bridge for server-properties evidence");
        } else if (pthread_mutex_lock(&readiness_mutex) != 0) {
            (*environment)->DeleteGlobalRef(environment, candidate);
            throw_io_failure(environment, "cannot lock the server-properties evidence bridge state");
        } else {
            jclass pinned_bridge = __atomic_load_n(
                    &trusted_server_properties_evidence_bridge, __ATOMIC_ACQUIRE);
            if (pinned_bridge == NULL) {
                __atomic_store_n(
                        &trusted_server_properties_evidence_bridge, candidate, __ATOMIC_RELEASE);
                candidate = NULL;
            } else if ((*environment)->IsSameObject(environment, pinned_bridge, prepared_class) != JNI_TRUE) {
                (void)pthread_mutex_unlock(&readiness_mutex);
                (*environment)->DeleteGlobalRef(environment, candidate);
                throw_io_failure(environment, "a second system-loader bridge was prepared");
                candidate = NULL;
            }
            (void)pthread_mutex_unlock(&readiness_mutex);
            if (candidate != NULL) {
                (*environment)->DeleteGlobalRef(environment, candidate);
            }
            JNINativeMethod evidence_methods[] = {
                {
                    .name = "verifyAuthorizedServerPropertiesInput",
                    .signature = "(Ljava/lang/String;)V",
                    .fnPtr = (void *)verify_authorized_server_properties_input,
                },
            };
            if (!(*environment)->ExceptionCheck(environment)
                    && (*environment)->RegisterNatives(
                            environment, prepared_class, evidence_methods,
                            (jint)(sizeof(evidence_methods) / sizeof(evidence_methods[0]))) != JNI_OK) {
                throw_io_failure(environment, "cannot register the private authorized-properties input verifier");
            }
        }
    }

    if (strcmp(signature, "Ldev/rsfabric/bridge/Phase4NativeEventBridge;") == 0
            && class_is_system_defined(jvmti, environment, prepared_class)) {
        JNINativeMethod promotion_methods[] = {
            {
                .name = "onPhase8PromotionWorldStateRestored",
                .signature = "(Ljava/lang/String;Ljava/lang/String;JLjava/lang/String;)V",
                .fnPtr = (void *)report_phase8_promotion_world_state_restored,
            },
            {
                .name = "onPhase8PromotionPlayerRestored",
                .signature = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V",
                .fnPtr = (void *)report_phase8_promotion_player_restored,
            },
        };
        if ((*environment)->RegisterNatives(
                    environment, prepared_class, promotion_methods,
                    (jint)(sizeof(promotion_methods) / sizeof(promotion_methods[0]))) != JNI_OK) {
            throw_io_failure(environment, "cannot register Phase 8 lifecycle evidence callbacks");
        }
    }

    if (strcmp(signature, "Lnet/minecraft/world/level/storage/LevelStorage;") == 0
            || strcmp(signature, "Lnet/minecraft/class_32;") == 0) {
        JNINativeMethod session_path_method = {
            .name = "$rsfabric$verifyConstructedSessionPath$8_3",
            .signature = "(Ljava/lang/Object;ILjava/lang/Class;Z)V",
            .fnPtr = (void *)verify_constructed_session_path,
        };
        if ((*environment)->RegisterNatives(environment, prepared_class, &session_path_method, 1) != JNI_OK) {
            throw_io_failure(environment, "cannot register the constructed Minecraft Session verifier");
        }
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
    int parsed_snapshot_descriptor = -1;
    char *snapshot_option = strstr(options, ",snapshot_fd=");
    if (snapshot_option != NULL) {
        if (strstr(snapshot_option + 1, ",snapshot_fd=") != NULL
                || strchr(snapshot_option + 1, ',') != NULL) {
            return fail_agent_load("snapshot descriptor option is duplicated or not final", 0);
        }
        *snapshot_option = '\0';
        if (parse_descriptor(snapshot_option + sizeof(",snapshot_fd=") - 1,
                &parsed_snapshot_descriptor) != 0) {
            return fail_agent_load("snapshot descriptor must be an unsigned decimal value", 0);
        }
    }
    char *first_separator = strchr(options, ',');
    char *second_separator = first_separator == NULL ? NULL : strchr(first_separator + 1, ',');
    char *third_separator = second_separator == NULL ? NULL : strchr(second_separator + 1, ',');
    char *fourth_separator = third_separator == NULL ? NULL : strchr(third_separator + 1, ',');
    char *fifth_separator = fourth_separator == NULL ? NULL : strchr(fourth_separator + 1, ',');
    if (first_separator == NULL || second_separator == NULL
            || (fifth_separator != NULL && strchr(fifth_separator + 1, ',') != NULL)) {
        return fail_agent_load(
                "expected authority_fd,readiness_fd,config_fd[,authorized_raw_sha256[,properties_fd[,lifecycle_fd]]]", 0);
    }
    *first_separator = '\0';
    *second_separator = '\0';
    if (third_separator != NULL) *third_separator = '\0';
    if (fourth_separator != NULL) *fourth_separator = '\0';
    if (fifth_separator != NULL) *fifth_separator = '\0';
    int authority_descriptor;
    int parsed_readiness_descriptor;
    int parsed_config_descriptor;
    int parsed_properties_descriptor = -1;
    int parsed_lifecycle_descriptor = -1;
    if (parse_descriptor(options, &authority_descriptor) != 0
            || parse_descriptor(first_separator + 1, &parsed_readiness_descriptor) != 0
            || parse_descriptor(second_separator + 1, &parsed_config_descriptor) != 0) {
        return fail_agent_load("descriptor tuple must contain unsigned decimal values", 0);
    }
    if (fourth_separator != NULL
            && (third_separator == NULL
                    || parse_descriptor(fourth_separator + 1, &parsed_properties_descriptor) != 0)) {
        return fail_agent_load("server.properties descriptor requires authenticated-v2 options", 0);
    }
    if (fifth_separator != NULL
            && (fourth_separator == NULL
                    || parse_descriptor(fifth_separator + 1, &parsed_lifecycle_descriptor) != 0)) {
        return fail_agent_load("lifecycle evidence descriptor requires authenticated-v2 options", 0);
    }
    if (third_separator != NULL) {
        const char *expected_hash = third_separator + 1;
        if (strlen(expected_hash) != 64) {
            return fail_agent_load("authenticated-v2 needs an authorized raw SHA-256", 0);
        }
        for (size_t index = 0; index < 64; index++) {
            unsigned char character = (unsigned char)expected_hash[index];
            if (!((character >= '0' && character <= '9') || (character >= 'a' && character <= 'f'))) {
                return fail_agent_load("authorized raw SHA-256 must be lowercase hexadecimal", 0);
            }
        }
        memcpy(expected_server_properties_input_sha256, expected_hash, 65);
        server_properties_evidence_enabled = 1;
    }
    if (authority_descriptor == parsed_readiness_descriptor
            || authority_descriptor == parsed_config_descriptor
            || parsed_readiness_descriptor == parsed_config_descriptor) {
        return fail_agent_load("authority, readiness and config descriptors must be distinct", 0);
    }
    if (parsed_properties_descriptor >= 0
            && (parsed_properties_descriptor == authority_descriptor
                    || parsed_properties_descriptor == parsed_readiness_descriptor
                    || parsed_properties_descriptor == parsed_config_descriptor)) {
        return fail_agent_load("server.properties descriptor must be distinct from authority/readiness/config", 0);
    }
    if (parsed_lifecycle_descriptor >= 0
            && (parsed_lifecycle_descriptor == authority_descriptor
                    || parsed_lifecycle_descriptor == parsed_readiness_descriptor
                    || parsed_lifecycle_descriptor == parsed_config_descriptor
                    || parsed_lifecycle_descriptor == parsed_properties_descriptor)) {
        return fail_agent_load("lifecycle evidence descriptor must be distinct", 0);
    }
    if (parsed_snapshot_descriptor >= 0
            && (parsed_snapshot_descriptor == authority_descriptor
                    || parsed_snapshot_descriptor == parsed_readiness_descriptor
                    || parsed_snapshot_descriptor == parsed_config_descriptor
                    || parsed_snapshot_descriptor == parsed_properties_descriptor
                    || parsed_snapshot_descriptor == parsed_lifecycle_descriptor)) {
        return fail_agent_load("launch snapshot lifetime descriptor must be distinct", 0);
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

    if (parsed_lifecycle_descriptor >= 0) {
        struct stat lifecycle_metadata;
        if (fstat(parsed_lifecycle_descriptor, &lifecycle_metadata) == -1) {
            return fail_agent_load("cannot inspect inherited lifecycle evidence descriptor", errno);
        }
        if (!S_ISFIFO(lifecycle_metadata.st_mode)) {
            return fail_agent_load("inherited lifecycle evidence descriptor is not a pipe", 0);
        }
        int lifecycle_flags = fcntl(parsed_lifecycle_descriptor, F_GETFL);
        if (lifecycle_flags == -1 || (lifecycle_flags & O_ACCMODE) != O_WRONLY) {
            return fail_agent_load("inherited lifecycle evidence descriptor is not write-only", errno);
        }
    }

    if (parsed_snapshot_descriptor >= 0) {
        struct stat snapshot_metadata;
        if (fstat(parsed_snapshot_descriptor, &snapshot_metadata) == -1) {
            return fail_agent_load("cannot inspect inherited launch snapshot lifetime descriptor", errno);
        }
        if (!S_ISREG(snapshot_metadata.st_mode)
                || (snapshot_metadata.st_mode & (S_IWUSR | S_IWGRP | S_IWOTH)) != 0) {
            return fail_agent_load(
                    "launch snapshot lifetime descriptor is not a read-only regular file", 0);
        }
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

    if (parsed_properties_descriptor >= 0) {
        struct stat properties_metadata;
        if (fstat(parsed_properties_descriptor, &properties_metadata) == -1) {
            return fail_agent_load("cannot inspect inherited server.properties descriptor", errno);
        }
        if (!S_ISREG(properties_metadata.st_mode)) {
            return fail_agent_load("inherited server.properties descriptor is not a regular file", 0);
        }
        int properties_seals = fcntl(parsed_properties_descriptor, F_GET_SEALS);
        if (properties_seals == -1
                || (properties_seals & required_config_seals) != required_config_seals) {
            return fail_agent_load("inherited server.properties descriptor is not immutably sealed", errno);
        }
    }

    if (set_close_on_exec(authority_descriptor, "authority descriptor") != 0
            || set_close_on_exec(parsed_readiness_descriptor, "readiness descriptor") != 0
            || set_close_on_exec(parsed_config_descriptor, "Loom config descriptor") != 0
            || (parsed_properties_descriptor >= 0
                    && set_close_on_exec(parsed_properties_descriptor, "server.properties descriptor") != 0)
            || (parsed_lifecycle_descriptor >= 0
                    && set_close_on_exec(parsed_lifecycle_descriptor, "lifecycle evidence descriptor") != 0)
            || (parsed_snapshot_descriptor >= 0
                    && set_close_on_exec(parsed_snapshot_descriptor, "launch snapshot lifetime descriptor") != 0)) {
        return JNI_ERR;
    }
    readiness_descriptor = parsed_readiness_descriptor;
    config_descriptor = parsed_config_descriptor;
    lifecycle_evidence_descriptor = parsed_lifecycle_descriptor;
    world_authority_descriptor = authority_descriptor;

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
            "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_SET fd=%d readiness_fd=%d config_fd=%d snapshot_fd=%d properties_v2=%s\n",
            authority_descriptor,
            parsed_readiness_descriptor,
            config_descriptor,
            parsed_snapshot_descriptor,
            server_properties_evidence_enabled ? "enabled" : "disabled");
    return JNI_OK;
}
