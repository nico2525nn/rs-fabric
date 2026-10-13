#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L

#include "runtime_definition_admission.h"

#include <jni.h>
#include <jvmti.h>

#include <ctype.h>
#include <errno.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

typedef jclass(JNICALL *DefineClass0Function)(
        JNIEnv *, jclass, jobject, jclass, jstring, jbyteArray, jint, jint, jobject,
        jboolean, jint, jobject);
typedef jclass(JNICALL *DefineClass1Function)(
        JNIEnv *, jclass, jobject, jstring, jbyteArray, jint, jint, jobject, jstring);
typedef jclass(JNICALL *DefineClass2Function)(
        JNIEnv *, jclass, jobject, jstring, jobject, jint, jint, jobject, jstring);
typedef jclass(JNICALL *UnsafeDefineClass0Function)(
        JNIEnv *, jobject, jstring, jbyteArray, jint, jint, jobject, jobject);
typedef jclass(JNICALL *JniDefineClassFunction)(
        JNIEnv *, const char *, jobject, const jbyte *, jsize);

typedef struct JImageFile JImageFile;
typedef jlong JImageLocationRef;
typedef JImageFile *(*JImageOpenFunction)(const char *, jint *);
typedef void (*JImageCloseFunction)(JImageFile *);
typedef const char *(*JImagePackageToModuleFunction)(JImageFile *, const char *);
typedef JImageLocationRef (*JImageFindResourceFunction)(
        JImageFile *, const char *, const char *, const char *, jlong *);
typedef jlong (*JImageGetResourceFunction)(
        JImageFile *, JImageLocationRef, char *, jlong);

typedef struct DefinitionTicket {
    jobject loader;
    jclass lookup_class;
    char *internal_name;
    unsigned char *bytes;
    jint byte_count;
    uint64_t identity;
    pthread_t owner;
    struct DefinitionTicket *parent;
} DefinitionTicket;

typedef struct DefinitionScope {
    RsFabricDefinitionAdmissionThreadState *thread_state;
    DefinitionTicket ticket;
    JNIEnv *jni_env;
    jbyteArray stable_bytes;
    jobject stable_buffer;
    unsigned char *stable_buffer_bytes;
    int lease;
    int ticket_pushed;
} DefinitionScope;

typedef struct EarlyNativeBinding {
    jmethodID method;
    void *address;
} EarlyNativeBinding;

#define EARLY_NATIVE_BINDING_CAPACITY 4096
#define MAX_AUTHORITY_CALLBACK_DEPTH 32
#define ARM_UNARMED_DEFINITION_TIMEOUT_SECONDS 10
#define MAX_CLASSFILE_BYTES (16 * 1024 * 1024)
#define MAX_INTERNAL_NAME_BYTES 4096
#define MAX_PROCESS_COMMAND_LINE_BYTES (4u * 1024u * 1024u)

#define UNARMED_DEFINITION_REJECTED 0
#define UNARMED_DEFINITION_TRACKED 1
#define UNARMED_DEFINITION_ALREADY_ARMED 2

static const char *const CLASS_LOADER_SIGNATURE = "Ljava/lang/ClassLoader;";
static const char *const UNSAFE_SIGNATURE = "Ljdk/internal/misc/Unsafe;";
static const char *const DEFINE_CLASS0_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BIILjava/security/ProtectionDomain;ZILjava/lang/Object;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS1_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[BIILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS2_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/nio/ByteBuffer;IILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";
static const char *const UNSAFE_DEFINE_CLASS0_SIGNATURE =
        "(Ljava/lang/String;[BIILjava/lang/ClassLoader;Ljava/security/ProtectionDomain;)Ljava/lang/Class;";
static const char *const AUTHORITY_SIGNATURE =
        "(JLjava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BLjava/security/ProtectionDomain;)Z";
static const char *const INSTRUMENTATION_IMPL_SIGNATURE = "Lsun/instrument/InstrumentationImpl;";
static const char *const ADD_TRANSFORMER_SIGNATURE = "(Ljava/lang/instrument/ClassFileTransformer;)V";
static const char *const ADD_RETRANSFORMABLE_TRANSFORMER_SIGNATURE =
        "(Ljava/lang/instrument/ClassFileTransformer;Z)V";
static const char *const REMOVE_TRANSFORMER_SIGNATURE = "(Ljava/lang/instrument/ClassFileTransformer;)Z";
static const char *const SET_NATIVE_METHOD_PREFIX_SIGNATURE =
        "(Ljava/lang/instrument/ClassFileTransformer;Ljava/lang/String;)V";

#define TRANSFORMER_REGISTRATION_METHOD_COUNT 4
#define TRANSFORMER_REGISTRATION_ARM_TIMEOUT_SECONDS 10
#define TRANSFORMER_REGISTRATION_STACK_DEPTH 128

static JavaVM *g_java_vm;
static jvmtiEnv *g_jvmti;
static jclass g_security_exception;
static jclass g_class_format_error;

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *java_vm, char *options, void *reserved);

static int is_native_agent_argument(const char *argument) {
    return strncmp(argument, "-agentpath:", sizeof("-agentpath:") - 1) == 0
            || strncmp(argument, "-agentlib:", sizeof("-agentlib:") - 1) == 0
            || strncmp(argument, "-Xrun", sizeof("-Xrun") - 1) == 0;
}

static int is_java_launcher_mode_boundary(const char *argument) {
    return strcmp(argument, "-jar") == 0
            || strcmp(argument, "-m") == 0
            || strcmp(argument, "--module") == 0
            || strncmp(argument, "--module=", sizeof("--module=") - 1) == 0
            || strcmp(argument, "--source") == 0
            || strncmp(argument, "--source=", sizeof("--source=") - 1) == 0
            || strcmp(argument, "--") == 0;
}

static int is_java_launcher_option_with_value(const char *argument) {
    static const char *const options[] = {
        "-cp", "-classpath", "--class-path",
        "-p", "--module-path", "--upgrade-module-path",
        "--add-modules", "--enable-native-access",
        "-d", "--describe-module",
        "--add-reads", "--add-exports", "--add-opens",
        "--limit-modules", "--patch-module"
    };
    for (size_t index = 0; index < sizeof(options) / sizeof(options[0]); ++index) {
        if (strcmp(argument, options[index]) == 0) return 1;
    }
    return 0;
}

static int process_argument_matches_agent_path(const char *argument, const char *agent_path) {
    static const char prefix[] = "-agentpath:";
    if (strncmp(argument, prefix, sizeof(prefix) - 1) != 0) return 0;
    const char *path_start = argument + sizeof(prefix) - 1;
    const char *options = strchr(path_start, '=');
    size_t path_length = options == NULL ? strlen(path_start) : (size_t) (options - path_start);
    if (path_length == 0 || path_length >= PATH_MAX) return 0;
    char path[PATH_MAX];
    memcpy(path, path_start, path_length);
    path[path_length] = '\0';
    char resolved_path[PATH_MAX];
    return realpath(path, resolved_path) != NULL && strcmp(resolved_path, agent_path) == 0;
}

static int jvm_option_token_can_change_agent_order(const char *token) {
    return token[0] == '@'
            || strncmp(token, "-javaagent:", sizeof("-javaagent:") - 1) == 0
            || is_native_agent_argument(token)
            || strncmp(token, "-XX:Flags=", sizeof("-XX:Flags=") - 1) == 0
            || strncmp(token, "-XX:VMOptionsFile", sizeof("-XX:VMOptionsFile") - 1) == 0
            || strcmp(token, "-XX:+DisableAttachMechanism") == 0
            || strcmp(token, "-XX:-DisableAttachMechanism") == 0;
}

static int jvm_option_environment_can_change_agent_order(void) {
    static const char *const names[] = {
        "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"
    };
    for (size_t index = 0; index < sizeof(names) / sizeof(names[0]); ++index) {
        const char *environment_options = getenv(names[index]);
        if (environment_options == NULL || environment_options[0] == '\0') continue;

        /*
         * The Java 17 launcher splits these environment variables on
         * whitespace, with matching single or double quotes grouping one
         * option. Quote characters are syntax and are removed before the VM
         * sees the option. Do not scan property values as raw text: values
         * commonly contain strings such as email addresses or names that
         * resemble VM options.
         */
        size_t environment_options_length = strlen(environment_options);
        char *token = malloc(environment_options_length + 1);
        if (token == NULL) {
            (void) fprintf(stderr,
                    "rs-fabric definition gate: cannot parse %s options safely\n",
                    names[index]);
            return 1;
        }

        size_t token_length = 0;
        int token_started = 0;
        unsigned char quote_character = '\0';
        int unsafe_option = 0;
        for (size_t cursor = 0; cursor <= environment_options_length; ++cursor) {
            unsigned char character = (unsigned char) environment_options[cursor];
            if (character == '\'' || character == '"') {
                if (quote_character == '\0') {
                    quote_character = character;
                    token_started = 1;
                    continue;
                }
                if (quote_character == character) {
                    quote_character = '\0';
                    continue;
                }
            }
            if (character == '\0' || (quote_character == '\0' && isspace(character))) {
                if (token_started) {
                    token[token_length] = '\0';
                    if (jvm_option_token_can_change_agent_order(token)) {
                        unsafe_option = 1;
                        break;
                    }
                    token_length = 0;
                    token_started = 0;
                }
                continue;
            }
            token[token_length++] = (char) character;
            token_started = 1;
        }
        free(token);
        if (quote_character != '\0') {
            (void) fprintf(stderr,
                    "rs-fabric definition gate: cannot parse %s options safely\n",
                    names[index]);
            return 1;
        }
        if (unsafe_option) {
            (void) fprintf(stderr,
                    "rs-fabric definition gate: %s cannot inject agent, attach, or argument-file options\n",
                    names[index]);
            return 1;
        }
    }
    return 0;
}

/*
 * A retransformation-capable native transformer loaded after this agent runs
 * after both the Java verifier and this JVMTI hook. Keep the controlled
 * verifier last and prevent Attach API from adding a later agent.
 */
