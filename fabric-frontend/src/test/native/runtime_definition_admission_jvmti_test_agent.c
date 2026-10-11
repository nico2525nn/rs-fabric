#define _POSIX_C_SOURCE 200809L
#define _GNU_SOURCE

#ifndef RS_FABRIC_DEFINITION_ADMISSION_TESTING
#error "the JVMTI sink wrapper is a live-test agent, not a production native agent"
#endif

#include "../../agent/native/runtime_definition_admission.h"

#include <jni.h>
#include <jvmti.h>

#include <errno.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

typedef jclass(JNICALL *DefineClass0Function)(
        JNIEnv *, jclass, jobject, jclass, jstring, jbyteArray, jint, jint, jobject,
        jboolean, jint, jobject);
typedef jclass(JNICALL *DefineClass1Function)(
        JNIEnv *, jclass, jobject, jstring, jbyteArray, jint, jint, jobject, jstring);
typedef jclass(JNICALL *DefineClass2Function)(
        JNIEnv *, jclass, jobject, jstring, jobject, jint, jint, jobject, jstring);

static const char *const CLASS_LOADER_SIGNATURE = "Ljava/lang/ClassLoader;";
static const char *const DEFINE_CLASS0_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BIILjava/security/ProtectionDomain;ZILjava/lang/Object;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS1_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[BIILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS2_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/nio/ByteBuffer;IILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";

static jvmtiEnv *g_jvmti;
static jclass g_security_exception_class;
static void *g_java_library;
static atomic_int g_install_failed;
static RsFabricDefinitionAdmission g_admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
static pthread_key_t g_thread_state_key;
static pthread_once_t g_thread_state_key_once = PTHREAD_ONCE_INIT;
static int g_thread_state_key_result = -1;
static _Atomic(DefineClass0Function) g_original_define_class0;
static _Atomic(DefineClass1Function) g_original_define_class1;
static _Atomic(DefineClass2Function) g_original_define_class2;
static atomic_int g_admission_enforced;
static atomic_int g_thread_state_failure;

#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
static atomic_uint g_native_bind_mask;
static atomic_uint g_define_class0_calls;
static atomic_uint g_define_class1_calls;
static atomic_uint g_define_class2_calls;
static atomic_uint g_unadmitted_fixture_definitions;
static atomic_uint g_fixture_definition_hooks;
static atomic_uint g_max_fixture_lease_depth;
static pthread_mutex_t g_test_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_drain_await_mutex = PTHREAD_MUTEX_INITIALIZER;
static atomic_int g_transform_entered;
static atomic_int g_release_transform;
static int g_drain_started;
static int g_drain_completed;
static int g_drain_result = -99;
static struct timespec g_drain_completed_at;
static int g_drain_completion_time_valid;
static pthread_t g_drain_thread;
static int g_drain_thread_valid;
static int g_drain_thread_joined;
static atomic_int g_drain_await_test_enabled;
static atomic_int g_drain_await_contention_observed;
static pthread_t g_test_mutex_holder_thread;
static int g_test_mutex_holder_thread_valid;
static atomic_int g_test_mutex_is_held;
static atomic_int g_test_mutex_hold_release;
static atomic_int g_test_mutex_hold_failure;
static atomic_int g_direct_bypass_result;
#endif

static jclass JNICALL guarded_define_class0(
        JNIEnv *, jclass, jobject, jclass, jstring, jbyteArray, jint, jint, jobject,
        jboolean, jint, jobject);
static jclass JNICALL guarded_define_class1(
        JNIEnv *, jclass, jobject, jstring, jbyteArray, jint, jint, jobject, jstring);
static jclass JNICALL guarded_define_class2(
        JNIEnv *, jclass, jobject, jstring, jobject, jint, jint, jobject, jstring);

static void *resolve_java_library_symbol(const char *java_home, const char *symbol_name) {
    char expected_library[PATH_MAX];
    char expected_real_path[PATH_MAX];
    int path_length;
    if (java_home == NULL || symbol_name == NULL
            || (path_length = snprintf(
                    expected_library, sizeof(expected_library), "%s/lib/libjava.so", java_home)) < 0
            || path_length >= (int) sizeof(expected_library)
            || realpath(expected_library, expected_real_path) == NULL) {
        return NULL;
    }
    if (g_java_library == NULL) {
        g_java_library = dlopen(expected_real_path, RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
        if (g_java_library == NULL) {
            return NULL;
        }
    }
    void *symbol = dlsym(g_java_library, symbol_name);
    Dl_info symbol_info;
    char symbol_real_path[PATH_MAX];
    if (symbol == NULL || dladdr(symbol, &symbol_info) == 0 || symbol_info.dli_fname == NULL
            || realpath(symbol_info.dli_fname, symbol_real_path) == NULL
            || strcmp(expected_real_path, symbol_real_path) != 0) {
        return NULL;
    }
    return symbol;
}

static int install_native_definition_wrappers(JNIEnv *jni_env) {
    jclass system_class = (*jni_env)->FindClass(jni_env, "java/lang/System");
    jmethodID get_property = system_class == NULL || (*jni_env)->ExceptionCheck(jni_env)
            ? NULL
            : (*jni_env)->GetStaticMethodID(
                    jni_env, system_class, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;");
    jstring java_home_key = get_property == NULL
            ? NULL
            : (*jni_env)->NewStringUTF(jni_env, "java.home");
    jstring java_home_value = java_home_key == NULL || (*jni_env)->ExceptionCheck(jni_env)
            ? NULL
            : (jstring) (*jni_env)->CallStaticObjectMethod(jni_env, system_class, get_property, java_home_key);
    const char *java_home = java_home_value == NULL || (*jni_env)->ExceptionCheck(jni_env)
            ? NULL
            : (*jni_env)->GetStringUTFChars(jni_env, java_home_value, NULL);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
        java_home = NULL;
    }

    void *define_class0 = resolve_java_library_symbol(
            java_home, "Java_java_lang_ClassLoader_defineClass0");
    void *define_class1 = resolve_java_library_symbol(
            java_home, "Java_java_lang_ClassLoader_defineClass1");
    void *define_class2 = resolve_java_library_symbol(
            java_home, "Java_java_lang_ClassLoader_defineClass2");
    if (java_home != NULL) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, java_home_value, java_home);
    }
    if (java_home_value != NULL) (*jni_env)->DeleteLocalRef(jni_env, java_home_value);
    if (java_home_key != NULL) (*jni_env)->DeleteLocalRef(jni_env, java_home_key);
    if (system_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, system_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
    }
    if (define_class0 == NULL || define_class1 == NULL || define_class2 == NULL) {
        return 0;
    }

    atomic_store_explicit(&g_original_define_class0, (DefineClass0Function) define_class0, memory_order_release);
    atomic_store_explicit(&g_original_define_class1, (DefineClass1Function) define_class1, memory_order_release);
    atomic_store_explicit(&g_original_define_class2, (DefineClass2Function) define_class2, memory_order_release);
    jclass class_loader = (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader");
    if (class_loader == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        return 0;
    }
    JNINativeMethod replacements[] = {
        {"defineClass0", (char *) DEFINE_CLASS0_SIGNATURE, (void *) guarded_define_class0},
        {"defineClass1", (char *) DEFINE_CLASS1_SIGNATURE, (void *) guarded_define_class1},
        {"defineClass2", (char *) DEFINE_CLASS2_SIGNATURE, (void *) guarded_define_class2}
    };
    int registered = (*jni_env)->RegisterNatives(
            jni_env, class_loader, replacements, (jint) (sizeof(replacements) / sizeof(replacements[0])))
            == JNI_OK && !(*jni_env)->ExceptionCheck(jni_env);
    if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
    (*jni_env)->DeleteLocalRef(jni_env, class_loader);
    return registered;
}

static void destroy_thread_state(void *opaque) {
    RsFabricDefinitionAdmissionThreadState *state =
            (RsFabricDefinitionAdmissionThreadState *) opaque;
    if (state == NULL) {
        return;
    }
    if (rs_fabric_definition_admission_thread_state_destroy(state) != 0) {
        atomic_store_explicit(&g_thread_state_failure, 1, memory_order_relaxed);
        return;
    }
    free(state);
}

static void create_thread_state_key(void) {
    g_thread_state_key_result = pthread_key_create(&g_thread_state_key, destroy_thread_state);
}

static RsFabricDefinitionAdmissionThreadState *current_thread_state(int create) {
    if (pthread_once(&g_thread_state_key_once, create_thread_state_key) != 0
            || g_thread_state_key_result != 0) {
        atomic_store_explicit(&g_thread_state_failure, 1, memory_order_relaxed);
        return NULL;
    }
    RsFabricDefinitionAdmissionThreadState *state =
            (RsFabricDefinitionAdmissionThreadState *) pthread_getspecific(g_thread_state_key);
    if (state != NULL || !create) {
        return state;
    }
    state = (RsFabricDefinitionAdmissionThreadState *) calloc(1, sizeof(*state));
    if (state == NULL || rs_fabric_definition_admission_thread_state_initialize(state) != 0) {
        free(state);
        atomic_store_explicit(&g_thread_state_failure, 1, memory_order_relaxed);
        return NULL;
    }
    if (pthread_setspecific(g_thread_state_key, state) != 0) {
        (void) rs_fabric_definition_admission_thread_state_destroy(state);
        free(state);
        atomic_store_explicit(&g_thread_state_failure, 1, memory_order_relaxed);
        return NULL;
    }
    return state;
}

static int begin_definition_admission(RsFabricDefinitionAdmissionThreadState **state_out) {
    if (state_out == NULL) {
        return -1;
    }
    *state_out = NULL;
    if (atomic_load_explicit(&g_admission_enforced, memory_order_acquire) == 0) {
        return 0;
    }
    RsFabricDefinitionAdmissionThreadState *state = current_thread_state(1);
    if (state == NULL) {
        return -1;
    }
    int result = rs_fabric_definition_admission_enter(&g_admission, state);
    if (result == 1) {
        *state_out = state;
    }
    return result;
}

static void leave_definition_admission(void *opaque) {
    RsFabricDefinitionAdmissionThreadState *state =
            (RsFabricDefinitionAdmissionThreadState *) opaque;
    if (state != NULL && rs_fabric_definition_admission_leave(&g_admission, state) != 0) {
        atomic_store_explicit(&g_thread_state_failure, 1, memory_order_relaxed);
    }
}

static void throw_admission_rejected(JNIEnv *jni_env, const char *message) {
    if (g_security_exception_class != NULL) {
        (void) (*jni_env)->ThrowNew(jni_env, g_security_exception_class, message);
        return;
    }
    jclass exception_class = (*jni_env)->FindClass(jni_env, "java/lang/SecurityException");
    if (exception_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        (void) (*jni_env)->ThrowNew(jni_env, exception_class, message);
        (*jni_env)->DeleteLocalRef(jni_env, exception_class);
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
        throw_admission_rejected(jni_env, "ClassLoader.defineClass0 has no captured JVM target");
        return NULL;
    }
    RsFabricDefinitionAdmissionThreadState *state = NULL;
    int admission = begin_definition_admission(&state);
    if (admission < 0) {
        throw_admission_rejected(jni_env, "class definition was rejected after admission closed");
        return NULL;
    }
    if (admission == 0) {
        return original(jni_env, class_loader_class, loader, lookup_class, name, bytes,
                offset, length, protection_domain, initialize, flags, class_data);
    }
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
    atomic_fetch_add_explicit(&g_define_class0_calls, 1, memory_order_relaxed);
#endif
    jclass result = NULL;
    pthread_cleanup_push(leave_definition_admission, state);
    result = original(jni_env, class_loader_class, loader, lookup_class, name, bytes,
            offset, length, protection_domain, initialize, flags, class_data);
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
        throw_admission_rejected(jni_env, "ClassLoader.defineClass1 has no captured JVM target");
        return NULL;
    }
    RsFabricDefinitionAdmissionThreadState *state = NULL;
    int admission = begin_definition_admission(&state);
    if (admission < 0) {
        throw_admission_rejected(jni_env, "class definition was rejected after admission closed");
        return NULL;
    }
    if (admission == 0) {
        return original(jni_env, class_loader_class, loader, name, bytes, offset,
                length, protection_domain, source);
    }
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
    atomic_fetch_add_explicit(&g_define_class1_calls, 1, memory_order_relaxed);
#endif
    jclass result = NULL;
    pthread_cleanup_push(leave_definition_admission, state);
    result = original(jni_env, class_loader_class, loader, name, bytes, offset,
            length, protection_domain, source);
    pthread_cleanup_pop(1);
    return result;
}

