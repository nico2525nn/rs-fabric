#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L

#include <jni.h>
#include <jvmti.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

static jvmtiEnv *agent_jvmti;
static int readiness_descriptor = -1;
static int config_descriptor = -1;
static pthread_mutex_t readiness_mutex = PTHREAD_MUTEX_INITIALIZER;
static int readiness_protocol = -1;
static int readiness_magic_sent;
static int readiness_failed;
static int hook_record_sent;
static int redirect_record_sent;
static int world_authority_descriptor = -1;
static jobject expected_knot_loader;
static jclass observer_agent_class;
static jmethodID verify_constructed_session_path_method;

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
    if (pthread_mutex_lock(&readiness_mutex) != 0) {
        throw_io_failure(environment, "cannot lock readiness protocol state");
        return;
    }
    if (readiness_protocol != -1 || readiness_magic_sent || readiness_failed
            || hook_record_sent || redirect_record_sent) {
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
    if (readiness_protocol == -1 || readiness_failed || *already_sent != 0) {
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
    if (!class_has_signature(
                agent_jvmti, owner, "Lnet/minecraft/world/level/storage/LevelStorage;")) {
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
    if (!class_has_signature(
                agent_jvmti, session_class,
                "Lnet/minecraft/world/level/storage/LevelStorage$Session;")) {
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
    };
    if (strcmp(signature, "Ldev/rsfabric/frontend/observer/NativeReadinessEvidenceSink;") == 0
            && class_is_system_defined(jvmti, environment, prepared_class)
            && (*environment)->RegisterNatives(
                    environment, prepared_class, readiness_methods,
                    (jint)(sizeof(readiness_methods) / sizeof(readiness_methods[0]))) != JNI_OK) {
        throw_io_failure(environment, "cannot register native readiness evidence sink");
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

    if (strcmp(signature, "Lnet/minecraft/world/level/storage/LevelStorage;") == 0) {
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
            "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_SET fd=%d readiness_fd=%d config_fd=%d\n",
            authority_descriptor,
            parsed_readiness_descriptor,
            config_descriptor);
    return JNI_OK;
}