static int verify_native_agent_startup_order(void) {
    Dl_info agent_library_info;
    char agent_library_path[PATH_MAX];
    memset(&agent_library_info, 0, sizeof(agent_library_info));
    if (dladdr((void *) Agent_OnLoad, &agent_library_info) == 0
            || agent_library_info.dli_fname == NULL
            || realpath(agent_library_info.dli_fname, agent_library_path) == NULL) {
        (void) fprintf(stderr,
                "rs-fabric definition gate: cannot identify its native agent library path\n");
        return 0;
    }
    if (jvm_option_environment_can_change_agent_order()) return 0;

    int command_line = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (command_line < 0) {
        (void) fprintf(stderr,
                "rs-fabric definition gate: cannot verify native agent order from process arguments\n");
        return 0;
    }
    char *arguments = malloc((size_t) MAX_PROCESS_COMMAND_LINE_BYTES + 1u);
    if (arguments == NULL) {
        (void) close(command_line);
        (void) fprintf(stderr,
                "rs-fabric definition gate: cannot allocate process argument buffer\n");
        return 0;
    }
    size_t argument_bytes = 0;
    int read_success = 1;
    while (argument_bytes <= MAX_PROCESS_COMMAND_LINE_BYTES) {
        ssize_t count = read(command_line, arguments + argument_bytes,
                (size_t) MAX_PROCESS_COMMAND_LINE_BYTES + 1u - argument_bytes);
        if (count == 0) break;
        if (count < 0) {
            if (errno == EINTR) continue;
            read_success = 0;
            break;
        }
        argument_bytes += (size_t) count;
        if (argument_bytes > MAX_PROCESS_COMMAND_LINE_BYTES) {
            read_success = 0;
            break;
        }
    }
    (void) close(command_line);
    if (!read_success || argument_bytes == 0 || arguments[argument_bytes - 1] != '\0') {
        free(arguments);
        (void) fprintf(stderr,
                "rs-fabric definition gate: process arguments are unavailable or exceed the limit\n");
        return 0;
    }

    int gate_seen = 0;
    int gate_duplicated = 0;
    int later_native_agent = 0;
    int attach_disabled = 0;
    size_t offset = 0;
    size_t executable_length = strnlen(arguments, argument_bytes);
    if (executable_length == argument_bytes) {
        read_success = 0;
    } else {
        offset = executable_length + 1;
    }
    while (read_success && offset < argument_bytes) {
        const char *argument = arguments + offset;
        size_t length = strnlen(argument, argument_bytes - offset);
        if (length == argument_bytes - offset) {
            read_success = 0;
            break;
        }
        if (is_java_launcher_mode_boundary(argument)) break;
        if (argument[0] == '@') {
            read_success = 0;
            break;
        }
        if (argument[0] != '-') break;
        if (is_java_launcher_option_with_value(argument)) {
            offset += length + 1;
            if (offset >= argument_bytes) {
                read_success = 0;
                break;
            }
            size_t value_length = strnlen(arguments + offset, argument_bytes - offset);
            if (value_length == argument_bytes - offset) {
                read_success = 0;
                break;
            }
            /* Do not hide a launcher-expanded argument file in an option value. */
            if (arguments[offset] == '@') {
                read_success = 0;
                break;
            }
            offset += value_length + 1;
            continue;
        }
        if (strcmp(argument, "-XX:+DisableAttachMechanism") == 0) {
            attach_disabled = 1;
        } else if (strcmp(argument, "-XX:-DisableAttachMechanism") == 0) {
            attach_disabled = 0;
        }
        if (strncmp(argument, "-XX:Flags=", sizeof("-XX:Flags=") - 1) == 0
                || strncmp(argument, "-XX:VMOptionsFile", sizeof("-XX:VMOptionsFile") - 1) == 0) {
            read_success = 0;
            break;
        }
        if (is_native_agent_argument(argument)) {
            int is_gate = process_argument_matches_agent_path(argument, agent_library_path);
            if (is_gate) {
                if (gate_seen) gate_duplicated = 1;
                gate_seen = 1;
            } else if (gate_seen) {
                later_native_agent = 1;
            }
        }
        offset += length + 1;
    }
    free(arguments);

    if (!read_success || !gate_seen || gate_duplicated || later_native_agent || !attach_disabled) {
        (void) fprintf(stderr,
                "rs-fabric definition gate: require one final -agentpath entry and "
                "-XX:+DisableAttachMechanism with no JVM argument injection; "
                "refusing an unsealed native transformer order\n");
        return 0;
    }
    return 1;
}
static jobject g_authority;
static jmethodID g_authorize_method;
static RsFabricDefinitionAdmission g_admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
static pthread_key_t g_thread_state_key;
static pthread_once_t g_thread_state_key_once = PTHREAD_ONCE_INIT;
static int g_thread_state_key_result = -1;
#ifdef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TESTING
static _Thread_local int g_fail_next_thread_state_lookup_for_test;
static atomic_int g_thread_state_lookup_failure_count_for_test;
static atomic_int g_jni_install_wait_observed_for_test;
#endif
static _Thread_local DefinitionTicket *g_active_ticket;
static _Thread_local unsigned int g_authority_callback_depth;
static _Thread_local unsigned int g_unarmed_definition_depth;
static _Thread_local unsigned int g_final_transformer_registration_allowance;
static atomic_int g_admission_armed;
static atomic_int g_arm_in_progress;
static atomic_int g_transformer_guard_ready;
static atomic_int g_transformer_registration_closed;
static atomic_uint_fast64_t g_unarmed_definitions_in_flight;
static atomic_int g_binding_failure;
static atomic_int g_jni_table_installed;
static atomic_int g_jni_table_install_failed;
static atomic_uint_fast64_t g_next_identity = 1;
static atomic_uint_fast64_t g_rejected_definitions;
static atomic_uint_fast64_t g_rejected_class_file_hooks;
static atomic_uint g_trusted_bootstrap_definitions;
static atomic_uint_fast64_t g_trusted_bootstrap_class_file_hooks;
static _Atomic(JImageFile *) g_jimage;
static void *g_jimage_library;
static JImageOpenFunction g_jimage_open;
static JImageCloseFunction g_jimage_close;
static JImagePackageToModuleFunction g_jimage_package_to_module;
static JImageFindResourceFunction g_jimage_find_resource;
static JImageGetResourceFunction g_jimage_get_resource;
static atomic_int g_jimage_ready;
static pthread_mutex_t g_jimage_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_jni_install_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_jni_install_ready;
static int g_jni_install_condition_initialized;
static int g_vm_initialized;
static int g_agent_unloading;
static pthread_t g_jni_install_thread;
static int g_jni_install_thread_created;
static pthread_mutex_t g_transformer_guard_mutex = PTHREAD_MUTEX_INITIALIZER;
static jmethodID g_transformer_registration_methods[TRANSFORMER_REGISTRATION_METHOD_COUNT];
static pthread_mutex_t g_early_binding_mutex = PTHREAD_MUTEX_INITIALIZER;
static EarlyNativeBinding g_early_bindings[EARLY_NATIVE_BINDING_CAPACITY];
static size_t g_early_binding_count;
static atomic_int g_early_binding_overflow;
static _Atomic(DefineClass0Function) g_original_define_class0;
static _Atomic(DefineClass1Function) g_original_define_class1;
static _Atomic(DefineClass2Function) g_original_define_class2;
static _Atomic(UnsafeDefineClass0Function) g_original_unsafe_define_class0;
static _Atomic(JniDefineClassFunction) g_original_jni_define_class;

static jclass JNICALL guarded_define_class0(
        JNIEnv *, jclass, jobject, jclass, jstring, jbyteArray, jint, jint, jobject,
        jboolean, jint, jobject);
static jclass JNICALL guarded_define_class1(
        JNIEnv *, jclass, jobject, jstring, jbyteArray, jint, jint, jobject, jstring);
static jclass JNICALL guarded_define_class2(
        JNIEnv *, jclass, jobject, jstring, jobject, jint, jint, jobject, jstring);
static jclass JNICALL guarded_unsafe_define_class0(
        JNIEnv *, jobject, jstring, jbyteArray, jint, jint, jobject, jobject);
static jclass JNICALL guarded_jni_define_class(
        JNIEnv *, const char *, jobject, const jbyte *, jsize);
static int bind_method(jvmtiEnv *, JNIEnv *, jmethodID, void *, void **);
static void throw_security_exception(JNIEnv *, const char *);

typedef struct ClassFileConstantPoolEntry {
    const unsigned char *utf8_bytes;
    uint16_t utf8_length;
    uint16_t class_name_index;
    unsigned char tag;
} ClassFileConstantPoolEntry;

static uint16_t read_u2(const unsigned char *bytes) {
    return (uint16_t) (((uint16_t) bytes[0] << 8) | (uint16_t) bytes[1]);
}

static int classfile_internal_name(
        const unsigned char *bytes, jint byte_count, char **name_out) {
    *name_out = NULL;
    if (bytes == NULL || byte_count < 10 || byte_count > MAX_CLASSFILE_BYTES
            || read_u2(bytes + 8) < 2) return 0;
    if (bytes[0] != 0xca || bytes[1] != 0xfe || bytes[2] != 0xba || bytes[3] != 0xbe) return 0;
    uint16_t constant_pool_count = read_u2(bytes + 8);
    ClassFileConstantPoolEntry *constant_pool = (ClassFileConstantPoolEntry *)
            calloc((size_t) constant_pool_count, sizeof(*constant_pool));
    if (constant_pool == NULL) return 0;
    size_t offset = 10;
    int valid = 0;
    for (uint16_t index = 1; index < constant_pool_count; ++index) {
        if (offset >= (size_t) byte_count) goto done;
        unsigned char tag = bytes[offset++];
        constant_pool[index].tag = tag;
        size_t payload_length;
        switch (tag) {
            case 1: {
                if ((size_t) byte_count - offset < 2) goto done;
                uint16_t utf8_length = read_u2(bytes + offset);
                offset += 2;
                if ((size_t) byte_count - offset < utf8_length) goto done;
                constant_pool[index].utf8_bytes = bytes + offset;
                constant_pool[index].utf8_length = utf8_length;
                offset += utf8_length;
                continue;
            }
            case 3:
            case 4:
                payload_length = 4;
                break;
            case 5:
            case 6:
                payload_length = 8;
                break;
            case 7:
            case 8:
            case 16:
            case 19:
            case 20:
                payload_length = 2;
                break;
            case 9:
            case 10:
            case 11:
            case 12:
            case 17:
            case 18:
                payload_length = 4;
                break;
            case 15:
                payload_length = 3;
                break;
            default:
                goto done;
        }
        if ((size_t) byte_count - offset < payload_length) goto done;
        if (tag == 7) constant_pool[index].class_name_index = read_u2(bytes + offset);
        offset += payload_length;
        if (tag == 5 || tag == 6) {
            if (++index >= constant_pool_count) goto done;
        }
    }
    if ((size_t) byte_count - offset < 6) goto done;
    uint16_t this_class_index = read_u2(bytes + offset + 2);
    if (this_class_index == 0 || this_class_index >= constant_pool_count
            || constant_pool[this_class_index].tag != 7) goto done;
    uint16_t name_index = constant_pool[this_class_index].class_name_index;
    if (name_index == 0 || name_index >= constant_pool_count
            || constant_pool[name_index].tag != 1) goto done;
    const unsigned char *name_bytes = constant_pool[name_index].utf8_bytes;
    size_t name_length = constant_pool[name_index].utf8_length;
    if (name_bytes == NULL || name_length == 0 || name_length > MAX_INTERNAL_NAME_BYTES) goto done;
    size_t segment_length = 0;
    for (size_t index = 0; index < name_length; ++index) {
        unsigned char character = name_bytes[index];
        if (character == 0 || character == '.' || character == ';' || character == '[') goto done;
        if (character == '/') {
            if (segment_length == 0) goto done;
            segment_length = 0;
        } else {
            ++segment_length;
        }
    }
    if (segment_length == 0) goto done;
    char *copy = (char *) malloc(name_length + 1);
    if (copy == NULL) goto done;
    memcpy(copy, name_bytes, name_length);
    copy[name_length] = '\0';
    *name_out = copy;
    valid = 1;
done:
    free(constant_pool);
    return valid;
}