static jclass JNICALL guarded_define_class2(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jstring name,
        jobject byte_buffer,
        jint offset,
        jint length,
        jobject protection_domain,
        jstring source) {
    DefineClass2Function original = atomic_load_explicit(&g_original_define_class2, memory_order_acquire);
    if (original == NULL) {
        throw_admission_rejected(jni_env, "ClassLoader.defineClass2 has no captured JVM target");
        return NULL;
    }
    RsFabricDefinitionAdmissionThreadState *state = NULL;
    int admission = begin_definition_admission(&state);
    if (admission < 0) {
        throw_admission_rejected(jni_env, "class definition was rejected after admission closed");
        return NULL;
    }
    if (admission == 0) {
        return original(jni_env, class_loader_class, loader, name, byte_buffer, offset,
                length, protection_domain, source);
    }
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
    atomic_fetch_add_explicit(&g_define_class2_calls, 1, memory_order_relaxed);
#endif
    jclass result = NULL;
    pthread_cleanup_push(leave_definition_admission, state);
    result = original(jni_env, class_loader_class, loader, name, byte_buffer, offset,
            length, protection_domain, source);
    pthread_cleanup_pop(1);
    return result;
}

static int bind_native_method(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jmethodID method,
        void *address,
        void **new_address_ptr) {
    char *method_name = NULL;
    char *signature = NULL;
    jclass declaring_class = NULL;
    char *class_signature = NULL;
    int result = 0;
    if ((*jvmti_env)->GetMethodName(jvmti_env, method, &method_name, &signature, NULL) != JVMTI_ERROR_NONE
            || (*jvmti_env)->GetMethodDeclaringClass(jvmti_env, method, &declaring_class) != JVMTI_ERROR_NONE
            || declaring_class == NULL
            || (*jvmti_env)->GetClassSignature(jvmti_env, declaring_class, &class_signature, NULL)
                    != JVMTI_ERROR_NONE) {
        goto done;
    }
    if (strcmp(class_signature, CLASS_LOADER_SIGNATURE) != 0) {
        goto done;
    }
    if (strcmp(method_name, "defineClass0") == 0 && strcmp(signature, DEFINE_CLASS0_SIGNATURE) == 0) {
        if (address != (void *) guarded_define_class0) {
            atomic_store_explicit(&g_original_define_class0, (DefineClass0Function) address, memory_order_release);
        }
        *new_address_ptr = (void *) guarded_define_class0;
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
        atomic_fetch_or_explicit(&g_native_bind_mask, 1U, memory_order_relaxed);
#endif
        result = 1;
    } else if (strcmp(method_name, "defineClass1") == 0 && strcmp(signature, DEFINE_CLASS1_SIGNATURE) == 0) {
        if (address != (void *) guarded_define_class1) {
            atomic_store_explicit(&g_original_define_class1, (DefineClass1Function) address, memory_order_release);
        }
        *new_address_ptr = (void *) guarded_define_class1;
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
        atomic_fetch_or_explicit(&g_native_bind_mask, 2U, memory_order_relaxed);
#endif
        result = 1;
    } else if (strcmp(method_name, "defineClass2") == 0 && strcmp(signature, DEFINE_CLASS2_SIGNATURE) == 0) {
        if (address != (void *) guarded_define_class2) {
            atomic_store_explicit(&g_original_define_class2, (DefineClass2Function) address, memory_order_release);
        }
        *new_address_ptr = (void *) guarded_define_class2;
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
        atomic_fetch_or_explicit(&g_native_bind_mask, 4U, memory_order_relaxed);
#endif
        result = 1;
    }

done:
    if (method_name != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) method_name);
    if (signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) signature);
    if (class_signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) class_signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    return result;
}

