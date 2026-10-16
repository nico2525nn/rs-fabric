#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L

#include <jni.h>
#include <jvmti.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static jvmtiEnv *agent_jvmti;
static int readiness_descriptor = -1;
static int config_descriptor = -1;
static int hook_record_sent;
static int redirect_record_sent;
static int loaded_properties_record_sent;
static int minecraft_server_ready_record_sent;
static int promotion_state_record_sent;
static int promotion_player_record_sent;
static jclass trusted_phase4_native_event_bridge;
static jclass trusted_world_authority_transformer;
static jclass trusted_level_storage;

static void throw_io_failure(JNIEnv *environment, const char *message);

static void clear_pending_exception(JNIEnv *environment) {
    if ((*environment)->ExceptionCheck(environment)) {
        (*environment)->ExceptionClear(environment);
    }
}

static jobject get_system_class_loader(JNIEnv *environment) {
    jclass class_loader = (*environment)->FindClass(environment, "java/lang/ClassLoader");
    if (class_loader == NULL) {
        clear_pending_exception(environment);
        return NULL;
    }
    jmethodID get_system_loader = (*environment)->GetStaticMethodID(
            environment, class_loader, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    if (get_system_loader == NULL) {
        clear_pending_exception(environment);
        (*environment)->DeleteLocalRef(environment, class_loader);
        return NULL;
    }
    jobject system_loader = (*environment)->CallStaticObjectMethod(environment, class_loader, get_system_loader);
    (*environment)->DeleteLocalRef(environment, class_loader);
    if ((*environment)->ExceptionCheck(environment)) {
        clear_pending_exception(environment);
        return NULL;
    }
    return system_loader;
}

static jobject get_defining_class_loader(JNIEnv *environment, jclass type) {
    jclass class_class = (*environment)->FindClass(environment, "java/lang/Class");
    if (class_class == NULL) {
        clear_pending_exception(environment);
        return NULL;
    }
    jmethodID get_class_loader = (*environment)->GetMethodID(
            environment, class_class, "getClassLoader", "()Ljava/lang/ClassLoader;");
    if (get_class_loader == NULL) {
        clear_pending_exception(environment);
        (*environment)->DeleteLocalRef(environment, class_class);
        return NULL;
    }
    jobject loader = (*environment)->CallObjectMethod(environment, type, get_class_loader);
    (*environment)->DeleteLocalRef(environment, class_class);
    if ((*environment)->ExceptionCheck(environment)) {
        clear_pending_exception(environment);
        return NULL;
    }
    return loader;
}

static int class_is_defined_by_system_loader(JNIEnv *environment, jclass type) {
    jobject system_loader = get_system_class_loader(environment);
    jobject defining_loader = get_defining_class_loader(environment, type);
    if (system_loader == NULL || defining_loader == NULL) {
        if (system_loader != NULL) (*environment)->DeleteLocalRef(environment, system_loader);
        if (defining_loader != NULL) (*environment)->DeleteLocalRef(environment, defining_loader);
        return 0;
    }
    int trusted = (*environment)->IsSameObject(environment, system_loader, defining_loader);
    (*environment)->DeleteLocalRef(environment, system_loader);
    (*environment)->DeleteLocalRef(environment, defining_loader);
    return trusted;
}

static int class_is_defined_by_verified_knot_loader(JNIEnv *environment, jclass type) {
    jobject system_loader = get_system_class_loader(environment);
    jobject defining_loader = get_defining_class_loader(environment, type);
    if (system_loader == NULL || defining_loader == NULL) {
        if (system_loader != NULL) (*environment)->DeleteLocalRef(environment, system_loader);
        if (defining_loader != NULL) (*environment)->DeleteLocalRef(environment, defining_loader);
        return 0;
    }
    jclass loader_type = (*environment)->GetObjectClass(environment, defining_loader);
    jobject loader_type_defining_loader = loader_type == NULL
            ? NULL
            : get_defining_class_loader(environment, loader_type);
    char *loader_signature = NULL;
    char *loader_generic_signature = NULL;
    int knot_type = loader_type != NULL
            && (*agent_jvmti)->GetClassSignature(
                    agent_jvmti, loader_type, &loader_signature, &loader_generic_signature) == JVMTI_ERROR_NONE
            && loader_signature != NULL
            && strcmp(loader_signature, "Lnet/fabricmc/loader/impl/launch/knot/KnotClassLoader;") == 0;
    int trusted = knot_type
            && loader_type_defining_loader != NULL
            && (*environment)->IsSameObject(environment, system_loader, loader_type_defining_loader);
    if (loader_signature != NULL) {
        (*agent_jvmti)->Deallocate(agent_jvmti, (unsigned char *)loader_signature);
    }
    if (loader_generic_signature != NULL) {
        (*agent_jvmti)->Deallocate(agent_jvmti, (unsigned char *)loader_generic_signature);
    }
    if (loader_type_defining_loader != NULL) {
        (*environment)->DeleteLocalRef(environment, loader_type_defining_loader);
    }
    if (loader_type != NULL) (*environment)->DeleteLocalRef(environment, loader_type);
    (*environment)->DeleteLocalRef(environment, system_loader);
    (*environment)->DeleteLocalRef(environment, defining_loader);
    return trusted;
}

static jclass pin_class(JNIEnv *environment, jclass *slot, jclass type) {
    jclass pinned = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (pinned != NULL) {
        return (*environment)->IsSameObject(environment, pinned, type) ? pinned : NULL;
    }
    jclass global = (jclass)(*environment)->NewGlobalRef(environment, type);
    if (global == NULL) {
        clear_pending_exception(environment);
        return NULL;
    }
    jclass expected = NULL;
    if (!__atomic_compare_exchange_n(slot, &expected, global, 0, __ATOMIC_RELEASE, __ATOMIC_ACQUIRE)) {
        (*environment)->DeleteGlobalRef(environment, global);
        pinned = expected;
    } else {
        pinned = global;
    }
    return (*environment)->IsSameObject(environment, pinned, type) ? pinned : NULL;
}

static int require_exact_native_owner(
        JNIEnv *environment, jclass owner, jclass *trusted_owner, const char *message) {
    jclass pinned = __atomic_load_n(trusted_owner, __ATOMIC_ACQUIRE);
    if (pinned != NULL && (*environment)->IsSameObject(environment, pinned, owner)) {
        return 0;
    }
    jclass exception_class = (*environment)->FindClass(environment, "java/lang/SecurityException");
    if (exception_class != NULL) {
        (*environment)->ThrowNew(environment, exception_class, message);
    }
    return -1;
}

static jmethodID trusted_world_authority_verifier(JNIEnv *environment) {
    jclass bridge = __atomic_load_n(&trusted_phase4_native_event_bridge, __ATOMIC_ACQUIRE);
    if (bridge == NULL) {
        return NULL;
    }
    return (*environment)->GetStaticMethodID(
            environment,
            bridge,
            "requireAuthenticatedWorldAuthorityNativeCallback",
            "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;"
                    "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
}

static int is_trusted_world_authority_owner(JNIEnv *environment, jclass owner) {
    jclass bridge = __atomic_load_n(&trusted_phase4_native_event_bridge, __ATOMIC_ACQUIRE);
    if (bridge == NULL) {
        return 0;
    }
    jmethodID verifier = (*environment)->GetStaticMethodID(
            environment, bridge, "isTrustedWorldAuthorityNativeOwner", "(Ljava/lang/Class;)Z");
    if (verifier == NULL) {
        clear_pending_exception(environment);
        return 0;
    }
    jboolean trusted = (*environment)->CallStaticBooleanMethod(environment, bridge, verifier, owner);
    if ((*environment)->ExceptionCheck(environment)) {
        clear_pending_exception(environment);
        return 0;
    }
    return trusted == JNI_TRUE;
}

static jint register_natives(
        JNIEnv *environment, jclass type, const JNINativeMethod *methods, jint method_count) {
    jint result = (*environment)->RegisterNatives(environment, type, (JNINativeMethod *)methods, method_count);
    if (result != JNI_OK || (*environment)->ExceptionCheck(environment)) {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_NATIVE_REGISTRATION_FAILED result=%d\n", (int)result);
        clear_pending_exception(environment);
        return JNI_ERR;
    }
    return JNI_OK;
}

static int require_authenticated_phase8_caller(
        JNIEnv *environment,
        jclass owner,
        const char *native_method,
        const char *native_descriptor,
        const char *wrapper_method,
        const char *wrapper_descriptor) {
    if (require_exact_native_owner(
                environment,
                owner,
                &trusted_phase4_native_event_bridge,
                "Phase 8 JNI callback owner is not the pinned system-loader bridge")
            != 0) {
        return -1;
    }
    jclass bridge = __atomic_load_n(&trusted_phase4_native_event_bridge, __ATOMIC_ACQUIRE);
    jmethodID authenticate = (*environment)->GetStaticMethodID(
            environment,
            bridge,
            "requireAuthenticatedNativeCallback",
            "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
    if (authenticate == NULL) {
        if (!(*environment)->ExceptionCheck(environment)) {
            throw_io_failure(environment, "authenticated Phase 8 JNI caller verifier is unavailable");
        }
        return -1;
    }
    jstring native_method_name = (*environment)->NewStringUTF(environment, native_method);
    jstring native_method_signature = (*environment)->NewStringUTF(environment, native_descriptor);
    jstring wrapper_method_name = (*environment)->NewStringUTF(environment, wrapper_method);
    jstring wrapper_method_signature = (*environment)->NewStringUTF(environment, wrapper_descriptor);
    if (native_method_name == NULL || native_method_signature == NULL
            || wrapper_method_name == NULL || wrapper_method_signature == NULL) {
        return -1;
    }
    (*environment)->CallStaticVoidMethod(
            environment,
            bridge,
            authenticate,
            native_method_name,
            native_method_signature,
            wrapper_method_name,
            wrapper_method_signature);
    return (*environment)->ExceptionCheck(environment) ? -1 : 0;
}

static int require_authenticated_world_authority_caller(
        JNIEnv *environment,
        jclass owner,
        const char *native_method,
        const char *native_descriptor,
        const char *wrapper_method,
        const char *wrapper_descriptor,
        const char *caller_method,
        const char *caller_descriptor) {
    jclass *expected_owner = NULL;
    if (strcmp(native_method, "signalVerifiedHookReady") == 0) {
        expected_owner = &trusted_world_authority_transformer;
    } else if (strcmp(native_method, "$rsfabric$signalVerifiedRedirectReady$8_3") == 0) {
        expected_owner = &trusted_level_storage;
    }
    if (expected_owner == NULL) {
        throw_io_failure(environment, "unknown world authority JNI callback");
        return -1;
    }
    if (require_exact_native_owner(
                environment,
                owner,
                expected_owner,
                "world authority callback owner is not the pinned runtime class")
            != 0) {
        return -1;
    }
    jmethodID authenticate = trusted_world_authority_verifier(environment);
    if (authenticate == NULL) {
        if (!(*environment)->ExceptionCheck(environment))
            throw_io_failure(environment, "pinned world authority JNI caller verifier is unavailable");
        return -1;
    }
    jclass bridge = __atomic_load_n(&trusted_phase4_native_event_bridge, __ATOMIC_ACQUIRE);
    jstring native_method_name = (*environment)->NewStringUTF(environment, native_method);
    jstring native_method_signature = (*environment)->NewStringUTF(environment, native_descriptor);
    jstring wrapper_method_name = (*environment)->NewStringUTF(environment, wrapper_method);
    jstring wrapper_method_signature = (*environment)->NewStringUTF(environment, wrapper_descriptor);
    jstring caller_method_name = (*environment)->NewStringUTF(environment, caller_method);
    jstring caller_method_signature = (*environment)->NewStringUTF(environment, caller_descriptor);
    if (native_method_name == NULL || native_method_signature == NULL
            || wrapper_method_name == NULL || wrapper_method_signature == NULL
            || caller_method_name == NULL || caller_method_signature == NULL) {
        return -1;
    }
    (*environment)->CallStaticVoidMethod(
            environment,
            bridge,
            authenticate,
            owner,
            native_method_name,
            native_method_signature,
            wrapper_method_name,
            wrapper_method_signature,
            caller_method_name,
            caller_method_signature);
    return (*environment)->ExceptionCheck(environment) ? -1 : 0;
}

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

static void JNICALL report_verified_hook_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_world_authority_caller(
                environment,
                owner,
                "signalVerifiedHookReady",
                "()V",
                "transform",
                "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                        "Ljava/security/ProtectionDomain;[B)[B",
                "",
                "")
            != 0) {
        return;
    }
    write_readiness_record(environment, 'H', &hook_record_sent);
}

static void JNICALL report_minecraft_server_properties_loaded(
        JNIEnv *environment,
        jclass owner,
        jstring loaded_properties_digest,
        jstring raw_server_properties_sha256) {
    if (require_authenticated_phase8_caller(
                environment,
                owner,
                "onMinecraftServerPropertiesLoaded",
            "(Ljava/lang/String;Ljava/lang/String;)V",
                "reportMinecraftServerPropertiesLoaded",
                "(Ljava/lang/Object;)V")
            != 0) {
        return;
    }
    if (__atomic_exchange_n(&loaded_properties_record_sent, 1, __ATOMIC_SEQ_CST) != 0) {
        return;
    }
    if (loaded_properties_digest == NULL
            || raw_server_properties_sha256 == NULL
            || (*environment)->GetStringUTFLength(environment, loaded_properties_digest) != 64
            || (*environment)->GetStringUTFLength(environment, raw_server_properties_sha256) != 64) {
        loaded_properties_record_sent = 0;
        throw_io_failure(environment, "Minecraft server.properties readiness digest is invalid");
        return;
    }
    const char *digest = (*environment)->GetStringUTFChars(environment, loaded_properties_digest, NULL);
    if (digest == NULL) {
        loaded_properties_record_sent = 0;
        return;
    }
    const char *raw_digest = (*environment)->GetStringUTFChars(
            environment, raw_server_properties_sha256, NULL);
    if (raw_digest == NULL) {
        (*environment)->ReleaseStringUTFChars(environment, loaded_properties_digest, digest);
        loaded_properties_record_sent = 0;
        return;
    }
    char frame[129];
    frame[0] = 'C';
    for (size_t index = 0; index < 64; index++) {
        unsigned char character = (unsigned char)digest[index];
        unsigned char raw_character = (unsigned char)raw_digest[index];
        if (!((character >= '0' && character <= '9')
                || (character >= 'a' && character <= 'f'))
                || !((raw_character >= '0' && raw_character <= '9')
                        || (raw_character >= 'a' && raw_character <= 'f'))) {
            (*environment)->ReleaseStringUTFChars(environment, raw_server_properties_sha256, raw_digest);
            (*environment)->ReleaseStringUTFChars(environment, loaded_properties_digest, digest);
            loaded_properties_record_sent = 0;
            throw_io_failure(environment, "Minecraft server.properties readiness digests are not lowercase SHA-256");
            return;
        }
        frame[index + 1] = (char)character;
        frame[index + 65] = (char)raw_character;
    }
    (*environment)->ReleaseStringUTFChars(environment, raw_server_properties_sha256, raw_digest);
    (*environment)->ReleaseStringUTFChars(environment, loaded_properties_digest, digest);

    ssize_t written;
    do {
        written = write(readiness_descriptor, frame, sizeof(frame));
    } while (written == -1 && errno == EINTR);
    if (written != (ssize_t)sizeof(frame)) {
        loaded_properties_record_sent = 0;
        throw_io_failure(environment, "cannot report loaded server.properties to the supervisor");
    }
}

static void JNICALL report_minecraft_server_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_phase8_caller(
                environment,
                owner,
                "onMinecraftServerReady",
                "()V",
                "reportMinecraftServerDone",
                "(Ljava/lang/Object;)V")
            != 0) {
        return;
    }
    write_readiness_record(environment, 'D', &minecraft_server_ready_record_sent);
}