static int enter_unarmed_definition(JNIEnv *jni_env) {
    if (atomic_load_explicit(&g_admission_armed, memory_order_seq_cst) != 0) {
        return UNARMED_DEFINITION_ALREADY_ARMED;
    }
    if (atomic_load_explicit(&g_arm_in_progress, memory_order_seq_cst) != 0) {
        throw_security_exception(jni_env, "class definition crossed the admission arm barrier");
        return UNARMED_DEFINITION_REJECTED;
    }
    if (g_unarmed_definition_depth == UINT_MAX) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        throw_security_exception(jni_env, "unarmed definition tracking capacity was exhausted");
        return UNARMED_DEFINITION_REJECTED;
    }
    uint_fast64_t prior = atomic_load_explicit(
            &g_unarmed_definitions_in_flight, memory_order_seq_cst);
    for (;;) {
        if (prior == UINT_FAST64_MAX) {
            atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
            throw_security_exception(jni_env, "unarmed definition tracking capacity was exhausted");
            return UNARMED_DEFINITION_REJECTED;
        }
        if (atomic_compare_exchange_weak_explicit(
                    &g_unarmed_definitions_in_flight, &prior, prior + 1,
                    memory_order_seq_cst, memory_order_seq_cst)) break;
    }
    if (atomic_load_explicit(&g_admission_armed, memory_order_seq_cst) != 0) {
        (void) atomic_fetch_sub_explicit(
                &g_unarmed_definitions_in_flight, 1, memory_order_seq_cst);
        return UNARMED_DEFINITION_ALREADY_ARMED;
    }
    if (atomic_load_explicit(&g_arm_in_progress, memory_order_seq_cst) != 0) {
        (void) atomic_fetch_sub_explicit(
                &g_unarmed_definitions_in_flight, 1, memory_order_seq_cst);
        throw_security_exception(jni_env, "class definition crossed the admission arm barrier");
        return UNARMED_DEFINITION_REJECTED;
    }
    ++g_unarmed_definition_depth;
    return UNARMED_DEFINITION_TRACKED;
}

static void leave_unarmed_definition(void *unused) {
    (void) unused;
    if (g_unarmed_definition_depth == 0) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    } else {
        --g_unarmed_definition_depth;
    }
    uint_fast64_t prior = atomic_fetch_sub_explicit(
            &g_unarmed_definitions_in_flight, 1, memory_order_seq_cst);
    if (prior == 0) atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
}

static int wait_for_unarmed_definitions(void) {
    struct timespec deadline;
    if (clock_gettime(CLOCK_MONOTONIC, &deadline) != 0) return 0;
    deadline.tv_sec += ARM_UNARMED_DEFINITION_TIMEOUT_SECONDS;
    while (atomic_load_explicit(
                   &g_unarmed_definitions_in_flight, memory_order_seq_cst) != 0) {
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return 0;
        if (now.tv_sec > deadline.tv_sec
                || (now.tv_sec == deadline.tv_sec && now.tv_nsec >= deadline.tv_nsec)) return 0;
        struct timespec pause = {0, 1000000};
        while (nanosleep(&pause, &pause) != 0) {
            if (errno != EINTR) return 0;
        }
    }
    return 1;
}

#define RETURN_IF_UNARMED_DEFINITION_IS_TRACKED(jni_env, original_call) \
    do { \
        int unarmed_result = enter_unarmed_definition(jni_env); \
        if (unarmed_result == UNARMED_DEFINITION_TRACKED) { \
            jclass unarmed_class_result; \
            pthread_cleanup_push(leave_unarmed_definition, NULL); \
            unarmed_class_result = (original_call); \
            pthread_cleanup_pop(1); \
            return unarmed_class_result; \
        } \
        if (unarmed_result == UNARMED_DEFINITION_REJECTED) return NULL; \
    } while (0)

static void throw_security_exception(JNIEnv *jni_env, const char *message) {
    if (g_security_exception != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ThrowNew(jni_env, g_security_exception, message);
    }
}

static int transformer_registration_method_index(const char *name, const char *signature) {
    if (name == NULL || signature == NULL) return -1;
    if (strcmp(name, "addTransformer") == 0
            && strcmp(signature, ADD_TRANSFORMER_SIGNATURE) == 0) return 0;
    if (strcmp(name, "addTransformer") == 0
            && strcmp(signature, ADD_RETRANSFORMABLE_TRANSFORMER_SIGNATURE) == 0) return 1;
    if (strcmp(name, "removeTransformer") == 0
            && strcmp(signature, REMOVE_TRANSFORMER_SIGNATURE) == 0) return 2;
    if (strcmp(name, "setNativeMethodPrefix") == 0
            && strcmp(signature, SET_NATIVE_METHOD_PREFIX_SIGNATURE) == 0) return 3;
    return -1;
}

static int install_transformer_registration_guard_for_class(jclass candidate) {
    char *class_signature = NULL;
    jmethodID *methods = NULL;
    jint method_count = 0;
    int result = 0;
    if (candidate == NULL
            || (*g_jvmti)->GetClassSignature(g_jvmti, candidate, &class_signature, NULL)
                    != JVMTI_ERROR_NONE) goto done;
    if (strcmp(class_signature, INSTRUMENTATION_IMPL_SIGNATURE) != 0) {
        result = 1;
        goto done;
    }
    if (pthread_mutex_lock(&g_transformer_guard_mutex) != 0) goto done;
    if (atomic_load_explicit(&g_transformer_guard_ready, memory_order_acquire) != 0) {
        (void) pthread_mutex_unlock(&g_transformer_guard_mutex);
        result = 1;
        goto done;
    }
    if ((*g_jvmti)->GetClassMethods(g_jvmti, candidate, &method_count, &methods)
                    != JVMTI_ERROR_NONE
            || methods == NULL) {
        (void) pthread_mutex_unlock(&g_transformer_guard_mutex);
        goto done;
    }

    jmethodID found[TRANSFORMER_REGISTRATION_METHOD_COUNT] = {NULL};
    for (jint index = 0; index < method_count; ++index) {
        char *name = NULL;
        char *signature = NULL;
        if ((*g_jvmti)->GetMethodName(g_jvmti, methods[index], &name, &signature, NULL)
                        == JVMTI_ERROR_NONE) {
            int slot = transformer_registration_method_index(name, signature);
            if (slot >= 0) found[slot] = methods[index];
        }
        if (name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) name);
        if (signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
    }

    int success = 1;
    for (size_t index = 0; index < TRANSFORMER_REGISTRATION_METHOD_COUNT; ++index) {
        jlocation start_location = 0;
        jlocation end_location = 0;
        if (found[index] == NULL
                || (*g_jvmti)->GetMethodLocation(
                           g_jvmti, found[index], &start_location, &end_location)
                        != JVMTI_ERROR_NONE
                || (*g_jvmti)->SetBreakpoint(g_jvmti, found[index], start_location)
                        != JVMTI_ERROR_NONE) {
            success = 0;
            break;
        }
        g_transformer_registration_methods[index] = found[index];
    }
    if (success) {
        atomic_store_explicit(&g_transformer_guard_ready, 1, memory_order_release);
        result = 1;
    }
    (void) pthread_mutex_unlock(&g_transformer_guard_mutex);

done:
    if (methods != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) methods);
    if (class_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    }
    return result;
}

static int install_transformer_registration_guard_in_loaded_classes(void) {
    jint class_count = 0;
    jclass *classes = NULL;
    if ((*g_jvmti)->GetLoadedClasses(g_jvmti, &class_count, &classes) != JVMTI_ERROR_NONE) {
        return 0;
    }
    int success = 1;
    for (jint index = 0; index < class_count; ++index) {
        if (!install_transformer_registration_guard_for_class(classes[index])) success = 0;
    }
    if (classes != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) classes);
    if (atomic_load_explicit(&g_transformer_guard_ready, memory_order_acquire) != 0) {
        (void) (*g_jvmti)->SetEventNotificationMode(
                g_jvmti, JVMTI_DISABLE, JVMTI_EVENT_CLASS_PREPARE, NULL);
    }
    return success;
}

static void JNICALL on_class_prepare(
        jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread, jclass prepared_class) {
    (void) jvmti_env;
    (void) jni_env;
    (void) thread;
    if (!install_transformer_registration_guard_for_class(prepared_class)) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    }
    if (atomic_load_explicit(&g_transformer_guard_ready, memory_order_acquire) != 0) {
        (void) (*g_jvmti)->SetEventNotificationMode(
                g_jvmti, JVMTI_DISABLE, JVMTI_EVENT_CLASS_PREPARE, NULL);
    }
}

static int transformer_registration_method_slot(jmethodID method) {
    for (size_t index = 0; index < TRANSFORMER_REGISTRATION_METHOD_COUNT; ++index) {
        if (g_transformer_registration_methods[index] == method) return (int) index;
    }
    return -1;
}

static void JNICALL on_breakpoint(
        jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread,
        jmethodID method, jlocation location) {
    (void) jvmti_env;
    (void) thread;
    (void) location;
    int registration_method = transformer_registration_method_slot(method);
    if (registration_method < 0) return;
    if (registration_method == 1 && g_final_transformer_registration_allowance == 1) {
        g_final_transformer_registration_allowance = 0;
        return;
    }
    if (atomic_load_explicit(&g_transformer_registration_closed, memory_order_acquire) == 0
            && atomic_load_explicit(&g_admission_armed, memory_order_acquire) == 0) return;
    if (g_security_exception == NULL
            || (*jni_env)->ThrowNew(
                       jni_env, g_security_exception,
                       "Java instrumentation transformer registration is closed after admission arm")
                    != JNI_OK
            || !(*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->FatalError(jni_env,
                "rs-fabric definition gate could not reject a late transformer registration");
    }
}

static int wait_for_transformer_registrations_to_finish(JNIEnv *jni_env) {
    struct timespec deadline;
    if (clock_gettime(CLOCK_MONOTONIC, &deadline) != 0) return 0;
    deadline.tv_sec += TRANSFORMER_REGISTRATION_ARM_TIMEOUT_SECONDS;
    for (;;) {
        jint thread_count = 0;
        jvmtiStackInfo *stacks = NULL;
        if ((*g_jvmti)->GetAllStackTraces(
                    g_jvmti, TRANSFORMER_REGISTRATION_STACK_DEPTH, &stacks, &thread_count)
                != JVMTI_ERROR_NONE) return 0;
        int active = 0;
        for (jint thread_index = 0; thread_index < thread_count && !active; ++thread_index) {
            for (jint frame_index = 0; frame_index < stacks[thread_index].frame_count; ++frame_index) {
                if (transformer_registration_method_slot(
                            stacks[thread_index].frame_buffer[frame_index].method) >= 0) {
                    active = 1;
                    break;
                }
            }
        }
        for (jint thread_index = 0; thread_index < thread_count; ++thread_index) {
            if (stacks[thread_index].thread != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, stacks[thread_index].thread);
            }
        }
        if (stacks != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) stacks);
        if (!active) return 1;

        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0
                || now.tv_sec > deadline.tv_sec
                || (now.tv_sec == deadline.tv_sec && now.tv_nsec >= deadline.tv_nsec)) return 0;
        const struct timespec pause = {.tv_sec = 0, .tv_nsec = 1000000L};
        (void) nanosleep(&pause, NULL);
    }
}

static int register_final_definition_transformer(
        JNIEnv *jni_env, jobject instrumentation, jobject final_transformer) {
    jclass instrumentation_class = (*jni_env)->GetObjectClass(jni_env, instrumentation);
    if (instrumentation_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        return 0;
    }
    jmethodID add_transformer = (*jni_env)->GetMethodID(
            jni_env, instrumentation_class, "addTransformer",
            ADD_RETRANSFORMABLE_TRANSFORMER_SIGNATURE);
    if (add_transformer == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, instrumentation_class);
        return 0;
    }

    g_final_transformer_registration_allowance = 1;
    (*jni_env)->CallVoidMethod(
            jni_env, instrumentation, add_transformer, final_transformer, JNI_TRUE);
    int registered_at_guarded_entry = g_final_transformer_registration_allowance == 0;
    g_final_transformer_registration_allowance = 0;
    int call_succeeded = !(*jni_env)->ExceptionCheck(jni_env);
    if (!call_succeeded) (*jni_env)->ExceptionClear(jni_env);
    (*jni_env)->DeleteLocalRef(jni_env, instrumentation_class);
    return registered_at_guarded_entry && call_succeeded;
}