static void JNICALL on_native_method_bind(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jthread thread,
        jmethodID method,
        void *address,
        void **new_address_ptr) {
    (void) thread;
    if (method == NULL || address == NULL || new_address_ptr == NULL) {
        return;
    }
    (void) bind_native_method(jvmti_env, jni_env, method, address, new_address_ptr);
}

static void JNICALL on_vm_init(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread) {
    (void) jvmti_env;
    (void) thread;
    jclass local = (*jni_env)->FindClass(jni_env, "java/lang/SecurityException");
    if (local == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        return;
    }
    g_security_exception_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, local);
    (*jni_env)->DeleteLocalRef(jni_env, local);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
        g_security_exception_class = NULL;
    }
    if (!install_native_definition_wrappers(jni_env)) {
        atomic_store_explicit(&g_install_failed, 1, memory_order_release);
    }
}

static int is_admission_fixture(const char *name) {
    static const char prefix[] = "dev/rsfabric/frontend/admission/fixture/";
    return name != NULL && strncmp(name, prefix, sizeof(prefix) - 1U) == 0;
}

static void record_max_depth(unsigned int depth) {
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
    unsigned int maximum = atomic_load_explicit(&g_max_fixture_lease_depth, memory_order_relaxed);
    while (maximum < depth
            && !atomic_compare_exchange_weak_explicit(
                    &g_max_fixture_lease_depth,
                    &maximum,
                    depth,
                    memory_order_relaxed,
                    memory_order_relaxed)) {
    }
#else
    (void) depth;
#endif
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
    (void) jvmti_env;
    (void) loader;
    (void) new_class_data_len;
    (void) new_class_data;
    (void) protection_domain;
    (void) class_data_len;
    (void) class_data;
    if (atomic_load_explicit(&g_admission_enforced, memory_order_acquire) == 0
            || class_being_redefined != NULL) {
        return;
    }

    RsFabricDefinitionAdmissionThreadState *state = current_thread_state(0);
    if (state != NULL && state->depth != 0) {
        if (is_admission_fixture(name)) {
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
            atomic_fetch_add_explicit(&g_fixture_definition_hooks, 1, memory_order_relaxed);
#endif
            record_max_depth((unsigned int) state->depth);
        }
        return;
    }

    /* Unnamed bootstrap definitions cannot be scoped by JVMTI name, so fail closed. */
    if (loader == NULL && name != NULL && !is_admission_fixture(name)) {
        return;
    }

    if (is_admission_fixture(name)) {
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
        atomic_fetch_add_explicit(&g_unadmitted_fixture_definitions, 1, memory_order_relaxed);
#endif
    }
    if (!(*jni_env)->ExceptionCheck(jni_env) && g_security_exception_class != NULL) {
        (void) (*jni_env)->ThrowNew(
                jni_env, g_security_exception_class,
                "class definition reached JVMTI without an admission lease");
    }
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *java_vm, char *options, void *reserved) {
    (void) options;
    (void) reserved;
    if (rs_fabric_definition_admission_initialize(&g_admission) != 0
            || pthread_once(&g_thread_state_key_once, create_thread_state_key) != 0
            || g_thread_state_key_result != 0
            || (*java_vm)->GetEnv(java_vm, (void **) &g_jvmti, JVMTI_VERSION_1_2) != JNI_OK) {
        return JNI_ERR;
    }
    jvmtiCapabilities capabilities;
    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_generate_native_method_bind_events = 1;
    capabilities.can_generate_all_class_hook_events = 1;
    if ((*g_jvmti)->AddCapabilities(g_jvmti, &capabilities) != JVMTI_ERROR_NONE) {
        return JNI_ERR;
    }
    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.VMInit = on_vm_init;
    callbacks.NativeMethodBind = on_native_method_bind;
    callbacks.ClassFileLoadHook = on_class_file_load;
    if ((*g_jvmti)->SetEventCallbacks(g_jvmti, &callbacks, sizeof(callbacks)) != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL) != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL) != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL) != JVMTI_ERROR_NONE) {
        return JNI_ERR;
    }
    return JNI_OK;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *java_vm, void *reserved) {
    (void) java_vm;
    (void) reserved;
    return JNI_VERSION_1_8;
}

