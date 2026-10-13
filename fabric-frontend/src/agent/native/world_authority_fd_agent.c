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
static int promotion_state_record_sent;
static int promotion_player_record_sent;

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
    (void)owner;
    write_readiness_record(environment, 'H', &hook_record_sent);
}

static void JNICALL report_verified_redirect_ready(JNIEnv *environment, jclass owner) {
    (void)owner;
    write_readiness_record(environment, 'R', &redirect_record_sent);
}

static int promotion_full_java_readiness_enabled(void) {
    const char *enabled = getenv("RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA");
    return enabled != NULL && strcmp(enabled, "1") == 0;
}

static void JNICALL report_promotion_world_state_ready(JNIEnv *environment, jclass owner) {
    (void)owner;
    if (promotion_full_java_readiness_enabled()) {
        write_readiness_record(environment, 'S', &promotion_state_record_sent);
    }
}

static void JNICALL report_promotion_player_ready(JNIEnv *environment, jclass owner) {
    (void)owner;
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

    JNINativeMethod hook_method = {
        .name = "signalVerifiedHookReady",
        .signature = "()V",
        .fnPtr = (void *)report_verified_hook_ready,
    };
    JNINativeMethod redirect_method = {
        .name = "$rsfabric$signalVerifiedRedirectReady$8_3",
        .signature = "()V",
        .fnPtr = (void *)report_verified_redirect_ready,
    };
    JNINativeMethod promotion_methods[] = {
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
    if (strcmp(signature, "Ldev/rsfabric/frontend/observer/WorldAuthoritySessionTransformer;") == 0) {
        (void)(*environment)->RegisterNatives(environment, prepared_class, &hook_method, 1);
    } else if (strcmp(signature, "Lnet/minecraft/world/level/storage/LevelStorage;") == 0) {
        (void)(*environment)->RegisterNatives(environment, prepared_class, &redirect_method, 1);
    } else if (strcmp(signature, "Ldev/rsfabric/bridge/Phase4NativeEventBridge;") == 0) {
        (void)(*environment)->RegisterNatives(
                environment, prepared_class, promotion_methods,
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