static void throw_class_format_error(JNIEnv *jni_env, const char *message) {
    if (g_class_format_error != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ThrowNew(jni_env, g_class_format_error, message);
    } else {
        throw_security_exception(jni_env, message);
    }
}

static void destroy_thread_state(void *opaque) {
    RsFabricDefinitionAdmissionThreadState *state =
            (RsFabricDefinitionAdmissionThreadState *) opaque;
    if (state == NULL) return;
    /* An unbalanced state intentionally remains allocated and keeps the gate closed. */
    if (rs_fabric_definition_admission_thread_state_destroy(state) == 0) free(state);
}

static void create_thread_state_key(void) {
    g_thread_state_key_result = pthread_key_create(&g_thread_state_key, destroy_thread_state);
}

static RsFabricDefinitionAdmissionThreadState *thread_state_for_current_thread(void) {
#ifdef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TESTING
    if (g_fail_next_thread_state_lookup_for_test != 0) {
        g_fail_next_thread_state_lookup_for_test = 0;
        atomic_fetch_add_explicit(
                &g_thread_state_lookup_failure_count_for_test, 1, memory_order_relaxed);
        return NULL;
    }
#endif
    if (pthread_once(&g_thread_state_key_once, create_thread_state_key) != 0
            || g_thread_state_key_result != 0) return NULL;
    RsFabricDefinitionAdmissionThreadState *state =
            (RsFabricDefinitionAdmissionThreadState *) pthread_getspecific(g_thread_state_key);
    if (state != NULL) return state;
    state = (RsFabricDefinitionAdmissionThreadState *) calloc(1, sizeof(*state));
    if (state == NULL || rs_fabric_definition_admission_thread_state_initialize(state) != 0) {
        free(state);
        return NULL;
    }
    if (pthread_setspecific(g_thread_state_key, state) != 0) {
        (void) rs_fabric_definition_admission_thread_state_destroy(state);
        free(state);
        return NULL;
    }
    return state;
}

static char *normalize_internal_name(JNIEnv *jni_env, jstring name) {
    if (name == NULL) return NULL;
    jsize utf_length = (*jni_env)->GetStringUTFLength(jni_env, name);
    if ((*jni_env)->ExceptionCheck(jni_env) || utf_length <= 0
            || utf_length > MAX_INTERNAL_NAME_BYTES) return NULL;
    const char *utf = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if (utf == NULL || (*jni_env)->ExceptionCheck(jni_env)) return NULL;
    size_t length = strlen(utf);
    if (length != (size_t) utf_length) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, name, utf);
        return NULL;
    }
    char *copy = (char *) malloc(length + 1);
    if (copy != NULL) {
        memcpy(copy, utf, length + 1);
        for (size_t index = 0; index < length; ++index) {
            if (copy[index] == '.') copy[index] = '/';
        }
    }
    (*jni_env)->ReleaseStringUTFChars(jni_env, name, utf);
    return copy;
}

static int copy_byte_array(
        JNIEnv *jni_env,
        jbyteArray input,
        jint offset,
        jint length,
        unsigned char **native_copy,
        jbyteArray *java_copy) {
    if (input == NULL || offset < 0 || length <= 0 || length > MAX_CLASSFILE_BYTES) return 0;
    jsize input_length = (*jni_env)->GetArrayLength(jni_env, input);
    if ((*jni_env)->ExceptionCheck(jni_env) || offset > input_length
            || length > input_length - offset) return 0;
    unsigned char *bytes = (unsigned char *) malloc((size_t) length);
    jbyteArray stable = (*jni_env)->NewByteArray(jni_env, length);
    if (bytes == NULL || stable == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        free(bytes);
        if (stable != NULL) (*jni_env)->DeleteLocalRef(jni_env, stable);
        return 0;
    }
    (*jni_env)->GetByteArrayRegion(jni_env, input, offset, length, (jbyte *) bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        free(bytes);
        (*jni_env)->DeleteLocalRef(jni_env, stable);
        return 0;
    }
    (*jni_env)->SetByteArrayRegion(jni_env, stable, 0, length, (const jbyte *) bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        free(bytes);
        (*jni_env)->DeleteLocalRef(jni_env, stable);
        return 0;
    }
    *native_copy = bytes;
    *java_copy = stable;
    return 1;
}

static int copy_native_bytes(
        JNIEnv *jni_env,
        const unsigned char *input,
        jint length,
        unsigned char **native_copy,
        jbyteArray *java_copy) {
    if (input == NULL || length <= 0 || length > MAX_CLASSFILE_BYTES) return 0;
    unsigned char *bytes = (unsigned char *) malloc((size_t) length);
    jbyteArray stable = (*jni_env)->NewByteArray(jni_env, length);
    if (bytes == NULL || stable == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        free(bytes);
        if (stable != NULL) (*jni_env)->DeleteLocalRef(jni_env, stable);
        return 0;
    }
    memcpy(bytes, input, (size_t) length);
    (*jni_env)->SetByteArrayRegion(jni_env, stable, 0, length, (const jbyte *) bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        free(bytes);
        (*jni_env)->DeleteLocalRef(jni_env, stable);
        return 0;
    }
    *native_copy = bytes;
    *java_copy = stable;
    return 1;
}

static int copy_direct_buffer(
        JNIEnv *jni_env,
        jobject input,
        jint offset,
        jint length,
        unsigned char **native_copy,
        jbyteArray *java_copy,
        jobject *stable_buffer) {
    if (input == NULL || offset < 0 || length <= 0 || length > MAX_CLASSFILE_BYTES) return 0;
    jlong capacity = (*jni_env)->GetDirectBufferCapacity(jni_env, input);
    void *address = (*jni_env)->GetDirectBufferAddress(jni_env, input);
    if (capacity < 0 || address == NULL || offset > capacity || length > capacity - offset) return 0;
    unsigned char *bytes = NULL;
    jbyteArray array = NULL;
    if (!copy_native_bytes(
                jni_env, (const unsigned char *) address + offset, length, &bytes, &array)) return 0;
    jobject buffer = (*jni_env)->NewDirectByteBuffer(jni_env, bytes, length);
    if (buffer == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        free(bytes);
        (*jni_env)->DeleteLocalRef(jni_env, array);
        return 0;
    }
    *native_copy = bytes;
    *java_copy = array;
    *stable_buffer = buffer;
    return 1;
}

static void cleanup_scope(void *opaque) {
    DefinitionScope *scope = (DefinitionScope *) opaque;
    if (scope == NULL) return;
    if (scope->ticket_pushed) {
        if (g_active_ticket == &scope->ticket) {
            g_active_ticket = scope->ticket.parent;
        } else {
            atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        }
    }
    if (scope->stable_buffer != NULL) {
        (*scope->jni_env)->DeleteLocalRef(scope->jni_env, scope->stable_buffer);
    }
    if (scope->stable_bytes != NULL) {
        (*scope->jni_env)->DeleteLocalRef(scope->jni_env, scope->stable_bytes);
    }
    free(scope->stable_buffer_bytes);
    free(scope->ticket.bytes);
    free(scope->ticket.internal_name);
    if (scope->lease && rs_fabric_definition_admission_leave(&g_admission, scope->thread_state) != 0) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    }
    scope->lease = 0;
}

static uint64_t allocate_admission_identity(void) {
    uint_fast64_t next = atomic_load_explicit(&g_next_identity, memory_order_relaxed);
    while (next != 0 && next < UINT64_MAX) {
        if (atomic_compare_exchange_weak_explicit(
                    &g_next_identity, &next, next + 1,
                    memory_order_relaxed, memory_order_relaxed)) {
            return (uint64_t) next;
        }
    }
    atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    return 0;
}

static int acquire_scope(DefinitionScope *scope) {
    scope->thread_state = thread_state_for_current_thread();
    if (scope->thread_state == NULL) return 0;
    /* Set before enter so the already-installed cleanup handler owns every success path. */
    scope->lease = 1;
    if (rs_fabric_definition_admission_enter(&g_admission, scope->thread_state) != 1) {
        scope->lease = 0;
        return 0;
    }
    DefinitionTicket *parent = g_active_ticket;
    if (parent != NULL && !pthread_equal(parent->owner, pthread_self())) {
        return 0;
    }
    uint64_t identity = parent == NULL ? allocate_admission_identity() : parent->identity;
    if (identity == 0) return 0;
    scope->ticket.parent = parent;
    scope->ticket.identity = identity;
    scope->ticket.owner = pthread_self();
    return 1;
}

static int authorize_scope(
        DefinitionScope *scope,
        JNIEnv *jni_env,
        jobject loader,
        jclass lookup_class,
        jstring name,
        jobject protection_domain,
        jbyteArray stable_bytes,
        const unsigned char *native_bytes,
        jint byte_count) {
    scope->jni_env = jni_env;
    scope->stable_bytes = stable_bytes;
    scope->ticket.loader = loader;
    scope->ticket.lookup_class = lookup_class;
    if (native_bytes == NULL || byte_count <= 0 || byte_count > MAX_CLASSFILE_BYTES
            || !classfile_internal_name(native_bytes, byte_count, &scope->ticket.internal_name)) return 0;
    char *requested_name = normalize_internal_name(jni_env, name);
    if (name != NULL && requested_name == NULL) return 0;
    if (requested_name != NULL && strcmp(scope->ticket.internal_name, requested_name) != 0) {
        free(requested_name);
        return 0;
    }
    free(requested_name);
    scope->ticket.bytes = (unsigned char *) malloc((size_t) byte_count);
    if (scope->ticket.bytes == NULL) return 0;
    memcpy(scope->ticket.bytes, native_bytes, (size_t) byte_count);
    scope->ticket.byte_count = byte_count;
    g_active_ticket = &scope->ticket;
    scope->ticket_pushed = 1;

    jstring internal_name = scope->ticket.internal_name == NULL
            ? NULL
            : (*jni_env)->NewStringUTF(jni_env, scope->ticket.internal_name);
    if (scope->ticket.internal_name != NULL
            && (internal_name == NULL || (*jni_env)->ExceptionCheck(jni_env))) return 0;
    if (g_authority_callback_depth >= MAX_AUTHORITY_CALLBACK_DEPTH) {
        atomic_fetch_add_explicit(&g_rejected_definitions, 1, memory_order_relaxed);
        throw_security_exception(jni_env, "recursive class definition authorization exceeded its bound");
        return 0;
    }
    ++g_authority_callback_depth;
    jboolean allowed = (*jni_env)->CallBooleanMethod(
            jni_env,
            g_authority,
            g_authorize_method,
            (jlong) scope->ticket.identity,
            loader,
            lookup_class,
            internal_name,
            stable_bytes,
            protection_domain);
    --g_authority_callback_depth;
    if (internal_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, internal_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) return 0;
    if (allowed != JNI_TRUE) {
        atomic_fetch_add_explicit(&g_rejected_definitions, 1, memory_order_relaxed);
        throw_security_exception(jni_env, "runtime class definition was rejected by the admission authority");
        return 0;
    }
    return 1;
}

static int prepare_array_scope(
        DefinitionScope *scope,
        JNIEnv *jni_env,
        jobject loader,
        jclass lookup_class,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject protection_domain) {
    unsigned char *copy = NULL;
    jbyteArray stable = NULL;
    if (!copy_byte_array(jni_env, bytes, offset, length, &copy, &stable)) {
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            throw_class_format_error(jni_env, "class definition bytes could not be snapshotted");
        }
        return 0;
    }
    int authorized = authorize_scope(
            scope, jni_env, loader, lookup_class, name, protection_domain, stable, copy, length);
    free(copy);
    return authorized;
}