#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
static int deadline_after_milliseconds(long milliseconds, struct timespec *deadline) {
    if (deadline == NULL || clock_gettime(CLOCK_MONOTONIC, deadline) != 0) {
        return -1;
    }
    deadline->tv_sec += milliseconds / 1000;
    deadline->tv_nsec += (milliseconds % 1000) * 1000000L;
    if (deadline->tv_nsec >= 1000000000L) {
        ++deadline->tv_sec;
        deadline->tv_nsec -= 1000000000L;
    }
    return 0;
}

static int deadline_after_jlong_milliseconds(jlong milliseconds, struct timespec *deadline) {
    if (milliseconds < 0 || milliseconds > 60000) return -1;
    return deadline_after_milliseconds((long) milliseconds, deadline);
}

static int is_before_deadline(const struct timespec *time, const struct timespec *deadline) {
    return time->tv_sec < deadline->tv_sec
            || (time->tv_sec == deadline->tv_sec && time->tv_nsec < deadline->tv_nsec);
}

static int pause_until_next_poll(const struct timespec *deadline) {
    struct timespec now;
    if (deadline == NULL || clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
    if (!is_before_deadline(&now, deadline)) return ETIMEDOUT;
    struct timespec wake = now;
    wake.tv_nsec += 1000000L;
    if (wake.tv_nsec >= 1000000000L) {
        ++wake.tv_sec;
        wake.tv_nsec -= 1000000000L;
    }
    if (!is_before_deadline(&wake, deadline)) wake = *deadline;
    int result = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &wake, NULL);
    if (result == EINTR) {
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
        return is_before_deadline(&now, deadline) ? 0 : ETIMEDOUT;
    }
    return result;
}