static void JNICALL report_verified_redirect_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_world_authority_caller(
                environment,
                owner,
                "$rsfabric$signalVerifiedRedirectReady$8_3",
                "()V",
                "$rsfabric$redirectWorldSessionPath$8_3",
                "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;",
                "createSession",
                "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;")
            != 0) {
        return;
    }
    write_readiness_record(environment, 'R', &redirect_record_sent);
}

static int promotion_full_java_readiness_enabled(void) {
    const char *enabled = getenv("RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA");
    return enabled != NULL && strcmp(enabled, "1") == 0;
}

static void JNICALL report_promotion_world_state_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_phase8_caller(
                environment,
                owner,
                "onPhase8PromotionWorldStateRestored",
                "()V",
                "phase8PromotionWorldStateRestored",
                "(Ljava/lang/Object;)V")
            != 0) {
        return;
    }
    if (promotion_full_java_readiness_enabled()) {
        write_readiness_record(environment, 'S', &promotion_state_record_sent);
    }
}

static void JNICALL report_promotion_player_ready(JNIEnv *environment, jclass owner) {
    if (require_authenticated_phase8_caller(
                environment,
                owner,
                "onPhase8PromotionPlayerRestored",
                "()V",
                "phase8PromotionPlayerRestored",
                "(Ljava/lang/Object;)V")
            != 0) {
        return;
    }
    if (promotion_full_java_readiness_enabled()) {
        write_readiness_record(environment, 'P', &promotion_player_record_sent);
    }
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

    JNINativeMethod authority_methods[] = {
        {
            .name = "signalVerifiedHookReady",
            .signature = "()V",
            .fnPtr = (void *)report_verified_hook_ready,
        },
    };
    JNINativeMethod redirect_method = {
        .name = "$rsfabric$signalVerifiedRedirectReady$8_3",
        .signature = "()V",
        .fnPtr = (void *)report_verified_redirect_ready,
    };
    JNINativeMethod promotion_methods[] = {
        {
            .name = "onMinecraftServerPropertiesLoaded",
            .signature = "(Ljava/lang/String;Ljava/lang/String;)V",
            .fnPtr = (void *)report_minecraft_server_properties_loaded,
        },
        {
            .name = "onMinecraftServerReady",
            .signature = "()V",
            .fnPtr = (void *)report_minecraft_server_ready,
        },
        {
            .name = "onPhase8PromotionWorldStateRestored",
            .signature = "()V",
            .fnPtr = (void *)report_promotion_world_state_ready,
        },
        {
            .name = "onPhase8PromotionPlayerRestored",
            .signature = "()V",
            .fnPtr = (void *)report_promotion_player_ready,
        },
    };
    if (strcmp(signature, "Ldev/rsfabric/frontend/observer/WorldAuthoritySessionTransformer;") == 0
            && class_is_defined_by_system_loader(environment, prepared_class)
            && pin_class(environment, &trusted_world_authority_transformer, prepared_class) != NULL) {
        (void)register_natives(
                environment,
                prepared_class,
                authority_methods,
                (jint)(sizeof(authority_methods) / sizeof(authority_methods[0])));
    } else if (strcmp(signature, "Lnet/minecraft/world/level/storage/LevelStorage;") == 0) {
        if (class_is_defined_by_verified_knot_loader(environment, prepared_class)
                && is_trusted_world_authority_owner(environment, prepared_class)
                && pin_class(environment, &trusted_level_storage, prepared_class) != NULL) {
            (void)register_natives(environment, prepared_class, &redirect_method, 1);
        }
    } else if (strcmp(signature, "Ldev/rsfabric/bridge/Phase4NativeEventBridge;") == 0
            && class_is_defined_by_system_loader(environment, prepared_class)
            && pin_class(environment, &trusted_phase4_native_event_bridge, prepared_class) != NULL) {
        (void)register_natives(
                environment,
                prepared_class,
                promotion_methods,
                (jint)(sizeof(promotion_methods) / sizeof(promotion_methods[0])));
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
    if (first_separator == NULL || second_separator == NULL || strchr(second_separator + 1, ',') != NULL) {
        return fail_agent_load("expected authority_fd,readiness_fd,config_fd descriptor tuple", 0);
    }
    *first_separator = '\0';
    *second_separator = '\0';
    int authority_descriptor;
    int parsed_readiness_descriptor;
    int parsed_config_descriptor;
    if (parse_descriptor(options, &authority_descriptor) != 0
            || parse_descriptor(first_separator + 1, &parsed_readiness_descriptor) != 0
            || parse_descriptor(second_separator + 1, &parsed_config_descriptor) != 0) {
        return fail_agent_load("descriptor tuple must contain unsigned decimal values", 0);
    }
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
    return JNI_OK;
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *vm) {
    JNIEnv *environment = NULL;
    if ((*vm)->GetEnv(vm, (void **)&environment, JNI_VERSION_1_6) != JNI_OK || environment == NULL) {
        return;
    }
    jclass bridge = __atomic_exchange_n(&trusted_phase4_native_event_bridge, NULL, __ATOMIC_ACQ_REL);
    jclass transformer = __atomic_exchange_n(&trusted_world_authority_transformer, NULL, __ATOMIC_ACQ_REL);
    jclass level_storage = __atomic_exchange_n(&trusted_level_storage, NULL, __ATOMIC_ACQ_REL);
    if (bridge != NULL) (*environment)->DeleteGlobalRef(environment, bridge);
    if (transformer != NULL) (*environment)->DeleteGlobalRef(environment, transformer);
    if (level_storage != NULL) (*environment)->DeleteGlobalRef(environment, level_storage);
}