static int prepare_direct_buffer_scope(
        DefinitionScope *scope,
        JNIEnv *jni_env,
        jobject loader,
        jstring name,
        jobject buffer,
        jint offset,
        jint length,
        jobject protection_domain) {
    unsigned char *copy = NULL;
    jbyteArray stable = NULL;
    jobject stable_buffer = NULL;
    if (!copy_direct_buffer(
                jni_env, buffer, offset, length, &copy, &stable, &stable_buffer)) {
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            throw_class_format_error(jni_env, "direct class definition buffer could not be snapshotted");
        }
        return 0;
    }
    scope->stable_buffer = stable_buffer;
    scope->stable_buffer_bytes = copy;
    int authorized = authorize_scope(
            scope, jni_env, loader, NULL, name, protection_domain, stable, copy, length);
    return authorized;
}

static int prepare_jni_scope(
        DefinitionScope *scope,
        JNIEnv *jni_env,
        jobject loader,
        const char *name,
        const jbyte *bytes,
        jsize byte_count) {
    if (name != NULL && strnlen(name, MAX_INTERNAL_NAME_BYTES + 1) > MAX_INTERNAL_NAME_BYTES) {
        throw_class_format_error(jni_env, "JNI class name exceeds the admission gate limit");
        return 0;
    }
    jstring jni_name = name == NULL ? NULL : (*jni_env)->NewStringUTF(jni_env, name);
    if (name != NULL && (jni_name == NULL || (*jni_env)->ExceptionCheck(jni_env))) return 0;
    unsigned char *copy = NULL;
    jbyteArray stable = NULL;
    if (!copy_native_bytes(
                jni_env, (const unsigned char *) bytes, byte_count, &copy, &stable)) {
        if (jni_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, jni_name);
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            throw_class_format_error(jni_env, "JNI DefineClass bytes could not be snapshotted");
        }
        return 0;
    }
    int authorized = authorize_scope(
            scope, jni_env, loader, NULL, jni_name, NULL, stable, copy, byte_count);
    free(copy);
    if (jni_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, jni_name);
    return authorized;
}

static int bind_method(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jmethodID method,
        void *address,
        void **new_address_ptr) {
    char *name = NULL;
    char *signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    /* Other native methods may not be introspectable at bind time; only missing
     * required targets make the gate unavailable, checked by nativeAvailable. */
    if ((*jvmti_env)->GetMethodName(jvmti_env, method, &name, &signature, NULL)
                    != JVMTI_ERROR_NONE
            || (*jvmti_env)->GetMethodDeclaringClass(jvmti_env, method, &declaring_class)
                    != JVMTI_ERROR_NONE
            || declaring_class == NULL
            || (*jvmti_env)->GetClassSignature(jvmti_env, declaring_class, &class_signature, NULL)
                    != JVMTI_ERROR_NONE) goto done;

    if (strcmp(class_signature, CLASS_LOADER_SIGNATURE) == 0) {
        if (strcmp(name, "defineClass0") == 0 && strcmp(signature, DEFINE_CLASS0_SIGNATURE) == 0) {
            if (address == (void *) guarded_define_class0) {
                *new_address_ptr = (void *) guarded_define_class0;
                goto done;
            }
            atomic_store_explicit(&g_original_define_class0, (DefineClass0Function) address, memory_order_release);
            *new_address_ptr = (void *) guarded_define_class0;
        } else if (strcmp(name, "defineClass1") == 0 && strcmp(signature, DEFINE_CLASS1_SIGNATURE) == 0) {
            if (address == (void *) guarded_define_class1) {
                *new_address_ptr = (void *) guarded_define_class1;
                goto done;
            }
            atomic_store_explicit(&g_original_define_class1, (DefineClass1Function) address, memory_order_release);
            *new_address_ptr = (void *) guarded_define_class1;
        } else if (strcmp(name, "defineClass2") == 0 && strcmp(signature, DEFINE_CLASS2_SIGNATURE) == 0) {
            if (address == (void *) guarded_define_class2) {
                *new_address_ptr = (void *) guarded_define_class2;
                goto done;
            }
            atomic_store_explicit(&g_original_define_class2, (DefineClass2Function) address, memory_order_release);
            *new_address_ptr = (void *) guarded_define_class2;
        } else if (strcmp(name, "defineClass0") == 0 || strcmp(name, "defineClass1") == 0
                || strcmp(name, "defineClass2") == 0) {
            atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        }
    } else if (strcmp(class_signature, UNSAFE_SIGNATURE) == 0
            && strcmp(name, "defineClass0") == 0) {
        if (strcmp(signature, UNSAFE_DEFINE_CLASS0_SIGNATURE) == 0) {
            if (address == (void *) guarded_unsafe_define_class0) {
                *new_address_ptr = (void *) guarded_unsafe_define_class0;
                goto done;
            }
            atomic_store_explicit(
                    &g_original_unsafe_define_class0,
                    (UnsafeDefineClass0Function) address,
                    memory_order_release);
            *new_address_ptr = (void *) guarded_unsafe_define_class0;
        } else {
            atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        }
    }

done:
    if (name != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) name);
    if (signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) signature);
    if (class_signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) class_signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    return atomic_load_explicit(&g_binding_failure, memory_order_acquire) == 0;
}

static void JNICALL on_native_method_bind(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jthread thread,
        jmethodID method,
        void *address,
        void **new_address_ptr) {
    (void) thread;
    if (jni_env == NULL) {
        if (pthread_mutex_lock(&g_early_binding_mutex) != 0) {
            atomic_store_explicit(&g_early_binding_overflow, 1, memory_order_release);
            return;
        }
        if (g_early_binding_count < EARLY_NATIVE_BINDING_CAPACITY) {
            g_early_bindings[g_early_binding_count++] = (EarlyNativeBinding) { method, address };
        } else {
            atomic_store_explicit(&g_early_binding_overflow, 1, memory_order_release);
        }
        (void) pthread_mutex_unlock(&g_early_binding_mutex);
        return;
    }
    (void) bind_method(jvmti_env, jni_env, method, address, new_address_ptr);
}

static int install_early_native_binding(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        const EarlyNativeBinding *binding) {
    char *name = NULL;
    char *signature = NULL;
    jclass declaring_class = NULL;
    if ((*jvmti_env)->GetMethodName(jvmti_env, binding->method, &name, &signature, NULL)
                    != JVMTI_ERROR_NONE
            || (*jvmti_env)->GetMethodDeclaringClass(
                       jvmti_env, binding->method, &declaring_class) != JVMTI_ERROR_NONE
            || name == NULL || signature == NULL || declaring_class == NULL) goto failed;

    void *replacement = binding->address;
    if (!bind_method(jvmti_env, jni_env, binding->method, binding->address, &replacement)) goto failed;
    if (replacement != binding->address) {
        JNINativeMethod native_method = { name, signature, replacement };
        if ((*jni_env)->RegisterNatives(jni_env, declaring_class, &native_method, 1) != JNI_OK
                || (*jni_env)->ExceptionCheck(jni_env)) goto failed;
    }
    (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) name);
    (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) signature);
    (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    return 1;

failed:
    if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
    if (name != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) name);
    if (signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    return 0;
}

static int install_early_native_bindings(jvmtiEnv *jvmti_env, JNIEnv *jni_env) {
    EarlyNativeBinding pending[EARLY_NATIVE_BINDING_CAPACITY];
    size_t pending_count;
    if (pthread_mutex_lock(&g_early_binding_mutex) != 0) return 0;
    pending_count = g_early_binding_count;
    memcpy(pending, g_early_bindings, pending_count * sizeof(*pending));
    (void) pthread_mutex_unlock(&g_early_binding_mutex);
    if (atomic_load_explicit(&g_early_binding_overflow, memory_order_acquire) != 0) return 0;

    if ((*jvmti_env)->SetEventNotificationMode(
                jvmti_env, JVMTI_DISABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL)
            != JVMTI_ERROR_NONE) return 0;
    int success = 1;
    for (size_t index = 0; index < pending_count; ++index) {
        if (!install_early_native_binding(jvmti_env, jni_env, &pending[index])) success = 0;
    }
    if ((*jvmti_env)->SetEventNotificationMode(
                jvmti_env, JVMTI_ENABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL)
            != JVMTI_ERROR_NONE) success = 0;
    if (!success) atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    return success;
}

static int initialize_jimage(void) {
    Dl_info vm_library_info;
    char vm_library_path[PATH_MAX];
    char java_home[PATH_MAX];
    memset(&vm_library_info, 0, sizeof(vm_library_info));
    if (g_jvmti == NULL || (*g_jvmti)->GetSystemProperty == NULL
            || dladdr((void *) (*g_jvmti)->GetSystemProperty, &vm_library_info) == 0
            || vm_library_info.dli_fname == NULL
            || realpath(vm_library_info.dli_fname, vm_library_path) == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: the loaded JVM library path is unavailable\n");
        return 0;
    }
    const char *vm_library_name = strrchr(vm_library_path, '/');
    if (vm_library_name == NULL || strcmp(vm_library_name + 1, "libjvm.so") != 0) {
        (void) fprintf(stderr, "rs-fabric definition gate: JVMTI is not backed by libjvm.so\n");
        return 0;
    }

    size_t vm_library_length = strlen(vm_library_path);
    if (vm_library_length >= sizeof(java_home)) return 0;
    memcpy(java_home, vm_library_path, vm_library_length + 1);
    int found_runtime_image = 0;
    for (unsigned int depth = 0; depth < 8; ++depth) {
        char modules_path[PATH_MAX];
        char jimage_library_path[PATH_MAX];
        int modules_length = snprintf(modules_path, sizeof(modules_path), "%s/lib/modules", java_home);
        int library_length = snprintf(
                jimage_library_path, sizeof(jimage_library_path), "%s/lib/libjimage.so", java_home);
        if (modules_length >= 0 && (size_t) modules_length < sizeof(modules_path)
                && library_length >= 0 && (size_t) library_length < sizeof(jimage_library_path)
                && access(modules_path, R_OK) == 0 && access(jimage_library_path, R_OK) == 0) {
            found_runtime_image = 1;
            break;
        }
        char *parent = strrchr(java_home, '/');
        if (parent == NULL || parent == java_home) break;
        *parent = '\0';
    }
    if (!found_runtime_image) {
        (void) fprintf(stderr,
                "rs-fabric definition gate: the loaded JVM has no readable lib/modules image\n");
        return 0;
    }

    char library_path[PATH_MAX];
    char image_path[PATH_MAX];
    int library_length = snprintf(
            library_path, sizeof(library_path), "%s/lib/libjimage.so", java_home);
    int image_length = snprintf(image_path, sizeof(image_path), "%s/lib/modules", java_home);
    if (library_length < 0 || (size_t) library_length >= sizeof(library_path)
            || image_length < 0 || (size_t) image_length >= sizeof(image_path)) {
        (void) fprintf(stderr, "rs-fabric definition gate: Java image path is too long\n");
        return 0;
    }

    void *library = dlopen(library_path, RTLD_NOW | RTLD_LOCAL);
    if (library == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: could not load libjimage.so: %s\n",
                dlerror());
        return 0;
    }
    JImageOpenFunction open_image = (JImageOpenFunction) dlsym(library, "JIMAGE_Open");
    JImageCloseFunction close_image = (JImageCloseFunction) dlsym(library, "JIMAGE_Close");
    JImagePackageToModuleFunction package_to_module =
            (JImagePackageToModuleFunction) dlsym(library, "JIMAGE_PackageToModule");
    JImageFindResourceFunction find_resource =
            (JImageFindResourceFunction) dlsym(library, "JIMAGE_FindResource");
    JImageGetResourceFunction get_resource =
            (JImageGetResourceFunction) dlsym(library, "JIMAGE_GetResource");
    if (open_image == NULL || close_image == NULL || package_to_module == NULL
            || find_resource == NULL || get_resource == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: libjimage API is incomplete\n");
        (void) dlclose(library);
        return 0;
    }

    jint error = 0;
    JImageFile *image = open_image(image_path, &error);
    if (image == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: could not open JDK modules image (%d)\n",
                (int) error);
        (void) dlclose(library);
        return 0;
    }
    g_jimage_library = library;
    g_jimage_open = open_image;
    g_jimage_close = close_image;
    g_jimage_package_to_module = package_to_module;
    g_jimage_find_resource = find_resource;
    g_jimage_get_resource = get_resource;
    atomic_store_explicit(&g_jimage, image, memory_order_release);
    atomic_store_explicit(&g_jimage_ready, 1, memory_order_release);
    return 1;
}