static int try_lock_until(
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        atomic_int *contention_observed) {
    if (mutex == NULL || deadline == NULL) return EINVAL;
    for (;;) {
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
        if (!is_before_deadline(&now, deadline)) return ETIMEDOUT;
        int result = pthread_mutex_trylock(mutex);
        if (result == 0) {
            if (clock_gettime(CLOCK_MONOTONIC, &now) != 0 || !is_before_deadline(&now, deadline)) {
                (void) pthread_mutex_unlock(mutex);
                return ETIMEDOUT;
            }
            return 0;
        }
        if (result != EBUSY && result != EINTR) return result;
        if (result == EBUSY && contention_observed != NULL) {
            atomic_store_explicit(contention_observed, 1, memory_order_release);
        }
        result = pause_until_next_poll(deadline);
        if (result != 0) return result;
    }
}

static int join_thread_until(pthread_t thread, const struct timespec *deadline, int *joined_out) {
    if (deadline == NULL || joined_out == NULL) return -1;
    *joined_out = 0;
    for (;;) {
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0 || !is_before_deadline(&now, deadline)) {
            return -1;
        }
        int join_result = pthread_tryjoin_np(thread, NULL);
        if (join_result == 0) {
            *joined_out = 1;
            if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
            return is_before_deadline(&now, deadline) ? 0 : -1;
        }
        if (join_result != EBUSY && join_result != EINTR) return -1;

        int sleep_result = pause_until_next_poll(deadline);
        if (sleep_result != 0) return -1;
    }
}