static int initialize_jni_install_condition(void) {
    pthread_condattr_t attributes;
    int result = pthread_condattr_init(&attributes);
    if (result != 0) {
        (void) fprintf(stderr,
                "rs-fabric definition gate: could not initialize JNI installer condition attributes (%d)\n",
                result);
        return 0;
    }
    result = pthread_condattr_setclock(&attributes, CLOCK_MONOTONIC);
    if (result != 0) {
        (void) pthread_condattr_destroy(&attributes);
        (void) fprintf(stderr,
                "rs-fabric definition gate: monotonic JNI installer condition clock is unavailable (%d)\n",
                result);
        return 0;
    }
    result = pthread_cond_init(&g_jni_install_ready, &attributes);
    int destroy_result = pthread_condattr_destroy(&attributes);
    if (result != 0 || destroy_result != 0) {
        if (result == 0) (void) pthread_cond_destroy(&g_jni_install_ready);
        (void) fprintf(stderr,
                "rs-fabric definition gate: could not initialize monotonic JNI installer condition (%d, %d)\n",
                result, destroy_result);
        return 0;
    }
    g_jni_install_condition_initialized = 1;
    return 1;
}

static void destroy_jni_install_condition(void) {
    if (!g_jni_install_condition_initialized) return;
    (void) pthread_cond_destroy(&g_jni_install_ready);
    g_jni_install_condition_initialized = 0;
}

static void signal_jni_install_completion(void) {
    if (pthread_mutex_lock(&g_jni_install_mutex) != 0) {
        atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        return;
    }
    (void) pthread_cond_broadcast(&g_jni_install_ready);
    (void) pthread_mutex_unlock(&g_jni_install_mutex);
}

static void JNICALL on_vm_init(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread) {
    (void) thread;
    (void) initialize_jimage();
    jclass local_security = (*jni_env)->FindClass(jni_env, "java/lang/SecurityException");
    if (local_security != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        g_security_exception = (jclass) (*jni_env)->NewGlobalRef(jni_env, local_security);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
    if (local_security != NULL) (*jni_env)->DeleteLocalRef(jni_env, local_security);
    jclass local_format = (*jni_env)->FindClass(jni_env, "java/lang/ClassFormatError");
    if (local_format != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        g_class_format_error = (jclass) (*jni_env)->NewGlobalRef(jni_env, local_format);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
    if (local_format != NULL) (*jni_env)->DeleteLocalRef(jni_env, local_format);
    if (!install_transformer_registration_guard_in_loaded_classes()) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    }
    if (!install_early_native_bindings(jvmti_env, jni_env)) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    }
    if (pthread_mutex_lock(&g_jni_install_mutex) == 0) {
        g_vm_initialized = 1;
        (void) pthread_cond_broadcast(&g_jni_install_ready);
        struct timespec install_deadline = { 0, 0 };
        if (clock_gettime(CLOCK_MONOTONIC, &install_deadline) != 0) {
            atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        } else {
            install_deadline.tv_sec += 10;
        }
        while (atomic_load_explicit(&g_jni_table_installed, memory_order_acquire) == 0
                && atomic_load_explicit(&g_jni_table_install_failed, memory_order_acquire) == 0
                && !g_agent_unloading) {
#ifdef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TESTING
            atomic_store_explicit(&g_jni_install_wait_observed_for_test, 1, memory_order_release);
#endif
            int wait_result = pthread_cond_timedwait(
                    &g_jni_install_ready, &g_jni_install_mutex, &install_deadline);
            if (wait_result != 0) {
                atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
                (void) fprintf(stderr,
                        "rs-fabric definition gate: JNI table installation did not complete before VMInit returned (%d)\n",
                        wait_result);
                break;
            }
        }
        if (atomic_load_explicit(&g_jni_table_installed, memory_order_acquire) == 0) {
            atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        }
        (void) pthread_mutex_unlock(&g_jni_install_mutex);
    } else {
        atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
    }
    if ((*jvmti_env)->SetEventNotificationMode(
                jvmti_env, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL)
            != JVMTI_ERROR_NONE) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        (void) fprintf(stderr, "rs-fabric definition gate: could not enable class file load hook\n");
    }
}

static int install_jni_function_table(void) {
    jniNativeInterface *jni_functions = NULL;
    jvmtiError get_result = (*g_jvmti)->GetJNIFunctionTable(g_jvmti, &jni_functions);
    if (get_result != JVMTI_ERROR_NONE || jni_functions == NULL
            || jni_functions->DefineClass == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: GetJNIFunctionTable failed (%d)\n",
                (int) get_result);
        atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        return 0;
    }
    atomic_store_explicit(
            &g_original_jni_define_class, (JniDefineClassFunction) jni_functions->DefineClass,
            memory_order_release);
    jni_functions->DefineClass = guarded_jni_define_class;
    jvmtiError set_result = (*g_jvmti)->SetJNIFunctionTable(g_jvmti, jni_functions);
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) jni_functions);
    if (set_result != JVMTI_ERROR_NONE) {
        (void) fprintf(stderr, "rs-fabric definition gate: SetJNIFunctionTable failed (%d)\n",
                (int) set_result);
        atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        return 0;
    }
    atomic_store_explicit(&g_jni_table_installed, 1, memory_order_release);
    return 1;
}

static void *install_jni_function_table_when_live(void *unused) {
    (void) unused;
    if (pthread_mutex_lock(&g_jni_install_mutex) != 0) {
        atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        return NULL;
    }
    while (!g_vm_initialized && !g_agent_unloading) {
        if (pthread_cond_wait(&g_jni_install_ready, &g_jni_install_mutex) != 0) {
            atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
            (void) pthread_mutex_unlock(&g_jni_install_mutex);
            signal_jni_install_completion();
            return NULL;
        }
    }
    int should_install = g_vm_initialized && !g_agent_unloading;
    (void) pthread_mutex_unlock(&g_jni_install_mutex);
    if (!should_install) return NULL;

    JNIEnv *jni_env = NULL;
    if ((*g_java_vm)->AttachCurrentThread(g_java_vm, (void **) &jni_env, NULL) != JNI_OK
            || jni_env == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: could not attach JNI table installer\n");
        atomic_store_explicit(&g_jni_table_install_failed, 1, memory_order_release);
        signal_jni_install_completion();
        return NULL;
    }
#ifdef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TESTING
    struct timespec install_delay = { .tv_sec = 2, .tv_nsec = 0 };
    while (nanosleep(&install_delay, &install_delay) != 0 && errno == EINTR) {}
#endif
    (void) install_jni_function_table();
    (void) (*g_java_vm)->DetachCurrentThread(g_java_vm);
    signal_jni_install_completion();
    return NULL;
}

static void reject_class_file_load(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jint *new_class_data_len,
        unsigned char **new_class_data,
        const char *message) {
    (void) message;
    atomic_fetch_add_explicit(&g_rejected_definitions, 1, memory_order_relaxed);
    atomic_fetch_add_explicit(&g_rejected_class_file_hooks, 1, memory_order_release);
    unsigned char *invalid = NULL;
    if (new_class_data_len != NULL && new_class_data != NULL
            && (*jvmti_env)->Allocate(jvmti_env, 1, &invalid) == JVMTI_ERROR_NONE
            && invalid != NULL) {
        invalid[0] = 0;
        *new_class_data_len = 1;
        *new_class_data = invalid;
        return;
    }
    /* JVMTI event callbacks must not return a pending exception. If even the
     * one-byte invalid replacement cannot be allocated, terminating the VM is
     * the only remaining way to avoid publishing an unadmitted definition. */
    (*jni_env)->FatalError(jni_env, "rs-fabric definition gate could not fail closed");
}

static int ticket_matches(
        JNIEnv *jni_env,
        DefinitionTicket *ticket,
        jobject loader,
        const char *name,
        jint byte_count,
        const unsigned char *bytes) {
    if (ticket == NULL || ticket->identity == 0 || !pthread_equal(ticket->owner, pthread_self())
            || ticket->byte_count != byte_count || byte_count <= 0 || bytes == NULL
            || !(*jni_env)->IsSameObject(jni_env, ticket->loader, loader)
            || memcmp(ticket->bytes, bytes, (size_t) byte_count) != 0) return 0;
    char *classfile_name = NULL;
    const char *observed_name = name;
    if (ticket->internal_name != NULL && observed_name == NULL) {
        if (!classfile_internal_name(bytes, byte_count, &classfile_name)) return 0;
        observed_name = classfile_name;
    }
    int name_matches = ticket->internal_name == NULL
            || (observed_name != NULL && strcmp(ticket->internal_name, observed_name) == 0);
    free(classfile_name);
    if (!name_matches) return 0;
    if (ticket->parent != NULL && ticket->parent->identity != ticket->identity) return 0;
    return 1;
}

static int safe_class_resource_name(const char *name, size_t *length_out) {
    if (name == NULL) return 0;
    size_t length = strnlen(name, 4097);
    if (length == 0 || length > 4096 || name[0] == '/' || name[length - 1] == '/') return 0;
    size_t segment_length = 0;
    for (size_t index = 0; index < length; ++index) {
        unsigned char character = (unsigned char) name[index];
        if (character == '/') {
            if (segment_length == 0) return 0;
            segment_length = 0;
            continue;
        }
        if (character == '.' || character == ';' || character == '['
                || character == '\\' || character == ':') return 0;
        ++segment_length;
    }
    if (segment_length == 0) return 0;
    *length_out = length;
    return 1;
}

static int verify_exact_bootstrap_image_bytes(
        const char *name, jint byte_count, const unsigned char *bytes) {
    size_t name_length = 0;
    if (atomic_load_explicit(&g_jimage_ready, memory_order_acquire) == 0
            || name == NULL || byte_count <= 0 || byte_count > 4 * 1024 * 1024
            || bytes == NULL || !safe_class_resource_name(name, &name_length)) return 0;
    const char *last_slash = strrchr(name, '/');
    if (last_slash == NULL || last_slash == name) return 0;
    size_t package_length = (size_t) (last_slash - name);
    char *package_name = (char *) malloc(package_length + 1);
    char *resource_name = (char *) malloc(name_length + sizeof(".class"));
    if (package_name == NULL || resource_name == NULL) {
        free(package_name);
        free(resource_name);
        return 0;
    }
    memcpy(package_name, name, package_length);
    package_name[package_length] = '\0';
    memcpy(resource_name, name, name_length);
    memcpy(resource_name + name_length, ".class", sizeof(".class"));

    int matches = 0;
    if (pthread_mutex_lock(&g_jimage_mutex) != 0) {
        free(package_name);
        free(resource_name);
        return 0;
    }
    JImageFile *image = atomic_load_explicit(&g_jimage, memory_order_acquire);
    if (image != NULL) {
        const char *module = g_jimage_package_to_module(image, package_name);
        if (module != NULL) {
            jlong image_size = -1;
            JImageLocationRef location = g_jimage_find_resource(
                    image, module, "9.0", resource_name, &image_size);
            if (location != 0 && image_size == (jlong) byte_count) {
                unsigned char *image_bytes = (unsigned char *) malloc((size_t) image_size);
                if (image_bytes != NULL) {
                    jlong read_size = g_jimage_get_resource(
                            image, location, (char *) image_bytes, image_size);
                    matches = read_size == image_size
                            && memcmp(image_bytes, bytes, (size_t) byte_count) == 0;
                    free(image_bytes);
                }
            }
        }
    }
    (void) pthread_mutex_unlock(&g_jimage_mutex);
    free(package_name);
    free(resource_name);
    return matches;
}

static void JNICALL on_class_file_load(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jclass class_being_redefined,
        jobject loader,
        const char *name,
        jobject protection_domain,
        jint class_data_len,
        const unsigned char *class_data,
        jint *new_class_data_len,
        unsigned char **new_class_data) {
    (void) protection_domain;
    /* Redefinition/retransformation has no wrapped sink whose full VM operation
     * can be leased. Reject it before the arm barrier so it cannot race the
     * final publication of a transformed class. */
    if (class_being_redefined != NULL) {
        reject_class_file_load(
                jvmti_env, jni_env, new_class_data_len, new_class_data,
                "class redefinition and retransformation are not admitted");
        return;
    }
    if (atomic_load_explicit(&g_admission_armed, memory_order_seq_cst) == 0) {
        /* A wrapped sink accounts for the full VM call. This callback alone
         * cannot lease an unwrapped definition through installation, so reject
         * every such definition except exact bootstrap image bytes. */
        if (g_unarmed_definition_depth != 0) return;
        if (loader == NULL && verify_exact_bootstrap_image_bytes(
                    name, class_data_len, class_data)) {
            atomic_fetch_add_explicit(&g_trusted_bootstrap_definitions, 1, memory_order_relaxed);
            atomic_fetch_add_explicit(&g_trusted_bootstrap_class_file_hooks, 1, memory_order_release);
            return;
        }
        reject_class_file_load(
                jvmti_env, jni_env, new_class_data_len, new_class_data,
                "unwrapped class definition lacks a full-sink admission lease");
        return;
    }
    DefinitionTicket *ticket = g_active_ticket;
    if (!ticket_matches(jni_env, ticket, loader, name, class_data_len, class_data)) {
        if (loader == NULL && verify_exact_bootstrap_image_bytes(name, class_data_len, class_data)) {
            atomic_fetch_add_explicit(&g_trusted_bootstrap_definitions, 1, memory_order_relaxed);
            atomic_fetch_add_explicit(&g_trusted_bootstrap_class_file_hooks, 1, memory_order_release);
            return;
        }
        reject_class_file_load(
                jvmti_env, jni_env, new_class_data_len, new_class_data,
                "class bytes reached the VM without the exact active definition ticket");
        return;
    }
}

static jclass JNICALL guarded_define_class0(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jclass lookup_class,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    DefineClass0Function original = atomic_load_explicit(&g_original_define_class0, memory_order_acquire);
    if (original == NULL) {
        throw_security_exception(jni_env, "ClassLoader.defineClass0 has no captured JVM target");
        return NULL;
    }
    RETURN_IF_UNARMED_DEFINITION_IS_TRACKED(jni_env,
            original(jni_env, class_loader_class, loader, lookup_class, name, bytes, offset,
                    length, protection_domain, initialize, flags, class_data));
    DefinitionScope scope = {0};
    jclass result = NULL;
    pthread_cleanup_push(cleanup_scope, &scope);
    if (acquire_scope(&scope)
            && prepare_array_scope(&scope, jni_env, loader, lookup_class, name, bytes, offset,
                    length, protection_domain)) {
        result = original(jni_env, class_loader_class, loader, lookup_class, name,
                scope.stable_bytes, 0, length, protection_domain, initialize, flags, class_data);
    } else if (!(*jni_env)->ExceptionCheck(jni_env)) {
        throw_security_exception(jni_env, "class definition was rejected after admission closed");
    }
    pthread_cleanup_pop(1);
    return result;
}

static jclass JNICALL guarded_define_class1(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jstring source) {
    DefineClass1Function original = atomic_load_explicit(&g_original_define_class1, memory_order_acquire);
    if (original == NULL) {
        throw_security_exception(jni_env, "ClassLoader.defineClass1 has no captured JVM target");
        return NULL;
    }
    RETURN_IF_UNARMED_DEFINITION_IS_TRACKED(jni_env,
            original(jni_env, class_loader_class, loader, name, bytes, offset,
                    length, protection_domain, source));
    DefinitionScope scope = {0};
    jclass result = NULL;
    pthread_cleanup_push(cleanup_scope, &scope);
    if (acquire_scope(&scope)
            && prepare_array_scope(&scope, jni_env, loader, NULL, name, bytes, offset,
                    length, protection_domain)) {
        result = original(jni_env, class_loader_class, loader, name,
                scope.stable_bytes, 0, length, protection_domain, source);
    } else if (!(*jni_env)->ExceptionCheck(jni_env)) {
        throw_security_exception(jni_env, "class definition was rejected after admission closed");
    }
    pthread_cleanup_pop(1);
    return result;
}

static jclass JNICALL guarded_define_class2(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jstring name,
        jobject buffer,
        jint offset,
        jint length,
        jobject protection_domain,
        jstring source) {
    DefineClass2Function original = atomic_load_explicit(&g_original_define_class2, memory_order_acquire);
    if (original == NULL) {
        throw_security_exception(jni_env, "ClassLoader.defineClass2 has no captured JVM target");
        return NULL;
    }
    RETURN_IF_UNARMED_DEFINITION_IS_TRACKED(jni_env,
            original(jni_env, class_loader_class, loader, name, buffer, offset,
                    length, protection_domain, source));
    DefinitionScope scope = {0};
    jclass result = NULL;
    pthread_cleanup_push(cleanup_scope, &scope);
    if (acquire_scope(&scope)
            && prepare_direct_buffer_scope(&scope, jni_env, loader, name, buffer,
                    offset, length, protection_domain)) {
        result = original(jni_env, class_loader_class, loader, name,
                scope.stable_buffer, 0, length, protection_domain, source);
    } else if (!(*jni_env)->ExceptionCheck(jni_env)) {
        throw_security_exception(jni_env, "class definition was rejected after admission closed");
    }
    pthread_cleanup_pop(1);
    return result;
}

static jclass JNICALL guarded_unsafe_define_class0(
        JNIEnv *jni_env,
        jobject unsafe,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject loader,
        jobject protection_domain) {
    UnsafeDefineClass0Function original = atomic_load_explicit(
            &g_original_unsafe_define_class0, memory_order_acquire);
    if (original == NULL) {
        throw_security_exception(jni_env, "Unsafe.defineClass0 has no captured JVM target");
        return NULL;
    }
    RETURN_IF_UNARMED_DEFINITION_IS_TRACKED(jni_env,
            original(jni_env, unsafe, name, bytes, offset, length, loader, protection_domain));
    DefinitionScope scope = {0};
    jclass result = NULL;
    pthread_cleanup_push(cleanup_scope, &scope);
    if (acquire_scope(&scope)
            && prepare_array_scope(&scope, jni_env, loader, NULL, name, bytes, offset,
                    length, protection_domain)) {
        result = original(jni_env, unsafe, name, scope.stable_bytes, 0,
                length, loader, protection_domain);
    } else if (!(*jni_env)->ExceptionCheck(jni_env)) {
        throw_security_exception(jni_env, "Unsafe class definition was rejected after admission closed");
    }
    pthread_cleanup_pop(1);
    return result;
}