static void *drain_worker(void *unused) {
    (void) unused;
    RsFabricDefinitionAdmissionThreadState *state = current_thread_state(1);
    int result = state == NULL
            ? -2
            : rs_fabric_definition_admission_close_and_drain(&g_admission, state);
    if (result == 0) {
        result = rs_fabric_definition_admission_publish_terminal(&g_admission, state);
    }
    pthread_mutex_lock(&g_test_mutex);
    g_drain_completion_time_valid =
            clock_gettime(CLOCK_MONOTONIC, &g_drain_completed_at) == 0;
    if (!g_drain_completion_time_valid && result == 0) result = -3;
    g_drain_result = result;
    g_drain_completed = 1;
    pthread_mutex_unlock(&g_test_mutex);
    return NULL;
}

static void *test_mutex_holder_worker(void *unused) {
    (void) unused;
    if (pthread_mutex_lock(&g_test_mutex) != 0) {
        atomic_store_explicit(&g_test_mutex_hold_failure, 1, memory_order_release);
        return NULL;
    }
    atomic_store_explicit(&g_test_mutex_is_held, 1, memory_order_release);
    struct timespec deadline;
    int result = deadline_after_milliseconds(10000, &deadline);
    while (result == 0
            && atomic_load_explicit(&g_test_mutex_hold_release, memory_order_acquire) == 0) {
        result = pause_until_next_poll(&deadline);
        if (result == ETIMEDOUT) break;
    }
    if (result != 0) atomic_store_explicit(&g_test_mutex_hold_failure, 1, memory_order_release);
    if (pthread_mutex_unlock(&g_test_mutex) != 0) {
        atomic_store_explicit(&g_test_mutex_hold_failure, 1, memory_order_release);
    }
    return NULL;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeActivate(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    if (g_security_exception_class == NULL
            || atomic_load_explicit(&g_install_failed, memory_order_acquire) != 0
            || atomic_load_explicit(&g_thread_state_failure, memory_order_acquire) != 0
            || atomic_load_explicit(&g_original_define_class0, memory_order_acquire) == NULL
            || atomic_load_explicit(&g_original_define_class1, memory_order_acquire) == NULL
            || atomic_load_explicit(&g_original_define_class2, memory_order_acquire) == NULL) {
        return -1;
    }
    atomic_store_explicit(&g_admission_enforced, 1, memory_order_release);
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeAwaitTransform(
        JNIEnv *jni_env,
        jclass harness_class,
        jlong timeout_milliseconds) {
    (void) jni_env;
    (void) harness_class;
    struct timespec deadline;
    if (deadline_after_jlong_milliseconds(timeout_milliseconds, &deadline) != 0) return -1;
    for (;;) {
        if (atomic_load_explicit(&g_transform_entered, memory_order_acquire) != 0) {
            struct timespec now;
            if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
            return is_before_deadline(&now, &deadline) ? JNI_TRUE : ETIMEDOUT;
        }
        int wait_result = pause_until_next_poll(&deadline);
        if (wait_result != 0) return wait_result;
    }
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeBlockTransform(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    struct timespec deadline;
    if (deadline_after_milliseconds(10000, &deadline) != 0) return -1;
    atomic_store_explicit(&g_transform_entered, 1, memory_order_release);
    for (;;) {
        if (atomic_load_explicit(&g_release_transform, memory_order_acquire) != 0) {
            struct timespec now;
            if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
            return is_before_deadline(&now, &deadline) ? 0 : ETIMEDOUT;
        }
        int wait_result = pause_until_next_poll(&deadline);
        if (wait_result != 0) return wait_result;
    }
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeStartDrain(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    pthread_mutex_lock(&g_test_mutex);
    if (g_drain_started) {
        pthread_mutex_unlock(&g_test_mutex);
        return -1;
    }
    g_drain_started = 1;
    int result = pthread_create(&g_drain_thread, NULL, drain_worker, NULL);
    if (result != 0) {
        g_drain_result = -2;
        g_drain_completed = 1;
    } else {
        g_drain_thread_valid = 1;
    }
    pthread_mutex_unlock(&g_test_mutex);
    return result;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeAwaitClosed(
        JNIEnv *jni_env,
        jclass harness_class,
        jlong timeout_milliseconds) {
    (void) jni_env;
    (void) harness_class;
    struct timespec deadline;
    if (deadline_after_jlong_milliseconds(timeout_milliseconds, &deadline) != 0) {
        return -1;
    }
    for (;;) {
        struct timespec now;
        if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
        if (!is_before_deadline(&now, &deadline)) return 0;
        int closed = rs_fabric_definition_admission_try_is_closed(&g_admission);
        if (closed == 1) {
            if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return -1;
            return is_before_deadline(&now, &deadline) ? JNI_TRUE : 0;
        }
        int sleep_result = pause_until_next_poll(&deadline);
        if (sleep_result != 0) {
            return -1;
        }
    }
}

JNIEXPORT void JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeReleaseTransform(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    atomic_store_explicit(&g_release_transform, 1, memory_order_release);
}

static int await_drain_until(const struct timespec *deadline) {
    for (;;) {
        int lock_result = try_lock_until(&g_test_mutex, deadline, NULL);
        if (lock_result != 0) return -1;
        int drain_started = g_drain_started;
        int drain_completed = g_drain_completed;
        int result = drain_completed ? g_drain_result : -1;
        int drain_thread_valid = g_drain_thread_valid;
        int drain_thread_joined = g_drain_thread_joined;
        int drain_completion_time_valid = g_drain_completion_time_valid;
        struct timespec drain_completed_at = g_drain_completed_at;
        int unlock_result = pthread_mutex_unlock(&g_test_mutex);
        if (unlock_result != 0) return -1;
        if (drain_completed) {
            struct timespec now;
            if (result != 0 || !drain_completion_time_valid
                    || !is_before_deadline(&drain_completed_at, deadline)
                    || clock_gettime(CLOCK_MONOTONIC, &now) != 0
                    || !is_before_deadline(&now, deadline)) {
                return -1;
            }
            if (drain_started && drain_thread_valid && !drain_thread_joined) {
                int joined = 0;
                int join_result = join_thread_until(g_drain_thread, deadline, &joined);
                if (joined) g_drain_thread_joined = 1;
                if (join_result != 0) return -1;
            }
            return 0;
        }
        int wait_result = pause_until_next_poll(deadline);
        if (wait_result != 0) return -1;
    }
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeAwaitDrain(
        JNIEnv *jni_env,
        jclass harness_class,
        jlong timeout_milliseconds) {
    (void) jni_env;
    (void) harness_class;
    struct timespec deadline;
    if (deadline_after_jlong_milliseconds(timeout_milliseconds, &deadline) != 0) {
        return -1;
    }
    if (try_lock_until(&g_drain_await_mutex, &deadline, &g_drain_await_contention_observed) != 0) {
        return -1;
    }
    if (atomic_load_explicit(&g_drain_await_test_enabled, memory_order_acquire) != 0) {
        while (atomic_load_explicit(&g_drain_await_contention_observed, memory_order_acquire) == 0) {
            int wait_result = pause_until_next_poll(&deadline);
            if (wait_result != 0) {
                (void) pthread_mutex_unlock(&g_drain_await_mutex);
                return -1;
            }
        }
    }
    int result = await_drain_until(&deadline);
    int unlock_result = pthread_mutex_unlock(&g_drain_await_mutex);
    return unlock_result == 0 ? result : -1;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeEnableDrainAwaitContentionTest(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    atomic_store_explicit(&g_drain_await_contention_observed, 0, memory_order_relaxed);
    atomic_store_explicit(&g_drain_await_test_enabled, 1, memory_order_release);
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeDrainAwaitContentionObserved(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    atomic_store_explicit(&g_drain_await_test_enabled, 0, memory_order_release);
    return atomic_load_explicit(&g_drain_await_contention_observed, memory_order_acquire);
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeStartTestMutexHold(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    if (g_test_mutex_holder_thread_valid) return -1;
    atomic_store_explicit(&g_test_mutex_is_held, 0, memory_order_relaxed);
    atomic_store_explicit(&g_test_mutex_hold_release, 0, memory_order_relaxed);
    atomic_store_explicit(&g_test_mutex_hold_failure, 0, memory_order_relaxed);
    if (pthread_create(&g_test_mutex_holder_thread, NULL, test_mutex_holder_worker, NULL) != 0) {
        return -1;
    }
    g_test_mutex_holder_thread_valid = 1;
    struct timespec deadline;
    if (deadline_after_milliseconds(5000, &deadline) != 0) {
        atomic_store_explicit(&g_test_mutex_hold_release, 1, memory_order_release);
        return -1;
    }
    while (atomic_load_explicit(&g_test_mutex_is_held, memory_order_acquire) == 0) {
        if (atomic_load_explicit(&g_test_mutex_hold_failure, memory_order_acquire) != 0) {
            atomic_store_explicit(&g_test_mutex_hold_release, 1, memory_order_release);
            return -1;
        }
        int wait_result = pause_until_next_poll(&deadline);
        if (wait_result != 0) {
            atomic_store_explicit(&g_test_mutex_hold_release, 1, memory_order_release);
            return -1;
        }
    }
    return 1;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeJoinTestMutexHolder(
        JNIEnv *jni_env,
        jclass harness_class,
        jlong timeout_milliseconds) {
    (void) jni_env;
    (void) harness_class;
    if (!g_test_mutex_holder_thread_valid) return -1;
    struct timespec deadline;
    if (deadline_after_jlong_milliseconds(timeout_milliseconds, &deadline) != 0) return -1;
    int joined = 0;
    int result = join_thread_until(g_test_mutex_holder_thread, &deadline, &joined);
    if (joined) {
        g_test_mutex_holder_thread_valid = 0;
        if (atomic_load_explicit(&g_test_mutex_hold_failure, memory_order_acquire) != 0) return -1;
    }
    return result;
}

JNIEXPORT void JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeReleaseTestMutexHold(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    atomic_store_explicit(&g_test_mutex_hold_release, 1, memory_order_release);
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeActiveLeases(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    size_t active = rs_fabric_definition_admission_active(&g_admission);
    return active > INT32_MAX ? -1 : (jint) active;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeTerminal(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    return rs_fabric_definition_admission_is_terminal(&g_admission) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeNativeBindMask(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    return (jint) atomic_load_explicit(&g_native_bind_mask, memory_order_relaxed);
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeDefinitionCounts(
        JNIEnv *jni_env,
        jclass harness_class,
        jint index) {
    (void) jni_env;
    (void) harness_class;
    switch (index) {
        case 0: return (jint) atomic_load_explicit(&g_define_class0_calls, memory_order_relaxed);
        case 1: return (jint) atomic_load_explicit(&g_define_class1_calls, memory_order_relaxed);
        case 2: return (jint) atomic_load_explicit(&g_define_class2_calls, memory_order_relaxed);
        case 3: return (jint) atomic_load_explicit(&g_fixture_definition_hooks, memory_order_relaxed);
        case 4: return (jint) atomic_load_explicit(&g_unadmitted_fixture_definitions, memory_order_relaxed);
        case 5: return (jint) atomic_load_explicit(&g_max_fixture_lease_depth, memory_order_relaxed);
        default: return -1;
    }
}

static jclass define_class_directly(
        JNIEnv *jni_env,
        jobject loader,
        jstring name,
        jbyteArray bytes) {
    if (bytes == NULL) {
        return NULL;
    }
    const char *binary_name = name == NULL
            ? NULL
            : (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if (name != NULL && (binary_name == NULL || (*jni_env)->ExceptionCheck(jni_env))) {
        if (binary_name != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
        return NULL;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, bytes);
    jbyte *byte_data = (*jni_env)->GetByteArrayElements(jni_env, bytes, NULL);
    if (byte_data == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if (binary_name != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
        return NULL;
    }
    char *internal_name = NULL;
    if (binary_name != NULL) {
        size_t name_length = strlen(binary_name);
        internal_name = (char *) malloc(name_length + 1U);
        if (internal_name == NULL) {
            (*jni_env)->ReleaseByteArrayElements(jni_env, bytes, byte_data, JNI_ABORT);
            (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
            jclass out_of_memory = (*jni_env)->FindClass(jni_env, "java/lang/OutOfMemoryError");
            if (out_of_memory != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
                (void) (*jni_env)->ThrowNew(jni_env, out_of_memory, "class name allocation failed");
                (*jni_env)->DeleteLocalRef(jni_env, out_of_memory);
            }
            return NULL;
        }
        for (size_t index = 0; index <= name_length; ++index) {
            internal_name[index] = binary_name[index] == '.' ? '/' : binary_name[index];
        }
    }
    jclass result = (*jni_env)->DefineClass(jni_env, internal_name, loader, byte_data, byte_count);
    free(internal_name);
    (*jni_env)->ReleaseByteArrayElements(jni_env, bytes, byte_data, JNI_ABORT);
    if (binary_name != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
    return result;
}

JNIEXPORT jclass JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeDefineBypass(
        JNIEnv *jni_env,
        jclass harness_class,
        jobject loader,
        jstring name,
        jbyteArray bytes) {
    (void) harness_class;
    jclass result = define_class_directly(jni_env, loader, name, bytes);
    atomic_store_explicit(&g_direct_bypass_result, result == NULL ? 1 : 0, memory_order_relaxed);
    return result;
}

JNIEXPORT jclass JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeDefineBootstrapNested(
        JNIEnv *jni_env,
        jclass harness_class,
        jstring name,
        jbyteArray bytes) {
    (void) harness_class;
    return define_class_directly(jni_env, NULL, name, bytes);
}

JNIEXPORT jint JNICALL
Java_dev_rsfabric_frontend_admission_AdmissionJvmtiIntegrationTest_nativeDirectBypassRejected(
        JNIEnv *jni_env,
        jclass harness_class) {
    (void) jni_env;
    (void) harness_class;
    return atomic_load_explicit(&g_direct_bypass_result, memory_order_relaxed);
}
#endif