static jclass JNICALL guarded_jni_define_class(
        JNIEnv *jni_env,
        const char *name,
        jobject loader,
        const jbyte *bytes,
        jsize byte_count) {
    JniDefineClassFunction original = atomic_load_explicit(
            &g_original_jni_define_class, memory_order_acquire);
    if (original == NULL) {
        throw_security_exception(jni_env, "JNI DefineClass has no captured JVM target");
        return NULL;
    }
    RETURN_IF_UNARMED_DEFINITION_IS_TRACKED(jni_env,
            original(jni_env, name, loader, bytes, byte_count));
    DefinitionScope scope = {0};
    jclass result = NULL;
    pthread_cleanup_push(cleanup_scope, &scope);
    if (acquire_scope(&scope) && prepare_jni_scope(&scope, jni_env, loader, name, bytes, byte_count)) {
        result = original(jni_env, name, loader, (const jbyte *) scope.ticket.bytes, byte_count);
    } else if (!(*jni_env)->ExceptionCheck(jni_env)) {
        throw_security_exception(jni_env, "JNI class definition was rejected after admission closed");
    }
    pthread_cleanup_pop(1);
    return result;
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *java_vm, char *options, void *reserved) {
    (void) options;
    (void) reserved;
    if (!verify_native_agent_startup_order()) return JNI_ERR;
    if (rs_fabric_definition_admission_initialize(&g_admission) != 0) {
        (void) fprintf(stderr, "rs-fabric definition gate: admission initialization failed\n");
        return JNI_ERR;
    }
    g_java_vm = java_vm;
    if ((*java_vm)->GetEnv(java_vm, (void **) &g_jvmti, JVMTI_VERSION_1_2) != JNI_OK
            || g_jvmti == NULL) {
        (void) fprintf(stderr, "rs-fabric definition gate: JVMTI 1.2 is unavailable\n");
        return JNI_ERR;
    }

    jvmtiCapabilities capabilities;
    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_generate_native_method_bind_events = 1;
    capabilities.can_generate_all_class_hook_events = 1;
    capabilities.can_generate_breakpoint_events = 1;
    /* The native hook must receive redefine/retransform callbacks so it can
     * reject those VM operations that have no lease-owning definition sink. */
    capabilities.can_retransform_classes = 1;
    jvmtiError capability_result = (*g_jvmti)->AddCapabilities(g_jvmti, &capabilities);
    if (capability_result != JVMTI_ERROR_NONE) {
        (void) fprintf(stderr, "rs-fabric definition gate: AddCapabilities failed (%d)\n",
                (int) capability_result);
        return JNI_ERR;
    }
    jvmtiCapabilities acquired_capabilities;
    memset(&acquired_capabilities, 0, sizeof(acquired_capabilities));
    if ((*g_jvmti)->GetCapabilities(g_jvmti, &acquired_capabilities) != JVMTI_ERROR_NONE
            || acquired_capabilities.can_retransform_classes == 0) {
        (void) fprintf(stderr,
                "rs-fabric definition gate: retransformation-capable class hooks are unavailable\n");
        return JNI_ERR;
    }

    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.VMInit = on_vm_init;
    callbacks.ClassPrepare = on_class_prepare;
    callbacks.Breakpoint = on_breakpoint;
    callbacks.NativeMethodBind = on_native_method_bind;
    callbacks.ClassFileLoadHook = on_class_file_load;
    if ((*g_jvmti)->SetEventCallbacks(g_jvmti, &callbacks, (jint) sizeof(callbacks))
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_BREAKPOINT, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL)
                    != JVMTI_ERROR_NONE) {
        (void) fprintf(stderr, "rs-fabric definition gate: could not register JVMTI callbacks\n");
        return JNI_ERR;
    }
    if (!initialize_jni_install_condition()) return JNI_ERR;
    if (pthread_create(
                &g_jni_install_thread, NULL, install_jni_function_table_when_live, NULL) != 0) {
        (void) fprintf(stderr, "rs-fabric definition gate: could not create JNI table installer\n");
        destroy_jni_install_condition();
        return JNI_ERR;
    }
    g_jni_install_thread_created = 1;
    return JNI_OK;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeAvailable(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    int available = g_jvmti != NULL && g_admission.initialized
                    && atomic_load_explicit(&g_jni_table_installed, memory_order_acquire) != 0
                    && atomic_load_explicit(&g_binding_failure, memory_order_acquire) == 0
                    && atomic_load_explicit(&g_early_binding_overflow, memory_order_acquire) == 0
                    && atomic_load_explicit(&g_jimage_ready, memory_order_acquire) != 0
                    && atomic_load_explicit(&g_transformer_guard_ready, memory_order_acquire) != 0
                    && g_security_exception != NULL && g_class_format_error != NULL
                    && atomic_load_explicit(&g_original_define_class0, memory_order_acquire) != NULL
                    && atomic_load_explicit(&g_original_define_class1, memory_order_acquire) != NULL
                    && atomic_load_explicit(&g_original_define_class2, memory_order_acquire) != NULL
                    && atomic_load_explicit(
                               &g_original_unsafe_define_class0, memory_order_acquire) != NULL
                    && atomic_load_explicit(&g_original_jni_define_class, memory_order_acquire) != NULL;
    return available ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeArm(
        JNIEnv *jni_env,
        jclass gate_class,
        jobject authority,
        jobject instrumentation,
        jobject final_transformer) {
    (void) gate_class;
    if (authority == NULL || instrumentation == NULL || final_transformer == NULL
            || g_jvmti == NULL || g_admission.initialized == 0
            || atomic_load_explicit(&g_jni_table_installed, memory_order_acquire) == 0
            || atomic_load_explicit(&g_binding_failure, memory_order_acquire) != 0
            || atomic_load_explicit(&g_jimage_ready, memory_order_acquire) == 0
            || atomic_load_explicit(&g_transformer_guard_ready, memory_order_acquire) == 0
            || rs_fabric_definition_admission_is_closed(&g_admission)) return JNI_FALSE;
    int expected = 0;
    if (!atomic_compare_exchange_strong_explicit(
                &g_arm_in_progress, &expected, 1, memory_order_seq_cst, memory_order_seq_cst)) {
        return JNI_FALSE;
    }
    if (atomic_load_explicit(&g_admission_armed, memory_order_acquire) != 0
            || rs_fabric_definition_admission_is_closed(&g_admission)) {
        atomic_store_explicit(&g_arm_in_progress, 0, memory_order_seq_cst);
        return JNI_FALSE;
    }
    if (!wait_for_unarmed_definitions()) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        return JNI_FALSE;
    }
    jclass authority_class = (*jni_env)->GetObjectClass(jni_env, authority);
    if (authority_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        return JNI_FALSE;
    }
    jmethodID authorize = (*jni_env)->GetMethodID(
            jni_env, authority_class, "authorize", AUTHORITY_SIGNATURE);
    if (authorize == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, authority_class);
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        return JNI_FALSE;
    }
    jobject authority_global = (*jni_env)->NewGlobalRef(jni_env, authority);
    if (authority_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, authority_class);
    if (authority_global == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        if (authority_global != NULL) (*jni_env)->DeleteGlobalRef(jni_env, authority_global);
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        return JNI_FALSE;
    }
    atomic_store_explicit(&g_transformer_registration_closed, 1, memory_order_release);
    if (!wait_for_transformer_registrations_to_finish(jni_env)) {
        atomic_store_explicit(&g_transformer_registration_closed, 0, memory_order_release);
        (*jni_env)->DeleteGlobalRef(jni_env, authority_global);
        atomic_store_explicit(&g_arm_in_progress, 0, memory_order_seq_cst);
        return JNI_FALSE;
    }
    if (!register_final_definition_transformer(jni_env, instrumentation, final_transformer)) {
        atomic_store_explicit(&g_binding_failure, 1, memory_order_release);
        (*jni_env)->DeleteGlobalRef(jni_env, authority_global);
        atomic_store_explicit(&g_arm_in_progress, 0, memory_order_seq_cst);
        return JNI_FALSE;
    }
    g_authority = authority_global;
    g_authorize_method = authorize;
    atomic_store_explicit(&g_admission_armed, 1, memory_order_seq_cst);
    atomic_store_explicit(&g_arm_in_progress, 0, memory_order_seq_cst);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeIsArming(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return atomic_load_explicit(&g_arm_in_progress, memory_order_seq_cst) != 0
            && atomic_load_explicit(&g_admission_armed, memory_order_seq_cst) == 0
            ? JNI_TRUE
            : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeIsTransformerRegistrationClosed(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return atomic_load_explicit(&g_transformer_registration_closed, memory_order_acquire) != 0
            ? JNI_TRUE
            : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeVerifyFinalDefinition(
        JNIEnv *jni_env,
        jclass gate_class,
        jobject loader,
        jstring class_name,
        jclass class_being_redefined,
        jbyteArray class_bytes) {
    (void) gate_class;
    if (atomic_load_explicit(&g_admission_armed, memory_order_acquire) == 0) return JNI_TRUE;
    if (class_being_redefined != NULL || class_bytes == NULL) return JNI_FALSE;
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count <= 0 || byte_count > MAX_CLASSFILE_BYTES) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        return JNI_FALSE;
    }
    jbyte *bytes = (*jni_env)->GetByteArrayElements(jni_env, class_bytes, NULL);
    if (bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        return JNI_FALSE;
    }
    char *actual_name = NULL;
    char *requested_name = normalize_internal_name(jni_env, class_name);
    int valid_name = class_name == NULL || requested_name != NULL;
    int valid_classfile = classfile_internal_name(
            (const unsigned char *) bytes, (jint) byte_count, &actual_name);
    jboolean admitted = JNI_FALSE;
    if (valid_name && valid_classfile
            && (requested_name == NULL || strcmp(requested_name, actual_name) == 0)) {
        if (loader == NULL
                && verify_exact_bootstrap_image_bytes(actual_name, (jint) byte_count,
                        (const unsigned char *) bytes)) {
            atomic_fetch_add_explicit(&g_trusted_bootstrap_definitions, 1, memory_order_relaxed);
            admitted = JNI_TRUE;
        } else {
            DefinitionTicket *ticket = g_active_ticket;
            if (ticket_matches(jni_env, ticket, loader, actual_name,
                        (jint) byte_count, (const unsigned char *) bytes)) {
                admitted = JNI_TRUE;
            }
        }
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
        admitted = JNI_FALSE;
    }
    (*jni_env)->ReleaseByteArrayElements(jni_env, class_bytes, bytes, JNI_ABORT);
    free(actual_name);
    free(requested_name);
    return admitted;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeBeginDrain(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    if (atomic_load_explicit(&g_admission_armed, memory_order_acquire) == 0) return JNI_FALSE;
    if (rs_fabric_definition_admission_request_close(&g_admission) != 0) return JNI_FALSE;
    RsFabricDefinitionAdmissionThreadState *state = thread_state_for_current_thread();
    if (state == NULL) return JNI_TRUE;
    (void) rs_fabric_definition_admission_begin_draining(&g_admission, state);
    return rs_fabric_definition_admission_try_is_closed(&g_admission) == 1
            ? JNI_TRUE
            : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeAwaitAndPublishTerminal(
        JNIEnv *jni_env, jclass gate_class) {
    (void) gate_class;
    if (atomic_load_explicit(&g_admission_armed, memory_order_acquire) == 0) return JNI_FALSE;
    if (rs_fabric_definition_admission_request_close(&g_admission) != 0) return JNI_FALSE;
    if (g_active_ticket != NULL) {
        throw_security_exception(jni_env, "definition drain cannot wait from inside a definition sink");
        return JNI_FALSE;
    }
    RsFabricDefinitionAdmissionThreadState *state = thread_state_for_current_thread();
    if (state == NULL) return JNI_FALSE;
    int drained = rs_fabric_definition_admission_close_and_drain(&g_admission, state);
    if (drained != 0) return JNI_FALSE;
    return rs_fabric_definition_admission_publish_terminal(&g_admission, state) == 0
            ? JNI_TRUE
            : JNI_FALSE;
}

#ifdef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TESTING
JNIEXPORT void JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeDefinitionAdmissionGateIntegrationTest_nativeFailNextThreadStateLookupForTest(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    g_fail_next_thread_state_lookup_for_test = 1;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeDefinitionAdmissionGateIntegrationTest_nativeThreadStateLookupFailureCountForTest(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return atomic_load_explicit(&g_thread_state_lookup_failure_count_for_test, memory_order_acquire);
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeDefinitionAdmissionGateIntegrationTest_nativeJniInstallWaitObservedForTest(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return atomic_load_explicit(&g_jni_install_wait_observed_for_test, memory_order_acquire);
}
#endif

JNIEXPORT jlong JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeActiveLeases(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return (jlong) rs_fabric_definition_admission_active(&g_admission);
}

JNIEXPORT jboolean JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeIsTerminal(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return rs_fabric_definition_admission_is_terminal(&g_admission) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeTrustedBootstrapDefinitionCount(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return (jlong) atomic_load_explicit(&g_trusted_bootstrap_definitions, memory_order_acquire);
}

JNIEXPORT jlong JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeRejectedClassFileHookCount(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return (jlong) atomic_load_explicit(&g_rejected_class_file_hooks, memory_order_acquire);
}

JNIEXPORT jlong JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeClassDefinitionGate_nativeTrustedBootstrapClassFileHookCount(
        JNIEnv *jni_env, jclass gate_class) {
    (void) jni_env;
    (void) gate_class;
    return (jlong) atomic_load_explicit(&g_trusted_bootstrap_class_file_hooks, memory_order_acquire);
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *java_vm) {
    if (g_jni_install_thread_created) {
        if (pthread_mutex_lock(&g_jni_install_mutex) == 0) {
            g_agent_unloading = 1;
            (void) pthread_cond_broadcast(&g_jni_install_ready);
            (void) pthread_mutex_unlock(&g_jni_install_mutex);
        }
        (void) pthread_join(g_jni_install_thread, NULL);
        g_jni_install_thread_created = 0;
    }
    destroy_jni_install_condition();
    JNIEnv *jni_env = NULL;
    if (g_authority != NULL && (*java_vm)->GetEnv(java_vm, (void **) &jni_env, JNI_VERSION_1_6) == JNI_OK) {
        (*jni_env)->DeleteGlobalRef(jni_env, g_authority);
    }
    if (g_security_exception != NULL && jni_env != NULL) {
        (*jni_env)->DeleteGlobalRef(jni_env, g_security_exception);
    }
    if (g_class_format_error != NULL && jni_env != NULL) {
        (*jni_env)->DeleteGlobalRef(jni_env, g_class_format_error);
    }
    if (pthread_mutex_lock(&g_jimage_mutex) == 0) {
        JImageFile *image = atomic_exchange_explicit(&g_jimage, NULL, memory_order_acq_rel);
        atomic_store_explicit(&g_jimage_ready, 0, memory_order_release);
        if (image != NULL && g_jimage_close != NULL) g_jimage_close(image);
        if (g_jimage_library != NULL) (void) dlclose(g_jimage_library);
        g_jimage_library = NULL;
        (void) pthread_mutex_unlock(&g_jimage_mutex);
    }
    g_java_vm = NULL;
}
