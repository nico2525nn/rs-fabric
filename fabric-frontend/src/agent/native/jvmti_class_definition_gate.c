#define _GNU_SOURCE

#include <jni.h>
#include <jvmti.h>
#include <dlfcn.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "runtime_definition_admission.h"
#include "runtime_log4j_lambda_policy.h"
#include "runtime_origin_snapshot.h"

typedef jclass(JNICALL *DefineClass0Function)(
        JNIEnv *, jclass, jobject, jclass, jstring, jbyteArray, jint, jint, jobject, jboolean, jint, jobject);
typedef jclass(JNICALL *DefineClass1Function)(
        JNIEnv *, jclass, jobject, jstring, jbyteArray, jint, jint, jobject, jstring);
typedef jclass(JNICALL *DefineClass2Function)(
        JNIEnv *, jclass, jobject, jstring, jobject, jint, jint, jobject, jstring);
typedef void(JNICALL *ThreadStart0Function)(JNIEnv *, jobject);

typedef struct DefinitionTicket {
    jobject definer;
    jobject lookup;
    jobject loader;
    jclass lookup_class;
    jstring name;
    jbyteArray class_bytes;
    jobject protection_domain;
    jobject class_data;
    jbyte *byte_snapshot;
    jint byte_count;
    jboolean initialize;
    jint flags;
    int admission_lease;
    int early_log4j_seed_admission_lease;
    struct DefinitionTicket *next;
} DefinitionTicket;

typedef struct ThreadTargetAdmission {
    jweak thread;
    jweak target;
    int target_is_null;
    struct ThreadTargetAdmission *next;
} ThreadTargetAdmission;

typedef enum Phase8MutationSourceKind {
    PHASE8_MUTATION_BYTE_ARRAY,
    PHASE8_MUTATION_DIRECT_BUFFER
} Phase8MutationSourceKind;

typedef struct Phase8MutationContext {
    jobject source;
    Phase8MutationSourceKind kind;
    jint offset;
    jint length;
} Phase8MutationContext;

typedef struct Phase8MutationTask {
    JavaVM *java_vm;
    jobject source;
    Phase8MutationSourceKind kind;
    jint offset;
    jint length;
    atomic_int mutated;
    atomic_int completed;
} Phase8MutationTask;

static const char *const OBSERVER_CLASS_SIGNATURE =
        "Ldev/rsfabric/frontend/observer/PostMixinObserverAgent;";
static const char *const GATE_CLASS_SIGNATURE =
        "Ldev/rsfabric/frontend/observer/RuntimeThreadStartGate;";
static const char *const CLASS_DEFINER_CLASS_SIGNATURE =
        "Ljava/lang/invoke/MethodHandles$Lookup$ClassDefiner;";
static const char *const SYSTEM_JLA_IMPLEMENTATION_SIGNATURE = "Ljava/lang/System$2;";
static const char *const CLASS_LOADER_CLASS_SIGNATURE = "Ljava/lang/ClassLoader;";
static const char *const KNOT_CLASS_LOADER_CLASS_SIGNATURE =
        "Lnet/fabricmc/loader/impl/launch/knot/KnotClassLoader;";
static const char *const KNOT_CLASS_DELEGATE_CLASS_SIGNATURE =
        "Lnet/fabricmc/loader/impl/launch/knot/KnotClassDelegate;";
static const char *const CLASS_DEFINER_METHOD_SIGNATURE = "(ZLjava/lang/Object;)Ljava/lang/Class;";
static const char *const CLASS_DEFINER_SIMPLE_METHOD_SIGNATURE = "(Z)Ljava/lang/Class;";
static const char *const BIND_CALLER_CLASS_SIGNATURE =
        "Ljava/lang/invoke/MethodHandleImpl$BindCaller;";
static const char *const BIND_CALLER_CACHE_CLASS_SIGNATURE =
        "Ljava/lang/invoke/MethodHandleImpl$BindCaller$1;";
static const char *const BIND_CALLER_INVOKER_METHOD_SIGNATURE =
        "(Ljava/lang/Class;)Ljava/lang/invoke/MethodHandle;";
static const char *const LOOKUP_DEFINE_CLASS_METHOD_SIGNATURE = "([B)Ljava/lang/Class;";
static const char *const JFR_ACTION_RUN_CLASS_METHOD_SIGNATURE = "()Ljava/lang/Class;";
static const char *const JFR_ACTION_RUN_OBJECT_METHOD_SIGNATURE = "()Ljava/lang/Object;";
static const char *const ACCESS_CONTROLLER_EXECUTE_PRIVILEGED_METHOD_SIGNATURE =
        "(Ljava/security/PrivilegedAction;Ljava/security/AccessControlContext;Ljava/lang/Class;)Ljava/lang/Object;";
static const char *const ACCESS_CONTROLLER_DO_PRIVILEGED_METHOD_SIGNATURE =
        "(Ljava/security/PrivilegedAction;)Ljava/lang/Object;";
static const char *const JFR_SECURITY_SUPPORT_DEFINE_CLASS_METHOD_SIGNATURE =
        "(Ljava/lang/Class;[B)Ljava/lang/Class;";
static const char *const JFR_EVENT_HANDLER_CREATE_METHOD_SIGNATURE = "()Ljava/lang/Class;";
static const char *const JFR_EVENT_HANDLER_CLASS_SIGNATURE = "Ljdk/jfr/internal/handlers/EventHandler;";
static const char *const LOOKUP_CLASS_SIGNATURE = "Ljava/lang/invoke/MethodHandles$Lookup;";
static const char *const JFR_SECURITY_SUPPORT_ACTION_CLASS_SIGNATURE =
        "Ljdk/jfr/internal/SecuritySupport$6;";
static const char *const ACCESS_CONTROLLER_CLASS_SIGNATURE = "Ljava/security/AccessController;";
static const char *const JFR_SECURITY_SUPPORT_CLASS_SIGNATURE = "Ljdk/jfr/internal/SecuritySupport;";
static const char *const JFR_EVENT_HANDLER_CREATOR_CLASS_SIGNATURE =
        "Ljdk/jfr/internal/EventHandlerCreator;";
static const char *const MIXINEXTRAS_CLASS_DEFINER_CLASS_SIGNATURE =
        "Ljava/lang/invoke/MethodHandles$Lookup$ClassDefiner;";
static const char *const MIXINEXTRAS_LOOKUP_CLASS_SIGNATURE =
        "Ljava/lang/invoke/MethodHandles$Lookup;";
static const char *const MIXINEXTRAS_NATIVE_METHOD_ACCESSOR_CLASS_SIGNATURE =
        "Ljdk/internal/reflect/NativeMethodAccessorImpl;";
static const char *const MIXINEXTRAS_DELEGATING_METHOD_ACCESSOR_CLASS_SIGNATURE =
        "Ljdk/internal/reflect/DelegatingMethodAccessorImpl;";
static const char *const MIXINEXTRAS_METHOD_CLASS_SIGNATURE = "Ljava/lang/reflect/Method;";
static const char *const MIXINEXTRAS_CLASS_GEN_UTILS_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/utils/ClassGenUtils;";
static const char *const MIXINEXTRAS_LOCAL_REF_GENERATOR_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator;";
static const char *const MIXINEXTRAS_LOCAL_SUGAR_APPLICATOR_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/sugar/impl/LocalSugarApplicator;";
static const char *const MIXINEXTRAS_SUGAR_INJECTOR_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/sugar/impl/SugarInjector;";
static const char *const MIXINEXTRAS_SUGAR_WRAPPER_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/sugar/impl/SugarWrapperImpl;";
static const char *const MIXINEXTRAS_INJECTOR_WRAPPER_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/wrapper/InjectorWrapperImpl;";
static const char *const MIXINEXTRAS_WRAPPER_INJECTION_INFO_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/wrapper/WrapperInjectionInfo;";
static const char *const MIXINEXTRAS_LATE_APPLICATOR_CLASS_SIGNATURE =
        "Lcom/llamalad7/mixinextras/injector/LateInjectionApplicatorExtension;";
static const char *const SYSTEM_DEFINE_CLASS_METHOD_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BLjava/security/ProtectionDomain;ZILjava/lang/Object;)Ljava/lang/Class;";
static const char *const SYSTEM_PROXY_DEFINE_CLASS_METHOD_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[BLjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS0_METHOD_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/Class;Ljava/lang/String;[BIILjava/security/ProtectionDomain;ZILjava/lang/Object;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS1_METHOD_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[BIILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";
static const char *const DEFINE_CLASS2_METHOD_SIGNATURE =
        "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/nio/ByteBuffer;IILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;";
static const char *const CLASS_LOADER_DEFINE_BYTES_METHOD_SIGNATURE =
        "(Ljava/lang/String;[BIILjava/security/ProtectionDomain;)Ljava/lang/Class;";
static const char *const CLASS_LOADER_DEFINE_BUFFER_METHOD_SIGNATURE =
        "(Ljava/lang/String;Ljava/nio/ByteBuffer;Ljava/security/ProtectionDomain;)Ljava/lang/Class;";
static const char *const SECURE_CLASS_LOADER_DEFINE_BYTES_METHOD_SIGNATURE =
        "(Ljava/lang/String;[BIILjava/security/CodeSource;)Ljava/lang/Class;";
static const char *const KNOT_DEFINE_CLASS_FWD_METHOD_SIGNATURE =
        "(Ljava/lang/String;[BIILjava/security/CodeSource;)Ljava/lang/Class;";
static const char *const KNOT_TRY_LOAD_CLASS_METHOD_SIGNATURE =
        "(Ljava/lang/String;Z)Ljava/lang/Class;";
static const char *const AUTHORIZE_WRAPPER_METHOD_SIGNATURE =
        "(Ljava/lang/Object;Ljava/lang/invoke/MethodHandles$Lookup;[BLjava/lang/String;IZLjava/lang/Object;ZZZZZ)V";
static const char *const NATIVE_AUTHORIZE_METHOD_SIGNATURE =
        "(Ljava/lang/Object;Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/ClassLoader;Ljava/lang/String;[BLjava/security/ProtectionDomain;ZILjava/lang/Object;ZZZZZ)V";

static jvmtiEnv *g_jvmti;
static JavaVM *g_java_vm;
static DefineClass0Function g_original_define_class0;
static DefineClass1Function g_original_define_class1;
static DefineClass2Function g_original_define_class2;
static ThreadStart0Function g_original_thread_start0;
static void *g_jvm_library;
static void *g_java_library;
static jclass g_system_class;
static jmethodID g_system_get_property_method;
static jclass g_security_exception_class;
static jclass g_observer_class;
static jclass g_runtime_transformer_class;
static jobject g_runtime_transformer;
static jclass g_gate_class;
static jclass g_class_definer_class;
static jclass g_system_jla_implementation_class;
static jclass g_bind_caller_class;
static jclass g_bind_caller_cache_class;
static jclass g_jfr_event_handler_class;
static jclass g_jfr_lookup_class;
static jclass g_jfr_security_support_action_class;
static jclass g_jfr_access_controller_class;
static jclass g_jfr_security_support_class;
static jclass g_jfr_event_handler_creator_class;
static jclass g_class_loader_class;
static jclass g_thread_class;
static jclass g_knot_class_loader_class;
static jclass g_knot_class_delegate_class;
static jclass g_secure_class_loader_class;
static jmethodID g_native_define_class0_method;
static jmethodID g_native_define_class1_method;
static jmethodID g_native_define_class2_method;
static jmethodID g_class_loader_define_bytes_method;
static jmethodID g_class_loader_define_buffer_method;
static jmethodID g_secure_class_loader_define_bytes_method;
static jmethodID g_knot_define_class_fwd_method;
static jmethodID g_knot_try_load_class_method;
static jmethodID g_thread_start0_method;
static jmethodID g_thread_start_method;
static jmethodID g_thread_run_method;
static jmethodID g_gate_before_thread_start_method;
static jmethodID g_gate_before_thread_run_method;
static jmethodID g_native_authorize_method;
static jmethodID g_native_cancel_method;
static jmethodID g_authorize_wrapper_method;
static jmethodID g_cancel_wrapper_method;
static jmethodID g_gate_before_definition_method;
static jmethodID g_gate_after_definition_method;
static jmethodID g_runtime_transformer_check_class_method;
static jmethodID g_runtime_transformer_check_class_definer_method;
static jmethodID g_runtime_transformer_check_thread_method;
static jmethodID g_runtime_transformer_check_jrt_method;
static jmethodID g_runtime_transformer_origin_snapshot_method;
static jmethodID g_runtime_transformer_class_name_method;
static jmethodID g_class_definer_define_method;
static jmethodID g_class_definer_simple_define_method;
static jmethodID g_system_define_class_method;
static jmethodID g_bind_caller_make_injected_invoker_method;
static jmethodID g_bind_caller_compute_value_method;
static jmethodID g_jfr_lookup_define_class_method;
static jmethodID g_jfr_security_support_action_run_class_method;
static jmethodID g_jfr_security_support_action_run_object_method;
static jmethodID g_jfr_access_controller_execute_privileged_method;
static jmethodID g_jfr_access_controller_do_privileged_method;
static jmethodID g_jfr_security_support_define_class_method;
static jmethodID g_jfr_event_handler_creator_make_method;
static jfieldID g_definer_lookup_field;
static jfieldID g_definer_name_field;
static jfieldID g_definer_bytes_field;
static jfieldID g_definer_flags_field;
static jfieldID g_thread_target_field;
static jmethodID g_class_loader_method;
static jmethodID g_class_loader_get_platform_method;
static jmethodID g_class_get_module_method;
static jmethodID g_lookup_class_method;
static jmethodID g_class_get_name_method;
static jmethodID g_class_is_hidden_method;
static jmethodID g_class_get_nest_host_method;
static jfieldID g_bind_caller_template_field;
static jbyte *g_bind_caller_template_snapshot;
static jint g_bind_caller_template_length;
static jmethodID g_native_bypass_handler;
static jmethodID g_jdk_species_validation_method;
static jmethodID g_jdk_reflection_accessor_validation_method;
static atomic_int g_native_gate_installed;
static atomic_int g_observer_callback_installed;
static atomic_int g_java_gate_enforced;
static atomic_int g_runtime_policy_enabled;
static atomic_int g_runtime_policy_arming;
static atomic_int g_runtime_policy_armed;
static atomic_int g_native_gate_install_failed;
static atomic_int g_thread_start_gate_installed;
static atomic_int g_native_bind_event_enabled;
static atomic_int g_class_load_hook_enabled;
static atomic_int g_native_rebind_events_observed;
static atomic_int g_rebind_probe_stub_called;
static atomic_int g_jdk_proxy_definition_logged;
static atomic_int g_jdk_reflection_accessor_definition_logged;
static atomic_int g_jdk_proxy_chain_debug_count;
static atomic_int g_definer_argument_debug_count;
static atomic_int g_class_definition_rejection_log_count;
static atomic_int g_runtime_lambda_metafactory_host_reported;
static atomic_int g_runtime_platform_jrt_definition_reported;
static atomic_int g_log4j_unseeded_lookup_rejection_logged;
static atomic_int g_log4j_parameter_formatter_borrowed_lookup_rejection_logged;
static atomic_int g_early_log4j_formatter_warmup_lambda_reported;
static atomic_int g_early_log4j_parameter_formatter_warmup_lambda_reported;
static atomic_int g_early_log4j_shutdown_cancellable_warmup_reported;
static atomic_int g_early_log4j_warmup_self_pair_rejection_logged;
static atomic_int g_early_log4j_seed_admission_drained_reported;
static RsFabricDefinitionAdmission g_definition_admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
static RsFabricDefinitionAdmission g_early_log4j_seed_admission =
        RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
static RsFabricRuntimeOriginSnapshot g_runtime_origin_snapshot;
static jweak *g_runtime_origin_loaders;
static size_t g_runtime_origin_loader_count;
static pthread_mutex_t g_runtime_origin_snapshot_lock = PTHREAD_MUTEX_INITIALIZER;
enum {
    EARLY_LOG4J_LOOKUP_HOST_LIMIT = 9,
    EARLY_LOG4J_ENVIRONMENT_LOOKUP_SIGNATURE_INDEX = 0
};
static atomic_int g_early_log4j_lambda_seed_closed;

typedef struct EarlyLog4jLambdaSeed {
    jweak caller_class;
    jweak terminal_formatter_class;
    jweak parameter_formatter_warmup_class;
    jweak shutdown_callback_cancellable_class;
    jweak lookup_classes[EARLY_LOG4J_LOOKUP_HOST_LIMIT];
    uint64_t lookup_artifact_ids[EARLY_LOG4J_LOOKUP_HOST_LIMIT];
    size_t lookup_count;
    uint64_t caller_artifact_id;
    uint64_t terminal_formatter_artifact_id;
    uint64_t parameter_formatter_warmup_artifact_id;
    uint64_t shutdown_callback_cancellable_artifact_id;
    int environment_lookup_index;
} EarlyLog4jLambdaSeed;
static EarlyLog4jLambdaSeed g_early_log4j_lambda_seed;
static RsFabricRuntimeModClassSnapshot g_runtime_mod_class_snapshot;
static jweak *g_runtime_mod_origin_loaders;
static size_t g_runtime_mod_origin_loader_count;
static atomic_int g_runtime_mod_origin_snapshot_armed;
static pthread_mutex_t g_runtime_mod_origin_snapshot_lock = PTHREAD_MUTEX_INITIALIZER;
typedef struct RsFabricUntrustedMixinMethod {
    char *class_name;
    char *method_name;
    char *descriptor;
} RsFabricUntrustedMixinMethod;
enum { RS_FABRIC_UNTRUSTED_MIXIN_METHOD_LIMIT = 65536 };
static RsFabricUntrustedMixinMethod *g_untrusted_mixin_methods;
static size_t g_untrusted_mixin_method_count;
static size_t g_untrusted_mixin_method_capacity;
static pthread_mutex_t g_untrusted_mixin_methods_lock = PTHREAD_MUTEX_INITIALIZER;
static atomic_int g_untrusted_mixin_lambda_rejection_logged;
static _Thread_local size_t g_definition_admission_depth;
static _Thread_local size_t g_early_log4j_seed_admission_depth;
static _Thread_local unsigned int g_authenticated_thread_start_transaction_depth;
static pthread_mutex_t g_thread_target_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_phase8_thread_start_failure_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t g_phase8_mutation_target_lock = PTHREAD_MUTEX_INITIALIZER;
static ThreadTargetAdmission *g_thread_target_admissions;
static jweak g_phase8_thread_start_failure_target;
static jstring g_phase8_mutation_target;
static _Thread_local Phase8MutationContext *g_phase8_mutation_context;

static void log_line(const char *message);
static void clear_exception(JNIEnv *jni_env);
static int current_thread(JNIEnv *jni_env, jthread *thread);
static int close_and_drain_early_log4j_seed_admissions(void);
static int capture_stack_prefix(
        jthread thread,
        jvmtiFrameInfo *frames,
        jint capacity,
        jint minimum_frames,
        jint *frame_count);
static int method_frame_is_exact(
        JNIEnv *jni_env, jvmtiFrameInfo frame, jmethodID expected_method, jclass expected_class);
static int method_frame_matches_class_and_loader(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        const char *expected_class_signature,
        const char *expected_method_name,
        const char *expected_method_signature,
        jobject expected_loader);
static int ensure_class_loader_method(JNIEnv *jni_env);
static int native_runtime_origin_host_artifact_id(
        JNIEnv *jni_env, jclass host_class, uint64_t *artifact_id);
static int early_log4j_seed_class_matches_loader_and_module(JNIEnv *jni_env, jclass candidate_class);
static jboolean JNICALL native_close_early_log4j_lambda_seed(JNIEnv *jni_env, jclass observer_class);
static jboolean JNICALL native_freeze_early_log4j_lambda_seed(
        JNIEnv *jni_env,
        jclass observer_class,
        jclass caller_class,
        jobjectArray lookup_classes,
        jlongArray lookup_artifact_ids,
        jlong caller_artifact_id,
        jclass terminal_formatter_class,
        jlong terminal_formatter_artifact_id,
        jclass parameter_formatter_warmup_class,
        jlong parameter_formatter_warmup_artifact_id,
        jclass shutdown_callback_cancellable_class,
        jlong shutdown_callback_cancellable_artifact_id,
        jclass minecraft_game_provider_class);
static int frozen_early_log4j_lambda_seed_matches_runtime_snapshot(JNIEnv *jni_env);
static void throw_security_exception(JNIEnv *jni_env, const char *message);
static void throw_class_format_error(JNIEnv *jni_env, const char *message);
static void JNICALL native_before_thread_run(JNIEnv *jni_env, jclass gate_class, jobject thread, jobject target);
static jboolean JNICALL native_arm_phase8_thread_start_failure(JNIEnv *jni_env, jclass observer_class, jobject thread);
static jboolean JNICALL native_thread_target_admission_present_for_probe(
        JNIEnv *jni_env, jclass observer_class, jobject thread);
static int untrusted_mixin_method_matches_frame(JNIEnv *jni_env, jvmtiFrameInfo frame);
static int current_stack_contains_untrusted_mixin(JNIEnv *jni_env, jint *matched_frame_index);

static jboolean JNICALL native_pin_runtime_transformer(
        JNIEnv *jni_env, jclass observer_class, jobject transformer) {
    if (transformer == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)) {
        return JNI_FALSE;
    }
    jthread current = NULL;
    jvmtiFrameInfo frames[4];
    jint frame_count = 0;
    jmethodID premain = (*jni_env)->GetStaticMethodID(
            jni_env, g_observer_class, "premain", "(Ljava/lang/String;Ljava/lang/instrument/Instrumentation;)V");
    jmethodID pin_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_observer_class,
            "nativePinRuntimeTransformer",
            "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;)Z");
    int authenticated = premain != NULL && pin_method != NULL && current_thread(jni_env, &current)
            && capture_stack_prefix(current, frames, 4, 2, &frame_count)
            && frame_count >= 2
            && method_frame_is_exact(jni_env, frames[0], pin_method, g_observer_class)
            && method_frame_is_exact(jni_env, frames[1], premain, g_observer_class);
    if (current != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, current);
    }
    if (!authenticated || g_runtime_transformer != NULL) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }

    jclass transformer_class = (*jni_env)->GetObjectClass(jni_env, transformer);
    if (transformer_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    g_runtime_transformer_check_class_method = (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "nativeShouldRejectRuntimeClassDefinition",
            "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/security/ProtectionDomain;[B)Z");
    g_runtime_transformer_check_class_definer_method = (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "nativeShouldRejectClassDefinerDefinition",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;[BIZZZZZLjava/lang/Class;)Z");
    g_runtime_transformer_check_thread_method = (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "nativeShouldRejectThreadStart",
            "(Ljava/lang/Thread;Ljava/lang/Runnable;)Z");
    g_runtime_transformer_check_jrt_method = (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "nativeIsExactJrtDefinition",
            "(Ljava/lang/String;[B)Z");
    g_runtime_transformer_origin_snapshot_method = (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "nativeRuntimeClassDefinitionRulesSnapshot",
            "()[Ljava/lang/Object;");
    g_runtime_transformer_class_name_method = (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "nativeRuntimeClassDefinitionName",
            "([B)Ljava/lang/String;");
    if ((*jni_env)->ExceptionCheck(jni_env)
            || g_runtime_transformer_check_class_method == NULL
            || g_runtime_transformer_check_class_definer_method == NULL
            || g_runtime_transformer_check_thread_method == NULL
            || g_runtime_transformer_check_jrt_method == NULL
            || g_runtime_transformer_origin_snapshot_method == NULL
            || g_runtime_transformer_class_name_method == NULL) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, transformer_class);
        return JNI_FALSE;
    }
    g_runtime_transformer_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, transformer_class);
    g_runtime_transformer = (*jni_env)->NewGlobalRef(jni_env, transformer);
    (*jni_env)->DeleteLocalRef(jni_env, transformer_class);
    if (g_runtime_transformer_class == NULL || g_runtime_transformer == NULL
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    atomic_store(&g_runtime_policy_enabled, 1);
    log_line("RS_FABRIC_JVMTI_RUNTIME_TRANSFORMER_PINNED_NATIVE");
    return JNI_TRUE;
}

static void destroy_runtime_origin_snapshot(JNIEnv *jni_env) {
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    RsFabricRuntimeOriginSnapshot snapshot = g_runtime_origin_snapshot;
    jweak *loaders = g_runtime_origin_loaders;
    size_t loader_count = g_runtime_origin_loader_count;
    memset(&g_runtime_origin_snapshot, 0, sizeof(g_runtime_origin_snapshot));
    g_runtime_origin_loaders = NULL;
    g_runtime_origin_loader_count = 0;
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);

    if (jni_env != NULL) {
        for (size_t index = 0; index < loader_count; ++index) {
            if (loaders[index] != NULL) {
                (*jni_env)->DeleteWeakGlobalRef(jni_env, loaders[index]);
            }
        }
    }
    free(loaders);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
}

static void destroy_early_log4j_lambda_seed(JNIEnv *jni_env) {
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    EarlyLog4jLambdaSeed seed = g_early_log4j_lambda_seed;
    memset(&g_early_log4j_lambda_seed, 0, sizeof(g_early_log4j_lambda_seed));
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    if (jni_env != NULL) {
        if (seed.caller_class != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, seed.caller_class);
        if (seed.terminal_formatter_class != NULL) {
            (*jni_env)->DeleteWeakGlobalRef(jni_env, seed.terminal_formatter_class);
        }
        if (seed.parameter_formatter_warmup_class != NULL) {
            (*jni_env)->DeleteWeakGlobalRef(jni_env, seed.parameter_formatter_warmup_class);
        }
        if (seed.shutdown_callback_cancellable_class != NULL) {
            (*jni_env)->DeleteWeakGlobalRef(jni_env, seed.shutdown_callback_cancellable_class);
        }
        for (size_t index = 0; index < seed.lookup_count; ++index) {
            if (seed.lookup_classes[index] != NULL) {
                (*jni_env)->DeleteWeakGlobalRef(jni_env, seed.lookup_classes[index]);
            }
        }
    }
}

static int early_log4j_lambda_seed_matches(
        JNIEnv *jni_env, jclass caller_class, jclass lookup_class) {
    if (caller_class == NULL || lookup_class == NULL
            || atomic_load(&g_early_log4j_lambda_seed_closed) != 0) return 0;
    int same_class_pair = (*jni_env)->IsSameObject(jni_env, caller_class, lookup_class);
    char *warmup_signature = NULL;
    int pinned_logger_class = 0;
    int same_seed_loader_and_module = 0;
    int candidate_artifact_id_captured = 0;
    int seeded_logger_artifact_matches = 0;
    uint64_t candidate_artifact_id = 0;
    if (same_class_pair
            && (*g_jvmti)->GetClassSignature(g_jvmti, caller_class, &warmup_signature, NULL)
                    == JVMTI_ERROR_NONE
            && warmup_signature != NULL) {
        pinned_logger_class = strncmp(
                                      warmup_signature,
                                      "Lorg/apache/logging/log4j/",
                                      strlen("Lorg/apache/logging/log4j/"))
                        == 0
                || strncmp(
                           warmup_signature,
                           "Lcom/mojang/logging/",
                           strlen("Lcom/mojang/logging/"))
                        == 0;
        if (pinned_logger_class) {
            same_seed_loader_and_module =
                    early_log4j_seed_class_matches_loader_and_module(jni_env, caller_class);
            if (same_seed_loader_and_module) {
                candidate_artifact_id_captured = native_runtime_origin_host_artifact_id(
                        jni_env, caller_class, &candidate_artifact_id)
                        && candidate_artifact_id != 0
                        && candidate_artifact_id != UINT64_MAX;
            }
        }
    }
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    EarlyLog4jLambdaSeed *seed = &g_early_log4j_lambda_seed;
    int caller_matches = atomic_load(&g_early_log4j_lambda_seed_closed) == 0
            && seed->caller_artifact_id > 0
            && seed->caller_class != NULL
            && seed->lookup_count > 0
            && (*jni_env)->IsSameObject(jni_env, seed->caller_class, caller_class);
    int lookup_matches = 0;
    for (size_t index = 0; caller_matches && index < seed->lookup_count; ++index) {
        if (seed->lookup_classes[index] != NULL
                && (*jni_env)->IsSameObject(jni_env, seed->lookup_classes[index], lookup_class)) {
            lookup_matches = 1;
            break;
        }
    }
    int environment_lookup_index = seed->environment_lookup_index;
    int seed_open = atomic_load(&g_early_log4j_lambda_seed_closed) == 0;
    int environment_identity_matches = environment_lookup_index >= 0
            && (size_t) environment_lookup_index < seed->lookup_count
            && seed->lookup_classes[environment_lookup_index] != NULL
            && (*jni_env)->IsSameObject(
                    jni_env, seed->lookup_classes[environment_lookup_index], caller_class);
    uint64_t environment_artifact_id = environment_identity_matches
            ? seed->lookup_artifact_ids[environment_lookup_index]
            : 0;
    int environment_pair_decision = rs_fabric_log4j_warmup_self_pair_decision(
            same_class_pair,
            warmup_signature,
            seed_open,
            environment_identity_matches,
            environment_artifact_id,
            seed->caller_artifact_id);
    int environment_warmup_matches = environment_pair_decision == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    int parameter_formatter_identity_matches = seed->parameter_formatter_warmup_class != NULL
            && (*jni_env)->IsSameObject(
                    jni_env, seed->parameter_formatter_warmup_class, caller_class);
    int parameter_formatter_pair_decision = rs_fabric_log4j_warmup_self_pair_decision(
            same_class_pair,
            warmup_signature,
            seed_open,
            parameter_formatter_identity_matches,
            parameter_formatter_identity_matches ? seed->parameter_formatter_warmup_artifact_id : 0,
            seed->caller_artifact_id);
    int parameter_formatter_warmup_matches =
            parameter_formatter_pair_decision == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    int shutdown_cancellable_identity_matches = seed->shutdown_callback_cancellable_class != NULL
            && (*jni_env)->IsSameObject(
                    jni_env, seed->shutdown_callback_cancellable_class, caller_class);
    int shutdown_cancellable_warmup_decision = rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
            same_class_pair,
            warmup_signature,
            seed_open,
            shutdown_cancellable_identity_matches,
            shutdown_cancellable_identity_matches
                    ? seed->shutdown_callback_cancellable_artifact_id
                    : 0);
    int shutdown_cancellable_warmup_matches =
            shutdown_cancellable_warmup_decision == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    int seeded_lookup_self_pair_matches = 0;
    for (size_t index = 0; same_class_pair && seed_open && index < seed->lookup_count; ++index) {
        int captured_identity_matches = seed->lookup_classes[index] != NULL
                && (*jni_env)->IsSameObject(jni_env, seed->lookup_classes[index], caller_class);
        int decision = rs_fabric_log4j_seeded_lookup_self_pair_decision(
                same_class_pair,
                seed_open,
                captured_identity_matches,
                captured_identity_matches ? seed->lookup_artifact_ids[index] : 0);
        if (decision == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED) {
            seeded_lookup_self_pair_matches = 1;
            break;
        }
    }
    seeded_logger_artifact_matches = candidate_artifact_id_captured && seed_open
            && (seed->caller_artifact_id == candidate_artifact_id
                    || seed->terminal_formatter_artifact_id == candidate_artifact_id
                    || seed->parameter_formatter_warmup_artifact_id == candidate_artifact_id);
    for (size_t index = 0; !seeded_logger_artifact_matches && candidate_artifact_id_captured && seed_open
            && index < seed->lookup_count; ++index) {
        seeded_logger_artifact_matches = seed->lookup_artifact_ids[index] != 0
                && seed->lookup_artifact_ids[index] == candidate_artifact_id;
    }
    int seeded_bootstrap_logger_self_pair =
            rs_fabric_log4j_seeded_artifact_self_pair_decision(
                    same_class_pair,
                    seed_open,
                    pinned_logger_class,
                    same_seed_loader_and_module,
                    seeded_logger_artifact_matches)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    if (warmup_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) warmup_signature);
    }
    int matches = (caller_matches && lookup_matches)
            || environment_warmup_matches
            || parameter_formatter_warmup_matches
            || shutdown_cancellable_warmup_matches
            || seeded_lookup_self_pair_matches
            || seeded_bootstrap_logger_self_pair;
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    if (environment_warmup_matches
            && atomic_exchange(&g_early_log4j_formatter_warmup_lambda_reported, 1) == 0) {
        log_line("RS_FABRIC_JVMTI_EARLY_LOG4J_FORMATTER_WARMUP_LAMBDA_ALLOWED");
    }
    if (parameter_formatter_warmup_matches
            && atomic_exchange(&g_early_log4j_parameter_formatter_warmup_lambda_reported, 1) == 0) {
        log_line("RS_FABRIC_JVMTI_EARLY_LOG4J_PARAMETER_FORMATTER_WARMUP_LAMBDA_ALLOWED");
    }
    if (shutdown_cancellable_warmup_matches
            && atomic_exchange(&g_early_log4j_shutdown_cancellable_warmup_reported, 1) == 0) {
        log_line("RS_FABRIC_JVMTI_EARLY_LOG4J_SHUTDOWN_CANCELLABLE_WARMUP_ALLOWED");
    }
    return matches;
}

static int early_log4j_seed_class_matches_loader_and_module(JNIEnv *jni_env, jclass candidate_class) {
    jclass seeded_caller_class = NULL;
    jobject seeded_loader = NULL;
    jobject candidate_loader = NULL;
    jobject seeded_module = NULL;
    jobject candidate_module = NULL;
    int matches = 0;
    if (candidate_class == NULL || !ensure_class_loader_method(jni_env)
            || g_class_get_module_method == NULL) {
        return 0;
    }
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    if (atomic_load(&g_early_log4j_lambda_seed_closed) == 0
            && g_early_log4j_lambda_seed.caller_class != NULL) {
        seeded_caller_class = (jclass) (*jni_env)->NewLocalRef(
                jni_env, g_early_log4j_lambda_seed.caller_class);
    }
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    if (seeded_caller_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) clear_exception(jni_env);
        goto cleanup;
    }
    seeded_loader = (*jni_env)->CallObjectMethod(jni_env, seeded_caller_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    candidate_loader = (*jni_env)->CallObjectMethod(jni_env, candidate_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    seeded_module = (*jni_env)->CallObjectMethod(jni_env, seeded_caller_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    candidate_module = (*jni_env)->CallObjectMethod(jni_env, candidate_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    matches = seeded_loader != NULL && candidate_loader != NULL
            && seeded_module != NULL && candidate_module != NULL
            && (*jni_env)->IsSameObject(jni_env, seeded_loader, candidate_loader)
            && (*jni_env)->IsSameObject(jni_env, seeded_module, candidate_module)
            && !(*jni_env)->ExceptionCheck(jni_env);
cleanup:
    if (seeded_caller_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, seeded_caller_class);
    if (seeded_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, seeded_loader);
    if (candidate_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, candidate_loader);
    if (seeded_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, seeded_module);
    if (candidate_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, candidate_module);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int is_early_log4j_warmup_self_pair(
        JNIEnv *jni_env, jclass caller_class, jclass lookup_class) {
    if (caller_class == NULL || lookup_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, caller_class, lookup_class)) return 0;
    char *signature = NULL;
    int matches = 0;
    if ((*g_jvmti)->GetClassSignature(g_jvmti, caller_class, &signature, NULL) == JVMTI_ERROR_NONE) {
        matches = rs_fabric_log4j_warmup_self_pair_decision(
                          1, signature, 0, 0, 0, 0)
                                == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED
                || rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                           1, signature, 0, 0, 0)
                        == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED;
    }
    if (signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static void destroy_runtime_mod_class_snapshot(JNIEnv *jni_env) {
    pthread_mutex_lock(&g_runtime_mod_origin_snapshot_lock);
    RsFabricRuntimeModClassSnapshot snapshot = g_runtime_mod_class_snapshot;
    jweak *loaders = g_runtime_mod_origin_loaders;
    size_t loader_count = g_runtime_mod_origin_loader_count;
    memset(&g_runtime_mod_class_snapshot, 0, sizeof(g_runtime_mod_class_snapshot));
    g_runtime_mod_origin_loaders = NULL;
    g_runtime_mod_origin_loader_count = 0;
    atomic_store(&g_runtime_mod_origin_snapshot_armed, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL);
    pthread_mutex_unlock(&g_runtime_mod_origin_snapshot_lock);
    if (jni_env != NULL) {
        for (size_t index = 0; index < loader_count; ++index) {
            if (loaders[index] != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, loaders[index]);
        }
    }
    free(loaders);
    rs_fabric_runtime_mod_class_snapshot_destroy(&snapshot);
}

static ptrdiff_t find_mod_origin_loader(JNIEnv *jni_env, const jweak *loaders, size_t loader_count, jobject target) {
    for (size_t index = 0; index < loader_count; ++index) {
        if (loaders[index] != NULL && (*jni_env)->IsSameObject(jni_env, loaders[index], target)) {
            return (ptrdiff_t) index;
        }
        if ((*jni_env)->ExceptionCheck(jni_env)) return -1;
    }
    return -1;
}

static int runtime_mod_class_snapshots_equal(
        JNIEnv *jni_env,
        const RsFabricRuntimeModClassSnapshot *left,
        const jweak *left_loaders,
        size_t left_loader_count,
        const RsFabricRuntimeModClassSnapshot *right,
        const jweak *right_loaders,
        size_t right_loader_count) {
    if (left->count != right->count) return 0;
    for (size_t index = 0; index < left->count; ++index) {
        const RsFabricRuntimeModClass *entry = &left->classes[index];
        if (entry->loader_index >= left_loader_count || left_loaders[entry->loader_index] == NULL) return 0;
        ptrdiff_t right_loader_index = find_mod_origin_loader(
                jni_env, right_loaders, right_loader_count, left_loaders[entry->loader_index]);
        if ((*jni_env)->ExceptionCheck(jni_env) || right_loader_index < 0
                || !rs_fabric_runtime_mod_class_snapshot_contains(
                        right,
                        (size_t) right_loader_index,
                        entry->class_name,
                        entry->class_name_length)) {
            return 0;
        }
    }
    return 1;
}

static int capture_runtime_mod_class_snapshot(JNIEnv *jni_env, jobjectArray snapshot_arrays) {
    if (snapshot_arrays == NULL || (*jni_env)->ExceptionCheck(jni_env)
            || (*jni_env)->GetArrayLength(jni_env, snapshot_arrays) != 3) {
        clear_exception(jni_env);
        if (snapshot_arrays != NULL) (*jni_env)->DeleteLocalRef(jni_env, snapshot_arrays);
        return 0;
    }
    jobjectArray loader_array = (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 0);
    jintArray loader_index_array = (jintArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 1);
    jobjectArray class_name_array = (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 2);
    if ((*jni_env)->ExceptionCheck(jni_env) || loader_array == NULL || loader_index_array == NULL
            || class_name_array == NULL) {
        clear_exception(jni_env);
        if (loader_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader_array);
        if (loader_index_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader_index_array);
        if (class_name_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name_array);
        (*jni_env)->DeleteLocalRef(jni_env, snapshot_arrays);
        return 0;
    }
    jsize loader_count = (*jni_env)->GetArrayLength(jni_env, loader_array);
    jsize class_count = (*jni_env)->GetArrayLength(jni_env, class_name_array);
    int dimensions_match = !(*jni_env)->ExceptionCheck(jni_env)
            && loader_count >= 0 && class_count >= 0
            && (*jni_env)->GetArrayLength(jni_env, loader_index_array) == class_count
            && (class_count == 0 || loader_count > 0);
    jweak *loader_refs = dimensions_match && loader_count > 0
            ? (jweak *) calloc((size_t) loader_count, sizeof(jweak))
            : NULL;
    jint *loader_indexes = dimensions_match && class_count > 0
            ? (jint *) malloc((size_t) class_count * sizeof(jint))
            : NULL;
    RsFabricRuntimeModClassSnapshot candidate = {0};
    int valid = dimensions_match && (loader_count == 0 || loader_refs != NULL)
            && (class_count == 0 || loader_indexes != NULL)
            && rs_fabric_runtime_mod_class_snapshot_initialize(&candidate, (size_t) class_count) == 0;
    jclass class_loader_type = valid ? (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader") : NULL;
    if (valid && (class_loader_type == NULL || (*jni_env)->ExceptionCheck(jni_env))) {
        clear_exception(jni_env);
        valid = 0;
    }
    if (valid && class_count > 0) {
        (*jni_env)->GetIntArrayRegion(jni_env, loader_index_array, 0, class_count, loader_indexes);
        valid = !(*jni_env)->ExceptionCheck(jni_env);
        if (!valid) clear_exception(jni_env);
    }
    for (jsize index = 0; valid && index < loader_count; ++index) {
        jobject loader = (*jni_env)->GetObjectArrayElement(jni_env, loader_array, index);
        if (loader == NULL || (*jni_env)->ExceptionCheck(jni_env)
                || !(*jni_env)->IsInstanceOf(jni_env, loader, class_loader_type)) {
            clear_exception(jni_env);
            if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
            valid = 0;
            break;
        }
        for (jsize prior = 0; prior < index; ++prior) {
            if ((*jni_env)->IsSameObject(jni_env, loader_refs[prior], loader)) {
                valid = 0;
                break;
            }
        }
        if (valid) {
            loader_refs[index] = (*jni_env)->NewWeakGlobalRef(jni_env, loader);
            valid = loader_refs[index] != NULL && !(*jni_env)->ExceptionCheck(jni_env);
        }
        (*jni_env)->DeleteLocalRef(jni_env, loader);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
    }
    for (jsize index = 0; valid && index < class_count; ++index) {
        if (loader_indexes[index] < 0 || loader_indexes[index] >= loader_count) {
            valid = 0;
            break;
        }
        jstring class_name = (jstring) (*jni_env)->GetObjectArrayElement(jni_env, class_name_array, index);
        if (class_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (class_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name);
            valid = 0;
            break;
        }
        const char *class_name_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
        jsize class_name_length = (*jni_env)->GetStringUTFLength(jni_env, class_name);
        if (class_name_utf == NULL || class_name_length <= 0 || (*jni_env)->ExceptionCheck(jni_env)
                || rs_fabric_runtime_mod_class_snapshot_add(
                           &candidate,
                           (size_t) loader_indexes[index],
                           class_name_utf,
                           (size_t) class_name_length)
                        != 0) {
            clear_exception(jni_env);
            valid = 0;
        }
        if (class_name_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, class_name_utf);
        (*jni_env)->DeleteLocalRef(jni_env, class_name);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
    }
    if (class_loader_type != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_loader_type);
    (*jni_env)->DeleteLocalRef(jni_env, loader_array);
    (*jni_env)->DeleteLocalRef(jni_env, loader_index_array);
    (*jni_env)->DeleteLocalRef(jni_env, class_name_array);
    (*jni_env)->DeleteLocalRef(jni_env, snapshot_arrays);
    free(loader_indexes);
    rs_fabric_runtime_mod_class_snapshot_sort(&candidate);
    if (valid) {
        pthread_mutex_lock(&g_runtime_mod_origin_snapshot_lock);
        int snapshot_state = atomic_load(&g_runtime_mod_origin_snapshot_armed);
        if (snapshot_state == RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE) {
            valid = runtime_mod_class_snapshots_equal(
                    jni_env,
                    &g_runtime_mod_class_snapshot,
                    g_runtime_mod_origin_loaders,
                    g_runtime_mod_origin_loader_count,
                    &candidate,
                    loader_refs,
                    (size_t) loader_count);
        } else if (snapshot_state == RS_FABRIC_MOD_ORIGIN_SNAPSHOT_UNARMED) {
            g_runtime_mod_class_snapshot = candidate;
            g_runtime_mod_origin_loaders = loader_refs;
            g_runtime_mod_origin_loader_count = (size_t) loader_count;
            memset(&candidate, 0, sizeof(candidate));
            loader_refs = NULL;
            atomic_store(
                    &g_runtime_mod_origin_snapshot_armed,
                    RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE);
        } else {
            valid = 0;
        }
        pthread_mutex_unlock(&g_runtime_mod_origin_snapshot_lock);
    }
    if (loader_refs != NULL) {
        for (jsize index = 0; index < loader_count; ++index) {
            if (loader_refs[index] != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, loader_refs[index]);
        }
    }
    free(loader_refs);
    rs_fabric_runtime_mod_class_snapshot_destroy(&candidate);
    return valid && !(*jni_env)->ExceptionCheck(jni_env);
}

static int capture_runtime_origin_snapshot(JNIEnv *jni_env, jobjectArray snapshot_arrays) {
    if (snapshot_arrays == NULL) {
        return 0;
    }
    if (snapshot_arrays == NULL || (*jni_env)->ExceptionCheck(jni_env)
            || (*jni_env)->GetArrayLength(jni_env, snapshot_arrays) != 9) {
        clear_exception(jni_env);
        if (snapshot_arrays != NULL) (*jni_env)->DeleteLocalRef(jni_env, snapshot_arrays);
        return 0;
    }
    jobjectArray loader_array = (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 0);
    jintArray loader_index_array = (jintArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 1);
    jobjectArray class_name_array = (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 2);
    jobjectArray digest_array = (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 3);
    jintArray artifact_id_array = (jintArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 4);
    jobjectArray bootstrap_host_name_array =
            (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 5);
    jintArray lambda_host_loader_index_array =
            (jintArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 6);
    jlongArray lambda_host_artifact_id_array =
            (jlongArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 7);
    jobjectArray lambda_host_name_array =
            (jobjectArray) (*jni_env)->GetObjectArrayElement(jni_env, snapshot_arrays, 8);
    if ((*jni_env)->ExceptionCheck(jni_env) || loader_array == NULL || loader_index_array == NULL
            || class_name_array == NULL || digest_array == NULL || artifact_id_array == NULL
            || bootstrap_host_name_array == NULL || lambda_host_loader_index_array == NULL
            || lambda_host_artifact_id_array == NULL || lambda_host_name_array == NULL) {
        clear_exception(jni_env);
        if (loader_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader_array);
        if (loader_index_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader_index_array);
        if (class_name_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name_array);
        if (digest_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, digest_array);
        if (artifact_id_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, artifact_id_array);
        if (bootstrap_host_name_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, bootstrap_host_name_array);
        if (lambda_host_loader_index_array != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, lambda_host_loader_index_array);
        }
        if (lambda_host_artifact_id_array != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, lambda_host_artifact_id_array);
        }
        if (lambda_host_name_array != NULL) (*jni_env)->DeleteLocalRef(jni_env, lambda_host_name_array);
        (*jni_env)->DeleteLocalRef(jni_env, snapshot_arrays);
        return 0;
    }

    jsize loader_count = (*jni_env)->GetArrayLength(jni_env, loader_array);
    jsize rule_count = (*jni_env)->GetArrayLength(jni_env, class_name_array);
    jsize bootstrap_host_count = (*jni_env)->GetArrayLength(jni_env, bootstrap_host_name_array);
    jsize lambda_host_count = (*jni_env)->GetArrayLength(jni_env, lambda_host_name_array);
    int dimensions_match = !(*jni_env)->ExceptionCheck(jni_env)
            && loader_count > 0 && rule_count > 0 && bootstrap_host_count >= 0
            && lambda_host_count >= 0
            && (*jni_env)->GetArrayLength(jni_env, loader_index_array) == rule_count
            && (*jni_env)->GetArrayLength(jni_env, digest_array) == rule_count
            && (*jni_env)->GetArrayLength(jni_env, artifact_id_array) == rule_count
            && (*jni_env)->GetArrayLength(jni_env, lambda_host_loader_index_array) == lambda_host_count
            && (*jni_env)->GetArrayLength(jni_env, lambda_host_artifact_id_array) == lambda_host_count;
    jweak *loader_refs = dimensions_match
            ? (jweak *) calloc((size_t) loader_count, sizeof(jweak))
            : NULL;
    jint *loader_indexes = dimensions_match
            ? (jint *) malloc((size_t) rule_count * sizeof(jint))
            : NULL;
    jint *artifact_ids = dimensions_match
            ? (jint *) malloc((size_t) rule_count * sizeof(jint))
            : NULL;
    jint *lambda_host_loader_indexes = dimensions_match && lambda_host_count > 0
            ? (jint *) malloc((size_t) lambda_host_count * sizeof(jint))
            : NULL;
    jlong *lambda_host_artifact_ids = dimensions_match && lambda_host_count > 0
            ? (jlong *) malloc((size_t) lambda_host_count * sizeof(jlong))
            : NULL;
    RsFabricRuntimeOriginSnapshot candidate = {0};
    size_t maximum_snapshot_entries = 0;
    int snapshot_entry_count_valid = dimensions_match;
    if (snapshot_entry_count_valid) {
        size_t host_entries = (size_t) bootstrap_host_count;
        if (host_entries > SIZE_MAX - (size_t) lambda_host_count) {
            snapshot_entry_count_valid = 0;
        } else {
            host_entries += (size_t) lambda_host_count;
            if (host_entries > SIZE_MAX - (size_t) rule_count) {
                snapshot_entry_count_valid = 0;
            } else {
                maximum_snapshot_entries = (size_t) rule_count + host_entries;
            }
        }
    }
    int valid = dimensions_match && loader_refs != NULL && loader_indexes != NULL && artifact_ids != NULL
            && (lambda_host_count == 0
                    || (lambda_host_loader_indexes != NULL && lambda_host_artifact_ids != NULL))
            && snapshot_entry_count_valid
            && rs_fabric_runtime_origin_snapshot_initialize(&candidate, maximum_snapshot_entries) == 0;
    if (!valid && (*jni_env)->ExceptionCheck(jni_env)) clear_exception(jni_env);

    jclass class_loader_type = valid ? (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader") : NULL;
    if (valid && (class_loader_type == NULL || (*jni_env)->ExceptionCheck(jni_env))) {
        clear_exception(jni_env);
        valid = 0;
    }
    if (valid) {
        (*jni_env)->GetIntArrayRegion(jni_env, loader_index_array, 0, rule_count, loader_indexes);
        valid = !(*jni_env)->ExceptionCheck(jni_env);
        if (!valid) clear_exception(jni_env);
    }
    if (valid) {
        (*jni_env)->GetIntArrayRegion(jni_env, artifact_id_array, 0, rule_count, artifact_ids);
        valid = !(*jni_env)->ExceptionCheck(jni_env);
        if (!valid) clear_exception(jni_env);
    }
    if (valid && lambda_host_count > 0) {
        (*jni_env)->GetIntArrayRegion(
                jni_env, lambda_host_loader_index_array, 0, lambda_host_count, lambda_host_loader_indexes);
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            (*jni_env)->GetLongArrayRegion(
                    jni_env,
                    lambda_host_artifact_id_array,
                    0,
                    lambda_host_count,
                    lambda_host_artifact_ids);
        }
        valid = !(*jni_env)->ExceptionCheck(jni_env);
        if (!valid) clear_exception(jni_env);
    }
    for (jsize index = 0; valid && index < loader_count; ++index) {
        jobject loader = (*jni_env)->GetObjectArrayElement(jni_env, loader_array, index);
        if (loader == NULL || (*jni_env)->ExceptionCheck(jni_env)
                || !(*jni_env)->IsInstanceOf(jni_env, loader, class_loader_type)) {
            clear_exception(jni_env);
            if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
            valid = 0;
            break;
        }
        for (jsize prior = 0; prior < index; ++prior) {
            if ((*jni_env)->IsSameObject(jni_env, loader_refs[prior], loader)) {
                valid = 0;
                break;
            }
        }
        if (valid) {
            loader_refs[index] = (*jni_env)->NewWeakGlobalRef(jni_env, loader);
            valid = loader_refs[index] != NULL && !(*jni_env)->ExceptionCheck(jni_env);
        }
        (*jni_env)->DeleteLocalRef(jni_env, loader);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
    }
    for (jsize index = 0; valid && index < rule_count; ++index) {
        if (loader_indexes[index] < 0 || loader_indexes[index] >= loader_count || artifact_ids[index] <= 0) {
            valid = 0;
            break;
        }
        jstring class_name = (jstring) (*jni_env)->GetObjectArrayElement(jni_env, class_name_array, index);
        jbyteArray class_digest = (jbyteArray) (*jni_env)->GetObjectArrayElement(jni_env, digest_array, index);
        if ((*jni_env)->ExceptionCheck(jni_env) || class_name == NULL || class_digest == NULL
                || (*jni_env)->GetArrayLength(jni_env, class_digest) != RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE) {
            clear_exception(jni_env);
            if (class_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name);
            if (class_digest != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_digest);
            valid = 0;
            break;
        }
        const char *class_name_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
        jsize class_name_length = (*jni_env)->GetStringUTFLength(jni_env, class_name);
        unsigned char class_digest_bytes[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
        if (class_name_utf != NULL && !(*jni_env)->ExceptionCheck(jni_env) && class_name_length > 0) {
            (*jni_env)->GetByteArrayRegion(
                    jni_env,
                    class_digest,
                    0,
                    RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE,
                    (jbyte *) class_digest_bytes);
        }
        if (class_name_utf == NULL || class_name_length <= 0 || (*jni_env)->ExceptionCheck(jni_env)
                || rs_fabric_runtime_origin_snapshot_add(
                           &candidate,
                           (size_t) loader_indexes[index],
                           (uint64_t) artifact_ids[index],
                           class_name_utf,
                           (size_t) class_name_length,
                           class_digest_bytes)
                        != 0) {
            clear_exception(jni_env);
            valid = 0;
        }
        if (class_name_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, class_name_utf);
        (*jni_env)->DeleteLocalRef(jni_env, class_name);
        (*jni_env)->DeleteLocalRef(jni_env, class_digest);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
    }

    for (jsize index = 0; valid && index < bootstrap_host_count; ++index) {
        jstring class_name = (jstring) (*jni_env)->GetObjectArrayElement(
                jni_env, bootstrap_host_name_array, index);
        if (class_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (class_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name);
            valid = 0;
            break;
        }
        const char *class_name_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
        jsize class_name_length = (*jni_env)->GetStringUTFLength(jni_env, class_name);
        if (class_name_utf == NULL || class_name_length <= 0 || (*jni_env)->ExceptionCheck(jni_env)
                || rs_fabric_runtime_origin_snapshot_add_host(
                           &candidate, SIZE_MAX, UINT64_MAX, class_name_utf, (size_t) class_name_length)
                        != 0) {
            clear_exception(jni_env);
            valid = 0;
        }
        if (class_name_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, class_name_utf);
        (*jni_env)->DeleteLocalRef(jni_env, class_name);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
    }

    for (jsize index = 0; valid && index < lambda_host_count; ++index) {
        jint loader_index = lambda_host_loader_indexes[index];
        if (loader_index < 0 || loader_index >= loader_count) {
            valid = 0;
            break;
        }
        jstring class_name = (jstring) (*jni_env)->GetObjectArrayElement(
                jni_env, lambda_host_name_array, index);
        if (class_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (class_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name);
            valid = 0;
            break;
        }
        const char *class_name_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
        jsize class_name_length = (*jni_env)->GetStringUTFLength(jni_env, class_name);
        if (class_name_utf == NULL || class_name_length <= 0 || (*jni_env)->ExceptionCheck(jni_env)
                || rs_fabric_runtime_origin_snapshot_add_host(
                           &candidate,
                           (size_t) loader_index,
                           (uint64_t) lambda_host_artifact_ids[index],
                           class_name_utf,
                           (size_t) class_name_length)
                        != 0) {
            clear_exception(jni_env);
            valid = 0;
        }
        if (class_name_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, class_name_utf);
        (*jni_env)->DeleteLocalRef(jni_env, class_name);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
    }

    if (class_loader_type != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_loader_type);
    (*jni_env)->DeleteLocalRef(jni_env, loader_array);
    (*jni_env)->DeleteLocalRef(jni_env, loader_index_array);
    (*jni_env)->DeleteLocalRef(jni_env, class_name_array);
    (*jni_env)->DeleteLocalRef(jni_env, digest_array);
    (*jni_env)->DeleteLocalRef(jni_env, artifact_id_array);
    (*jni_env)->DeleteLocalRef(jni_env, bootstrap_host_name_array);
    (*jni_env)->DeleteLocalRef(jni_env, lambda_host_loader_index_array);
    (*jni_env)->DeleteLocalRef(jni_env, lambda_host_artifact_id_array);
    (*jni_env)->DeleteLocalRef(jni_env, lambda_host_name_array);
    (*jni_env)->DeleteLocalRef(jni_env, snapshot_arrays);
    free(loader_indexes);
    free(artifact_ids);
    free(lambda_host_loader_indexes);
    free(lambda_host_artifact_ids);
    if (valid) {
        pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
        valid = g_runtime_origin_snapshot.rules == NULL;
        if (valid) {
            g_runtime_origin_snapshot = candidate;
            g_runtime_origin_loaders = loader_refs;
            g_runtime_origin_loader_count = (size_t) loader_count;
            loader_refs = NULL;
            memset(&candidate, 0, sizeof(candidate));
        }
        pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    }
    if (loader_refs != NULL) {
        for (jsize index = 0; index < loader_count; ++index) {
            if (loader_refs[index] != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, loader_refs[index]);
        }
    }
    free(loader_refs);
    rs_fabric_runtime_origin_snapshot_destroy(&candidate);
    return valid;
}

static int native_runtime_origin_rule_matches(
        JNIEnv *jni_env, jobject loader, jstring class_name, jbyteArray bytes) {
    if (loader == NULL || bytes == NULL) {
        return 0;
    }
    jstring resolved_name = class_name;
    int delete_resolved_name = 0;
    if (resolved_name == NULL) {
        if (g_runtime_transformer == NULL || g_runtime_transformer_class_name_method == NULL) {
            return 0;
        }
        resolved_name = (jstring) (*jni_env)->CallObjectMethod(
                jni_env, g_runtime_transformer, g_runtime_transformer_class_name_method, bytes);
        if (resolved_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (resolved_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, resolved_name);
            return 0;
        }
        delete_resolved_name = 1;
    }
    const char *name_utf = (*jni_env)->GetStringUTFChars(jni_env, resolved_name, NULL);
    jsize name_length = (*jni_env)->GetStringUTFLength(jni_env, resolved_name);
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, bytes);
    char *normalized_name = name_length > 0 ? (char *) malloc((size_t) name_length) : NULL;
    unsigned char *byte_copy = byte_count > 0 ? (unsigned char *) malloc((size_t) byte_count) : NULL;
    unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
    int valid = name_utf != NULL && name_length > 0 && normalized_name != NULL
            && byte_count > 0 && byte_copy != NULL && !(*jni_env)->ExceptionCheck(jni_env);
    if (valid) {
        for (jsize index = 0; index < name_length; ++index) {
            normalized_name[index] = name_utf[index] == '.' ? '/' : name_utf[index];
        }
        (*jni_env)->GetByteArrayRegion(jni_env, bytes, 0, byte_count, (jbyte *) byte_copy);
        valid = !(*jni_env)->ExceptionCheck(jni_env);
    }
    if (name_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, resolved_name, name_utf);
    if (delete_resolved_name) (*jni_env)->DeleteLocalRef(jni_env, resolved_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        valid = 0;
    }
    if (!valid) {
        free(normalized_name);
        free(byte_copy);
        return 0;
    }
    rs_fabric_sha256(byte_copy, (size_t) byte_count, digest);
    free(byte_copy);

    int permitted = 0;
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    for (size_t loader_index = 0; loader_index < g_runtime_origin_loader_count; ++loader_index) {
        if (g_runtime_origin_loaders[loader_index] != NULL
                && (*jni_env)->IsSameObject(jni_env, g_runtime_origin_loaders[loader_index], loader)) {
            permitted = rs_fabric_runtime_origin_snapshot_matches(
                    &g_runtime_origin_snapshot,
                    loader_index,
                    normalized_name,
                    (size_t) name_length,
                    digest);
            break;
        }
    }
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    free(normalized_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return permitted;
}

static int native_runtime_origin_host_artifact_id(
        JNIEnv *jni_env, jclass host_class, uint64_t *artifact_id) {
    if (host_class == NULL || artifact_id == NULL || g_class_loader_method == NULL || g_jvmti == NULL) {
        return 0;
    }
    jobject loader = (*jni_env)->CallObjectMethod(jni_env, host_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
        return 0;
    }
    char *signature = NULL;
    jvmtiError signature_error = (*g_jvmti)->GetClassSignature(g_jvmti, host_class, &signature, NULL);
    int valid_signature = signature_error == JVMTI_ERROR_NONE && signature != NULL
            && signature[0] == 'L' && strlen(signature) > 2 && signature[strlen(signature) - 1] == ';';
    if (!valid_signature) {
        if (signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
        (*jni_env)->DeleteLocalRef(jni_env, loader);
        return 0;
    }
    const char *class_name = signature + 1;
    size_t class_name_length = strlen(signature) - 2U;
    int permitted = 0;
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    if (loader == NULL) {
        permitted = rs_fabric_runtime_origin_snapshot_host_artifact_id(
                &g_runtime_origin_snapshot, SIZE_MAX, class_name, class_name_length, artifact_id);
    } else {
        for (size_t loader_index = 0; loader_index < g_runtime_origin_loader_count; ++loader_index) {
            if (g_runtime_origin_loaders[loader_index] != NULL
                    && (*jni_env)->IsSameObject(jni_env, g_runtime_origin_loaders[loader_index], loader)) {
                permitted = rs_fabric_runtime_origin_snapshot_host_artifact_id(
                        &g_runtime_origin_snapshot, loader_index, class_name, class_name_length, artifact_id);
                break;
            }
        }
    }
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
    if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return permitted;
}

static int native_runtime_origin_host_matches(JNIEnv *jni_env, jclass host_class) {
    uint64_t artifact_id = 0;
    return native_runtime_origin_host_artifact_id(jni_env, host_class, &artifact_id);
}

static int authenticated_runtime_policy_arm(JNIEnv *jni_env, jclass observer_class) {
    if (observer_class == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)) {
        return 0;
    }
    jobject observer_loader = (*jni_env)->CallObjectMethod(jni_env, g_observer_class, g_class_loader_method);
    if (observer_loader == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (observer_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, observer_loader);
        return 0;
    }
    jthread current = NULL;
    jvmtiFrameInfo frames[8];
    jint frame_count = 0;
    int authenticated = current_thread(jni_env, &current)
            && capture_stack_prefix(current, frames, 8, 4, &frame_count)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[0],
                    OBSERVER_CLASS_SIGNATURE,
                    "nativeArmRuntimePolicy",
                    "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;[Ljava/lang/Object;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[1],
                    OBSERVER_CLASS_SIGNATURE,
                    "armRuntimeGuard",
                    "()V",
                    observer_loader);
    int lifecycle_wrapper = -1;
    int started_caller = -1;
    for (jint index = 2; authenticated && index < frame_count; ++index) {
        if (lifecycle_wrapper < 0
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[index],
                        "Ldev/rsfabric/bridge/Phase4NativeEventBridge;",
                        "invokeRuntimeObserverLifecycle",
                        "(Ljava/lang/String;)V",
                        observer_loader)) {
            lifecycle_wrapper = index;
            continue;
        }
        if (lifecycle_wrapper >= 0
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[index],
                        "Ldev/rsfabric/bridge/Phase4NativeEventBridge;",
                        "serverStarted",
                        "(Ljava/lang/Object;)V",
                        observer_loader)) {
            started_caller = index;
            break;
        }
    }
    authenticated = authenticated && lifecycle_wrapper >= 0 && started_caller > lifecycle_wrapper;
    if (current != NULL) (*jni_env)->DeleteLocalRef(jni_env, current);
    (*jni_env)->DeleteLocalRef(jni_env, observer_loader);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return authenticated;
}

static int authenticated_mod_thread_origin_freeze(JNIEnv *jni_env, jclass observer_class) {
    if (observer_class == NULL || g_observer_class == NULL || g_runtime_transformer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)) {
        return 0;
    }
    jmethodID thread_start_callback = (*jni_env)->GetMethodID(
            jni_env,
            g_runtime_transformer_class,
            "nativeShouldRejectThreadStart",
            "(Ljava/lang/Thread;Ljava/lang/Runnable;)Z");
    jmethodID freeze_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            observer_class,
            "nativeFreezeModThreadOrigins0",
            "([Ljava/lang/Object;)Z");
    jmethodID freeze_wrapper_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            observer_class,
            "freezeNativeModThreadOrigins",
            "(Ldev/rsfabric/frontend/observer/RuntimeClassOriginIndex;)Z");
    jmethodID pre_launch_inventory_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            observer_class,
            "prepareRuntimeModInventoryBeforeModPreLaunch",
            "()V");
    if ((*jni_env)->ExceptionCheck(jni_env) || thread_start_callback == NULL || freeze_method == NULL
            || freeze_wrapper_method == NULL || pre_launch_inventory_method == NULL) {
        clear_exception(jni_env);
        return 0;
    }
    jthread current = NULL;
    jvmtiFrameInfo frames[12];
    jint frame_count = 0;
    if (!current_thread(jni_env, &current)
            || !capture_stack_prefix(current, frames, 12, 3, &frame_count)) {
        if (current != NULL) (*jni_env)->DeleteLocalRef(jni_env, current);
        return 0;
    }
    int from_thread_gate = 0;
    for (jint index = 0; index < frame_count; ++index) {
        if (method_frame_is_exact(jni_env, frames[index], thread_start_callback, g_runtime_transformer_class)) {
            from_thread_gate = g_authenticated_thread_start_transaction_depth > 0;
            break;
        }
        if ((*jni_env)->ExceptionCheck(jni_env)) break;
    }
    jobject observer_loader = (*jni_env)->CallObjectMethod(jni_env, g_observer_class, g_class_loader_method);
    int from_pre_launch_inventory = observer_loader != NULL && !(*jni_env)->ExceptionCheck(jni_env)
            && frame_count >= 4
            && method_frame_is_exact(jni_env, frames[0], freeze_method, observer_class)
            && method_frame_is_exact(jni_env, frames[1], freeze_wrapper_method, observer_class)
            && method_frame_is_exact(jni_env, frames[2], pre_launch_inventory_method, observer_class)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[3],
                    "Lnet/fabricmc/loader/impl/launch/knot/Knot;",
                    "init",
                    "([Ljava/lang/String;)Ljava/lang/ClassLoader;",
                    observer_loader);
    int from_java_thread_start_gate = observer_loader != NULL && !(*jni_env)->ExceptionCheck(jni_env)
            && frame_count >= 7
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[0],
                    OBSERVER_CLASS_SIGNATURE,
                    "nativeFreezeModThreadOrigins0",
                    "([Ljava/lang/Object;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[1],
                    OBSERVER_CLASS_SIGNATURE,
                    "freezeNativeModThreadOrigins",
                    "(Ldev/rsfabric/frontend/observer/RuntimeClassOriginIndex;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[2],
                    "Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;",
                    "shouldRejectThreadStartUnderLifecycleRead",
                    "(Ljava/lang/Thread;Ljava/lang/Runnable;[Ljava/lang/Class;[Ljava/lang/StackWalker$StackFrame;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[3],
                    "Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;",
                    "shouldRejectThreadStart",
                    "(Ljava/lang/Thread;Ljava/lang/Runnable;[Ljava/lang/Class;[Ljava/lang/StackWalker$StackFrame;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[4],
                    OBSERVER_CLASS_SIGNATURE,
                    "beforeThreadStart",
                    "(Ljava/lang/Thread;Ljava/lang/Runnable;)V",
                    observer_loader);
    jint bootstrap_gate_index = -1;
    jint thread_start_index = -1;
    for (jint index = 5; from_java_thread_start_gate && index < frame_count; ++index) {
        if (bootstrap_gate_index < 0
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[index],
                        "Ldev/rsfabric/frontend/observer/RuntimeThreadStartGate;",
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V",
                        NULL)) {
            bootstrap_gate_index = index;
            continue;
        }
        if (bootstrap_gate_index >= 0
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[index],
                        "Ljava/lang/Thread;",
                        "start",
                        "()V",
                        NULL)) {
            thread_start_index = index;
            break;
        }
        if ((*jni_env)->ExceptionCheck(jni_env)) break;
    }
    from_java_thread_start_gate = from_java_thread_start_gate
            && bootstrap_gate_index >= 0 && thread_start_index > bootstrap_gate_index;
    int from_runtime_guard_arm = observer_loader != NULL && !(*jni_env)->ExceptionCheck(jni_env)
            && frame_count >= 5
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[0],
                    OBSERVER_CLASS_SIGNATURE,
                    "nativeFreezeModThreadOrigins0",
                    "([Ljava/lang/Object;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[1],
                    OBSERVER_CLASS_SIGNATURE,
                    "freezeNativeModThreadOrigins",
                    "(Ldev/rsfabric/frontend/observer/RuntimeClassOriginIndex;)Z",
                    observer_loader)
            && method_frame_matches_class_and_loader(
                    jni_env,
                    frames[2],
                    OBSERVER_CLASS_SIGNATURE,
                    "armRuntimeGuard",
                    "()V",
                    observer_loader);
    int lifecycle_wrapper = -1;
    int started_caller = -1;
    for (jint index = 3; from_runtime_guard_arm && index < frame_count; ++index) {
        if (lifecycle_wrapper < 0
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[index],
                        "Ldev/rsfabric/bridge/Phase4NativeEventBridge;",
                        "invokeRuntimeObserverLifecycle",
                        "(Ljava/lang/String;)V",
                        observer_loader)) {
            lifecycle_wrapper = index;
            continue;
        }
        if (lifecycle_wrapper >= 0
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[index],
                        "Ldev/rsfabric/bridge/Phase4NativeEventBridge;",
                        "serverStarted",
                        "(Ljava/lang/Object;)V",
                        observer_loader)) {
            started_caller = index;
            break;
        }
    }
    from_runtime_guard_arm = from_runtime_guard_arm
            && lifecycle_wrapper >= 0 && started_caller > lifecycle_wrapper;
    int authenticated = from_thread_gate || from_java_thread_start_gate
            || from_pre_launch_inventory || from_runtime_guard_arm;
    if (current != NULL) (*jni_env)->DeleteLocalRef(jni_env, current);
    if (observer_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, observer_loader);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return authenticated;
}

static jboolean JNICALL native_freeze_mod_thread_origins(
        JNIEnv *jni_env, jclass observer_class, jobjectArray native_mod_thread_origins) {
    if (atomic_load(&g_runtime_policy_enabled) == 0
            || !authenticated_mod_thread_origin_freeze(jni_env, observer_class)) {
        throw_security_exception(jni_env, "Mod thread-origin authority freeze was not authenticated");
        return JNI_FALSE;
    }
    if (!close_and_drain_early_log4j_seed_admissions()) {
        throw_security_exception(jni_env, "native Log4j seed definitions did not drain before Mod startup");
        return JNI_FALSE;
    }
    if (!capture_runtime_mod_class_snapshot(jni_env, native_mod_thread_origins)) {
        throw_security_exception(jni_env, "native Mod thread-origin authority could not be frozen");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static int native_class_is_frozen_mod_origin(JNIEnv *jni_env, jobject class_object) {
    if (class_object == NULL || g_class_loader_method == NULL || g_class_get_name_method == NULL
            || g_class_get_nest_host_method == NULL) {
        return -1;
    }
    jclass nest_host = (jclass) (*jni_env)->CallObjectMethod(
            jni_env, class_object, g_class_get_nest_host_method);
    if (nest_host == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (nest_host != NULL) (*jni_env)->DeleteLocalRef(jni_env, nest_host);
        return -1;
    }
    jobject loader = (*jni_env)->CallObjectMethod(jni_env, nest_host, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
        (*jni_env)->DeleteLocalRef(jni_env, nest_host);
        return -1;
    }
    jstring class_name = (jstring) (*jni_env)->CallObjectMethod(jni_env, nest_host, g_class_get_name_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || class_name == NULL) {
        clear_exception(jni_env);
        if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
        if (class_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name);
        (*jni_env)->DeleteLocalRef(jni_env, nest_host);
        return -1;
    }
    if (loader == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, class_name);
        (*jni_env)->DeleteLocalRef(jni_env, nest_host);
        return 0;
    }
    const char *name_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
    jsize name_length = (*jni_env)->GetStringUTFLength(jni_env, class_name);
    char *internal_name = name_length > 0 ? (char *) malloc((size_t) name_length) : NULL;
    int valid = name_utf != NULL && name_length > 0 && internal_name != NULL
            && !(*jni_env)->ExceptionCheck(jni_env);
    if (valid) {
        for (jsize index = 0; index < name_length; ++index) {
            internal_name[index] = name_utf[index] == '.' ? '/' : name_utf[index];
        }
    }
    if (name_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, name_utf);
    (*jni_env)->DeleteLocalRef(jni_env, class_name);
    (*jni_env)->DeleteLocalRef(jni_env, nest_host);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        valid = 0;
    }
    if (!valid) {
        if (loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader);
        free(internal_name);
        return -1;
    }
    int is_mod_origin = 0;
    pthread_mutex_lock(&g_runtime_mod_origin_snapshot_lock);
    if (atomic_load(&g_runtime_mod_origin_snapshot_armed) == 0) {
        is_mod_origin = -1;
    } else {
        ptrdiff_t loader_index = find_mod_origin_loader(
                jni_env, g_runtime_mod_origin_loaders, g_runtime_mod_origin_loader_count, loader);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            is_mod_origin = -1;
        } else if (loader_index >= 0) {
            is_mod_origin = rs_fabric_runtime_mod_class_snapshot_contains(
                    &g_runtime_mod_class_snapshot,
                    (size_t) loader_index,
                    internal_name,
                    (size_t) name_length);
        }
    }
    pthread_mutex_unlock(&g_runtime_mod_origin_snapshot_lock);
    (*jni_env)->DeleteLocalRef(jni_env, loader);
    free(internal_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return -1;
    }
    return is_mod_origin;
}

static jboolean JNICALL native_mod_thread_origin_violation(
        JNIEnv *jni_env,
        jclass observer_class,
        jobjectArray caller_classes,
        jobject thread,
        jobject target) {
    if (observer_class == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)
            || caller_classes == NULL || thread == NULL) {
        return JNI_TRUE;
    }
    jint matched_frame_index = -1;
    if (current_stack_contains_untrusted_mixin(jni_env, &matched_frame_index) != 0) {
        if (matched_frame_index >= 128) {
            fprintf(stderr,
                    "RS_FABRIC_JVMTI_DEEP_UNTRUSTED_MIXIN_THREAD_START_REJECTED frame_index=%d\n",
                    matched_frame_index);
            fflush(stderr);
        }
        return JNI_TRUE;
    }
    int snapshot_state = atomic_load(&g_runtime_mod_origin_snapshot_armed);
    if (snapshot_state == RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL) {
        // SERVER_STOPPED uses Java's immutable artifact-path/digest inventory.
        // Native ClassLoader references are released when terminal admission publishes.
        return JNI_FALSE;
    }
    if (snapshot_state != RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE) return JNI_TRUE;
    jsize caller_count = (*jni_env)->GetArrayLength(jni_env, caller_classes);
    if ((*jni_env)->ExceptionCheck(jni_env) || caller_count < 0 || caller_count > 1024) {
        clear_exception(jni_env);
        return JNI_TRUE;
    }
    for (jsize index = 0; index < caller_count; ++index) {
        jobject caller = (*jni_env)->GetObjectArrayElement(jni_env, caller_classes, index);
        if (caller == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (caller != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller);
            return JNI_TRUE;
        }
        int is_mod_origin = native_class_is_frozen_mod_origin(jni_env, caller);
        (*jni_env)->DeleteLocalRef(jni_env, caller);
        if (rs_fabric_mod_thread_origin_requires_rejection(
                    is_mod_origin, atomic_load(&g_runtime_mod_origin_snapshot_armed))) {
            return JNI_TRUE;
        }
    }
    jobject thread_class = (*jni_env)->GetObjectClass(jni_env, thread);
    if (thread_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (thread_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, thread_class);
        return JNI_TRUE;
    }
    int thread_is_mod = native_class_is_frozen_mod_origin(jni_env, thread_class);
    (*jni_env)->DeleteLocalRef(jni_env, thread_class);
    if (rs_fabric_mod_thread_origin_requires_rejection(
                thread_is_mod, atomic_load(&g_runtime_mod_origin_snapshot_armed))) {
        return JNI_TRUE;
    }
    if (target != NULL) {
        jobject target_class = (*jni_env)->GetObjectClass(jni_env, target);
        if (target_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (target_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, target_class);
            return JNI_TRUE;
        }
        int target_is_mod = native_class_is_frozen_mod_origin(jni_env, target_class);
        (*jni_env)->DeleteLocalRef(jni_env, target_class);
        if (rs_fabric_mod_thread_origin_requires_rejection(
                    target_is_mod, atomic_load(&g_runtime_mod_origin_snapshot_armed))) {
            return JNI_TRUE;
        }
    }
    return JNI_FALSE;
}

static jboolean JNICALL native_mod_thread_origins_frozen(JNIEnv *jni_env, jclass observer_class) {
    if (observer_class == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)) {
        return JNI_FALSE;
    }
    return atomic_load(&g_runtime_mod_origin_snapshot_armed)
                    == RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE
            ? JNI_TRUE
            : JNI_FALSE;
}

static jboolean JNICALL native_arm_runtime_policy(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject transformer,
        jobjectArray native_origin_rules) {
    if (atomic_load(&g_java_gate_enforced) == 0 || g_runtime_transformer == NULL || transformer == NULL
            || !(*jni_env)->IsSameObject(jni_env, transformer, g_runtime_transformer)
            || !authenticated_runtime_policy_arm(jni_env, observer_class)) {
        throw_security_exception(jni_env, "runtime policy can only arm at authenticated SERVER_STARTED");
        return JNI_FALSE;
    }
    int expected_arming = 0;
    if (atomic_load(&g_runtime_policy_armed) != 0
            || !atomic_compare_exchange_strong(&g_runtime_policy_arming, &expected_arming, 1)) {
        throw_security_exception(jni_env, "runtime policy arming is one-shot");
        return JNI_FALSE;
    }
    if (!capture_runtime_origin_snapshot(jni_env, native_origin_rules)) {
        log_line("RS_FABRIC_JVMTI_RUNTIME_ORIGIN_SNAPSHOT_FAILED");
        throw_security_exception(jni_env, "native class-definition authority snapshot could not be frozen");
        return JNI_FALSE;
    }
    if (!frozen_early_log4j_lambda_seed_matches_runtime_snapshot(jni_env)) {
        log_line("RS_FABRIC_JVMTI_EARLY_LOG4J_LAMBDA_SEED_SNAPSHOT_MISMATCH");
        throw_security_exception(jni_env, "early Log4j lambda identities are not unique in the runtime snapshot");
        return JNI_FALSE;
    }
    // The setup-return seed is closed already. Its weak class references are
    // needed only for the exact identity comparison above, then can be released
    // before the armed policy begins serving class-definition requests.
    destroy_early_log4j_lambda_seed(jni_env);
    atomic_store(&g_runtime_policy_armed, 1);
    atomic_store(&g_runtime_policy_arming, 0);
    fprintf(stderr,
            "RS_FABRIC_JVMTI_RUNTIME_ORIGIN_POLICY_ARMED rules=%zu loaders=%zu\n",
            g_runtime_origin_snapshot.count,
            g_runtime_origin_loader_count);
    fflush(stderr);
    return JNI_TRUE;
}

static int early_log4j_lookup_signature_index(const char *signature) {
    static const char *const signatures[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {
        "Lorg/apache/logging/log4j/util/PropertiesUtil$Environment;",
        "Lorg/apache/logging/log4j/util/ProviderUtil;",
        "Lorg/apache/logging/log4j/util/ServiceLoaderUtil;",
        "Lorg/apache/logging/log4j/util/SortedArrayStringMap;",
        "Lorg/apache/logging/log4j/util/StackLocator;",
        "Lorg/apache/logging/log4j/util/Strings;",
        "Lorg/apache/logging/log4j/core/impl/ThreadContextDataInjector;",
        "Lorg/apache/logging/log4j/core/util/WatchManager;",
        "Lcom/mojang/logging/LogQueues;"
    };
    if (signature == NULL) return -1;
    for (size_t index = 0; index < EARLY_LOG4J_LOOKUP_HOST_LIMIT; ++index) {
        if (strcmp(signature, signatures[index]) == 0) return (int) index;
    }
    return -1;
}

static int frozen_early_log4j_lambda_seed_matches_runtime_snapshot(JNIEnv *jni_env) {
    jclass caller_class = NULL;
    jclass terminal_formatter_class = NULL;
    jclass parameter_formatter_warmup_class = NULL;
    jclass shutdown_callback_cancellable_class = NULL;
    jclass lookup_classes[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {0};
    uint64_t lookup_artifact_ids[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {0};
    size_t lookup_count = 0;
    uint64_t seeded_artifact_id = 0;
    uint64_t seeded_formatter_artifact_id = 0;
    uint64_t seeded_parameter_formatter_artifact_id = 0;
    uint64_t seeded_shutdown_cancellable_artifact_id = 0;
    int absent = 0;
    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    EarlyLog4jLambdaSeed *seed = &g_early_log4j_lambda_seed;
    absent = seed->caller_class == NULL
            && seed->terminal_formatter_class == NULL
            && seed->parameter_formatter_warmup_class == NULL
            && seed->shutdown_callback_cancellable_class == NULL
            && seed->lookup_count == 0
            && seed->caller_artifact_id == 0
            && seed->terminal_formatter_artifact_id == 0
            && seed->parameter_formatter_warmup_artifact_id == 0
            && seed->shutdown_callback_cancellable_artifact_id == 0;
    if (!absent && seed->caller_class != NULL && seed->lookup_count == EARLY_LOG4J_LOOKUP_HOST_LIMIT
            && seed->caller_artifact_id > 0
            && seed->terminal_formatter_class != NULL
            && seed->terminal_formatter_artifact_id == seed->caller_artifact_id
            && seed->parameter_formatter_warmup_class != NULL
            && seed->parameter_formatter_warmup_artifact_id == seed->caller_artifact_id
            && seed->shutdown_callback_cancellable_class != NULL
            && seed->shutdown_callback_cancellable_artifact_id > 0
            && seed->environment_lookup_index >= 0
            && (size_t) seed->environment_lookup_index < seed->lookup_count
            && seed->lookup_artifact_ids[seed->environment_lookup_index] == seed->caller_artifact_id) {
        caller_class = (jclass) (*jni_env)->NewLocalRef(jni_env, seed->caller_class);
        terminal_formatter_class = (jclass) (*jni_env)->NewLocalRef(jni_env, seed->terminal_formatter_class);
        parameter_formatter_warmup_class =
                (jclass) (*jni_env)->NewLocalRef(jni_env, seed->parameter_formatter_warmup_class);
        shutdown_callback_cancellable_class =
                (jclass) (*jni_env)->NewLocalRef(jni_env, seed->shutdown_callback_cancellable_class);
        seeded_artifact_id = seed->caller_artifact_id;
        seeded_formatter_artifact_id = seed->terminal_formatter_artifact_id;
        seeded_parameter_formatter_artifact_id = seed->parameter_formatter_warmup_artifact_id;
        seeded_shutdown_cancellable_artifact_id = seed->shutdown_callback_cancellable_artifact_id;
        for (size_t index = 0; index < seed->lookup_count; ++index) {
            lookup_classes[index] = seed->lookup_classes[index] == NULL
                    ? NULL
                    : (jclass) (*jni_env)->NewLocalRef(jni_env, seed->lookup_classes[index]);
            lookup_artifact_ids[index] = seed->lookup_artifact_ids[index];
            if (lookup_classes[index] == NULL || (*jni_env)->ExceptionCheck(jni_env)) break;
            lookup_count++;
        }
    }
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);
    if (absent) return 1;
    if (caller_class == NULL || terminal_formatter_class == NULL || parameter_formatter_warmup_class == NULL
            || shutdown_callback_cancellable_class == NULL
            || lookup_count != EARLY_LOG4J_LOOKUP_HOST_LIMIT
            || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) clear_exception(jni_env);
        if (caller_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller_class);
        if (terminal_formatter_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, terminal_formatter_class);
        if (parameter_formatter_warmup_class != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, parameter_formatter_warmup_class);
        }
        if (shutdown_callback_cancellable_class != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, shutdown_callback_cancellable_class);
        }
        for (size_t index = 0; index < lookup_count; ++index) {
            (*jni_env)->DeleteLocalRef(jni_env, lookup_classes[index]);
        }
        return 0;
    }

    uint64_t caller_artifact_id = 0;
    int matches = native_runtime_origin_host_artifact_id(jni_env, caller_class, &caller_artifact_id)
            && caller_artifact_id != UINT64_MAX
            && caller_artifact_id == seeded_artifact_id;
    uint64_t formatter_artifact_id = 0;
    matches = matches
            && native_runtime_origin_host_artifact_id(
                    jni_env, terminal_formatter_class, &formatter_artifact_id)
            && formatter_artifact_id != UINT64_MAX
            && formatter_artifact_id == seeded_formatter_artifact_id;
    uint64_t parameter_formatter_artifact_id = 0;
    matches = matches
            && native_runtime_origin_host_artifact_id(
                    jni_env, parameter_formatter_warmup_class, &parameter_formatter_artifact_id)
            && parameter_formatter_artifact_id != UINT64_MAX
            && parameter_formatter_artifact_id == seeded_parameter_formatter_artifact_id;
    uint64_t shutdown_cancellable_artifact_id = 0;
    matches = matches
            && native_runtime_origin_host_artifact_id(
                    jni_env, shutdown_callback_cancellable_class, &shutdown_cancellable_artifact_id)
            && shutdown_cancellable_artifact_id != UINT64_MAX
            && shutdown_cancellable_artifact_id == seeded_shutdown_cancellable_artifact_id;
    for (size_t index = 0; matches && index < lookup_count; ++index) {
        uint64_t lookup_artifact_id = 0;
        matches = native_runtime_origin_host_artifact_id(jni_env, lookup_classes[index], &lookup_artifact_id)
                && lookup_artifact_id != UINT64_MAX
                && lookup_artifact_id == lookup_artifact_ids[index];
    }
    (*jni_env)->DeleteLocalRef(jni_env, caller_class);
    (*jni_env)->DeleteLocalRef(jni_env, terminal_formatter_class);
    (*jni_env)->DeleteLocalRef(jni_env, parameter_formatter_warmup_class);
    (*jni_env)->DeleteLocalRef(jni_env, shutdown_callback_cancellable_class);
    for (size_t index = 0; index < lookup_count; ++index) {
        (*jni_env)->DeleteLocalRef(jni_env, lookup_classes[index]);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    if (matches) log_line("RS_FABRIC_JVMTI_EARLY_LOG4J_LAMBDA_SEED_CONFIRMED_IN_RUNTIME_SNAPSHOT");
    return matches;
}

static jboolean JNICALL native_freeze_early_log4j_lambda_seed(
        JNIEnv *jni_env,
        jclass observer_class,
        jclass caller_class,
        jobjectArray lookup_classes,
        jlongArray lookup_artifact_ids,
        jlong caller_artifact_id,
        jclass terminal_formatter_class,
        jlong terminal_formatter_artifact_id,
        jclass parameter_formatter_warmup_class,
        jlong parameter_formatter_warmup_artifact_id,
            jclass shutdown_callback_cancellable_class,
            jlong shutdown_callback_cancellable_artifact_id,
        jclass minecraft_game_provider_class) {
    jthread current_thread_handle = NULL;
    jobject caller_module = NULL;
    jobject caller_loader = NULL;
    jobject formatter_module = NULL;
    jobject formatter_loader = NULL;
    jobject parameter_formatter_module = NULL;
    jobject parameter_formatter_loader = NULL;
    jobject shutdown_cancellable_module = NULL;
    jobject shutdown_cancellable_loader = NULL;
    jweak caller_weak = NULL;
    jweak formatter_weak = NULL;
    jweak parameter_formatter_weak = NULL;
    jweak shutdown_cancellable_weak = NULL;
    jweak lookup_weaks[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {0};
    jclass lookup_local[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {0};
    jobject lookup_modules[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {0};
    jlong lookup_artifact_values[EARLY_LOG4J_LOOKUP_HOST_LIMIT] = {0};
    size_t lookup_count = 0;
    int environment_lookup_index = -1;
    char *provider_signature = NULL;
    char *caller_signature = NULL;
    char *formatter_signature = NULL;
    char *parameter_formatter_signature = NULL;
    char *shutdown_cancellable_signature = NULL;
    jmethodID native_method = NULL;
    jmethodID java_hook = NULL;
    jmethodID setup_log_handler = NULL;
    jmethodID initialize = NULL;
    jvmtiFrameInfo frames[6];
    jint frame_count = 0;
    int authenticated = 0;
    int frozen = 0;

    if (observer_class == NULL || g_observer_class == NULL || caller_class == NULL
            || terminal_formatter_class == NULL || parameter_formatter_warmup_class == NULL
            || shutdown_callback_cancellable_class == NULL
            || lookup_classes == NULL || lookup_artifact_ids == NULL
            || minecraft_game_provider_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)
            || caller_artifact_id <= 0
            || terminal_formatter_artifact_id <= 0
            || terminal_formatter_artifact_id != caller_artifact_id
            || parameter_formatter_warmup_artifact_id <= 0
            || parameter_formatter_warmup_artifact_id != caller_artifact_id
            || shutdown_callback_cancellable_artifact_id <= 0
            || atomic_load(&g_runtime_policy_arming) != 0
            || atomic_load(&g_runtime_policy_armed) != 0
            || !ensure_class_loader_method(jni_env)) {
        goto rejected;
    }

    native_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_observer_class,
            "nativeFreezeEarlyLog4jLambdaSeed0",
            "(Ljava/lang/Class;[Ljava/lang/Class;[JJLjava/lang/Class;JLjava/lang/Class;JLjava/lang/Class;JLjava/lang/Class;)Z");
    java_hook = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_observer_class,
            "prepareRuntimeLog4jLambdaSeed",
            "(Ljava/lang/Object;)V");
    setup_log_handler = (*jni_env)->GetMethodID(
            jni_env,
            minecraft_game_provider_class,
            "setupLogHandler",
            "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V");
    initialize = (*jni_env)->GetMethodID(
            jni_env,
            minecraft_game_provider_class,
            "initialize",
            "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V");
    if ((*jni_env)->ExceptionCheck(jni_env)
            || native_method == NULL || java_hook == NULL || setup_log_handler == NULL || initialize == NULL
            || current_thread(jni_env, &current_thread_handle) != 1
            || !capture_stack_prefix(current_thread_handle, frames, 6, 4, &frame_count)
            || frame_count < 4) {
        goto rejected;
    }
    jsize java_lookup_count = (*jni_env)->GetArrayLength(jni_env, lookup_classes);
    jsize artifact_count = (*jni_env)->GetArrayLength(jni_env, lookup_artifact_ids);
    if ((*jni_env)->ExceptionCheck(jni_env)
            || java_lookup_count != EARLY_LOG4J_LOOKUP_HOST_LIMIT
            || artifact_count != java_lookup_count) goto rejected;
    (*jni_env)->GetLongArrayRegion(
            jni_env, lookup_artifact_ids, 0, java_lookup_count, lookup_artifact_values);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    for (jsize index = 0; index < java_lookup_count; ++index) {
        if (lookup_artifact_values[index] <= 0) goto rejected;
    }

    authenticated = method_frame_is_exact(jni_env, frames[0], native_method, g_observer_class)
            && method_frame_is_exact(jni_env, frames[1], java_hook, g_observer_class)
            && method_frame_is_exact(jni_env, frames[2], setup_log_handler, minecraft_game_provider_class)
            && method_frame_is_exact(jni_env, frames[3], initialize, minecraft_game_provider_class)
            && (*g_jvmti)->GetClassSignature(
                       g_jvmti, minecraft_game_provider_class, &provider_signature, NULL)
                    == JVMTI_ERROR_NONE
            && provider_signature != NULL
            && strcmp(provider_signature,
                    "Lnet/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider;") == 0
            && (*g_jvmti)->GetClassSignature(g_jvmti, caller_class, &caller_signature, NULL)
                    == JVMTI_ERROR_NONE
            && caller_signature != NULL
            && strcmp(caller_signature, "Lorg/apache/logging/log4j/util/ServiceLoaderUtil;") == 0;
    if (caller_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) caller_signature);
        caller_signature = NULL;
    }
    if (!authenticated) goto rejected;

    jboolean caller_hidden = (*jni_env)->CallBooleanMethod(jni_env, caller_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    caller_loader = (*jni_env)->CallObjectMethod(jni_env, caller_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    caller_module = (*jni_env)->CallObjectMethod(jni_env, caller_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    if ((*jni_env)->ExceptionCheck(jni_env) || caller_hidden != JNI_FALSE
            || caller_loader == NULL || caller_module == NULL) {
        goto rejected;
    }

    caller_weak = (*jni_env)->NewWeakGlobalRef(jni_env, caller_class);
    if (caller_weak == NULL || (*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    unsigned int lookup_signature_mask = 0;
    for (jsize index = 0; index < java_lookup_count; ++index) {
        lookup_local[index] = (jclass) (*jni_env)->GetObjectArrayElement(jni_env, lookup_classes, index);
        if (lookup_local[index] == NULL || (*jni_env)->ExceptionCheck(jni_env)) goto rejected;
        lookup_count++;
        jboolean lookup_hidden = (*jni_env)->CallBooleanMethod(jni_env, lookup_local[index], g_class_is_hidden_method);
        if ((*jni_env)->ExceptionCheck(jni_env) || lookup_hidden != JNI_FALSE) goto rejected;
        jobject lookup_loader = (*jni_env)->CallObjectMethod(jni_env, lookup_local[index], g_class_loader_method);
        if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
        lookup_modules[index] = (*jni_env)->CallObjectMethod(
                jni_env, lookup_local[index], g_class_get_module_method);
        if ((*jni_env)->ExceptionCheck(jni_env)
                || lookup_loader == NULL
                || lookup_modules[index] == NULL
                || !(*jni_env)->IsSameObject(jni_env, caller_loader, lookup_loader)
                || !(*jni_env)->IsSameObject(jni_env, caller_module, lookup_modules[index])) {
            if (lookup_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, lookup_loader);
            goto rejected;
        }
        (*jni_env)->DeleteLocalRef(jni_env, lookup_loader);
        char *lookup_signature = NULL;
        if ((*g_jvmti)->GetClassSignature(g_jvmti, lookup_local[index], &lookup_signature, NULL)
                != JVMTI_ERROR_NONE || lookup_signature == NULL) {
            goto rejected;
        }
        int signature_index = early_log4j_lookup_signature_index(lookup_signature);
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) lookup_signature);
        if (signature_index < 0 || (lookup_signature_mask & (1U << (unsigned int) signature_index)) != 0) {
            goto rejected;
        }
        lookup_signature_mask |= 1U << (unsigned int) signature_index;
        if (signature_index == EARLY_LOG4J_ENVIRONMENT_LOOKUP_SIGNATURE_INDEX) {
            environment_lookup_index = (int) index;
        }
        lookup_weaks[index] = (*jni_env)->NewWeakGlobalRef(jni_env, lookup_local[index]);
        if (lookup_weaks[index] == NULL || (*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    }
    if (lookup_signature_mask != ((1U << EARLY_LOG4J_LOOKUP_HOST_LIMIT) - 1U)
            || environment_lookup_index < 0) goto rejected;

    jboolean formatter_hidden = (*jni_env)->CallBooleanMethod(
            jni_env, terminal_formatter_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || formatter_hidden != JNI_FALSE) goto rejected;
    formatter_loader = (*jni_env)->CallObjectMethod(
            jni_env, terminal_formatter_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    formatter_module = (*jni_env)->CallObjectMethod(
            jni_env, terminal_formatter_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)
            || formatter_loader == NULL
            || formatter_module == NULL
            || !(*jni_env)->IsSameObject(jni_env, caller_loader, formatter_loader)
            || !(*jni_env)->IsSameObject(jni_env, caller_module, formatter_module)
            || lookup_artifact_values[environment_lookup_index] != terminal_formatter_artifact_id) {
        goto rejected;
    }
    if ((*g_jvmti)->GetClassSignature(
                g_jvmti, terminal_formatter_class, &formatter_signature, NULL)
                    != JVMTI_ERROR_NONE
            || formatter_signature == NULL
            || strcmp(formatter_signature,
                    "Lorg/apache/logging/log4j/message/ParameterizedNoReferenceMessageFactory;") != 0) {
        goto rejected;
    }
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) formatter_signature);
    formatter_signature = NULL;
    formatter_weak = (*jni_env)->NewWeakGlobalRef(jni_env, terminal_formatter_class);
    if (formatter_weak == NULL || (*jni_env)->ExceptionCheck(jni_env)) goto rejected;

    jboolean parameter_formatter_hidden = (*jni_env)->CallBooleanMethod(
            jni_env, parameter_formatter_warmup_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || parameter_formatter_hidden != JNI_FALSE) goto rejected;
    parameter_formatter_loader = (*jni_env)->CallObjectMethod(
            jni_env, parameter_formatter_warmup_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    parameter_formatter_module = (*jni_env)->CallObjectMethod(
            jni_env, parameter_formatter_warmup_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)
            || parameter_formatter_loader == NULL
            || parameter_formatter_module == NULL
            || !(*jni_env)->IsSameObject(jni_env, caller_loader, parameter_formatter_loader)
            || !(*jni_env)->IsSameObject(jni_env, caller_module, parameter_formatter_module)) {
        goto rejected;
    }
    if ((*g_jvmti)->GetClassSignature(
                g_jvmti, parameter_formatter_warmup_class, &parameter_formatter_signature, NULL)
                    != JVMTI_ERROR_NONE
            || parameter_formatter_signature == NULL
            || strcmp(parameter_formatter_signature,
                    "Lorg/apache/logging/log4j/message/ParameterFormatter;") != 0) {
        goto rejected;
    }
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) parameter_formatter_signature);
    parameter_formatter_signature = NULL;
    parameter_formatter_weak = (*jni_env)->NewWeakGlobalRef(jni_env, parameter_formatter_warmup_class);
    if (parameter_formatter_weak == NULL || (*jni_env)->ExceptionCheck(jni_env)) goto rejected;

    jboolean shutdown_cancellable_hidden = (*jni_env)->CallBooleanMethod(
            jni_env, shutdown_callback_cancellable_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || shutdown_cancellable_hidden != JNI_FALSE) goto rejected;
    shutdown_cancellable_loader = (*jni_env)->CallObjectMethod(
            jni_env, shutdown_callback_cancellable_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto rejected;
    shutdown_cancellable_module = (*jni_env)->CallObjectMethod(
            jni_env, shutdown_callback_cancellable_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)
            || shutdown_cancellable_loader == NULL
            || shutdown_cancellable_module == NULL
            || !(*jni_env)->IsSameObject(jni_env, caller_loader, shutdown_cancellable_loader)
            || !(*jni_env)->IsSameObject(jni_env, caller_module, shutdown_cancellable_module)) {
        goto rejected;
    }
    if ((*g_jvmti)->GetClassSignature(
                g_jvmti, shutdown_callback_cancellable_class, &shutdown_cancellable_signature, NULL)
                    != JVMTI_ERROR_NONE
            || shutdown_cancellable_signature == NULL
            || strcmp(shutdown_cancellable_signature,
                    "Lorg/apache/logging/log4j/core/util/DefaultShutdownCallbackRegistry$RegisteredCancellable;")
                    != 0) {
        goto rejected;
    }
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) shutdown_cancellable_signature);
    shutdown_cancellable_signature = NULL;
    shutdown_cancellable_weak = (*jni_env)->NewWeakGlobalRef(jni_env, shutdown_callback_cancellable_class);
    if (shutdown_cancellable_weak == NULL || (*jni_env)->ExceptionCheck(jni_env)) goto rejected;

    pthread_mutex_lock(&g_runtime_origin_snapshot_lock);
    int seed_empty = g_early_log4j_lambda_seed.caller_class == NULL
            && g_early_log4j_lambda_seed.terminal_formatter_class == NULL
            && g_early_log4j_lambda_seed.parameter_formatter_warmup_class == NULL
            && g_early_log4j_lambda_seed.shutdown_callback_cancellable_class == NULL
            && g_early_log4j_lambda_seed.lookup_count == 0
            && g_early_log4j_lambda_seed.caller_artifact_id == 0
            && g_early_log4j_lambda_seed.terminal_formatter_artifact_id == 0
            && g_early_log4j_lambda_seed.parameter_formatter_warmup_artifact_id == 0
            && g_early_log4j_lambda_seed.shutdown_callback_cancellable_artifact_id == 0;
    int snapshot_empty = g_runtime_origin_snapshot.count == 0
            && g_runtime_origin_snapshot.host_count == 0;
    if (seed_empty && snapshot_empty
            && atomic_load(&g_runtime_policy_arming) == 0
            && atomic_load(&g_runtime_policy_armed) == 0) {
        g_early_log4j_lambda_seed.caller_class = caller_weak;
        g_early_log4j_lambda_seed.terminal_formatter_class = formatter_weak;
        g_early_log4j_lambda_seed.parameter_formatter_warmup_class = parameter_formatter_weak;
        for (size_t index = 0; index < lookup_count; ++index) {
            g_early_log4j_lambda_seed.lookup_classes[index] = lookup_weaks[index];
            g_early_log4j_lambda_seed.lookup_artifact_ids[index] =
                    (uint64_t) lookup_artifact_values[index];
            lookup_weaks[index] = NULL;
        }
        g_early_log4j_lambda_seed.lookup_count = lookup_count;
        g_early_log4j_lambda_seed.caller_artifact_id = (uint64_t) caller_artifact_id;
        g_early_log4j_lambda_seed.terminal_formatter_artifact_id =
                (uint64_t) terminal_formatter_artifact_id;
        g_early_log4j_lambda_seed.parameter_formatter_warmup_artifact_id =
                (uint64_t) parameter_formatter_warmup_artifact_id;
        g_early_log4j_lambda_seed.shutdown_callback_cancellable_class = shutdown_cancellable_weak;
        g_early_log4j_lambda_seed.shutdown_callback_cancellable_artifact_id =
                (uint64_t) shutdown_callback_cancellable_artifact_id;
        g_early_log4j_lambda_seed.environment_lookup_index = environment_lookup_index;
        caller_weak = NULL;
        formatter_weak = NULL;
        parameter_formatter_weak = NULL;
        shutdown_cancellable_weak = NULL;
        frozen = 1;
    }
    pthread_mutex_unlock(&g_runtime_origin_snapshot_lock);

rejected:
    if (current_thread_handle != NULL) (*jni_env)->DeleteLocalRef(jni_env, current_thread_handle);
    if (caller_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller_module);
    if (caller_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller_loader);
    if (formatter_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, formatter_module);
    if (formatter_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, formatter_loader);
    if (parameter_formatter_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, parameter_formatter_module);
    if (parameter_formatter_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, parameter_formatter_loader);
    if (shutdown_cancellable_module != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, shutdown_cancellable_module);
    }
    if (shutdown_cancellable_loader != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, shutdown_cancellable_loader);
    }
    for (size_t index = 0; index < lookup_count; ++index) {
        if (lookup_local[index] != NULL) (*jni_env)->DeleteLocalRef(jni_env, lookup_local[index]);
        if (lookup_modules[index] != NULL) (*jni_env)->DeleteLocalRef(jni_env, lookup_modules[index]);
    }
    if (caller_weak != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, caller_weak);
    if (formatter_weak != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, formatter_weak);
    if (parameter_formatter_weak != NULL) {
        (*jni_env)->DeleteWeakGlobalRef(jni_env, parameter_formatter_weak);
    }
    if (shutdown_cancellable_weak != NULL) {
        (*jni_env)->DeleteWeakGlobalRef(jni_env, shutdown_cancellable_weak);
    }
    for (size_t index = 0; index < EARLY_LOG4J_LOOKUP_HOST_LIMIT; ++index) {
        if (lookup_weaks[index] != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, lookup_weaks[index]);
    }
    if (provider_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) provider_signature);
    if (caller_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) caller_signature);
    if (formatter_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) formatter_signature);
    if (parameter_formatter_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) parameter_formatter_signature);
    }
    if (shutdown_cancellable_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) shutdown_cancellable_signature);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) clear_exception(jni_env);
    if (!frozen) {
        throw_security_exception(
                jni_env,
                "early Log4j lambda seed failed exact Fabric callsite or per-class artifact verification");
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static jboolean JNICALL native_close_early_log4j_lambda_seed(JNIEnv *jni_env, jclass observer_class) {
    if (atomic_load(&g_runtime_policy_enabled) == 0
            || observer_class == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)) {
        throw_security_exception(jni_env, "Log4j seed closure was not issued by the pinned observer");
        return JNI_FALSE;
    }

    jmethodID native_method = (*jni_env)->GetStaticMethodID(
            jni_env, g_observer_class, "nativeCloseEarlyLog4jLambdaSeed0", "()Z");
    jmethodID java_hook = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_observer_class,
            "closeRuntimeLog4jLambdaSeed",
            "()V");
    jthread current = NULL;
    jvmtiFrameInfo frames[6];
    jint frame_count = 0;
    jclass provider_class = NULL;
    char *provider_signature = NULL;
    jmethodID setup_log_handler = NULL;
    jmethodID initialize = NULL;
    int authenticated = 0;
    if (native_method != NULL && java_hook != NULL
            && !(*jni_env)->ExceptionCheck(jni_env)
            && current_thread(jni_env, &current)
            && capture_stack_prefix(current, frames, 6, 4, &frame_count)
            && frame_count >= 4
            && method_frame_is_exact(jni_env, frames[0], native_method, g_observer_class)
            && method_frame_is_exact(jni_env, frames[1], java_hook, g_observer_class)
            && (*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frames[2].method, &provider_class)
                    == JVMTI_ERROR_NONE
            && provider_class != NULL
            && (*g_jvmti)->GetClassSignature(g_jvmti, provider_class, &provider_signature, NULL)
                    == JVMTI_ERROR_NONE
            && provider_signature != NULL
            && strcmp(provider_signature,
                    "Lnet/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider;") == 0) {
        setup_log_handler = (*jni_env)->GetMethodID(
                jni_env,
                provider_class,
                "setupLogHandler",
                "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V");
        initialize = (*jni_env)->GetMethodID(
                jni_env,
                provider_class,
                "initialize",
                "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V");
        authenticated = setup_log_handler != NULL && initialize != NULL
                && !(*jni_env)->ExceptionCheck(jni_env)
                && method_frame_is_exact(jni_env, frames[2], setup_log_handler, provider_class)
                && method_frame_is_exact(jni_env, frames[3], initialize, provider_class);
    }
    if (provider_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) provider_signature);
    }
    if (provider_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, provider_class);
    if (current != NULL) (*jni_env)->DeleteLocalRef(jni_env, current);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        authenticated = 0;
    }
    if (!authenticated) {
        throw_security_exception(jni_env, "Log4j seed closure did not follow exact Fabric logger setup");
        return JNI_FALSE;
    }
    int seed_was_open = atomic_load(&g_early_log4j_lambda_seed_closed) == 0;
    if (!close_and_drain_early_log4j_seed_admissions()) {
        throw_security_exception(jni_env, "native Log4j seed definitions did not drain after logger setup");
        return JNI_FALSE;
    }
    if (seed_was_open) {
        log_line("RS_FABRIC_JVMTI_EARLY_LOG4J_LAMBDA_SEED_CLOSED_AFTER_LOG_HANDLER");
    }
    return JNI_TRUE;
}

static jboolean JNICALL native_runtime_guard_active(JNIEnv *jni_env, jclass observer_class) {
    (void) jni_env;
    (void) observer_class;
    return atomic_load(&g_runtime_policy_armed) != 0 ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNICALL native_runtime_guard_configured(JNIEnv *jni_env, jclass observer_class) {
    (void) jni_env;
    (void) observer_class;
    return atomic_load(&g_runtime_policy_enabled) != 0 ? JNI_TRUE : JNI_FALSE;
}

static int property_equals(JNIEnv *jni_env, const char *name, const char *expected);
static int current_thread(JNIEnv *jni_env, jthread *thread);
static int capture_stack_prefix(
        jthread thread,
        jvmtiFrameInfo *frames,
        jint capacity,
        jint minimum_frames,
        jint *frame_count);
static int method_frame_is_exact(
        JNIEnv *jni_env, jvmtiFrameInfo frame, jmethodID expected_method, jclass expected_class);
static int method_frame_matches_class_and_loader(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        const char *expected_class_signature,
        const char *expected_method_name,
        const char *expected_method_signature,
        jobject expected_loader);
static void throw_security_exception(JNIEnv *jni_env, const char *message);
static jboolean JNICALL native_rebind_class_loader_for_probe(JNIEnv *jni_env, jclass observer_class);
static jboolean JNICALL native_rebind_probe_stub_called(JNIEnv *jni_env, jclass observer_class);
static jclass JNICALL native_probe_define_class_bypass(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject loader,
        jstring binary_name,
        jbyteArray class_bytes);

static void log_line(const char *message) {
    fprintf(stderr, "%s\n", message);
    fflush(stderr);
}

static int is_phase8_platform_jrt_fixture_name(JNIEnv *jni_env, jstring name) {
    static const char fixture_name[] = "com.sun.security.auth.module.NTSystem";
    if (name == NULL) {
        return 0;
    }
    const char *requested_name = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if (requested_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    jsize requested_length = (*jni_env)->GetStringUTFLength(jni_env, name);
    int matches = requested_length == (jsize) (sizeof(fixture_name) - 1U);
    for (jsize index = 0; matches && index < requested_length; ++index) {
        char actual = requested_name[index] == '/' ? '.' : requested_name[index];
        matches = actual == fixture_name[index];
    }
    (*jni_env)->ReleaseStringUTFChars(jni_env, name, requested_name);
    return matches && !(*jni_env)->ExceptionCheck(jni_env);
}

static void log_native_class_definition_rejection(JNIEnv *jni_env, jstring name) {
    int count = atomic_fetch_add(&g_class_definition_rejection_log_count, 1);
    if (count >= 64) {
        return;
    }
    const char *class_name = name == NULL ? NULL : (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        class_name = NULL;
    }
    fprintf(stderr, "RS_FABRIC_JVMTI_CLASS_DEFINITION_REJECTED class=%s\n",
            class_name == NULL ? "<unknown>" : class_name);
    fflush(stderr);
    if (class_name != NULL) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, name, class_name);
    }
}

static void clear_exception(JNIEnv *jni_env) {
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
    }
}

/*
 * Admission covers the complete native class-definition call, including JVM
 * transformer callbacks and the original defineClassN implementation. A
 * ClassDefiner authorization holds a second lease from ticket creation through
 * sink return or cancellation so disarm cannot pass the Java/native gap.
 *
 * Return 0 when the guard is not active, 1 for an acquired lease, and -1 when
 * terminal admission is closed. Reentrant definitions are part of an already
 * admitted operation and remain admissible while close drains that operation.
 */
static int begin_definition_admission(void) {
    if (atomic_load(&g_java_gate_enforced) == 0) {
        return 0;
    }
    return rs_fabric_definition_admission_enter(
            &g_definition_admission, &g_definition_admission_depth);
}

static void end_definition_admission(void) {
    if (rs_fabric_definition_admission_leave(
                &g_definition_admission, &g_definition_admission_depth)
            != 0) {
        log_line("RS_FABRIC_CLASS_DEFINITION_ADMISSION_LEASE_UNDERFLOW");
    }
}

static int begin_early_log4j_seed_admission(void) {
    if (atomic_load(&g_java_gate_enforced) == 0
            || atomic_load(&g_runtime_policy_enabled) == 0
            || atomic_load(&g_early_log4j_lambda_seed_closed) != 0) {
        return 0;
    }
    return rs_fabric_definition_admission_enter(
            &g_early_log4j_seed_admission, &g_early_log4j_seed_admission_depth);
}

static void end_early_log4j_seed_admission(void) {
    if (rs_fabric_definition_admission_leave(
                &g_early_log4j_seed_admission, &g_early_log4j_seed_admission_depth)
            != 0) {
        log_line("RS_FABRIC_EARLY_LOG4J_SEED_ADMISSION_LEASE_UNDERFLOW");
    }
}

/*
 * Close admission for every ClassDefiner request that began while the early
 * Log4j seed was open, then drain each operation from before its Java policy
 * callback through its native ticket sink/cancellation. The lease is broader
 * than the seed-dependent permits themselves: it also keeps unrelated Java
 * policy callbacks from outliving the temporary origin index. A drained lease
 * has finished its Java origin-index read before the setup boundary returns.
 */
static int close_and_drain_early_log4j_seed_admissions(void) {
    int was_open = atomic_exchange(&g_early_log4j_lambda_seed_closed, 1) == 0;
    size_t active = rs_fabric_definition_admission_active(&g_early_log4j_seed_admission);
    if (was_open || active != 0) {
        fprintf(stderr,
                "RS_FABRIC_EARLY_LOG4J_SEED_ADMISSION_DRAINING active=%zu\n",
                active);
        fflush(stderr);
    }
    int result = rs_fabric_definition_admission_close_and_drain(
            &g_early_log4j_seed_admission, &g_early_log4j_seed_admission_depth);
    if (result == 0) {
        if (atomic_exchange(&g_early_log4j_seed_admission_drained_reported, 1) == 0) {
            log_line("RS_FABRIC_EARLY_LOG4J_SEED_ADMISSION_CLOSED_AND_DRAINED");
        }
        return 1;
    }
    if (result == -1) {
        log_line("RS_FABRIC_EARLY_LOG4J_SEED_ADMISSION_CLOSE_REENTRANT");
    } else if (result == -3) {
        size_t remaining = rs_fabric_definition_admission_active(&g_early_log4j_seed_admission);
        fprintf(stderr,
                "RS_FABRIC_EARLY_LOG4J_SEED_ADMISSION_DRAIN_TIMED_OUT active=%zu; admission remains closed\n",
                remaining);
        fflush(stderr);
    } else {
        fprintf(stderr,
                "RS_FABRIC_EARLY_LOG4J_SEED_ADMISSION_DRAIN_FAILED result=%d; admission remains closed\n",
                result);
        fflush(stderr);
    }
    return 0;
}

static int ensure_class_loader_method(JNIEnv *jni_env) {
    if (g_class_loader_method != NULL && g_class_get_module_method != NULL) {
        return 1;
    }
    jclass class_class = (*jni_env)->FindClass(jni_env, "java/lang/Class");
    if (class_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    g_class_loader_method = (*jni_env)->GetMethodID(
            jni_env, class_class, "getClassLoader", "()Ljava/lang/ClassLoader;");
    g_class_get_module_method = (*jni_env)->GetMethodID(
            jni_env, class_class, "getModule", "()Ljava/lang/Module;");
    g_class_get_name_method = (*jni_env)->GetMethodID(jni_env, class_class, "getName", "()Ljava/lang/String;");
    g_class_is_hidden_method = (*jni_env)->GetMethodID(jni_env, class_class, "isHidden", "()Z");
    (*jni_env)->DeleteLocalRef(jni_env, class_class);
    if (g_class_loader_method == NULL || g_class_get_module_method == NULL
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return 1;
}

static int class_uses_bootstrap_loader(JNIEnv *jni_env, jclass clazz) {
    if (clazz == NULL || !ensure_class_loader_method(jni_env)) {
        return 0;
    }
    jobject loader = (*jni_env)->CallObjectMethod(jni_env, clazz, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    int is_bootstrap = loader == NULL;
    if (loader != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, loader);
    }
    return is_bootstrap;
}

static int class_uses_system_loader(JNIEnv *jni_env, jclass clazz) {
    if (clazz == NULL || !ensure_class_loader_method(jni_env)) {
        return 0;
    }
    jclass class_loader_class = (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader");
    if (class_loader_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    jmethodID get_system_loader = (*jni_env)->GetStaticMethodID(
            jni_env, class_loader_class, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    if (get_system_loader == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, class_loader_class);
        return 0;
    }
    jobject actual_loader = (*jni_env)->CallObjectMethod(jni_env, clazz, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, class_loader_class);
        return 0;
    }
    jobject system_loader = (*jni_env)->CallStaticObjectMethod(jni_env, class_loader_class, get_system_loader);
    int matches = !(*jni_env)->ExceptionCheck(jni_env) && actual_loader != NULL && system_loader != NULL
            && (*jni_env)->IsSameObject(jni_env, actual_loader, system_loader);
    if (actual_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, actual_loader);
    if (system_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, system_loader);
    (*jni_env)->DeleteLocalRef(jni_env, class_loader_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int cache_system_runtime_class(
        JNIEnv *jni_env, jclass prepared_class, jclass *global_slot, const char *description) {
    if (!class_uses_system_loader(jni_env, prepared_class)) {
        fprintf(stderr, "RS_FABRIC_JVMTI_GATE_CLASS_REJECTED non_system=%s\n", description);
        fflush(stderr);
        return 0;
    }
    if (*global_slot == NULL) {
        jclass global_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, prepared_class);
        if (global_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            return 0;
        }
        *global_slot = global_class;
    }
    return (*jni_env)->IsSameObject(jni_env, *global_slot, prepared_class);
}

static jclass cache_bootstrap_class(
        JNIEnv *jni_env, jclass prepared_class, jclass *global_slot, const char *description) {
    if (!class_uses_bootstrap_loader(jni_env, prepared_class)) {
        fprintf(stderr, "RS_FABRIC_JVMTI_GATE_CLASS_REJECTED non_bootstrap=%s\n", description);
        fflush(stderr);
        return NULL;
    }
    if (*global_slot == NULL) {
        jclass global_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, prepared_class);
        if (global_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            return NULL;
        }
        *global_slot = global_class;
    } else if (!(*jni_env)->IsSameObject(jni_env, *global_slot, prepared_class)) {
        return NULL;
    }
    return *global_slot;
}

static int method_frame_is_exact(
        JNIEnv *jni_env, jvmtiFrameInfo frame, jmethodID expected_method, jclass expected_class) {
    if (expected_method == NULL || expected_class == NULL || frame.method != expected_method) {
        return 0;
    }
    jclass declaring_class = NULL;
    if ((*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frame.method, &declaring_class)
                    != JVMTI_ERROR_NONE
            || declaring_class == NULL) {
        return 0;
    }
    int matches = (*jni_env)->IsSameObject(jni_env, declaring_class, expected_class);
    (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    return matches;
}

static int method_frame_matches_bootstrap_class(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        const char *expected_class_signature,
        const char *expected_method_name,
        const char *expected_method_signature) {
    char *method_name = NULL;
    char *method_signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    int matches = (*g_jvmti)->GetMethodName(
                          g_jvmti, frame.method, &method_name, &method_signature, NULL)
                            == JVMTI_ERROR_NONE
            && (*g_jvmti)->GetMethodDeclaringClass(
                       g_jvmti, frame.method, &declaring_class)
                    == JVMTI_ERROR_NONE
            && declaring_class != NULL
            && (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL)
                    == JVMTI_ERROR_NONE
            && method_name != NULL && strcmp(method_name, expected_method_name) == 0
            && method_signature != NULL && strcmp(method_signature, expected_method_signature) == 0
            && class_signature != NULL && strcmp(class_signature, expected_class_signature) == 0
            && class_uses_bootstrap_loader(jni_env, declaring_class);
    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
    if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int method_frame_matches_bootstrap_proxy_lambda(JNIEnv *jni_env, jvmtiFrameInfo frame) {
    char *method_name = NULL;
    char *method_signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    const char *lambda_class_prefix = "Ljava/lang/reflect/Proxy$$Lambda$";
    int matches = (*g_jvmti)->GetMethodName(
                          g_jvmti, frame.method, &method_name, &method_signature, NULL)
                            == JVMTI_ERROR_NONE
            && (*g_jvmti)->GetMethodDeclaringClass(
                       g_jvmti, frame.method, &declaring_class)
                    == JVMTI_ERROR_NONE
            && declaring_class != NULL
            && (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL)
                    == JVMTI_ERROR_NONE
            && method_name != NULL && strcmp(method_name, "apply") == 0
            && method_signature != NULL
                    && strcmp(method_signature, "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;") == 0
            && class_signature != NULL
            && strncmp(class_signature, lambda_class_prefix, strlen(lambda_class_prefix)) == 0
            && class_uses_bootstrap_loader(jni_env, declaring_class);
    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
    if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int method_frame_matches_jdk_proxy_cache_callback(JNIEnv *jni_env, jvmtiFrameInfo frame) {
    static const char *const callback_names[] = {
            "lambda$getProxyConstructor$0", "lambda$getProxyConstructor$1"};
    for (size_t index = 0; index < sizeof(callback_names) / sizeof(callback_names[0]); ++index) {
        if (method_frame_matches_bootstrap_class(
                    jni_env,
                    frame,
                    "Ljava/lang/reflect/Proxy;",
                    callback_names[index],
                    "(Ljava/lang/ClassLoader;Ljdk/internal/loader/AbstractClassLoaderValue$Sub;)"
                            "Ljava/lang/reflect/Constructor;")) {
            return 1;
        }
    }
    return 0;
}

static int resolve_or_match_frame(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        jmethodID *method_slot,
        jclass *class_slot,
        const char *expected_class_signature,
        const char *expected_method_name,
        const char *expected_method_signature,
        const char *description) {
    if (*method_slot != NULL && *class_slot != NULL) {
        return method_frame_is_exact(jni_env, frame, *method_slot, *class_slot);
    }

    char *method_name = NULL;
    char *method_signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    int matches = (*g_jvmti)->GetMethodName(
                          g_jvmti, frame.method, &method_name, &method_signature, NULL)
                            == JVMTI_ERROR_NONE
            && (*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frame.method, &declaring_class)
                    == JVMTI_ERROR_NONE
            && declaring_class != NULL
            && (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL)
                    == JVMTI_ERROR_NONE
            && method_name != NULL && strcmp(method_name, expected_method_name) == 0
            && method_signature != NULL && strcmp(method_signature, expected_method_signature) == 0
            && class_signature != NULL && strcmp(class_signature, expected_class_signature) == 0
            && class_uses_bootstrap_loader(jni_env, declaring_class);
    if (matches && *class_slot == NULL) {
        *class_slot = (jclass) (*jni_env)->NewGlobalRef(jni_env, declaring_class);
        matches = *class_slot != NULL && !(*jni_env)->ExceptionCheck(jni_env);
    }
    if (matches && *class_slot != NULL) {
        matches = (*jni_env)->IsSameObject(jni_env, *class_slot, declaring_class);
    }
    if (matches) {
        *method_slot = frame.method;
    } else {
        fprintf(stderr, "RS_FABRIC_JVMTI_FRAME_IDENTITY_RESOLUTION_FAILED method=%s\n", description);
        fflush(stderr);
    }

    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
    if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int capture_stack_prefix(
        jthread thread,
        jvmtiFrameInfo *frames,
        jint capacity,
        jint minimum_frames,
        jint *frame_count);

static int method_frame_matches_class_and_loader(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        const char *expected_class_signature,
        const char *expected_method_name,
        const char *expected_method_signature,
        jobject expected_loader) {
    char *method_name = NULL;
    char *method_signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    jobject declaring_loader = NULL;
    int matches = (*g_jvmti)->GetMethodName(
                          g_jvmti, frame.method, &method_name, &method_signature, NULL)
                            == JVMTI_ERROR_NONE
            && (*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frame.method, &declaring_class)
                    == JVMTI_ERROR_NONE
            && declaring_class != NULL
            && (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL)
                    == JVMTI_ERROR_NONE
            && method_name != NULL && strcmp(method_name, expected_method_name) == 0
            && method_signature != NULL && strcmp(method_signature, expected_method_signature) == 0
            && class_signature != NULL && strcmp(class_signature, expected_class_signature) == 0;
    if (matches) {
        declaring_loader = (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_loader_method);
        matches = !(*jni_env)->ExceptionCheck(jni_env)
                && (*jni_env)->IsSameObject(jni_env, declaring_loader, expected_loader);
    }
    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
    if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    if (declaring_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_loader);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int method_frame_matches_exact_mixinextras_lambda(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        const char *expected_class_prefix,
        const char *expected_nest_host_signature,
        const char *expected_method_name,
        const char *expected_method_signature,
        jobject expected_loader) {
    char *method_name = NULL;
    char *method_signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    jobject declaring_loader = NULL;
    int matches = (*g_jvmti)->GetMethodName(
                          g_jvmti, frame.method, &method_name, &method_signature, NULL)
                            == JVMTI_ERROR_NONE
            && (*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frame.method, &declaring_class)
                    == JVMTI_ERROR_NONE
            && declaring_class != NULL
            && (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL)
                    == JVMTI_ERROR_NONE
            && method_name != NULL && strcmp(method_name, expected_method_name) == 0
            && method_signature != NULL && strcmp(method_signature, expected_method_signature) == 0
            && class_signature != NULL
            && strncmp(class_signature, expected_class_prefix, strlen(expected_class_prefix)) == 0;
    if (matches) {
        declaring_loader = (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_loader_method);
        matches = !(*jni_env)->ExceptionCheck(jni_env)
                && (*jni_env)->IsSameObject(jni_env, declaring_loader, expected_loader);
    }
    if (matches && g_class_is_hidden_method != NULL) {
        jboolean hidden = (*jni_env)->CallBooleanMethod(jni_env, declaring_class, g_class_is_hidden_method);
        matches = !(*jni_env)->ExceptionCheck(jni_env) && hidden == JNI_TRUE;
    } else {
        matches = 0;
    }
    if (matches) {
        if (g_class_get_nest_host_method == NULL) {
            jclass class_class = (*jni_env)->FindClass(jni_env, "java/lang/Class");
            if (class_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
                g_class_get_nest_host_method = (*jni_env)->GetMethodID(
                        jni_env, class_class, "getNestHost", "()Ljava/lang/Class;");
            }
            if (class_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_class);
        }
        jclass nest_host = g_class_get_nest_host_method == NULL || (*jni_env)->ExceptionCheck(jni_env)
                ? NULL
                : (jclass) (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_get_nest_host_method);
        char *nest_host_signature = NULL;
        jobject nest_host_loader = NULL;
        matches = nest_host != NULL && !(*jni_env)->ExceptionCheck(jni_env)
                && (*g_jvmti)->GetClassSignature(g_jvmti, nest_host, &nest_host_signature, NULL)
                        == JVMTI_ERROR_NONE
                && nest_host_signature != NULL
                && strcmp(nest_host_signature, expected_nest_host_signature) == 0;
        if (matches) {
            nest_host_loader = (*jni_env)->CallObjectMethod(jni_env, nest_host, g_class_loader_method);
            matches = !(*jni_env)->ExceptionCheck(jni_env)
                    && (*jni_env)->IsSameObject(jni_env, nest_host_loader, expected_loader);
        }
        if (nest_host_signature != NULL) {
            (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) nest_host_signature);
        }
        if (nest_host_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, nest_host_loader);
        if (nest_host != NULL) (*jni_env)->DeleteLocalRef(jni_env, nest_host);
    }
    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
    if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    if (declaring_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_loader);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int exact_mixinextras_local_ref_definition_chain(
        JNIEnv *jni_env, jthread thread, jobject loader) {
    static const struct {
        const char *class_signature;
        const char *method_name;
        const char *method_signature;
        int frame_kind;
    } expected[] = {
            {MIXINEXTRAS_CLASS_DEFINER_CLASS_SIGNATURE, "defineClass",
                    "(ZLjava/lang/Object;)Ljava/lang/Class;", 1},
            {MIXINEXTRAS_CLASS_DEFINER_CLASS_SIGNATURE, "defineClass", "(Z)Ljava/lang/Class;", 1},
            {MIXINEXTRAS_LOOKUP_CLASS_SIGNATURE, "defineClass", "([B)Ljava/lang/Class;", 1},
            {MIXINEXTRAS_NATIVE_METHOD_ACCESSOR_CLASS_SIGNATURE, "invoke0",
                    "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", 1},
            {MIXINEXTRAS_NATIVE_METHOD_ACCESSOR_CLASS_SIGNATURE, "invoke",
                    "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", 1},
            {MIXINEXTRAS_DELEGATING_METHOD_ACCESSOR_CLASS_SIGNATURE, "invoke",
                    "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", 1},
            {MIXINEXTRAS_METHOD_CLASS_SIGNATURE, "invoke",
                    "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", 1},
            {MIXINEXTRAS_CLASS_GEN_UTILS_CLASS_SIGNATURE, "lambda$static$1",
                    "(Ljava/lang/reflect/Method;Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V", 0},
            {"Lcom/llamalad7/mixinextras/utils/ClassGenUtils$$Lambda$", "define",
                    "(Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V", 2},
            {MIXINEXTRAS_CLASS_GEN_UTILS_CLASS_SIGNATURE, "defineClass",
                    "(Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/invoke/MethodHandles$Lookup;)V", 0},
            {MIXINEXTRAS_LOCAL_REF_GENERATOR_CLASS_SIGNATURE, "getForType",
                    "(Lorg/objectweb/asm/Type;)Ljava/lang/String;", 0},
            {MIXINEXTRAS_LOCAL_SUGAR_APPLICATOR_CLASS_SIGNATURE, "initAndLoadLocalRef",
                    "(Lorg/spongepowered/asm/mixin/injection/struct/Target;Lorg/spongepowered/asm/mixin/injection/struct/InjectionNodes$InjectionNode;ILcom/llamalad7/mixinextras/injector/StackExtension;)V", 0},
            {MIXINEXTRAS_LOCAL_SUGAR_APPLICATOR_CLASS_SIGNATURE, "inject",
                    "(Lorg/spongepowered/asm/mixin/injection/struct/Target;Lorg/spongepowered/asm/mixin/injection/struct/InjectionNodes$InjectionNode;Lcom/llamalad7/mixinextras/injector/StackExtension;)V", 0},
            {MIXINEXTRAS_SUGAR_INJECTOR_CLASS_SIGNATURE, "transformHandlerCalls", "(Ljava/util/Map;)V", 0},
            {MIXINEXTRAS_SUGAR_WRAPPER_CLASS_SIGNATURE, "granularInject",
                    "(Lcom/llamalad7/mixinextras/wrapper/InjectorWrapperImpl$HandlerCallCallback;)V", 0},
            {MIXINEXTRAS_INJECTOR_WRAPPER_CLASS_SIGNATURE, "doInject", "()V", 0},
            {MIXINEXTRAS_WRAPPER_INJECTION_INFO_CLASS_SIGNATURE, "lateInject", "()V", 0},
            {"Lcom/llamalad7/mixinextras/injector/LateInjectionApplicatorExtension$$Lambda$", "run",
                    "()V", 2},
            {MIXINEXTRAS_LATE_APPLICATOR_CLASS_SIGNATURE, "postApply",
                    "(Lorg/spongepowered/asm/mixin/transformer/ext/ITargetClassContext;)V", 0},
    };
    if (thread == NULL || loader == NULL || !ensure_class_loader_method(jni_env)) {
        return 0;
    }
    jvmtiFrameInfo frames[64];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 64, 16, &frame_count)) {
        return 0;
    }
    jint cursor = -1;
    for (jint index = 0; index < frame_count; ++index) {
        if (method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[index],
                    expected[0].class_signature,
                    expected[0].method_name,
                    expected[0].method_signature)) {
            cursor = index;
            break;
        }
    }
    if (cursor < 0) {
        return 0;
    }
    for (size_t item = 0; item < sizeof(expected) / sizeof(expected[0]); ++item) {
        if ((size_t) cursor >= (size_t) frame_count) {
            return 0;
        }
        int matches = expected[item].frame_kind == 1
                ? method_frame_matches_bootstrap_class(
                        jni_env,
                        frames[cursor],
                        expected[item].class_signature,
                        expected[item].method_name,
                        expected[item].method_signature)
                : expected[item].frame_kind == 2
                        ? method_frame_matches_exact_mixinextras_lambda(
                                jni_env,
                                frames[cursor],
                                expected[item].class_signature,
                                strcmp(
                                                expected[item].class_signature,
                                                "Lcom/llamalad7/mixinextras/utils/ClassGenUtils$$Lambda$")
                                                == 0
                                        ? "Lcom/llamalad7/mixinextras/utils/ClassGenUtils;"
                                        : "Lcom/llamalad7/mixinextras/injector/LateInjectionApplicatorExtension;",
                                expected[item].method_name,
                                expected[item].method_signature,
                                loader)
                        : method_frame_matches_class_and_loader(
                        jni_env,
                        frames[cursor],
                        expected[item].class_signature,
                        expected[item].method_name,
                        expected[item].method_signature,
                        loader);
        if (!matches) {
            return 0;
        }
        ++cursor;
    }
    return 1;
}

static int mixinextras_local_ref_name_matches(JNIEnv *jni_env, jstring name) {
    static const char *const generated_names[] = {
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalBooleanRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalByteRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalCharRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalDoubleRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalFloatRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalIntRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalLongRefImpl",
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalShortRefImpl",
    };
    if (name == NULL) {
        return 0;
    }
    const char *candidate = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if (candidate == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    int matches = 0;
    for (size_t index = 0; index < sizeof(generated_names) / sizeof(generated_names[0]); ++index) {
        const char *expected = generated_names[index];
        size_t offset = 0;
        while (candidate[offset] != '\0' && expected[offset] != '\0') {
            char normalized = candidate[offset] == '.' ? '/' : candidate[offset];
            if (normalized != expected[offset]) break;
            ++offset;
        }
        if (candidate[offset] == '\0' && expected[offset] == '\0') {
            matches = 1;
            break;
        }
    }
    (*jni_env)->ReleaseStringUTFChars(jni_env, name, candidate);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int verify_mixinextras_local_ref_definition(
        JNIEnv *jni_env,
        jthread thread,
        jclass lookup_class,
        jobject loader,
        jstring name,
        jobject protection_domain,
        jbyteArray class_bytes,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    if (lookup_class == NULL || loader == NULL || class_bytes == NULL || name == NULL
            || g_class_get_name_method == NULL || g_class_loader_method == NULL || g_class_is_hidden_method == NULL
            || !mixinextras_local_ref_name_matches(jni_env, name)) {
        return 0;
    }
    char *class_signature = NULL;
    int exact_host = (*g_jvmti)->GetClassSignature(g_jvmti, lookup_class, &class_signature, NULL)
                    == JVMTI_ERROR_NONE
            && class_signature != NULL
            && strcmp(class_signature,
                    "Lcom/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy;") == 0;
    if (class_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    }
    if (!exact_host) {
        return 0;
    }
    jobject actual_loader = (*jni_env)->CallObjectMethod(jni_env, lookup_class, g_class_loader_method);
    jstring actual_host_name = NULL;
    jboolean host_hidden = JNI_TRUE;
    jclass class_class = NULL;
    jobject actual_protection_domain = NULL;
    jboolean exact_lookup = JNI_FALSE;
    jmethodID get_protection_domain = NULL;
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        goto release_local_references;
    }
    class_class = (*jni_env)->FindClass(jni_env, "java/lang/Class");
    if (class_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        goto release_local_references;
    }
    actual_host_name = (jstring) (*jni_env)->CallObjectMethod(jni_env, lookup_class, g_class_get_name_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        goto release_local_references;
    }
    host_hidden = (*jni_env)->CallBooleanMethod(jni_env, lookup_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        goto release_local_references;
    }
    get_protection_domain = (*jni_env)->GetMethodID(
            jni_env,
            class_class,
            "getProtectionDomain",
            "()Ljava/security/ProtectionDomain;");
    if (get_protection_domain == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        goto release_local_references;
    }
    actual_protection_domain = (*jni_env)->CallObjectMethod(jni_env, lookup_class, get_protection_domain);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        goto release_local_references;
    }
    exact_lookup = actual_host_name != NULL
            && (*jni_env)->IsSameObject(jni_env, actual_loader, loader)
            && (*jni_env)->IsSameObject(jni_env, actual_protection_domain, protection_domain)
            && host_hidden == JNI_FALSE;
    if (actual_host_name != NULL) {
        const char *host_name = (*jni_env)->GetStringUTFChars(jni_env, actual_host_name, NULL);
        exact_lookup = exact_lookup && host_name != NULL && !(*jni_env)->ExceptionCheck(jni_env)
                && strcmp(host_name, "com.llamalad7.mixinextras.sugar.impl.ref.generated.GeneratedImplDummy") == 0;
        if (host_name != NULL) {
            (*jni_env)->ReleaseStringUTFChars(jni_env, actual_host_name, host_name);
        }
    } else {
        exact_lookup = 0;
    }
release_local_references:
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        exact_lookup = JNI_FALSE;
    }
    if (actual_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, actual_loader);
    if (actual_host_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, actual_host_name);
    if (actual_protection_domain != NULL) (*jni_env)->DeleteLocalRef(jni_env, actual_protection_domain);
    if (class_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_class);
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    return exact_lookup && !(*jni_env)->ExceptionCheck(jni_env)
            && byte_count >= 128 && byte_count <= 8192
            && initialize == JNI_FALSE && flags == 4 && class_data == NULL
            && exact_mixinextras_local_ref_definition_chain(jni_env, thread, loader)
            && !(*jni_env)->ExceptionCheck(jni_env);
}

static jboolean JNICALL native_mixinextras_local_ref_definition_matches(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject loader,
        jstring internal_name,
        jbyteArray classfile_buffer,
        jboolean java_shape_valid) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0 || g_jvmti == NULL || loader == NULL
            || internal_name == NULL || classfile_buffer == NULL || java_shape_valid != JNI_TRUE
            || !mixinextras_local_ref_name_matches(jni_env, internal_name)) {
        return JNI_FALSE;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, classfile_buffer);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count < 128 || byte_count > 8192) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    jthread thread = NULL;
    int matches = current_thread(jni_env, &thread)
            && exact_mixinextras_local_ref_definition_chain(jni_env, thread, loader)
            && !(*jni_env)->ExceptionCheck(jni_env);
    if (thread != NULL) (*jni_env)->DeleteLocalRef(jni_env, thread);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    return matches ? JNI_TRUE : JNI_FALSE;
}

static int capture_stack_prefix(
        jthread thread,
        jvmtiFrameInfo *frames,
        jint capacity,
        jint minimum_frames,
        jint *frame_count) {
    *frame_count = 0;
    jvmtiError error = (*g_jvmti)->GetStackTrace(
            g_jvmti, thread, 0, capacity, frames, frame_count);
    return error == JVMTI_ERROR_NONE && *frame_count >= minimum_frames && *frame_count <= capacity;
}

static int untrusted_mixin_method_matches_frame(JNIEnv *jni_env, jvmtiFrameInfo frame) {
    if (jni_env == NULL || g_jvmti == NULL || frame.method == NULL) return -1;
    jclass declaring_class = NULL;
    char *class_signature = NULL;
    char *method_name = NULL;
    char *descriptor = NULL;
    // Unknown frame metadata is not evidence that the frame is trusted. Callers
    // treat every nonzero result as a reason to reject the operation.
    int matches = -1;
    if ((*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frame.method, &declaring_class) != JVMTI_ERROR_NONE
            || declaring_class == NULL
            || (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL)
                    != JVMTI_ERROR_NONE
            || class_signature == NULL
            || class_signature[0] != 'L') {
        goto cleanup;
    }
    jvmtiError method_error = (*g_jvmti)->GetMethodName(
            g_jvmti, frame.method, &method_name, &descriptor, NULL);
    if (method_error != JVMTI_ERROR_NONE || method_name == NULL || descriptor == NULL) goto cleanup;
    size_t signature_length = strlen(class_signature);
    if (signature_length < 3 || class_signature[signature_length - 1] != ';') goto cleanup;
    const char *internal_class_name = class_signature + 1;
    size_t internal_class_name_length = signature_length - 2;
    matches = 0;
    pthread_mutex_lock(&g_untrusted_mixin_methods_lock);
    for (size_t index = 0; index < g_untrusted_mixin_method_count; ++index) {
        const RsFabricUntrustedMixinMethod *entry = &g_untrusted_mixin_methods[index];
        if (strlen(entry->class_name) == internal_class_name_length
                && memcmp(entry->class_name, internal_class_name, internal_class_name_length) == 0
                && strcmp(entry->method_name, method_name) == 0
                && strcmp(entry->descriptor, descriptor) == 0) {
            matches = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_untrusted_mixin_methods_lock);

cleanup:
    if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (descriptor != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) descriptor);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return -1;
    }
    return matches;
}

static int current_stack_contains_untrusted_mixin(JNIEnv *jni_env, jint *matched_frame_index) {
    if (matched_frame_index != NULL) *matched_frame_index = -1;
    if (jni_env == NULL || g_jvmti == NULL) return -1;
    jthread current = NULL;
    if (!current_thread(jni_env, &current)) return -1;

    // Scan the complete current Java stack. A fixed prefix can omit a Mod
    // Mixin frame below attacker-controlled recursion. Keep allocation bounded
    // and fail closed when the VM reports an unreasonable depth.
    enum { MAX_SECURITY_STACK_FRAMES = 65536 };
    jint reported_frame_count = 0;
    jvmtiError count_error = (*g_jvmti)->GetFrameCount(g_jvmti, current, &reported_frame_count);
    if (count_error != JVMTI_ERROR_NONE || reported_frame_count < 2
            || reported_frame_count > MAX_SECURITY_STACK_FRAMES
            || (size_t) reported_frame_count > SIZE_MAX / sizeof(jvmtiFrameInfo)) {
        (*jni_env)->DeleteLocalRef(jni_env, current);
        return -1;
    }
    jvmtiFrameInfo *frames = calloc((size_t) reported_frame_count, sizeof(*frames));
    if (frames == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, current);
        return -1;
    }
    jint frame_count = 0;
    jvmtiError stack_error = (*g_jvmti)->GetStackTrace(
            g_jvmti, current, 0, reported_frame_count, frames, &frame_count);
    jint confirmed_frame_count = 0;
    jvmtiError confirm_error = (*g_jvmti)->GetFrameCount(g_jvmti, current, &confirmed_frame_count);
    (*jni_env)->DeleteLocalRef(jni_env, current);
    if (stack_error != JVMTI_ERROR_NONE || confirm_error != JVMTI_ERROR_NONE
            || frame_count != reported_frame_count || confirmed_frame_count != reported_frame_count) {
        free(frames);
        return -1;
    }
    int result = 0;
    for (jint index = 0; index < frame_count; ++index) {
        int frame_result = untrusted_mixin_method_matches_frame(jni_env, frames[index]);
        if (frame_result != 0) {
            result = frame_result > 0 ? 1 : -1;
            if (frame_result > 0 && matched_frame_index != NULL) {
                *matched_frame_index = index;
            }
            break;
        }
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            result = -1;
            break;
        }
    }
    free(frames);
    return result;
}

static void log_untrusted_mixin_registration_stack(JNIEnv *jni_env, const jvmtiFrameInfo *frames, jint count) {
    for (jint index = 0; frames != NULL && index < count; ++index) {
        jclass declaring_class = NULL;
        char *class_signature = NULL;
        char *method_name = NULL;
        char *descriptor = NULL;
        if ((*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frames[index].method, &declaring_class)
                        == JVMTI_ERROR_NONE
                && declaring_class != NULL) {
            (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL);
            (*g_jvmti)->GetMethodName(g_jvmti, frames[index].method, &method_name, &descriptor, NULL);
        }
        fprintf(stderr,
                "RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_REGISTRATION_FRAME index=%d class=%s method=%s descriptor=%s\n",
                index,
                class_signature == NULL ? "<unavailable>" : class_signature,
                method_name == NULL ? "<unavailable>" : method_name,
                descriptor == NULL ? "<unavailable>" : descriptor);
        if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
        if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
        if (descriptor != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) descriptor);
        if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
        if ((*jni_env)->ExceptionCheck(jni_env)) clear_exception(jni_env);
    }
}

static int native_register_untrusted_mixin_methods_authenticated(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject transformer,
        jobjectArray target_class_names,
        jobjectArray method_names,
        jobjectArray descriptors) {
    if (observer_class == NULL || g_observer_class == NULL || transformer == NULL
            || target_class_names == NULL || method_names == NULL || descriptors == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)
            || g_runtime_transformer == NULL
            || !(*jni_env)->IsSameObject(jni_env, transformer, g_runtime_transformer)) {
        return 0;
    }
    jsize count = (*jni_env)->GetArrayLength(jni_env, target_class_names);
    if ((*jni_env)->ExceptionCheck(jni_env) || count <= 0
            || count > RS_FABRIC_UNTRUSTED_MIXIN_METHOD_LIMIT
            || (*jni_env)->GetArrayLength(jni_env, method_names) != count
            || (*jni_env)->GetArrayLength(jni_env, descriptors) != count) {
        clear_exception(jni_env);
        return 0;
    }

    jmethodID native_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_observer_class,
            "nativeRegisterUntrustedMixinMethods0",
            "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;"
                    "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)Z");
    jmethodID java_wrapper = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_observer_class,
            "registerUntrustedMixinMethods",
            "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;"
                    "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)Z");
    jclass transformer_class = (*jni_env)->GetObjectClass(jni_env, transformer);
    jmethodID transformer_registration_helper = transformer_class == NULL ? NULL : (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "registerUntrustedMixinMethods",
            "(Ljava/util/List;)Z");
    jmethodID transform_under_read = transformer_class == NULL ? NULL : (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "transformUnderLifecycleRead",
            "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                    "Ljava/security/ProtectionDomain;[B)[B");
    jmethodID transform = transformer_class == NULL ? NULL : (*jni_env)->GetMethodID(
            jni_env,
            transformer_class,
            "transform",
            "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                    "Ljava/security/ProtectionDomain;[B)[B");
    jthread current = NULL;
    jvmtiFrameInfo frames[8];
    jint frame_count = 0;
    int captured = native_method != NULL && java_wrapper != NULL
            && transformer_registration_helper != NULL
            && transform_under_read != NULL && transform != NULL
            && !(*jni_env)->ExceptionCheck(jni_env)
            && current_thread(jni_env, &current)
            && capture_stack_prefix(current, frames, 8, 5, &frame_count);
    int frame0_matches = captured && method_frame_is_exact(jni_env, frames[0], native_method, g_observer_class);
    int frame1_matches = captured && method_frame_is_exact(jni_env, frames[1], java_wrapper, g_observer_class);
    int frame2_matches = captured
            && method_frame_is_exact(jni_env, frames[2], transformer_registration_helper, transformer_class);
    int frame3_matches = captured
            && method_frame_is_exact(jni_env, frames[3], transform_under_read, transformer_class);
    int frame4_matches = captured && method_frame_is_exact(jni_env, frames[4], transform, transformer_class);
    int authenticated = frame0_matches && frame1_matches && frame2_matches && frame3_matches && frame4_matches;
    if (current != NULL) (*jni_env)->DeleteLocalRef(jni_env, current);
    if (transformer_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, transformer_class);
    if (!authenticated || (*jni_env)->ExceptionCheck(jni_env)) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_REGISTRATION_AUTH_REJECTED captured=%d frame0=%d frame1=%d frame2=%d frame3=%d frame4=%d count=%d\n",
                captured,
                frame0_matches,
                frame1_matches,
                frame2_matches,
                frame3_matches,
                frame4_matches,
                frame_count);
        fflush(stderr);
        log_untrusted_mixin_registration_stack(jni_env, frames, frame_count);
        clear_exception(jni_env);
        return 0;
    }

    pthread_mutex_lock(&g_untrusted_mixin_methods_lock);
    size_t previous_count = g_untrusted_mixin_method_count;
    int valid = 1;
    for (jsize index = 0; valid && index < count; ++index) {
        jstring target_class = (jstring) (*jni_env)->GetObjectArrayElement(jni_env, target_class_names, index);
        jstring method_name = (jstring) (*jni_env)->GetObjectArrayElement(jni_env, method_names, index);
        jstring descriptor = (jstring) (*jni_env)->GetObjectArrayElement(jni_env, descriptors, index);
        if ((*jni_env)->ExceptionCheck(jni_env) || target_class == NULL || method_name == NULL || descriptor == NULL) {
            clear_exception(jni_env);
            valid = 0;
        }
        const char *target_utf = valid ? (*jni_env)->GetStringUTFChars(jni_env, target_class, NULL) : NULL;
        const char *method_utf = valid ? (*jni_env)->GetStringUTFChars(jni_env, method_name, NULL) : NULL;
        const char *descriptor_utf = valid ? (*jni_env)->GetStringUTFChars(jni_env, descriptor, NULL) : NULL;
        if (valid && (target_utf == NULL || method_utf == NULL || descriptor_utf == NULL
                || (*jni_env)->ExceptionCheck(jni_env))) {
            clear_exception(jni_env);
            valid = 0;
        }
        size_t target_length = target_utf == NULL ? 0 : strlen(target_utf);
        size_t method_length = method_utf == NULL ? 0 : strlen(method_utf);
        size_t descriptor_length = descriptor_utf == NULL ? 0 : strlen(descriptor_utf);
        if (valid && (target_length == 0 || target_length > 1024 || method_length == 0 || method_length > 1024
                || descriptor_length == 0 || descriptor_length > 4096)) {
            valid = 0;
        }
        char *target_copy = valid ? strdup(target_utf) : NULL;
        char *method_copy = valid ? strdup(method_utf) : NULL;
        char *descriptor_copy = valid ? strdup(descriptor_utf) : NULL;
        if (valid && (target_copy == NULL || method_copy == NULL || descriptor_copy == NULL)) valid = 0;
        if (target_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, target_class, target_utf);
        if (method_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, method_name, method_utf);
        if (descriptor_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, descriptor, descriptor_utf);
        if (target_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, target_class);
        if (method_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, method_name);
        if (descriptor != NULL) (*jni_env)->DeleteLocalRef(jni_env, descriptor);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            valid = 0;
        }
        if (!valid) {
            free(target_copy);
            free(method_copy);
            free(descriptor_copy);
            break;
        }
        int duplicate = 0;
        for (size_t existing = 0; existing < g_untrusted_mixin_method_count; ++existing) {
            RsFabricUntrustedMixinMethod *entry = &g_untrusted_mixin_methods[existing];
            if (strcmp(entry->class_name, target_copy) == 0
                    && strcmp(entry->method_name, method_copy) == 0
                    && strcmp(entry->descriptor, descriptor_copy) == 0) {
                duplicate = 1;
                break;
            }
        }
        if (duplicate) {
            free(target_copy);
            free(method_copy);
            free(descriptor_copy);
            continue;
        }
        if (g_untrusted_mixin_method_count >= RS_FABRIC_UNTRUSTED_MIXIN_METHOD_LIMIT) {
            free(target_copy);
            free(method_copy);
            free(descriptor_copy);
            valid = 0;
            break;
        }
        if (g_untrusted_mixin_method_count == g_untrusted_mixin_method_capacity) {
            size_t new_capacity = g_untrusted_mixin_method_capacity == 0
                    ? 64
                    : g_untrusted_mixin_method_capacity * 2;
            if (new_capacity > RS_FABRIC_UNTRUSTED_MIXIN_METHOD_LIMIT) {
                new_capacity = RS_FABRIC_UNTRUSTED_MIXIN_METHOD_LIMIT;
            }
            RsFabricUntrustedMixinMethod *new_entries = (RsFabricUntrustedMixinMethod *) realloc(
                    g_untrusted_mixin_methods, new_capacity * sizeof(RsFabricUntrustedMixinMethod));
            if (new_entries == NULL) {
                free(target_copy);
                free(method_copy);
                free(descriptor_copy);
                valid = 0;
                break;
            }
            g_untrusted_mixin_methods = new_entries;
            g_untrusted_mixin_method_capacity = new_capacity;
        }
        g_untrusted_mixin_methods[g_untrusted_mixin_method_count++] = (RsFabricUntrustedMixinMethod) {
            .class_name = target_copy,
            .method_name = method_copy,
            .descriptor = descriptor_copy};
        fprintf(stderr,
                "RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_METHOD_REGISTERED target=%s method=%s descriptor=%s total=%zu\n",
                target_copy,
                method_copy,
                descriptor_copy,
                g_untrusted_mixin_method_count);
        fflush(stderr);
    }
    size_t registered_count = g_untrusted_mixin_method_count;
    pthread_mutex_unlock(&g_untrusted_mixin_methods_lock);
    if (!valid) {
        log_line("RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_PROVENANCE_REGISTRATION_FAILED");
    } else if (registered_count > previous_count) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_PROVENANCE_REGISTERED added=%zu total=%zu\n",
                registered_count - previous_count, registered_count);
        fflush(stderr);
    }
    return valid;
}

static jboolean JNICALL native_register_untrusted_mixin_methods(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject transformer,
        jobjectArray target_class_names,
        jobjectArray method_names,
        jobjectArray descriptors) {
    return native_register_untrusted_mixin_methods_authenticated(
                    jni_env, observer_class, transformer, target_class_names, method_names, descriptors)
            ? JNI_TRUE
            : JNI_FALSE;
}

static jboolean JNICALL native_current_stack_contains_untrusted_mixin(JNIEnv *jni_env, jclass observer_class) {
    if (observer_class == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)) {
        return JNI_TRUE;
    }
    jint matched_frame_index = -1;
    int result = current_stack_contains_untrusted_mixin(jni_env, &matched_frame_index);
    if (result > 0 && matched_frame_index >= 128) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_DEEP_UNTRUSTED_MIXIN_CLASS_DEFINITION_REJECTED frame_index=%d\n",
                matched_frame_index);
        fflush(stderr);
    }
    return result == 0 ? JNI_FALSE : JNI_TRUE;
}

static int is_jdk_proxy_internal_name(const char *name, char separator) {
    static const char generated[] = "$Proxy";
    if (name == NULL) {
        return 0;
    }

    const char *class_name = strrchr(name, separator);
    if (class_name == NULL || class_name == name || class_name[1] == '\0') {
        return 0;
    }

    const char *package_start = name;
    for (const char *cursor = name; cursor <= class_name; ++cursor) {
        if (cursor != class_name && *cursor != separator) {
            if (*cursor == ';' || *cursor == '[' || *cursor == (separator == '.' ? '/' : '.')) {
                return 0;
            }
            continue;
        }
        if (cursor == package_start) {
            return 0;
        }
        package_start = cursor + 1;
    }

    const char *cursor = class_name + 1;
    if (strncmp(cursor, generated, sizeof(generated) - 1) != 0) {
        return 0;
    }
    cursor += sizeof(generated) - 1;
    const char *class_start = cursor;
    while (*cursor >= '0' && *cursor <= '9') {
        ++cursor;
    }
    return cursor != class_start && *cursor == '\0';
}

static int is_jdk_bound_method_handle_species_name(const char *name, char separator) {
    const char *prefix = separator == '.'
            ? "java.lang.invoke.BoundMethodHandle$Species_"
            : "java/lang/invoke/BoundMethodHandle$Species_";
    size_t prefix_length = strlen(prefix);
    if (name == NULL || strncmp(name, prefix, prefix_length) != 0) {
        return 0;
    }
    const char *key = name + prefix_length;
    size_t key_length = strlen(key);
    if (key_length < 2 || key_length > 255 || key[0] != 'L') {
        return 0;
    }
    for (size_t index = 0; index < key_length; ++index) {
        if (key[index] != 'L' && key[index] != 'I' && key[index] != 'J'
                && key[index] != 'F' && key[index] != 'D') {
            return 0;
        }
    }
    return 1;
}

static int is_jdk_reflection_accessor_name(const char *name, char separator) {
    const char *prefixes[] = {
            "jdk/internal/reflect/GeneratedConstructorAccessor",
            "jdk/internal/reflect/GeneratedMethodAccessor",
            "jdk/internal/reflect/GeneratedSerializationConstructorAccessor"};
    const size_t prefix_count = sizeof(prefixes) / sizeof(prefixes[0]);
    if (name == NULL) {
        return 0;
    }
    char normalized[320];
    size_t length = strlen(name);
    if (length == 0 || length >= sizeof(normalized)) {
        return 0;
    }
    for (size_t index = 0; index < length; ++index) {
        normalized[index] = name[index] == separator ? '/' : name[index];
    }
    normalized[length] = '\0';
    for (size_t prefix_index = 0; prefix_index < prefix_count; ++prefix_index) {
        size_t prefix_length = strlen(prefixes[prefix_index]);
        if (strncmp(normalized, prefixes[prefix_index], prefix_length) != 0
                || normalized[prefix_length] < '1' || normalized[prefix_length] > '9') {
            continue;
        }
        const char *digits = normalized + prefix_length;
        while (*digits >= '0' && *digits <= '9') {
            ++digits;
        }
        if (*digits == '\0') {
            return 1;
        }
    }
    return 0;
}

static int jstring_equals_utf8(JNIEnv *jni_env, jstring value, const char *expected) {
    if (value == NULL || expected == NULL) {
        return 0;
    }
    const char *actual = (*jni_env)->GetStringUTFChars(jni_env, value, NULL);
    if (actual == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    int matches = strcmp(actual, expected) == 0;
    (*jni_env)->ReleaseStringUTFChars(jni_env, value, actual);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int exact_jdk_bound_method_handle_species_definition_chain(JNIEnv *jni_env, jthread thread) {
    jvmtiFrameInfo frames[6];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 6, 6, &frame_count)) {
        return 0;
    }
    return frame_count == 6
            && method_frame_is_exact(jni_env, frames[0], g_native_define_class1_method, g_class_loader_class)
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[1],
                    SYSTEM_JLA_IMPLEMENTATION_SIGNATURE,
                    "defineClass",
                    SYSTEM_PROXY_DEFINE_CLASS_METHOD_SIGNATURE)
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[2],
                    "Ljava/lang/invoke/ClassSpecializer$Factory;",
                    "generateConcreteSpeciesCode",
                    "(Ljava/lang/String;Ljava/lang/invoke/ClassSpecializer$SpeciesData;)Ljava/lang/Class;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[3],
                    "Ljava/lang/invoke/ClassSpecializer$Factory;",
                    "loadSpecies",
                    "(Ljava/lang/invoke/ClassSpecializer$SpeciesData;)Ljava/lang/invoke/ClassSpecializer$SpeciesData;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[4],
                    "Ljava/lang/invoke/ClassSpecializer;",
                    "findSpecies",
                    "(Ljava/lang/Object;)Ljava/lang/invoke/ClassSpecializer$SpeciesData;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[5],
                    "Ljava/lang/invoke/BoundMethodHandle$SpeciesData;",
                    "extendWith",
                    "(B)Ljava/lang/invoke/BoundMethodHandle$SpeciesData;");
}

static int method_frame_is_jdk_reflection_accessor_entrypoint(JNIEnv *jni_env, jvmtiFrameInfo frame) {
    return method_frame_matches_bootstrap_class(
                    jni_env,
                    frame,
                    "Ljdk/internal/reflect/MethodAccessorGenerator;",
                    "generateConstructor",
                    "(Ljava/lang/Class;[Ljava/lang/Class;[Ljava/lang/Class;I)Ljdk/internal/reflect/ConstructorAccessor;")
            || method_frame_matches_bootstrap_class(
                    jni_env,
                    frame,
                    "Ljdk/internal/reflect/MethodAccessorGenerator;",
                    "generateMethod",
                    "(Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/Class;Ljava/lang/Class;[Ljava/lang/Class;I)Ljdk/internal/reflect/MethodAccessor;")
            || method_frame_matches_bootstrap_class(
                    jni_env,
                    frame,
                    "Ljdk/internal/reflect/MethodAccessorGenerator;",
                    "generateSerializationConstructor",
                    "(Ljava/lang/Class;[Ljava/lang/Class;[Ljava/lang/Class;ILjava/lang/Class;)"
                            "Ljdk/internal/reflect/SerializationConstructorAccessorImpl;");
}

static int jdk_reflection_accessor_generator_frames_match(
        JNIEnv *jni_env, const jvmtiFrameInfo *frames, jint offset) {
    return method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset],
                    SYSTEM_JLA_IMPLEMENTATION_SIGNATURE,
                    "defineClass",
                    SYSTEM_PROXY_DEFINE_CLASS_METHOD_SIGNATURE)
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset + 1],
                    "Ljdk/internal/reflect/ClassDefiner;",
                    "defineClass",
                    "(Ljava/lang/String;[BIILjava/lang/ClassLoader;)Ljava/lang/Class;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset + 2],
                    "Ljdk/internal/reflect/MethodAccessorGenerator$1;",
                    "run",
                    "()Ljdk/internal/reflect/MagicAccessorImpl;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset + 3],
                    "Ljdk/internal/reflect/MethodAccessorGenerator$1;",
                    "run",
                    "()Ljava/lang/Object;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset + 4],
                    "Ljava/security/AccessController;",
                    "executePrivileged",
                    ACCESS_CONTROLLER_EXECUTE_PRIVILEGED_METHOD_SIGNATURE)
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset + 5],
                    "Ljava/security/AccessController;",
                    "doPrivileged",
                    ACCESS_CONTROLLER_DO_PRIVILEGED_METHOD_SIGNATURE)
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[offset + 6],
                    "Ljdk/internal/reflect/MethodAccessorGenerator;",
                    "generate",
                    "(Ljava/lang/Class;Ljava/lang/String;[Ljava/lang/Class;Ljava/lang/Class;[Ljava/lang/Class;IZZ"
                            "Ljava/lang/Class;)Ljdk/internal/reflect/MagicAccessorImpl;")
            && method_frame_is_jdk_reflection_accessor_entrypoint(jni_env, frames[offset + 7]);
}

static int exact_jdk_reflection_accessor_definition_chain(JNIEnv *jni_env, jthread thread) {
    jvmtiFrameInfo frames[9];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 9, 9, &frame_count)) {
        return 0;
    }
    return method_frame_is_exact(jni_env, frames[0], g_native_define_class1_method, g_class_loader_class)
            && jdk_reflection_accessor_generator_frames_match(jni_env, frames, 1);
}

static jboolean JNICALL native_jdk_reflection_accessor_definition_matches(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject loader,
        jstring internal_name,
        jbyteArray classfile_buffer,
        jboolean java_shape_valid) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0 || g_jvmti == NULL
            || g_jdk_reflection_accessor_validation_method == NULL
            || loader == NULL || internal_name == NULL || classfile_buffer == NULL
            || java_shape_valid != JNI_TRUE) {
        return JNI_FALSE;
    }
    const char *name = (*jni_env)->GetStringUTFChars(jni_env, internal_name, NULL);
    if (name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    int valid_name = is_jdk_reflection_accessor_name(name, '/');
    (*jni_env)->ReleaseStringUTFChars(jni_env, internal_name, name);
    if (!valid_name || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, classfile_buffer);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count < 64 || byte_count > 65535) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }

    jclass loader_class = (*jni_env)->GetObjectClass(jni_env, loader);
    char *loader_signature = NULL;
    int pinned_loader = loader_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)
            && (*g_jvmti)->GetClassSignature(g_jvmti, loader_class, &loader_signature, NULL)
                    == JVMTI_ERROR_NONE
            && loader_signature != NULL
            && strcmp(loader_signature, "Ljdk/internal/reflect/DelegatingClassLoader;") == 0;
    if (loader_signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) loader_signature);
    }
    if (loader_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, loader_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    if (!pinned_loader) {
        return JNI_FALSE;
    }

    jthread thread = NULL;
    jvmtiFrameInfo frames[32];
    jint frame_count = 0;
    if (!current_thread(jni_env, &thread)
            || !capture_stack_prefix(thread, frames, 32, 9, &frame_count)
            || !method_frame_is_exact(
                    jni_env,
                    frames[0],
                    g_jdk_reflection_accessor_validation_method,
                    g_observer_class)) {
        if (thread != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, thread);
        }
        return JNI_FALSE;
    }
    int matches = 0;
    for (jint index = 1; index + 8 < frame_count; ++index) {
        if (method_frame_is_exact(jni_env, frames[index], g_native_define_class1_method, g_class_loader_class)
                && jdk_reflection_accessor_generator_frames_match(jni_env, frames, index + 1)) {
            matches = 1;
            break;
        }
    }
    (*jni_env)->DeleteLocalRef(jni_env, thread);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    return matches ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNICALL native_jdk_bound_method_handle_species_definition_matches(
        JNIEnv *jni_env,
        jclass observer_class,
        jstring internal_name,
        jbyteArray classfile_buffer,
        jboolean java_shape_valid) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0 || g_jvmti == NULL || g_jdk_species_validation_method == NULL
            || internal_name == NULL || classfile_buffer == NULL) {
        return JNI_FALSE;
    }
    const char *name = (*jni_env)->GetStringUTFChars(jni_env, internal_name, NULL);
    if (name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    int valid_name = is_jdk_bound_method_handle_species_name(name, '/');
    (*jni_env)->ReleaseStringUTFChars(jni_env, internal_name, name);
    if (!valid_name || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, classfile_buffer);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count < 128 || byte_count > 8192) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    if (java_shape_valid != JNI_TRUE) {
        return JNI_FALSE;
    }

    jthread thread = NULL;
    jvmtiFrameInfo frames[11];
    jint frame_count = 0;
    if (!current_thread(jni_env, &thread)
            || !capture_stack_prefix(thread, frames, 11, 11, &frame_count)) {
        if (thread != NULL) (*jni_env)->DeleteLocalRef(jni_env, thread);
        return JNI_FALSE;
    }
    jobject observer_loader = g_class_loader_method == NULL || g_observer_class == NULL
            ? NULL
            : (*jni_env)->CallObjectMethod(jni_env, g_observer_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (observer_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, observer_loader);
        (*jni_env)->DeleteLocalRef(jni_env, thread);
        return JNI_FALSE;
    }
    int frame_matches[11] = {
            method_frame_is_exact(jni_env, frames[0], g_jdk_species_validation_method, g_observer_class),
            method_frame_matches_class_and_loader(
                    jni_env,
                    frames[1],
                    "Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;",
                    "transformUnderLifecycleRead",
                    "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                            "Ljava/security/ProtectionDomain;[B)[B",
                    observer_loader),
            method_frame_matches_class_and_loader(
                    jni_env,
                    frames[2],
                    "Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;",
                    "transform",
                    "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                            "Ljava/security/ProtectionDomain;[B)[B",
                    observer_loader),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[3],
                    "Lsun/instrument/TransformerManager;",
                    "transform",
                    "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                            "Ljava/security/ProtectionDomain;[B)[B"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[4],
                    "Lsun/instrument/InstrumentationImpl;",
                    "transform",
                    "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                            "Ljava/security/ProtectionDomain;[BZ)[B"),
            method_frame_is_exact(jni_env, frames[5], g_native_define_class1_method, g_class_loader_class),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[6],
                    SYSTEM_JLA_IMPLEMENTATION_SIGNATURE,
                    "defineClass",
                    SYSTEM_PROXY_DEFINE_CLASS_METHOD_SIGNATURE),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[7],
                    "Ljava/lang/invoke/ClassSpecializer$Factory;",
                    "generateConcreteSpeciesCode",
                    "(Ljava/lang/String;Ljava/lang/invoke/ClassSpecializer$SpeciesData;)Ljava/lang/Class;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[8],
                    "Ljava/lang/invoke/ClassSpecializer$Factory;",
                    "loadSpecies",
                    "(Ljava/lang/invoke/ClassSpecializer$SpeciesData;)Ljava/lang/invoke/ClassSpecializer$SpeciesData;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[9],
                    "Ljava/lang/invoke/ClassSpecializer;",
                    "findSpecies",
                    "(Ljava/lang/Object;)Ljava/lang/invoke/ClassSpecializer$SpeciesData;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[10],
                    "Ljava/lang/invoke/BoundMethodHandle$SpeciesData;",
                    "extendWith",
                    "(B)Ljava/lang/invoke/BoundMethodHandle$SpeciesData;")};
    int matches = !(*jni_env)->ExceptionCheck(jni_env) && frame_count == 11;
    for (size_t index = 0; index < sizeof(frame_matches) / sizeof(frame_matches[0]); ++index) {
        matches = matches && frame_matches[index];
    }
    if (observer_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, observer_loader);
    (*jni_env)->DeleteLocalRef(jni_env, thread);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    return matches ? JNI_TRUE : JNI_FALSE;
}

static int jdk_proxy_name_matches(JNIEnv *jni_env, jstring name) {
    if (name == NULL) {
        return 0;
    }
    const char *binary_name = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if (binary_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    int matches = is_jdk_proxy_internal_name(binary_name, '.');
    (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int exact_jdk_proxy_builder_definition_chain(JNIEnv *jni_env, jthread thread) {
    jvmtiFrameInfo frames[10];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 10, 10, &frame_count)) {
        return 0;
    }
    int frame_matches[10] = {
            method_frame_is_exact(jni_env, frames[0], g_native_define_class1_method, g_class_loader_class),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[1],
                    SYSTEM_JLA_IMPLEMENTATION_SIGNATURE,
                    "defineClass",
                    SYSTEM_PROXY_DEFINE_CLASS_METHOD_SIGNATURE),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[2],
                    "Ljava/lang/reflect/Proxy$ProxyBuilder;",
                    "defineProxyClass",
                    "(Ljava/lang/Module;Ljava/util/List;)Ljava/lang/Class;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[3],
                    "Ljava/lang/reflect/Proxy$ProxyBuilder;",
                    "build",
                    "()Ljava/lang/reflect/Constructor;"),
            method_frame_matches_jdk_proxy_cache_callback(jni_env, frames[4]),
            method_frame_matches_bootstrap_proxy_lambda(jni_env, frames[5]),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[6],
                    "Ljdk/internal/loader/AbstractClassLoaderValue$Memoizer;",
                    "get",
                    "()Ljava/lang/Object;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[7],
                    "Ljdk/internal/loader/AbstractClassLoaderValue;",
                    "computeIfAbsent",
                    "(Ljava/lang/ClassLoader;Ljava/util/function/BiFunction;)Ljava/lang/Object;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[8],
                    "Ljava/lang/reflect/Proxy;",
                    "getProxyConstructor",
                    "(Ljava/lang/Class;Ljava/lang/ClassLoader;[Ljava/lang/Class;)Ljava/lang/reflect/Constructor;"),
            method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[9],
                    "Ljava/lang/reflect/Proxy;",
                    "newProxyInstance",
                    "(Ljava/lang/ClassLoader;[Ljava/lang/Class;Ljava/lang/reflect/InvocationHandler;)Ljava/lang/Object;")};
    int matches = 1;
    for (size_t index = 0; index < sizeof(frame_matches) / sizeof(frame_matches[0]); ++index) {
        matches = matches && frame_matches[index];
    }
    if (!matches && atomic_fetch_add(&g_jdk_proxy_chain_debug_count, 1) < 3) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_PROXY_CHAIN_REJECTED frames=%d match=%d%d%d%d%d%d%d%d%d%d\n",
                frame_count,
                frame_matches[0], frame_matches[1], frame_matches[2], frame_matches[3],
                frame_matches[4], frame_matches[5], frame_matches[6], frame_matches[7],
                frame_matches[8], frame_matches[9]);
        fflush(stderr);
    }
    if (!matches) {
        return 0;
    }
    return 1;
}

static void log_jdk_proxy_admitted(void) {
    if (atomic_exchange(&g_jdk_proxy_definition_logged, 1) == 0) {
        log_line("RS_FABRIC_JVMTI_JDK_PROXY_BUILDER_DEFINITION_ALLOWED");
    }
}

static void log_jdk_reflection_accessor_admitted(void) {
    if (atomic_exchange(&g_jdk_reflection_accessor_definition_logged, 1) == 0) {
        log_line("RS_FABRIC_JVMTI_JDK_REFLECTION_ACCESSOR_DEFINITION_ALLOWED");
    }
}

static int trusted_jdk_proxy_builder_definition(
        JNIEnv *jni_env, jthread thread, const char *class_name, char separator) {
    if (!is_jdk_proxy_internal_name(class_name, separator)
            || !exact_jdk_proxy_builder_definition_chain(jni_env, thread)) {
        return 0;
    }
    log_jdk_proxy_admitted();
    return 1;
}

static int current_thread(JNIEnv *jni_env, jthread *thread) {
    (void) jni_env;
    *thread = NULL;
    return (*g_jvmti)->GetCurrentThread(g_jvmti, thread) == JVMTI_ERROR_NONE && *thread != NULL;
}

static int exact_classloader_define_wrapper(
        JNIEnv *jni_env, jthread thread, jmethodID native_method, int direct_buffer) {
    jvmtiFrameInfo frames[2];
    jint frame_count = 0;
    if (thread == NULL || !capture_stack_prefix(thread, frames, 2, 2, &frame_count)
            || frame_count != 2
            || !method_frame_is_exact(jni_env, frames[0], native_method, g_class_loader_class)) {
        return 0;
    }
    static const char *const byte_array_descriptors[] = {
            "([BII)Ljava/lang/Class;",
            "([BIILjava/security/ProtectionDomain;)Ljava/lang/Class;",
            "(Ljava/lang/String;[BII)Ljava/lang/Class;",
            "(Ljava/lang/String;[BIILjava/security/ProtectionDomain;)Ljava/lang/Class;"};
    if (direct_buffer) {
        return method_frame_matches_bootstrap_class(
                jni_env,
                frames[1],
                CLASS_LOADER_CLASS_SIGNATURE,
                "defineClass",
                "(Ljava/lang/String;Ljava/nio/ByteBuffer;Ljava/security/ProtectionDomain;)Ljava/lang/Class;");
    }
    for (size_t index = 0; index < sizeof(byte_array_descriptors) / sizeof(byte_array_descriptors[0]); ++index) {
        if (method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[1],
                    CLASS_LOADER_CLASS_SIGNATURE,
                    "defineClass",
                    byte_array_descriptors[index])) {
            return 1;
        }
    }
    return 0;
}

static int runtime_class_definition_snapshot_required(void) {
    return atomic_load(&g_java_gate_enforced) != 0
            || atomic_load(&g_runtime_policy_enabled) != 0;
}

/*
 * Capture the exact ClassLoader.defineClass1 slice before any Java policy
 * callback runs. The returned array is private to this native invocation and
 * is the same array passed to both policy and the VM definition sink.
 */
static jbyteArray snapshot_class_definition_slice(
        JNIEnv *jni_env,
        jbyteArray bytes,
        jint offset,
        jint length) {
    if (bytes == NULL || offset < 0 || length < 0) {
        return NULL;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, bytes);
    if ((*jni_env)->ExceptionCheck(jni_env) || offset > byte_count || length > byte_count - offset) {
        return NULL;
    }
    jbyteArray snapshot = (*jni_env)->NewByteArray(jni_env, length);
    if (snapshot == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        return NULL;
    }
    size_t allocation_size = length == 0 ? 1U : (size_t) length;
    jbyte *snapshot_bytes = (jbyte *) malloc(allocation_size);
    if (snapshot_bytes == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, snapshot);
        return NULL;
    }
    if (length > 0) {
        (*jni_env)->GetByteArrayRegion(jni_env, bytes, offset, length, snapshot_bytes);
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            (*jni_env)->SetByteArrayRegion(jni_env, snapshot, 0, length, snapshot_bytes);
        }
    }
    free(snapshot_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->DeleteLocalRef(jni_env, snapshot);
        return NULL;
    }
    return snapshot;
}

static jobject snapshot_direct_class_definition_buffer(
        JNIEnv *jni_env,
        jobject byte_buffer,
        jint offset,
        jint length,
        unsigned char **snapshot_address) {
    *snapshot_address = NULL;
    void *address = byte_buffer == NULL ? NULL : (*jni_env)->GetDirectBufferAddress(jni_env, byte_buffer);
    jlong capacity = byte_buffer == NULL ? -1 : (*jni_env)->GetDirectBufferCapacity(jni_env, byte_buffer);
    if (address == NULL || capacity < 0 || offset < 0 || length < 0
            || (jlong) offset > capacity || (jlong) length > capacity - offset) {
        return NULL;
    }
    size_t allocation_size = length == 0 ? 1U : (size_t) length;
    unsigned char *snapshot = (unsigned char *) malloc(allocation_size);
    if (snapshot == NULL) {
        return NULL;
    }
    if (length > 0) {
        memcpy(snapshot, (unsigned char *) address + offset, (size_t) length);
    }
    jobject stable_buffer = (*jni_env)->NewDirectByteBuffer(jni_env, snapshot, length);
    if (stable_buffer == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        free(snapshot);
        return NULL;
    }
    *snapshot_address = snapshot;
    return stable_buffer;
}

static int native_exact_platform_jrt_definition_matches(
        JNIEnv *jni_env, jobject loader, jstring requested_name, jbyteArray bytes) {
    if (loader == NULL || bytes == NULL || g_class_loader_class == NULL
            || g_class_loader_get_platform_method == NULL
            || g_runtime_transformer == NULL
            || g_runtime_transformer_check_jrt_method == NULL
            || g_runtime_transformer_class_name_method == NULL) {
        return 0;
    }
    jobject platform_loader = (*jni_env)->CallStaticObjectMethod(
            jni_env, g_class_loader_class, g_class_loader_get_platform_method);
    if (platform_loader == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (platform_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, platform_loader);
        return 0;
    }
    int platform_loader_matches = (*jni_env)->IsSameObject(jni_env, loader, platform_loader);
    (*jni_env)->DeleteLocalRef(jni_env, platform_loader);
    if (!platform_loader_matches || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }

    jstring internal_name = (jstring) (*jni_env)->CallObjectMethod(
            jni_env, g_runtime_transformer, g_runtime_transformer_class_name_method, bytes);
    if (internal_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (internal_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, internal_name);
        return 0;
    }
    int requested_name_matches = 1;
    if (requested_name != NULL) {
        const char *requested_utf = (*jni_env)->GetStringUTFChars(jni_env, requested_name, NULL);
        const char *internal_utf = (*jni_env)->GetStringUTFChars(jni_env, internal_name, NULL);
        jsize requested_length = (*jni_env)->GetStringUTFLength(jni_env, requested_name);
        if (requested_utf == NULL || internal_utf == NULL || requested_length <= 0
                || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            requested_name_matches = 0;
        } else {
            char *normalized_name = (char *) malloc((size_t) requested_length + 1U);
            if (normalized_name == NULL) {
                requested_name_matches = 0;
            } else {
                for (jsize index = 0; index < requested_length; ++index) {
                    normalized_name[index] = requested_utf[index] == '.' ? '/' : requested_utf[index];
                }
                normalized_name[requested_length] = '\0';
                requested_name_matches = strcmp(normalized_name, internal_utf) == 0;
                free(normalized_name);
            }
        }
        if (requested_utf != NULL) {
            (*jni_env)->ReleaseStringUTFChars(jni_env, requested_name, requested_utf);
        }
        if (internal_utf != NULL) {
            (*jni_env)->ReleaseStringUTFChars(jni_env, internal_name, internal_utf);
        }
    }
    jboolean exact_jrt = JNI_FALSE;
    if (requested_name_matches && !(*jni_env)->ExceptionCheck(jni_env)) {
        exact_jrt = (*jni_env)->CallBooleanMethod(
                jni_env,
                g_runtime_transformer,
                g_runtime_transformer_check_jrt_method,
                internal_name,
                bytes);
    }
    (*jni_env)->DeleteLocalRef(jni_env, internal_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return exact_jrt == JNI_TRUE;
}

static jboolean JNICALL native_exact_platform_jrt_definition_for_probe(
        JNIEnv *jni_env, jclass observer_class, jobject loader, jstring class_name, jbyteArray bytes) {
    if (observer_class == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)
            || atomic_load(&g_runtime_policy_armed) == 0) {
        throw_security_exception(jni_env, "exact platform JRT probe requires the armed pinned observer");
        return JNI_FALSE;
    }
    return native_exact_platform_jrt_definition_matches(jni_env, loader, class_name, bytes)
            ? JNI_TRUE
            : JNI_FALSE;
}

static int native_runtime_class_definition_rejected(
        JNIEnv *jni_env,
        jobject loader,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        int natively_verified_exception) {
    if (atomic_load(&g_runtime_policy_enabled) == 0) {
        return 0;
    }
    if (g_runtime_transformer == NULL || g_runtime_transformer_check_class_method == NULL
            || bytes == NULL || offset < 0 || length < 0) {
        return 1;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, bytes);
    if ((*jni_env)->ExceptionCheck(jni_env) || offset > byte_count || length > byte_count - offset) {
        clear_exception(jni_env);
        return 1;
    }
    jbyteArray stable_bytes = bytes;
    int local_copy = 0;
    if (offset != 0 || length != byte_count) {
        stable_bytes = (*jni_env)->NewByteArray(jni_env, length);
        if (stable_bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            return 1;
        }
        if (length > 0) {
            jbyte *slice = (jbyte *) malloc((size_t) length);
            if (slice == NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, stable_bytes);
                return 1;
            }
            (*jni_env)->GetByteArrayRegion(jni_env, bytes, offset, length, slice);
            if (!(*jni_env)->ExceptionCheck(jni_env)) {
                (*jni_env)->SetByteArrayRegion(jni_env, stable_bytes, 0, length, slice);
            }
            free(slice);
        }
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            (*jni_env)->DeleteLocalRef(jni_env, stable_bytes);
            return 1;
        }
        local_copy = 1;
    }
    jboolean rejected = (*jni_env)->CallBooleanMethod(
            jni_env,
            g_runtime_transformer,
            g_runtime_transformer_check_class_method,
            loader,
            name,
            protection_domain,
            stable_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (local_copy) (*jni_env)->DeleteLocalRef(jni_env, stable_bytes);
        return 1;
    }
    if (rejected == JNI_FALSE && atomic_load(&g_runtime_policy_armed) != 0
            && !natively_verified_exception) {
        int runtime_origin_matches = native_runtime_origin_rule_matches(jni_env, loader, name, stable_bytes);
        int exact_platform_jrt_matches = !runtime_origin_matches
                && native_exact_platform_jrt_definition_matches(jni_env, loader, name, stable_bytes);
        if (!runtime_origin_matches && !exact_platform_jrt_matches) {
            fprintf(stderr, "RS_FABRIC_JVMTI_RUNTIME_ORIGIN_SNAPSHOT_REJECTED\n");
            fflush(stderr);
            rejected = JNI_TRUE;
        } else if (exact_platform_jrt_matches
                && is_phase8_platform_jrt_fixture_name(jni_env, name)
                && atomic_exchange(&g_runtime_platform_jrt_definition_reported, 1) == 0) {
            log_line("RS_FABRIC_JVMTI_RUNTIME_PLATFORM_JRT_BYTES_ALLOWED class=com.sun.security.auth.module.NTSystem");
        }
    }
    if (local_copy) {
        (*jni_env)->DeleteLocalRef(jni_env, stable_bytes);
    }
    return rejected == JNI_TRUE;
}

static int native_runtime_buffer_definition_rejected(
        JNIEnv *jni_env,
        jobject loader,
        jstring name,
        jobject byte_buffer,
        jint offset,
        jint length,
        jobject protection_domain) {
    if (atomic_load(&g_runtime_policy_enabled) == 0) {
        return 0;
    }
    void *address = byte_buffer == NULL ? NULL : (*jni_env)->GetDirectBufferAddress(jni_env, byte_buffer);
    jlong capacity = byte_buffer == NULL ? -1 : (*jni_env)->GetDirectBufferCapacity(jni_env, byte_buffer);
    if (address == NULL || capacity < 0 || offset < 0 || length < 0
            || (jlong) offset > capacity || (jlong) length > capacity - offset) {
        return 1;
    }
    jbyteArray bytes = (*jni_env)->NewByteArray(jni_env, length);
    if (bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 1;
    }
    if (length > 0) {
        (*jni_env)->SetByteArrayRegion(
                jni_env, bytes, 0, length, (const jbyte *) address + offset);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, bytes);
        return 1;
    }
    int rejected = native_runtime_class_definition_rejected(
            jni_env, loader, name, bytes, 0, length, protection_domain, 0);
    (*jni_env)->DeleteLocalRef(jni_env, bytes);
    return rejected;
}

static int phase8_mutation_target_is_allowed(JNIEnv *jni_env, jstring target) {
    static const char *const allowed_targets[] = {
            "dev/rsfabric/phase8mutation/Phase8MutationFullTarget",
            "dev/rsfabric/phase8mutation/Phase8MutationSliceTarget",
            "dev/rsfabric/phase8mutation/Phase8MutationBufferTarget",
            "dev/rsfabric/phase8/Phase8MutationClassDefinerTarget"};
    for (size_t index = 0; index < sizeof(allowed_targets) / sizeof(allowed_targets[0]); ++index) {
        if (jstring_equals_utf8(jni_env, target, allowed_targets[index])) {
            return 1;
        }
    }
    return 0;
}

static int phase8_mutation_target_matches(JNIEnv *jni_env, jstring class_name) {
    if (class_name == NULL) {
        return 0;
    }
    pthread_mutex_lock(&g_phase8_mutation_target_lock);
    jstring target_local = g_phase8_mutation_target == NULL
            ? NULL
            : (jstring) (*jni_env)->NewLocalRef(jni_env, g_phase8_mutation_target);
    int target_ref_exception = (*jni_env)->ExceptionCheck(jni_env);
    pthread_mutex_unlock(&g_phase8_mutation_target_lock);
    if (target_ref_exception) {
        clear_exception(jni_env);
        if (target_local != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, target_local);
        }
        return 0;
    }
    if (target_local == NULL) {
        return 0;
    }
    const char *target = (*jni_env)->GetStringUTFChars(jni_env, target_local, NULL);
    if (target == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, target_local);
        return 0;
    }
    const char *candidate = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
    if (candidate == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->ReleaseStringUTFChars(jni_env, target_local, target);
        (*jni_env)->DeleteLocalRef(jni_env, target_local);
        return 0;
    }
    size_t target_index = 0;
    size_t candidate_index = 0;
    int matches = 1;
    while (target[target_index] != '\0' && candidate[candidate_index] != '\0') {
        char normalized_candidate = candidate[candidate_index] == '.' ? '/' : candidate[candidate_index];
        if (target[target_index] != normalized_candidate) {
            matches = 0;
            break;
        }
        ++target_index;
        ++candidate_index;
    }
    if (target[target_index] != '\0' || candidate[candidate_index] != '\0') {
        matches = 0;
    }
    (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, candidate);
    (*jni_env)->ReleaseStringUTFChars(jni_env, target_local, target);
    (*jni_env)->DeleteLocalRef(jni_env, target_local);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int phase8_mutation_marker_offset(const unsigned char *bytes, size_t length, size_t *offset) {
    static const unsigned char original[] = "ORIGINAL";
    static const size_t marker_length = sizeof(original) - 1;
    size_t found = 0;
    for (size_t index = 0; index + marker_length <= length; ++index) {
        if (memcmp(bytes + index, original, marker_length) == 0) {
            *offset = index;
            ++found;
        }
    }
    return found == 1;
}

static void *phase8_mutation_worker(void *opaque) {
    Phase8MutationTask *task = (Phase8MutationTask *) opaque;
    JNIEnv *jni_env = NULL;
    int mutated_input = 0;
    JavaVMAttachArgs attach_args = {JNI_VERSION_1_6, "rs-fabric-phase8-byte-mutator", NULL};
    if ((*task->java_vm)->AttachCurrentThreadAsDaemon(
                task->java_vm, (void **) &jni_env, &attach_args) != JNI_OK
            || jni_env == NULL) {
        goto complete;
    }

    static const unsigned char mutated[] = "MUTATED!";
    size_t marker_offset = 0;
    if (task->kind == PHASE8_MUTATION_BYTE_ARRAY) {
        jsize capacity = (*jni_env)->GetArrayLength(jni_env, (jarray) task->source);
        if (!(*jni_env)->ExceptionCheck(jni_env) && task->offset >= 0 && task->length >= 0
                && task->offset <= capacity && task->length <= capacity - task->offset) {
            unsigned char *snapshot = (unsigned char *) malloc(task->length == 0 ? 1U : (size_t) task->length);
            if (snapshot != NULL) {
                if (task->length > 0) {
                    (*jni_env)->GetByteArrayRegion(
                            jni_env,
                            (jbyteArray) task->source,
                            task->offset,
                            task->length,
                            (jbyte *) snapshot);
                }
                if (!(*jni_env)->ExceptionCheck(jni_env)
                        && phase8_mutation_marker_offset(snapshot, (size_t) task->length, &marker_offset)) {
                    (*jni_env)->SetByteArrayRegion(
                            jni_env,
                            (jbyteArray) task->source,
                            task->offset + (jint) marker_offset,
                            (jsize) (sizeof(mutated) - 1),
                            (const jbyte *) mutated);
                    mutated_input = !(*jni_env)->ExceptionCheck(jni_env);
                }
                free(snapshot);
            }
        }
    } else if (task->kind == PHASE8_MUTATION_DIRECT_BUFFER) {
        void *address = (*jni_env)->GetDirectBufferAddress(jni_env, task->source);
        jlong capacity = (*jni_env)->GetDirectBufferCapacity(jni_env, task->source);
        if (address != NULL && capacity >= 0 && task->offset >= 0 && task->length >= 0
                && (jlong) task->offset <= capacity && (jlong) task->length <= capacity - task->offset) {
            unsigned char *selected_bytes = (unsigned char *) address + task->offset;
            if (phase8_mutation_marker_offset(selected_bytes, (size_t) task->length, &marker_offset)) {
                memcpy(selected_bytes + marker_offset, mutated, sizeof(mutated) - 1);
                mutated_input = 1;
            }
        }
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
        mutated_input = 0;
    }
    (*task->java_vm)->DetachCurrentThread(task->java_vm);
complete:
    atomic_store_explicit(&task->mutated, mutated_input, memory_order_relaxed);
    /* The completion store is the worker's final access to this heap-owned task. */
    atomic_store_explicit(&task->completed, 1, memory_order_release);
    return NULL;
}

static jboolean JNICALL native_arm_phase8_byte_mutation_race(JNIEnv *jni_env, jclass observer_class, jstring target) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0 || atomic_load(&g_runtime_policy_enabled) == 0
            || !phase8_mutation_target_is_allowed(jni_env, target)) {
        return JNI_FALSE;
    }
    jstring target_global = (jstring) (*jni_env)->NewGlobalRef(jni_env, target);
    if (target_global == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        return JNI_FALSE;
    }
    pthread_mutex_lock(&g_phase8_mutation_target_lock);
    int already_armed = g_phase8_mutation_target != NULL;
    if (!already_armed) {
        g_phase8_mutation_target = target_global;
    }
    pthread_mutex_unlock(&g_phase8_mutation_target_lock);
    if (already_armed) {
        (*jni_env)->DeleteGlobalRef(jni_env, target_global);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

static void JNICALL native_clear_phase8_byte_mutation_race(JNIEnv *jni_env, jclass observer_class) {
    (void) observer_class;
    pthread_mutex_lock(&g_phase8_mutation_target_lock);
    jstring target_global = g_phase8_mutation_target;
    g_phase8_mutation_target = NULL;
    pthread_mutex_unlock(&g_phase8_mutation_target_lock);
    if (target_global != NULL) {
        (*jni_env)->DeleteGlobalRef(jni_env, target_global);
    }
    g_phase8_mutation_context = NULL;
}

static jboolean JNICALL native_mutate_phase8_byte_mutation_race_input(JNIEnv *jni_env, jclass observer_class) {
    (void) observer_class;
    Phase8MutationContext *context = g_phase8_mutation_context;
    if (context == NULL || context->source == NULL || g_java_vm == NULL || context->offset < 0
            || context->length < 0) {
        return JNI_FALSE;
    }
    jobject source_global = (*jni_env)->NewGlobalRef(jni_env, context->source);
    if (source_global == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        return JNI_FALSE;
    }
    Phase8MutationTask *task = (Phase8MutationTask *) calloc(1, sizeof(*task));
    if (task == NULL) {
        (*jni_env)->DeleteGlobalRef(jni_env, source_global);
        return JNI_FALSE;
    }
    task->java_vm = g_java_vm;
    task->source = source_global;
    task->kind = context->kind;
    task->offset = context->offset;
    task->length = context->length;
    atomic_init(&task->mutated, 0);
    atomic_init(&task->completed, 0);
    pthread_t worker;
    int created = pthread_create(&worker, NULL, phase8_mutation_worker, task);
    if (created != 0) {
        (*jni_env)->DeleteGlobalRef(jni_env, source_global);
        free(task);
        return JNI_FALSE;
    }
    int joined = pthread_join(worker, NULL);
    if (joined != 0) {
        /* Keep both the task and JNI global alive until the worker has stopped using them. */
        const struct timespec pause = {0, 1000000L};
        while (!atomic_load_explicit(&task->completed, memory_order_acquire)) {
            (void) nanosleep(&pause, NULL);
        }
        (void) pthread_detach(worker);
    }
    int mutated_input = atomic_load_explicit(&task->mutated, memory_order_relaxed);
    (*jni_env)->DeleteGlobalRef(jni_env, source_global);
    free(task);
    return joined == 0 && mutated_input ? JNI_TRUE : JNI_FALSE;
}

static void log_classloader_definition_stack(JNIEnv *jni_env, const char *native_method_name, jstring name) {
    jthread thread = NULL;
    jvmtiFrameInfo frames[12];
    jint frame_count = 0;
    const char *binary_name = name == NULL ? NULL : (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        binary_name = NULL;
    }
    if (!current_thread(jni_env, &thread)) {
        log_line("RS_FABRIC_JVMTI_KNOT_DEFINITION_STACK_UNAVAILABLE");
        if (binary_name != NULL) {
            (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
        }
        return;
    }
    int captured = capture_stack_prefix(thread, frames, 12, 1, &frame_count);
    (*jni_env)->DeleteLocalRef(jni_env, thread);
    if (!captured) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_KNOT_DEFINITION_STACK_UNAVAILABLE native=%s name=%s\n",
                native_method_name,
                binary_name == NULL ? "<null>" : binary_name);
        fflush(stderr);
        if (binary_name != NULL) {
            (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
        }
        return;
    }
    fprintf(stderr,
            "RS_FABRIC_JVMTI_KNOT_DEFINITION_STACK native=%s name=%s frames=%d\n",
            native_method_name,
            binary_name == NULL ? "<null>" : binary_name,
            frame_count);
    for (jint index = 0; index < frame_count; ++index) {
        char *method_name = NULL;
        char *method_signature = NULL;
        char *class_signature = NULL;
        jclass declaring_class = NULL;
        if ((*g_jvmti)->GetMethodName(
                    g_jvmti, frames[index].method, &method_name, &method_signature, NULL)
                        == JVMTI_ERROR_NONE
                && (*g_jvmti)->GetMethodDeclaringClass(
                           g_jvmti, frames[index].method, &declaring_class)
                        == JVMTI_ERROR_NONE
                && declaring_class != NULL) {
            (void) (*g_jvmti)->GetClassSignature(g_jvmti, declaring_class, &class_signature, NULL);
        }
        fprintf(stderr, "RS_FABRIC_JVMTI_KNOT_DEFINITION_FRAME index=%d class=%s method=%s signature=%s\n",
                index,
                class_signature == NULL ? "<unavailable>" : class_signature,
                method_name == NULL ? "<unavailable>" : method_name,
                method_signature == NULL ? "<unavailable>" : method_signature);
        if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
        if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
        if (class_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) class_signature);
        if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    }
    fflush(stderr);
    if (binary_name != NULL) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
    }
}

static int exact_native_sink_chain(JNIEnv *jni_env, jthread thread) {
    jvmtiFrameInfo frames[8];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 8, 3, &frame_count)) {
        return 0;
    }
    int frame0_matches = method_frame_is_exact(
            jni_env, frames[0], g_native_define_class0_method, g_class_loader_class);
    int frame1_matches = resolve_or_match_frame(
            jni_env,
            frames[1],
            &g_system_define_class_method,
            &g_system_jla_implementation_class,
            SYSTEM_JLA_IMPLEMENTATION_SIGNATURE,
            "defineClass",
            SYSTEM_DEFINE_CLASS_METHOD_SIGNATURE,
            "System$2.defineClass");
    int frame2_matches = resolve_or_match_frame(
            jni_env,
            frames[2],
            &g_class_definer_define_method,
            &g_class_definer_class,
            CLASS_DEFINER_CLASS_SIGNATURE,
            "defineClass",
            CLASS_DEFINER_METHOD_SIGNATURE,
            "Lookup.ClassDefiner.defineClass");
    if (!frame0_matches || !frame1_matches || !frame2_matches) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_SINK_IDENTITY_MISMATCH frame0=%d frame1=%d frame2=%d ids=%p/%p/%p actual=%p/%p/%p\n",
                frame0_matches,
                frame1_matches,
                frame2_matches,
                (void *) g_native_define_class0_method,
                (void *) g_system_define_class_method,
                (void *) g_class_definer_define_method,
                (void *) frames[0].method,
                (void *) frames[1].method,
                (void *) frames[2].method);
        fflush(stderr);
    }
    return frame0_matches && frame1_matches && frame2_matches;
}

static int exact_java_authorization_chain(
        JNIEnv *jni_env,
        jthread thread,
        jvmtiFrameInfo *frames,
        jint frame_capacity,
        jint *frame_count,
        jint *class_definer_index) {
    if (frames == NULL || frame_capacity < 4 || frame_count == NULL || class_definer_index == NULL
            || !capture_stack_prefix(thread, frames, frame_capacity, 4, frame_count)
            || !method_frame_is_exact(jni_env, frames[0], g_native_authorize_method, g_observer_class)
            || !method_frame_is_exact(jni_env, frames[1], g_authorize_wrapper_method, g_observer_class)) {
        return 0;
    }

    for (jint index = 2; index + 1 < *frame_count; ++index) {
        if (frames[index].method == g_gate_before_definition_method) {
            int matches = method_frame_is_exact(jni_env, frames[index], g_gate_before_definition_method, g_gate_class)
                    && method_frame_is_exact(
                            jni_env,
                            frames[index + 1],
                            g_class_definer_define_method,
                            g_class_definer_class);
            if (matches) {
                *class_definer_index = index + 1;
                return 1;
            }
            return 0;
        }
    }
    return 0;
}

static int exact_java_cancellation_chain(JNIEnv *jni_env, jthread thread) {
    jvmtiFrameInfo frames[32];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 32, 4, &frame_count)
            || !method_frame_is_exact(jni_env, frames[0], g_native_cancel_method, g_observer_class)
            || !method_frame_is_exact(jni_env, frames[1], g_cancel_wrapper_method, g_observer_class)) {
        return 0;
    }
    for (jint index = 2; index + 1 < frame_count; ++index) {
        if (frames[index].method == g_gate_after_definition_method) {
            return method_frame_is_exact(jni_env, frames[index], g_gate_after_definition_method, g_gate_class)
                    && method_frame_is_exact(
                            jni_env,
                            frames[index + 1],
                            g_class_definer_define_method,
                            g_class_definer_class);
        }
    }
    return 0;
}

static int exact_jdk_bind_caller_template_chain(JNIEnv *jni_env, jthread thread) {
    if (g_class_definer_define_method == NULL || g_class_definer_simple_define_method == NULL
            || g_bind_caller_make_injected_invoker_method == NULL
            || g_bind_caller_compute_value_method == NULL || g_bind_caller_class == NULL
            || g_bind_caller_cache_class == NULL) {
        return 0;
    }
    jvmtiFrameInfo frames[32];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 32, 4, &frame_count)) {
        return 0;
    }
    for (jint index = 0; index + 3 < frame_count; ++index) {
        if (method_frame_is_exact(
                    jni_env, frames[index], g_class_definer_define_method, g_class_definer_class)
                && method_frame_is_exact(
                        jni_env,
                        frames[index + 1],
                        g_class_definer_simple_define_method,
                        g_class_definer_class)
                && method_frame_is_exact(
                        jni_env,
                        frames[index + 2],
                        g_bind_caller_make_injected_invoker_method,
                        g_bind_caller_class)
                && method_frame_is_exact(
                        jni_env,
                        frames[index + 3],
                        g_bind_caller_compute_value_method,
                        g_bind_caller_cache_class)) {
            return 1;
        }
    }
    return 0;
}

static int lookup_class_is_jdk_jfr_event_handler(JNIEnv *jni_env, jclass lookup_class) {
    if (lookup_class == NULL || !class_uses_bootstrap_loader(jni_env, lookup_class)) {
        return 0;
    }
    char *signature = NULL;
    if ((*g_jvmti)->GetClassSignature(g_jvmti, lookup_class, &signature, NULL) != JVMTI_ERROR_NONE
            || signature == NULL) {
        return 0;
    }
    int expected_type = strcmp(signature, JFR_EVENT_HANDLER_CLASS_SIGNATURE) == 0;
    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
    if (!expected_type) {
        return 0;
    }
    if (g_jfr_event_handler_class == NULL) {
        g_jfr_event_handler_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, lookup_class);
        if (g_jfr_event_handler_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            return 0;
        }
    }
    return (*jni_env)->IsSameObject(jni_env, g_jfr_event_handler_class, lookup_class);
}

static int exact_jdk_jfr_event_handler_definition_chain(JNIEnv *jni_env, jthread thread) {
    if (g_class_definer_define_method == NULL || g_class_definer_simple_define_method == NULL) {
        return 0;
    }
    jvmtiFrameInfo frames[32];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 32, 4, &frame_count)) {
        return 0;
    }
    for (jint index = 0; index + 8 < frame_count; ++index) {
        if (!method_frame_is_exact(
                    jni_env, frames[index], g_class_definer_define_method, g_class_definer_class)
                || !method_frame_is_exact(
                        jni_env,
                        frames[index + 1],
                        g_class_definer_simple_define_method,
                        g_class_definer_class)) {
            continue;
        }
        return resolve_or_match_frame(
                        jni_env,
                        frames[index + 2],
                        &g_jfr_lookup_define_class_method,
                        &g_jfr_lookup_class,
                        LOOKUP_CLASS_SIGNATURE,
                        "defineClass",
                        LOOKUP_DEFINE_CLASS_METHOD_SIGNATURE,
                        "JDK JFR Lookup.defineClass")
                && resolve_or_match_frame(
                        jni_env,
                        frames[index + 3],
                        &g_jfr_security_support_action_run_class_method,
                        &g_jfr_security_support_action_class,
                        JFR_SECURITY_SUPPORT_ACTION_CLASS_SIGNATURE,
                        "run",
                        JFR_ACTION_RUN_CLASS_METHOD_SIGNATURE,
                        "JDK JFR SecuritySupport class action")
                && resolve_or_match_frame(
                        jni_env,
                        frames[index + 4],
                        &g_jfr_security_support_action_run_object_method,
                        &g_jfr_security_support_action_class,
                        JFR_SECURITY_SUPPORT_ACTION_CLASS_SIGNATURE,
                        "run",
                        JFR_ACTION_RUN_OBJECT_METHOD_SIGNATURE,
                        "JDK JFR SecuritySupport bridge action")
                && resolve_or_match_frame(
                        jni_env,
                        frames[index + 5],
                        &g_jfr_access_controller_execute_privileged_method,
                        &g_jfr_access_controller_class,
                        ACCESS_CONTROLLER_CLASS_SIGNATURE,
                        "executePrivileged",
                        ACCESS_CONTROLLER_EXECUTE_PRIVILEGED_METHOD_SIGNATURE,
                        "JDK AccessController.executePrivileged")
                && resolve_or_match_frame(
                        jni_env,
                        frames[index + 6],
                        &g_jfr_access_controller_do_privileged_method,
                        &g_jfr_access_controller_class,
                        ACCESS_CONTROLLER_CLASS_SIGNATURE,
                        "doPrivileged",
                        ACCESS_CONTROLLER_DO_PRIVILEGED_METHOD_SIGNATURE,
                        "JDK AccessController.doPrivileged")
                && resolve_or_match_frame(
                        jni_env,
                        frames[index + 7],
                        &g_jfr_security_support_define_class_method,
                        &g_jfr_security_support_class,
                        JFR_SECURITY_SUPPORT_CLASS_SIGNATURE,
                        "defineClass",
                        JFR_SECURITY_SUPPORT_DEFINE_CLASS_METHOD_SIGNATURE,
                        "JDK JFR SecuritySupport.defineClass")
                && resolve_or_match_frame(
                        jni_env,
                        frames[index + 8],
                        &g_jfr_event_handler_creator_make_method,
                        &g_jfr_event_handler_creator_class,
                        JFR_EVENT_HANDLER_CREATOR_CLASS_SIGNATURE,
                        "makeEventHandlerClass",
                        JFR_EVENT_HANDLER_CREATE_METHOD_SIGNATURE,
                        "JDK JFR EventHandlerCreator.makeEventHandlerClass");
    }
    return 0;
}

static int jdk_jfr_event_handler_name_matches(JNIEnv *jni_env, jstring name) {
    static const char prefix[] = "jdk/jfr/internal/handlers/EventHandler";
    if (name == NULL) {
        return 0;
    }
    const char *candidate = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
    if (candidate == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    size_t prefix_length = sizeof(prefix) - 1;
    int matches = strlen(candidate) >= prefix_length;
    for (size_t index = 0; matches && index < prefix_length; ++index) {
        char normalized = candidate[index] == '.' ? '/' : candidate[index];
        if (normalized != prefix[index]) {
            matches = 0;
            break;
        }
    }
    if (!matches) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, name, candidate);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            return 0;
        }
        return 0;
    }
    const char *cursor = candidate + prefix_length;
    if (matches) {
        const char *event_id = cursor;
        while (*cursor >= '0' && *cursor <= '9') ++cursor;
        matches = cursor > event_id && *cursor == '_';
    }
    if (matches) {
        const char *timestamp = ++cursor;
        while (*cursor >= '0' && *cursor <= '9') ++cursor;
        matches = cursor > timestamp && *cursor == '-';
    }
    if (matches) {
        const char *process_id = ++cursor;
        while (*cursor >= '0' && *cursor <= '9') ++cursor;
        matches = cursor > process_id && *cursor == '\0';
    }
    (*jni_env)->ReleaseStringUTFChars(jni_env, name, candidate);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int class_name_is_jdk_bind_caller_template(
        JNIEnv *jni_env, jclass lookup_class, jstring class_name) {
    if (lookup_class == NULL || class_name == NULL || g_class_get_name_method == NULL
            || g_class_is_hidden_method == NULL) {
        return 0;
    }
    jstring host_name = (jstring) (*jni_env)->CallObjectMethod(jni_env, lookup_class, g_class_get_name_method);
    if (host_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (host_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, host_name);
        return 0;
    }
    jboolean hidden = (*jni_env)->CallBooleanMethod(jni_env, lookup_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, host_name);
        return 0;
    }
    const char *host_utf = (*jni_env)->GetStringUTFChars(jni_env, host_name, NULL);
    if (host_utf == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (host_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, host_name, host_utf);
        (*jni_env)->DeleteLocalRef(jni_env, host_name);
        return 0;
    }
    const char *candidate_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
    if (candidate_utf == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->ReleaseStringUTFChars(jni_env, host_name, host_utf);
        (*jni_env)->DeleteLocalRef(jni_env, host_name);
        return 0;
    }
    int matches = 0;
    {
        static const char suffix[] = "$$InjectedInvoker";
        size_t host_length = strlen(host_utf);
        size_t suffix_length = sizeof(suffix) - 1;
        char *expected = (char *) malloc(host_length + suffix_length + 1);
        if (expected != NULL) {
            for (size_t index = 0; index < host_length; ++index) {
                char value = host_utf[index];
                expected[index] = hidden && value == '/' ? '_' : value;
            }
            memcpy(expected + host_length, suffix, suffix_length + 1);
            matches = strcmp(candidate_utf, expected) == 0;
            free(expected);
        }
    }
    if (host_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, host_name, host_utf);
    if (candidate_utf != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, candidate_utf);
    (*jni_env)->DeleteLocalRef(jni_env, host_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int class_bytes_match_jdk_bind_caller_template(JNIEnv *jni_env, jbyteArray class_bytes) {
    if (class_bytes == NULL || g_bind_caller_template_snapshot == NULL || g_bind_caller_template_length <= 0) {
        return 0;
    }
    jsize length = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    if (length != g_bind_caller_template_length) {
        return 0;
    }
    jbyte *candidate = (jbyte *) malloc((size_t) length);
    if (candidate == NULL) {
        return 0;
    }
    (*jni_env)->GetByteArrayRegion(jni_env, class_bytes, 0, length, candidate);
    int read_succeeded = !(*jni_env)->ExceptionCheck(jni_env);
    if (!read_succeeded) {
        clear_exception(jni_env);
    }
    int matches = read_succeeded
            && memcmp(candidate, g_bind_caller_template_snapshot, (size_t) length) == 0;
    free(candidate);
    return matches;
}

static int verify_jdk_bind_caller_template_definition(
        JNIEnv *jni_env,
        jthread thread,
        jclass lookup_class,
        jstring name,
        jbyteArray class_bytes,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    const jint allowed_flags = 0x00000002 | 0x00000008;
    return initialize == JNI_TRUE && class_data == NULL && (flags & ~allowed_flags) == 0
            && (flags & 0x00000002) != 0
            && exact_jdk_bind_caller_template_chain(jni_env, thread)
            && class_name_is_jdk_bind_caller_template(jni_env, lookup_class, name)
            && class_bytes_match_jdk_bind_caller_template(jni_env, class_bytes)
            && !(*jni_env)->ExceptionCheck(jni_env);
}

static int verify_jdk_jfr_event_handler_definition(
        JNIEnv *jni_env,
        jthread thread,
        jclass lookup_class,
        jobject loader,
        jstring name,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    const jint strong_loader_link_flag = 0x00000004;
    return loader == NULL && protection_domain == NULL && initialize == JNI_FALSE
            && flags == strong_loader_link_flag && class_data == NULL
            && lookup_class_is_jdk_jfr_event_handler(jni_env, lookup_class)
            && jdk_jfr_event_handler_name_matches(jni_env, name)
            && exact_jdk_jfr_event_handler_definition_chain(jni_env, thread)
            && !(*jni_env)->ExceptionCheck(jni_env);
}

static jboolean JNICALL native_jdk_jfr_event_handler_definition_matches(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject loader,
        jstring internal_name,
        jbyteArray classfile_buffer) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0 || g_jvmti == NULL || loader != NULL
            || internal_name == NULL || classfile_buffer == NULL
            || !jdk_jfr_event_handler_name_matches(jni_env, internal_name)) {
        return JNI_FALSE;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, classfile_buffer);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count < 128 || byte_count > 262144) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    jthread thread = NULL;
    int matches = current_thread(jni_env, &thread)
            && exact_jdk_jfr_event_handler_definition_chain(jni_env, thread)
            && !(*jni_env)->ExceptionCheck(jni_env);
    if (thread != NULL) (*jni_env)->DeleteLocalRef(jni_env, thread);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    return matches ? JNI_TRUE : JNI_FALSE;
}

static int class_matches_bootstrap_signature(
        JNIEnv *jni_env, jclass clazz, const char *expected_signature) {
    if (clazz == NULL || expected_signature == NULL || !class_uses_bootstrap_loader(jni_env, clazz)) {
        return 0;
    }
    char *signature = NULL;
    int matches = (*g_jvmti)->GetClassSignature(g_jvmti, clazz, &signature, NULL) == JVMTI_ERROR_NONE
            && signature != NULL && strcmp(signature, expected_signature) == 0;
    if (signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
    }
    return matches;
}

static int exact_jdk_lambda_form_definition(
        JNIEnv *jni_env,
        const jvmtiFrameInfo *frames,
        jint frame_count,
        jint definer_index,
        jclass lookup_class,
        jint class_flags) {
    const jint hidden_class_flag = 0x00000002;
    if (frames == NULL || definer_index < 0 || definer_index + 3 >= frame_count
            || (class_flags & hidden_class_flag) == 0
            || !class_matches_bootstrap_signature(
                    jni_env, lookup_class, "Ljava/lang/invoke/LambdaForm;")) {
        return 0;
    }
    if (!method_frame_is_exact(
                jni_env, frames[definer_index], g_class_definer_define_method, g_class_definer_class)
            || !method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 1],
                    "Ljava/lang/invoke/InvokerBytecodeGenerator;",
                    "loadMethod",
                    "([B)Ljava/lang/invoke/MemberName;")) {
        return 0;
    }

    int customized_code = method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 2],
                    "Ljava/lang/invoke/InvokerBytecodeGenerator;",
                    "generateCustomizedCode",
                    "(Ljava/lang/invoke/LambdaForm;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MemberName;")
                    && method_frame_matches_bootstrap_class(
                            jni_env,
                            frames[definer_index + 3],
                            "Ljava/lang/invoke/LambdaForm;",
                            "compileToBytecode",
                            "()V");
    int interpreter_entry_point = method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 2],
                    "Ljava/lang/invoke/InvokerBytecodeGenerator;",
                    "generateLambdaFormInterpreterEntryPoint",
                    "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MemberName;")
                    && method_frame_matches_bootstrap_class(
                            jni_env,
                            frames[definer_index + 3],
                            "Ljava/lang/invoke/LambdaForm;",
                            "prepare",
                            "()V");
    int named_function_invoker = method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 2],
                    "Ljava/lang/invoke/InvokerBytecodeGenerator;",
                    "generateNamedFunctionInvoker",
                    "(Ljava/lang/invoke/MethodTypeForm;)Ljava/lang/invoke/MemberName;")
                    && method_frame_matches_bootstrap_class(
                            jni_env,
                            frames[definer_index + 3],
                            "Ljava/lang/invoke/LambdaForm$NamedFunction;",
                            "computeInvoker",
                            "(Ljava/lang/invoke/MethodTypeForm;)Ljava/lang/invoke/MethodHandle;");
    return customized_code || interpreter_entry_point || named_function_invoker;
}

static int direct_lambda_metafactory_caller_matches_lookup(
        JNIEnv *jni_env,
        jvmtiFrameInfo caller_frame,
        jclass lookup_class,
        jclass *verified_caller_class);

static int method_frame_matches_jdk_lambdaform_adapter(
        JNIEnv *jni_env,
        jvmtiFrameInfo frame,
        const char *host_name,
        const char *method_name_expected,
        const char *method_signature_expected) {
    char *method_name = NULL;
    char *method_signature = NULL;
    jclass declaring_class = NULL;
    jclass object_class = NULL;
    jclass lambda_form_class = NULL;
    jobject class_loader = NULL;
    jobject class_module = NULL;
    jobject base_module = NULL;
    jobject nest_host = NULL;
    jstring class_name = NULL;
    const char *class_name_utf = NULL;
    int matches = 0;
    if (!ensure_class_loader_method(jni_env)
            || (*g_jvmti)->GetMethodName(
                       g_jvmti, frame.method, &method_name, &method_signature, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->GetMethodDeclaringClass(g_jvmti, frame.method, &declaring_class)
                    != JVMTI_ERROR_NONE
            || declaring_class == NULL) {
        goto cleanup;
    }
    if (method_name == NULL || method_signature == NULL
            || strcmp(method_name, method_name_expected) != 0
            || strcmp(method_signature, method_signature_expected) != 0) {
        goto cleanup;
    }
    if (g_class_is_hidden_method == NULL || g_class_get_name_method == NULL
            || g_class_get_nest_host_method == NULL || g_class_get_module_method == NULL) {
        goto cleanup;
    }
    jboolean is_hidden = (*jni_env)->CallBooleanMethod(jni_env, declaring_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || is_hidden != JNI_TRUE) {
        goto cleanup;
    }
    class_loader = (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    class_module = (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    nest_host = (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_get_nest_host_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    class_name = (jstring) (*jni_env)->CallObjectMethod(jni_env, declaring_class, g_class_get_name_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || class_loader != NULL
            || class_module == NULL || nest_host == NULL || class_name == NULL) {
        goto cleanup;
    }
    class_name_utf = (*jni_env)->GetStringUTFChars(jni_env, class_name, NULL);
    if (class_name_utf == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        goto cleanup;
    }
    size_t prefix_length = strlen(host_name);
    const char *dynamic_suffix = "/0x";
    size_t suffix_length = strlen(dynamic_suffix);
    size_t name_length = strlen(class_name_utf);
    if (name_length != prefix_length + suffix_length + 16U
            || strncmp(class_name_utf, host_name, prefix_length) != 0
            || strncmp(class_name_utf + prefix_length, dynamic_suffix, suffix_length) != 0) {
        goto cleanup;
    }
    for (size_t index = prefix_length + suffix_length; index < name_length; ++index) {
        char character = class_name_utf[index];
        if (!((character >= '0' && character <= '9') || (character >= 'a' && character <= 'f'))) {
            goto cleanup;
        }
    }
    object_class = (*jni_env)->FindClass(jni_env, "java/lang/Object");
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    lambda_form_class = (*jni_env)->FindClass(jni_env, "java/lang/invoke/LambdaForm");
    if (object_class == NULL || lambda_form_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        goto cleanup;
    }
    base_module = (*jni_env)->CallObjectMethod(jni_env, object_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || base_module == NULL
            || !(*jni_env)->IsSameObject(jni_env, class_module, base_module)
            || (!(*jni_env)->IsSameObject(jni_env, declaring_class, nest_host)
                    && !(*jni_env)->IsSameObject(jni_env, lambda_form_class, nest_host))) {
        goto cleanup;
    }
    matches = 1;
cleanup:
    if (class_name_utf != NULL && class_name != NULL) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, class_name, class_name_utf);
    }
    if (method_name != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_name);
    if (method_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) method_signature);
    if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    if (object_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, object_class);
    if (lambda_form_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, lambda_form_class);
    if (class_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_loader);
    if (class_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_module);
    if (base_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, base_module);
    if (nest_host != NULL) (*jni_env)->DeleteLocalRef(jni_env, nest_host);
    if (class_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_name);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int exact_jdk_lambda_metafactory_definition(
        JNIEnv *jni_env,
        const jvmtiFrameInfo *frames,
        jint frame_count,
        jint definer_index,
        jclass lookup_class,
        jint class_flags,
        jclass *verified_caller_class) {
    if (verified_caller_class != NULL) {
        *verified_caller_class = NULL;
    }
    const jint hidden_class_flag = 0x00000002;
    const char *const class_definer_signature = CLASS_DEFINER_CLASS_SIGNATURE;
    if (frames == NULL || lookup_class == NULL || definer_index < 0 || definer_index + 7 >= frame_count
            || (class_flags & hidden_class_flag) == 0
            || !method_frame_is_exact(
                    jni_env, frames[definer_index], g_class_definer_define_method, g_class_definer_class)) {
        return 0;
    }

    int define_as_lookup_matches = method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 1],
                    class_definer_signature,
                    "defineClassAsLookup",
                    "(ZLjava/lang/Object;)Ljava/lang/invoke/MethodHandles$Lookup;")
            || method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 1],
                    class_definer_signature,
                    "defineClassAsLookup",
                    "(Z)Ljava/lang/invoke/MethodHandles$Lookup;");
    int hidden_lookup_matches = method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 2],
                    LOOKUP_CLASS_SIGNATURE,
                    "defineHiddenClass",
                    "([BZ[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;")
            || method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 2],
                    LOOKUP_CLASS_SIGNATURE,
                    "defineHiddenClassWithClassData",
                    "([BLjava/lang/Object;Z[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)"
                            "Ljava/lang/invoke/MethodHandles$Lookup;");
    int exact_call_site = define_as_lookup_matches && hidden_lookup_matches
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 3],
                    "Ljava/lang/invoke/InnerClassLambdaMetafactory;",
                    "generateInnerClass",
                    "()Ljava/lang/Class;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 4],
                    "Ljava/lang/invoke/InnerClassLambdaMetafactory;",
                    "spinInnerClass",
                    "()Ljava/lang/Class;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 5],
                    "Ljava/lang/invoke/InnerClassLambdaMetafactory;",
                    "buildCallSite",
                    "()Ljava/lang/invoke/CallSite;");
    if (!exact_call_site
            || !(method_frame_matches_bootstrap_class(
                            jni_env,
                            frames[definer_index + 6],
                            "Ljava/lang/invoke/LambdaMetafactory;",
                            "metafactory",
                            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                                    "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;"
                                    "Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;")
                    || method_frame_matches_bootstrap_class(
                            jni_env,
                            frames[definer_index + 6],
                            "Ljava/lang/invoke/LambdaMetafactory;",
                            "altMetafactory",
                            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                                    "[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;"))) {
        return 0;
    }
    jint bootstrap_index = definer_index + 7;
    int exact_metafactory = method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 6],
                    "Ljava/lang/invoke/LambdaMetafactory;",
                    "metafactory",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                            "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;"
                            "Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;")
            || method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[definer_index + 6],
                    "Ljava/lang/invoke/LambdaMetafactory;",
                    "altMetafactory",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                            "[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;");
    jclass direct_caller_class = NULL;
    if (exact_metafactory
            && direct_lambda_metafactory_caller_matches_lookup(
                    jni_env, frames[bootstrap_index], lookup_class, &direct_caller_class)) {
        if (untrusted_mixin_method_matches_frame(jni_env, frames[bootstrap_index])) {
            if (atomic_exchange(&g_untrusted_mixin_lambda_rejection_logged, 1) == 0) {
                log_line("RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_LAMBDA_REJECTED");
            }
            if (direct_caller_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, direct_caller_class);
            return 0;
        }
        if (verified_caller_class != NULL) {
            *verified_caller_class = direct_caller_class;
        } else if (direct_caller_class != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, direct_caller_class);
        }
        return 1;
    }
    if (definer_index + 11 >= frame_count) {
        return 0;
    }
    int direct_bootstrap = method_frame_matches_bootstrap_class(
            jni_env,
            frames[bootstrap_index],
            "Ljava/lang/invoke/BootstrapMethodInvoker;",
            "invoke",
            "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/Object;"
                    "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;");
    int invokers_holder = bootstrap_index + 2 < frame_count
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 1],
                    "Ljava/lang/invoke/Invokers$Holder;",
                    "invokeExact_MT",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
                            "Ljava/lang/Object;");
    int direct_handle_adapters = bootstrap_index + 2 < frame_count
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index],
                    "Ljava/lang/invoke/DirectMethodHandle$Holder;",
                    "invokeStatic",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
            && invokers_holder;
    int delegated_lambda_form_adapters = bootstrap_index + 3 < frame_count
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index],
                    "Ljava/lang/invoke/DirectMethodHandle$Holder;",
                    "invokeStatic",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;)Ljava/lang/Object;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 1],
                    "Ljava/lang/invoke/DelegatingMethodHandle$Holder;",
                    "delegate",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;)Ljava/lang/Object;")
            && method_frame_matches_jdk_lambdaform_adapter(
                    jni_env,
                    frames[bootstrap_index + 2],
                    "java.lang.invoke.LambdaForm$MH",
                    "invokeExact_MT",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 3],
                    "Ljava/lang/invoke/BootstrapMethodInvoker;",
                    "invoke",
                    "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;");
    int lambda_form_direct_handle = bootstrap_index + 2 < frame_count
            && method_frame_matches_jdk_lambdaform_adapter(
                    jni_env,
                    frames[bootstrap_index],
                    "java.lang.invoke.LambdaForm$DMH",
                    "invokeStatic",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
    int lambda_form_exact_invoker = bootstrap_index + 2 < frame_count
            && method_frame_matches_jdk_lambdaform_adapter(
                    jni_env,
                    frames[bootstrap_index + 1],
                    "java.lang.invoke.LambdaForm$MH",
                    "invokeExact_MT",
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
                            "Ljava/lang/Object;");
    int lambda_form_adapters = lambda_form_direct_handle
            && (invokers_holder || lambda_form_exact_invoker);
    int invokedynamic_adapter_bootstrap = (direct_handle_adapters || lambda_form_adapters)
            && method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 2],
                    "Ljava/lang/invoke/BootstrapMethodInvoker;",
                    "invoke",
                    "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/Object;"
                            "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;");
    if (!direct_bootstrap && !invokedynamic_adapter_bootstrap && !delegated_lambda_form_adapters) {
        return 0;
    }
    if (delegated_lambda_form_adapters) {
        bootstrap_index += 3;
    } else if (invokedynamic_adapter_bootstrap) {
        bootstrap_index += 2;
    }
    if (bootstrap_index + 4 >= frame_count
            || !method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 1],
                    "Ljava/lang/invoke/CallSite;",
                    "makeSite",
                    "(Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                            "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/invoke/CallSite;")
            || !method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 2],
                    "Ljava/lang/invoke/MethodHandleNatives;",
                    "linkCallSiteImpl",
                    "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;"
                            "Ljava/lang/invoke/MethodType;Ljava/lang/Object;[Ljava/lang/Object;)"
                            "Ljava/lang/invoke/MemberName;")
            || !method_frame_matches_bootstrap_class(
                    jni_env,
                    frames[bootstrap_index + 3],
                    "Ljava/lang/invoke/MethodHandleNatives;",
                    "linkCallSite",
                    "(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            "Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/invoke/MemberName;")) {
        return 0;
    }
    jclass call_site_owner = NULL;
    int caller_is_lookup_host = (*g_jvmti)->GetMethodDeclaringClass(
                    g_jvmti, frames[bootstrap_index + 4].method, &call_site_owner)
                    == JVMTI_ERROR_NONE
            && call_site_owner != NULL
            && g_class_is_hidden_method != NULL
            && (*jni_env)->IsSameObject(jni_env, call_site_owner, lookup_class);
    if (caller_is_lookup_host) {
        jboolean lookup_hidden = (*jni_env)->CallBooleanMethod(
                jni_env, lookup_class, g_class_is_hidden_method);
        if ((*jni_env)->ExceptionCheck(jni_env) || lookup_hidden != JNI_FALSE) {
            caller_is_lookup_host = 0;
        }
    }
    if (caller_is_lookup_host
            && untrusted_mixin_method_matches_frame(jni_env, frames[bootstrap_index + 4])) {
        if (atomic_exchange(&g_untrusted_mixin_lambda_rejection_logged, 1) == 0) {
            log_line("RS_FABRIC_JVMTI_UNTRUSTED_MIXIN_LAMBDA_REJECTED");
        }
        caller_is_lookup_host = 0;
    } else if (caller_is_lookup_host) {
        // BootstrapMethodInvoker hides the ordinary invokedynamic caller from the
        // direct-caller slot above. This native check authenticates the JDK frame
        // chain, Lookup identity, and Mixin provenance. The Java ClassDefiner policy
        // then binds a seeded Log4j host to pinned artifact and class-entry evidence
        // in the retained startup-origin index.
        if (!early_log4j_lambda_seed_matches(jni_env, call_site_owner, lookup_class)
                && is_early_log4j_warmup_self_pair(jni_env, call_site_owner, lookup_class)) {
            if (atomic_load(&g_early_log4j_lambda_seed_closed) != 0
                    && atomic_exchange(&g_early_log4j_warmup_self_pair_rejection_logged, 1) == 0) {
                log_line("RS_FABRIC_JVMTI_CLOSED_LOG4J_WARMUP_SELF_PAIR_REJECTED");
            }
            caller_is_lookup_host = 0;
        }
    }
    if (caller_is_lookup_host && !(*jni_env)->ExceptionCheck(jni_env)
            && verified_caller_class != NULL) {
        *verified_caller_class = (jclass) (*jni_env)->NewLocalRef(jni_env, call_site_owner);
        if (*verified_caller_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            caller_is_lookup_host = 0;
        }
    }
    if (call_site_owner != NULL) (*jni_env)->DeleteLocalRef(jni_env, call_site_owner);
    if (!caller_is_lookup_host && verified_caller_class != NULL && *verified_caller_class != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, *verified_caller_class);
        *verified_caller_class = NULL;
    }
    return caller_is_lookup_host && !(*jni_env)->ExceptionCheck(jni_env);
}

static int direct_lambda_metafactory_caller_matches_lookup(
        JNIEnv *jni_env,
        jvmtiFrameInfo caller_frame,
        jclass lookup_class,
        jclass *verified_caller_class) {
    jclass caller_class = NULL;
    jobject caller_loader = NULL;
    jobject lookup_loader = NULL;
    jobject caller_module = NULL;
    jobject lookup_module = NULL;
    char *caller_signature = NULL;
    uint64_t caller_artifact_id = 0;
    uint64_t lookup_artifact_id = 0;
    int matches = 0;
    if (verified_caller_class != NULL) {
        *verified_caller_class = NULL;
    }
    if (lookup_class == NULL
            || !ensure_class_loader_method(jni_env)
            || g_class_is_hidden_method == NULL
            || (*g_jvmti)->GetMethodDeclaringClass(g_jvmti, caller_frame.method, &caller_class)
                    != JVMTI_ERROR_NONE
            || caller_class == NULL) {
        goto cleanup;
    }
    jboolean caller_hidden = (*jni_env)->CallBooleanMethod(jni_env, caller_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || caller_hidden != JNI_FALSE) goto cleanup;
    jboolean lookup_hidden = (*jni_env)->CallBooleanMethod(jni_env, lookup_class, g_class_is_hidden_method);
    if ((*jni_env)->ExceptionCheck(jni_env) || lookup_hidden != JNI_FALSE) goto cleanup;
    caller_loader = (*jni_env)->CallObjectMethod(jni_env, caller_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    lookup_loader = (*jni_env)->CallObjectMethod(jni_env, lookup_class, g_class_loader_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    caller_module = (*jni_env)->CallObjectMethod(jni_env, caller_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) goto cleanup;
    lookup_module = (*jni_env)->CallObjectMethod(jni_env, lookup_class, g_class_get_module_method);
    if ((*jni_env)->ExceptionCheck(jni_env)
            || caller_loader == NULL
            || lookup_loader == NULL
            || caller_module == NULL
            || lookup_module == NULL
            || !(*jni_env)->IsSameObject(jni_env, caller_loader, lookup_loader)
            || !(*jni_env)->IsSameObject(jni_env, caller_module, lookup_module)) {
        goto cleanup;
    }

    // Before SERVER_STARTED, only the exact Log4j caller/Lookup identities authenticated at logger
    // setup may use the early seed. Afterward, ServiceLoaderUtil's public caller-supplied Lookup
    // path remains excluded; other direct pairs require the same unique artifact identity.
    matches = early_log4j_lambda_seed_matches(jni_env, caller_class, lookup_class);
    if (!matches) {
        if (is_early_log4j_warmup_self_pair(jni_env, caller_class, lookup_class)) {
            if (atomic_load(&g_early_log4j_lambda_seed_closed) != 0
                    && atomic_exchange(&g_early_log4j_warmup_self_pair_rejection_logged, 1) == 0) {
                log_line("RS_FABRIC_JVMTI_CLOSED_LOG4J_WARMUP_SELF_PAIR_REJECTED");
            }
            goto cleanup;
        }
        if ((*g_jvmti)->GetClassSignature(g_jvmti, caller_class, &caller_signature, NULL)
                        == JVMTI_ERROR_NONE
                && caller_signature != NULL
                && strcmp(caller_signature, "Lorg/apache/logging/log4j/util/ServiceLoaderUtil;") == 0) {
            int service_loader_caller = 1;
            if (atomic_load(&g_early_log4j_lambda_seed_closed) != 0
                    && atomic_load(&g_runtime_policy_armed) != 0
                    && atomic_exchange(&g_log4j_unseeded_lookup_rejection_logged, 1) == 0) {
                log_line("RS_FABRIC_JVMTI_LOG4J_UNSEEDED_LOOKUP_REJECTED");
            }
            char *lookup_signature = NULL;
            int is_parameter_formatter_lookup = (*g_jvmti)->GetClassSignature(
                            g_jvmti, lookup_class, &lookup_signature, NULL)
                            == JVMTI_ERROR_NONE
                    && lookup_signature != NULL
                    && strcmp(lookup_signature,
                            "Lorg/apache/logging/log4j/message/ParameterFormatter;") == 0;
            if (lookup_signature != NULL) {
                (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) lookup_signature);
            }
            if (is_parameter_formatter_lookup
                    && rs_fabric_log4j_service_loader_lookup_pair_rejected(service_loader_caller, matches)
                    && atomic_load(&g_early_log4j_lambda_seed_closed) != 0
                    && atomic_exchange(&g_log4j_parameter_formatter_borrowed_lookup_rejection_logged, 1) == 0) {
                log_line("RS_FABRIC_JVMTI_LOG4J_PARAMETER_FORMATTER_BORROWED_LOOKUP_REJECTED");
            }
            if (rs_fabric_log4j_service_loader_lookup_pair_rejected(service_loader_caller, matches)) {
                goto cleanup;
            }
        }
        matches = native_runtime_origin_host_artifact_id(jni_env, caller_class, &caller_artifact_id)
                && native_runtime_origin_host_artifact_id(jni_env, lookup_class, &lookup_artifact_id)
                && caller_artifact_id != UINT64_MAX
                && lookup_artifact_id != UINT64_MAX
                && caller_artifact_id == lookup_artifact_id;
    }
    if (matches && verified_caller_class != NULL) {
        *verified_caller_class = (jclass) (*jni_env)->NewLocalRef(jni_env, caller_class);
        if (*verified_caller_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            matches = 0;
        }
    }
cleanup:
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        matches = 0;
    }
    if (caller_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller_class);
    if (caller_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller_loader);
    if (lookup_loader != NULL) (*jni_env)->DeleteLocalRef(jni_env, lookup_loader);
    if (caller_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, caller_module);
    if (lookup_module != NULL) (*jni_env)->DeleteLocalRef(jni_env, lookup_module);
    if (caller_signature != NULL) (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) caller_signature);
    if (!matches && verified_caller_class != NULL && *verified_caller_class != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, *verified_caller_class);
        *verified_caller_class = NULL;
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static jint native_verified_definition_exception_flags(
        JNIEnv *jni_env,
        jthread thread,
        const jvmtiFrameInfo *frames,
        jint frame_count,
        jint definer_index,
        jclass lookup_class,
        jobject loader,
        jstring name,
        jbyteArray class_bytes,
        jobject protection_domain,
        jboolean initialize,
        jint class_flags,
        jobject class_data,
        jclass *verified_lambda_caller_class) {
    jint flags = 0;
    if (verified_lambda_caller_class != NULL) {
        *verified_lambda_caller_class = NULL;
    }
    if (verify_jdk_bind_caller_template_definition(
                jni_env,
                thread,
                lookup_class,
                name,
                class_bytes,
                initialize,
                class_flags,
                class_data)) {
        flags |= 1;
    }
    if (verify_jdk_jfr_event_handler_definition(
                jni_env,
                thread,
                lookup_class,
                loader,
                name,
                protection_domain,
                initialize,
                class_flags,
                class_data)) {
        flags |= 2;
    }
    if (verify_mixinextras_local_ref_definition(
                jni_env,
                thread,
                lookup_class,
                loader,
                name,
                protection_domain,
                class_bytes,
                initialize,
                class_flags,
                class_data)) {
        flags |= 4;
    }
    if (exact_jdk_lambda_form_definition(
                jni_env, frames, frame_count, definer_index, lookup_class, class_flags)) {
        flags |= 8;
    } else if (exact_jdk_lambda_metafactory_definition(
                       jni_env,
                       frames,
                       frame_count,
                       definer_index,
                       lookup_class,
                       class_flags,
                       verified_lambda_caller_class)) {
        flags |= 16;
    }
    return flags;
}

static jobject nullable_global_ref(JNIEnv *jni_env, jobject reference) {
    if (reference == NULL) {
        return NULL;
    }
    return (*jni_env)->NewGlobalRef(jni_env, reference);
}

static void release_ticket(JNIEnv *jni_env, DefinitionTicket *ticket) {
    if (ticket == NULL) {
        return;
    }
    jobject references[] = {
            ticket->definer,
            ticket->lookup,
            ticket->loader,
            ticket->lookup_class,
            ticket->name,
            ticket->class_bytes,
            ticket->protection_domain,
            ticket->class_data};
    for (size_t index = 0; index < sizeof(references) / sizeof(references[0]); ++index) {
        if (references[index] != NULL) {
            (*jni_env)->DeleteGlobalRef(jni_env, references[index]);
        }
    }
    free(ticket->byte_snapshot);
    if (ticket->admission_lease) {
        end_definition_admission();
    }
    if (ticket->early_log4j_seed_admission_lease) {
        end_early_log4j_seed_admission();
    }
    free(ticket);
}

static DefinitionTicket *current_ticket_stack(JNIEnv *jni_env, jthread *thread) {
    if (!current_thread(jni_env, thread)) {
        return NULL;
    }
    void *storage = NULL;
    if ((*g_jvmti)->GetThreadLocalStorage(g_jvmti, *thread, &storage) != JVMTI_ERROR_NONE) {
        return NULL;
    }
    return (DefinitionTicket *) storage;
}

static void clear_current_ticket_stack(JNIEnv *jni_env, jthread thread) {
    void *storage = NULL;
    if ((*g_jvmti)->GetThreadLocalStorage(g_jvmti, thread, &storage) != JVMTI_ERROR_NONE) {
        return;
    }
    (*g_jvmti)->SetThreadLocalStorage(g_jvmti, thread, NULL);
    DefinitionTicket *ticket = (DefinitionTicket *) storage;
    while (ticket != NULL) {
        DefinitionTicket *next = ticket->next;
        release_ticket(jni_env, ticket);
        ticket = next;
    }
}

static int ticket_matches_native_arguments(
        JNIEnv *jni_env,
        DefinitionTicket *ticket,
        jobject loader,
        jclass lookup_class,
        jstring name,
        jbyteArray class_bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    if (ticket == NULL || offset != 0 || length != ticket->byte_count
            || !(*jni_env)->IsSameObject(jni_env, ticket->loader, loader)
            || !(*jni_env)->IsSameObject(jni_env, ticket->lookup_class, lookup_class)
            || !(*jni_env)->IsSameObject(jni_env, ticket->name, name)
            || !(*jni_env)->IsSameObject(jni_env, ticket->class_bytes, class_bytes)
            || !(*jni_env)->IsSameObject(jni_env, ticket->protection_domain, protection_domain)
            || !(*jni_env)->IsSameObject(jni_env, ticket->class_data, class_data)
            || ticket->initialize != initialize || ticket->flags != flags) {
        return 0;
    }
    return class_bytes != NULL && (*jni_env)->GetArrayLength(jni_env, class_bytes) == ticket->byte_count
            && !(*jni_env)->ExceptionCheck(jni_env);
}

static int verify_definer_arguments(
        JNIEnv *jni_env,
        jobject definer,
        jobject lookup,
        jclass lookup_class,
        jobject loader,
        jstring name,
        jbyteArray class_bytes,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    (void) loader;
    (void) protection_domain;
    (void) initialize;
    (void) class_data;
    if (definer == NULL || lookup == NULL || class_bytes == NULL || g_definer_lookup_field == NULL
            || !(*jni_env)->IsInstanceOf(jni_env, definer, g_class_definer_class)
            || (*jni_env)->ExceptionCheck(jni_env)) {
        return 0;
    }

    jobject stored_lookup = (*jni_env)->GetObjectField(jni_env, definer, g_definer_lookup_field);
    jobject stored_name = (*jni_env)->GetObjectField(jni_env, definer, g_definer_name_field);
    jobject stored_bytes = (*jni_env)->GetObjectField(jni_env, definer, g_definer_bytes_field);
    jint stored_flags = (*jni_env)->GetIntField(jni_env, definer, g_definer_flags_field);
    jclass resolved_lookup_class = (jclass) (*jni_env)->CallObjectMethod(jni_env, lookup, g_lookup_class_method);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        if (stored_lookup != NULL) (*jni_env)->DeleteLocalRef(jni_env, stored_lookup);
        if (stored_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, stored_name);
        if (stored_bytes != NULL) (*jni_env)->DeleteLocalRef(jni_env, stored_bytes);
        return 0;
    }

    int lookup_matches = !(*jni_env)->ExceptionCheck(jni_env)
            && (*jni_env)->IsSameObject(jni_env, stored_lookup, lookup);
    int name_matches = !(*jni_env)->ExceptionCheck(jni_env)
            && (*jni_env)->IsSameObject(jni_env, stored_name, name);
    int bytes_match = !(*jni_env)->ExceptionCheck(jni_env)
            && (*jni_env)->IsSameObject(jni_env, stored_bytes, class_bytes);
    int flags_match = stored_flags == flags;
    int lookup_class_matches = !(*jni_env)->ExceptionCheck(jni_env)
            && (*jni_env)->IsSameObject(jni_env, resolved_lookup_class, lookup_class);
    int matches = !(*jni_env)->ExceptionCheck(jni_env)
            && lookup_matches && name_matches && bytes_match && flags_match && lookup_class_matches;
    if (!matches && atomic_fetch_add(&g_definer_argument_debug_count, 1) < 8) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_DEFINER_ARGUMENT_MISMATCH lookup=%d name=%d bytes=%d flags=%d lookup_class=%d exception=%d stored_flags=%d supplied_flags=%d\n",
                lookup_matches,
                name_matches,
                bytes_match,
                flags_match,
                lookup_class_matches,
                (*jni_env)->ExceptionCheck(jni_env),
                stored_flags,
                flags);
        fflush(stderr);
    }
    (void) initialize;
    (void) class_data;

    jobject local_references[] = {
            stored_lookup,
            stored_name,
            stored_bytes,
            resolved_lookup_class};
    for (size_t index = 0; index < sizeof(local_references) / sizeof(local_references[0]); ++index) {
        if (local_references[index] != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, local_references[index]);
        }
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        return 0;
    }
    return matches;
}

static void throw_security_exception(JNIEnv *jni_env, const char *message) {
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        return;
    }
    if (g_security_exception_class != NULL) {
        (*jni_env)->ThrowNew(jni_env, g_security_exception_class, message);
    } else {
        jclass exception_class = (*jni_env)->FindClass(jni_env, "java/lang/SecurityException");
        if (exception_class != NULL) {
            (*jni_env)->ThrowNew(jni_env, exception_class, message);
            (*jni_env)->DeleteLocalRef(jni_env, exception_class);
        }
    }
}

static void throw_class_format_error(JNIEnv *jni_env, const char *message) {
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        return;
    }
    jclass error_class = (*jni_env)->FindClass(jni_env, "java/lang/ClassFormatError");
    if (error_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ThrowNew(jni_env, error_class, message);
        (*jni_env)->DeleteLocalRef(jni_env, error_class);
    }
}

static void signal_runtime_violation(JNIEnv *jni_env, jint flags, const char *reason) {
    fprintf(stderr, "RS_FABRIC_JVMTI_DIRECT_CLASS_DEFINITION_REJECTED flags=%d reason=%s\n", flags, reason);
    fflush(stderr);
    if (atomic_load(&g_java_gate_enforced) == 0 || g_observer_class == NULL
            || g_native_bypass_handler == NULL) {
        return;
    }
    (*jni_env)->CallStaticVoidMethod(jni_env, g_observer_class, g_native_bypass_handler);
}

static void signal_runtime_thread_violation(const char *reason) {
    fprintf(stderr, "RS_FABRIC_JVMTI_THREAD_START_REJECTED reason=%s\n", reason);
    fflush(stderr);
}

static int exact_thread_start0_entry(JNIEnv *jni_env, jthread current) {
    jvmtiFrameInfo frames[2];
    jint frame_count = 0;
    if (current == NULL || !capture_stack_prefix(current, frames, 2, 2, &frame_count)) {
        return 0;
    }
    return frame_count == 2
            && method_frame_is_exact(jni_env, frames[0], g_thread_start0_method, g_thread_class)
            && method_frame_is_exact(jni_env, frames[1], g_thread_start_method, g_thread_class);
}

static void release_thread_target_admission(JNIEnv *jni_env, ThreadTargetAdmission *entry) {
    if (entry->thread != NULL) {
        (*jni_env)->DeleteWeakGlobalRef(jni_env, entry->thread);
    }
    if (entry->target != NULL) {
        (*jni_env)->DeleteWeakGlobalRef(jni_env, entry->target);
    }
    free(entry);
}

static int remove_thread_target_admission(JNIEnv *jni_env, jobject thread) {
    int removed = 0;
    pthread_mutex_lock(&g_thread_target_lock);
    ThreadTargetAdmission *previous = NULL;
    ThreadTargetAdmission *entry = g_thread_target_admissions;
    while (entry != NULL) {
        jboolean same_thread = (*jni_env)->IsSameObject(jni_env, entry->thread, thread);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            pthread_mutex_unlock(&g_thread_target_lock);
            return -1;
        }
        if (same_thread) {
            if (previous == NULL) {
                g_thread_target_admissions = entry->next;
            } else {
                previous->next = entry->next;
            }
            release_thread_target_admission(jni_env, entry);
            removed = 1;
            break;
        }
        previous = entry;
        entry = entry->next;
    }
    pthread_mutex_unlock(&g_thread_target_lock);
    return removed;
}

static int remove_thread_target_admission_preserving_pending_exception(JNIEnv *jni_env, jobject thread) {
    jthrowable pending = (*jni_env)->ExceptionOccurred(jni_env);
    if (pending != NULL) {
        (*jni_env)->ExceptionClear(jni_env);
    }
    int removed = remove_thread_target_admission(jni_env, thread);
    if (pending != NULL) {
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            (*jni_env)->ExceptionClear(jni_env);
        }
        (*jni_env)->Throw(jni_env, pending);
        (*jni_env)->DeleteLocalRef(jni_env, pending);
    }
    return removed;
}

static void prune_collected_thread_target_admissions(JNIEnv *jni_env) {
    ThreadTargetAdmission *previous = NULL;
    ThreadTargetAdmission *entry = g_thread_target_admissions;
    while (entry != NULL) {
        if ((*jni_env)->IsSameObject(jni_env, entry->thread, NULL)) {
            ThreadTargetAdmission *collected = entry;
            entry = entry->next;
            if (previous == NULL) {
                g_thread_target_admissions = entry;
            } else {
                previous->next = entry;
            }
            release_thread_target_admission(jni_env, collected);
            continue;
        }
        previous = entry;
        entry = entry->next;
    }
}

static int record_approved_thread_target(JNIEnv *jni_env, jobject thread, jobject target) {
    ThreadTargetAdmission *entry = (ThreadTargetAdmission *) calloc(1, sizeof(ThreadTargetAdmission));
    if (entry == NULL) {
        return 0;
    }
    entry->thread = (*jni_env)->NewWeakGlobalRef(jni_env, thread);
    entry->target_is_null = target == NULL;
    entry->target = target == NULL ? NULL : (*jni_env)->NewWeakGlobalRef(jni_env, target);
    if (entry->thread == NULL || (target != NULL && entry->target == NULL)
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        if (entry->thread != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, entry->thread);
        if (entry->target != NULL) (*jni_env)->DeleteWeakGlobalRef(jni_env, entry->target);
        free(entry);
        return 0;
    }
    pthread_mutex_lock(&g_thread_target_lock);
    prune_collected_thread_target_admissions(jni_env);
    ThreadTargetAdmission *previous = NULL;
    ThreadTargetAdmission *current = g_thread_target_admissions;
    while (current != NULL) {
        if ((*jni_env)->IsSameObject(jni_env, current->thread, thread)) {
            if (previous == NULL) {
                g_thread_target_admissions = current->next;
            } else {
                previous->next = current->next;
            }
            release_thread_target_admission(jni_env, current);
            break;
        }
        previous = current;
        current = current->next;
    }
    entry->next = g_thread_target_admissions;
    g_thread_target_admissions = entry;
    pthread_mutex_unlock(&g_thread_target_lock);
    return 1;
}

static void JNICALL native_before_thread_run(JNIEnv *jni_env, jclass gate_class, jobject thread, jobject target) {
    if (atomic_load(&g_runtime_policy_enabled) == 0) {
        return;
    }
    jthread current_thread_ref = NULL;
    jvmtiFrameInfo frames[3];
    jint frame_count = 0;
    int exact_run_entry = gate_class != NULL && g_gate_class != NULL
            && (*jni_env)->IsSameObject(jni_env, gate_class, g_gate_class)
            && current_thread(jni_env, &current_thread_ref)
            && capture_stack_prefix(current_thread_ref, frames, 3, 2, &frame_count)
            && method_frame_is_exact(
                    jni_env, frames[0], g_gate_before_thread_run_method, g_gate_class)
            && method_frame_is_exact(jni_env, frames[1], g_thread_run_method, g_thread_class);
    if (current_thread_ref != NULL) (*jni_env)->DeleteLocalRef(jni_env, current_thread_ref);
    if (!exact_run_entry || thread == NULL) {
        throw_security_exception(jni_env, "direct Thread.run target-gate invocation was rejected");
        return;
    }

    int found = 0;
    int target_matches = 0;
    pthread_mutex_lock(&g_thread_target_lock);
    ThreadTargetAdmission *previous = NULL;
    ThreadTargetAdmission *entry = g_thread_target_admissions;
    while (entry != NULL) {
        if ((*jni_env)->IsSameObject(jni_env, entry->thread, thread)) {
            if (previous == NULL) {
                g_thread_target_admissions = entry->next;
            } else {
                previous->next = entry->next;
            }
            found = 1;
            target_matches = entry->target_is_null
                    ? target == NULL
                    : target != NULL && entry->target != NULL
                            && (*jni_env)->IsSameObject(jni_env, entry->target, target);
            release_thread_target_admission(jni_env, entry);
            break;
        }
        previous = entry;
        entry = entry->next;
    }
    pthread_mutex_unlock(&g_thread_target_lock);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        target_matches = 0;
    }
    if (found && !target_matches) {
        log_line("RS_FABRIC_JVMTI_THREAD_TARGET_CHANGED_BEFORE_RUN_REJECTED");
        throw_security_exception(jni_env, "Thread.target changed after native start admission");
    }
}

static jboolean JNICALL native_arm_phase8_thread_start_failure(
        JNIEnv *jni_env, jclass observer_class, jobject thread) {
    if (thread == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)
            || !property_equals(jni_env, "rsfabric.phase8.probe", "thread")
            || atomic_load(&g_runtime_policy_enabled) == 0) {
        return JNI_FALSE;
    }
    jweak target = (*jni_env)->NewWeakGlobalRef(jni_env, thread);
    if (target == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    pthread_mutex_lock(&g_phase8_thread_start_failure_lock);
    if (g_phase8_thread_start_failure_target != NULL) {
        (*jni_env)->DeleteWeakGlobalRef(jni_env, g_phase8_thread_start_failure_target);
    }
    g_phase8_thread_start_failure_target = target;
    pthread_mutex_unlock(&g_phase8_thread_start_failure_lock);
    return JNI_TRUE;
}

static jboolean JNICALL native_thread_target_admission_present_for_probe(
        JNIEnv *jni_env, jclass observer_class, jobject thread) {
    if (thread == NULL || g_observer_class == NULL
            || !(*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class)
            || !property_equals(jni_env, "rsfabric.phase8.probe", "thread")) {
        return JNI_FALSE;
    }
    int found = 0;
    pthread_mutex_lock(&g_thread_target_lock);
    for (ThreadTargetAdmission *entry = g_thread_target_admissions; entry != NULL; entry = entry->next) {
        if ((*jni_env)->IsSameObject(jni_env, entry->thread, thread)) {
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_thread_target_lock);
    return found ? JNI_TRUE : JNI_FALSE;
}

static int consume_phase8_thread_start_failure(JNIEnv *jni_env, jobject thread) {
    int matches = 0;
    pthread_mutex_lock(&g_phase8_thread_start_failure_lock);
    if (g_phase8_thread_start_failure_target != NULL
            && (*jni_env)->IsSameObject(jni_env, g_phase8_thread_start_failure_target, thread)) {
        (*jni_env)->DeleteWeakGlobalRef(jni_env, g_phase8_thread_start_failure_target);
        g_phase8_thread_start_failure_target = NULL;
        matches = 1;
    }
    pthread_mutex_unlock(&g_phase8_thread_start_failure_lock);
    return matches;
}

static void JNICALL guarded_thread_start0(JNIEnv *jni_env, jobject thread) {
    if (atomic_load(&g_thread_start_gate_installed) == 0 || g_original_thread_start0 == NULL) {
        throw_security_exception(jni_env, "Thread.start0 has no installed runtime gate");
        return;
    }

    jthread current = NULL;
    int has_current = current_thread(jni_env, &current);
    int normal_thread_start = has_current && exact_thread_start0_entry(jni_env, current);
    if (current != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, current);
    }
    if (normal_thread_start) {
        if (atomic_load(&g_runtime_policy_enabled) != 0) {
            if (g_runtime_transformer == NULL || g_runtime_transformer_check_thread_method == NULL) {
                throw_security_exception(jni_env, "native Thread.start policy is unavailable");
                return;
            }
            jobject target = thread == NULL || g_thread_target_field == NULL
                    ? NULL
                    : (*jni_env)->GetObjectField(jni_env, thread, g_thread_target_field);
            if ((*jni_env)->ExceptionCheck(jni_env)) {
                return;
            }
            ++g_authenticated_thread_start_transaction_depth;
            jboolean rejected = (*jni_env)->CallBooleanMethod(
                    jni_env,
                    g_runtime_transformer,
                    g_runtime_transformer_check_thread_method,
                    thread,
                    target);
            --g_authenticated_thread_start_transaction_depth;
            if ((*jni_env)->ExceptionCheck(jni_env)) {
                if (target != NULL) (*jni_env)->DeleteLocalRef(jni_env, target);
                return;
            }
            if (rejected == JNI_TRUE) {
                if (target != NULL) (*jni_env)->DeleteLocalRef(jni_env, target);
                signal_runtime_thread_violation("native policy rejected an untrusted Thread.start");
                throw_security_exception(jni_env, "Thread.start was rejected by the native runtime policy");
                return;
            }
            if (!record_approved_thread_target(jni_env, thread, target)) {
                if (target != NULL) (*jni_env)->DeleteLocalRef(jni_env, target);
                throw_security_exception(jni_env, "native Thread.run target snapshot could not be recorded");
                return;
            }
            log_line("RS_FABRIC_JVMTI_THREAD_TARGET_SNAPSHOT_RECORDED");
            if (target != NULL) (*jni_env)->DeleteLocalRef(jni_env, target);
            if (consume_phase8_thread_start_failure(jni_env, thread)) {
                throw_security_exception(jni_env, "Phase 8 injected Thread.start0 failure after admission");
            } else {
                g_original_thread_start0(jni_env, thread);
            }
            /* Roll back from the same pending-JNI-exception path as a real JVM start0 failure. */
            if ((*jni_env)->ExceptionCheck(jni_env) && atomic_load(&g_runtime_policy_enabled) != 0) {
                remove_thread_target_admission_preserving_pending_exception(jni_env, thread);
            }
            return;
        }
        g_original_thread_start0(jni_env, thread);
        return;
    }

    log_line("RS_FABRIC_JVMTI_DIRECT_THREAD_START0_REJECTED");
    if (g_gate_class != NULL && g_gate_before_thread_start_method != NULL && thread != NULL) {
        jobject target = (*jni_env)->GetObjectField(jni_env, thread, g_thread_target_field);
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            (*jni_env)->CallStaticVoidMethod(
                    jni_env, g_gate_class, g_gate_before_thread_start_method, thread, target);
        }
        if (target != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, target);
        }
    }
    if (!(*jni_env)->ExceptionCheck(jni_env)) {
        throw_security_exception(jni_env, "direct Thread.start0 invocation bypassed Thread.start policy");
    }
}

static int resolve_pinned_jvm_start_thread(JNIEnv *jni_env) {
    if (!property_equals(jni_env, "java.runtime.version", "17.0.20.1+1")
            || !property_equals(jni_env, "java.vm.vendor", "Eclipse Adoptium")
            || !property_equals(jni_env, "os.name", "Linux")
            || !property_equals(jni_env, "os.arch", "amd64")) {
        return 0;
    }
    jstring key = (*jni_env)->NewStringUTF(jni_env, "java.home");
    if (key == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    jstring home_value = (jstring) (*jni_env)->CallStaticObjectMethod(
            jni_env, g_system_class, g_system_get_property_method, key);
    if (home_value == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, key);
        return 0;
    }
    (*jni_env)->DeleteLocalRef(jni_env, key);
    const char *home = (*jni_env)->GetStringUTFChars(jni_env, home_value, NULL);
    if (home == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, home_value);
        clear_exception(jni_env);
        return 0;
    }
    char expected_path[PATH_MAX];
    int path_length = snprintf(
            expected_path, sizeof(expected_path), "%s/lib/server/libjvm.so", home);
    (*jni_env)->ReleaseStringUTFChars(jni_env, home_value, home);
    (*jni_env)->DeleteLocalRef(jni_env, home_value);
    char expected_real_path[PATH_MAX];
    char symbol_real_path[PATH_MAX];
    if (path_length <= 0 || (size_t) path_length >= sizeof(expected_path)
            || realpath(expected_path, expected_real_path) == NULL) {
        return 0;
    }
    // The embedded runtime loads libjvm through JavaVM::with_libjvm, which keeps
    // the library local to that dlopen scope. RTLD_DEFAULT therefore does not
    // see its exported JNI symbols even though the pinned VM exports
    // JVM_StartThread. Reopen the already loaded, canonical libjvm by its exact
    // path and resolve the symbol from that handle; RTLD_NOLOAD ensures this
    // cannot load a second VM library into the process.
    void *jvm_library = dlopen(expected_real_path, RTLD_NOW | RTLD_NOLOAD | RTLD_LOCAL);
    if (jvm_library == NULL) {
        return 0;
    }
    void *symbol = dlsym(jvm_library, "JVM_StartThread");
    Dl_info symbol_info;
    if (symbol == NULL || dladdr(symbol, &symbol_info) == 0 || symbol_info.dli_fname == NULL
            || realpath(symbol_info.dli_fname, symbol_real_path) == NULL
            || strcmp(expected_real_path, symbol_real_path) != 0) {
        dlclose(jvm_library);
        return 0;
    }
    g_jvm_library = jvm_library;
    g_original_thread_start0 = (ThreadStart0Function) symbol;
    return 1;
}

static int is_knot_class_loader(JNIEnv *jni_env, jobject loader) {
    if (loader == NULL) {
        return 0;
    }
    jclass actual_class = (*jni_env)->GetObjectClass(jni_env, loader);
    if (actual_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return -1;
    }
    char *signature = NULL;
    int signature_available = (*g_jvmti)->GetClassSignature(g_jvmti, actual_class, &signature, NULL)
            == JVMTI_ERROR_NONE;
    int exact_name = signature_available && signature != NULL
            && strcmp(signature, KNOT_CLASS_LOADER_CLASS_SIGNATURE) == 0;
    if (signature != NULL) {
        (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) signature);
    }
    int matches = 0;
    if (g_knot_class_loader_class != NULL) {
        matches = (*jni_env)->IsInstanceOf(jni_env, loader, g_knot_class_loader_class) ? 1 : 0;
    } else if (exact_name) {
        matches = -1;
    }
    (*jni_env)->DeleteLocalRef(jni_env, actual_class);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return -1;
    }
    return matches;
}

static int trusted_classloader_definition_chain(
        JNIEnv *jni_env, jobject loader, jstring name, jmethodID native_method, int direct_buffer) {
    jthread thread = NULL;
    jvmtiFrameInfo frames[5];
    jint frame_count = 0;
    if (!current_thread(jni_env, &thread)
            || !capture_stack_prefix(thread, frames, 5, 2, &frame_count)) {
        if (thread != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, thread);
        }
        return 0;
    }
    int frame0_matches = method_frame_is_exact(jni_env, frames[0], native_method, g_class_loader_class);
    int frame1_matches = method_frame_is_exact(
            jni_env,
            frames[1],
            direct_buffer ? g_class_loader_define_buffer_method : g_class_loader_define_bytes_method,
            g_class_loader_class);
    int wrapper_matches = frame0_matches && frame1_matches;
    int knot_loader = is_knot_class_loader(jni_env, loader);
    int normal_knot_chain = 1;
    int authorized_proxy_chain = 0;
    int frame2_matches = 0;
    int frame3_matches = 0;
    int frame4_matches = 0;
    if (knot_loader != 0) {
        frame2_matches = frame_count >= 3 && method_frame_is_exact(
                jni_env, frames[2], g_secure_class_loader_define_bytes_method,
                g_secure_class_loader_class);
        frame3_matches = frame_count >= 4 && method_frame_is_exact(
                jni_env, frames[3], g_knot_define_class_fwd_method, g_knot_class_loader_class);
        frame4_matches = frame_count >= 5 && method_frame_is_exact(
                jni_env, frames[4], g_knot_try_load_class_method, g_knot_class_delegate_class);
        normal_knot_chain = knot_loader == 1 && !direct_buffer && frame_count >= 5
                && frame2_matches && frame3_matches && frame4_matches;
        authorized_proxy_chain = knot_loader == 1 && !direct_buffer
                && native_method == g_native_define_class1_method
                && jdk_proxy_name_matches(jni_env, name)
                && exact_jdk_proxy_builder_definition_chain(jni_env, thread);
        if (authorized_proxy_chain) {
            log_jdk_proxy_admitted();
        }
    }
    (*jni_env)->DeleteLocalRef(jni_env, thread);
    return knot_loader == 1
            && ((wrapper_matches && normal_knot_chain) || authorized_proxy_chain);
}

static jclass JNICALL guarded_define_class1_impl(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jstring source) {
    if (atomic_load(&g_java_gate_enforced) != 0 && name != NULL) {
        const char *binary_name = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
        if (binary_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
        } else {
            int generated_species = is_jdk_bound_method_handle_species_name(binary_name, '.');
            (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
            if ((*jni_env)->ExceptionCheck(jni_env)) {
                clear_exception(jni_env);
                generated_species = 0;
            }
            if (generated_species) {
                jthread thread = NULL;
                jsize byte_count = bytes == NULL
                        ? -1
                        : (*jni_env)->GetArrayLength(jni_env, bytes);
                int trusted = loader == NULL && offset == 0 && byte_count >= 128 && byte_count <= 8192
                        && length == byte_count && protection_domain == NULL
                        && jstring_equals_utf8(
                                jni_env, source, "_ClassSpecializer_generateConcreteSpeciesCode")
                        && current_thread(jni_env, &thread)
                        && exact_jdk_bound_method_handle_species_definition_chain(jni_env, thread);
                if (thread != NULL) (*jni_env)->DeleteLocalRef(jni_env, thread);
                if (trusted && !(*jni_env)->ExceptionCheck(jni_env)) {
                    return g_original_define_class1(
                            jni_env,
                            class_loader_class,
                            loader,
                            name,
                            bytes,
                            offset,
                            length,
                            protection_domain,
                            source);
                }
                clear_exception(jni_env);
                signal_runtime_violation(
                        jni_env, 0, "unverified bootstrap BoundMethodHandle species definition");
                throw_security_exception(
                        jni_env, "BoundMethodHandle species definition did not use the pinned JDK generator");
                return NULL;
            }
        }
    }

    int knot_loader = is_knot_class_loader(jni_env, loader);
    if (knot_loader == 0) {
        if (atomic_load(&g_java_gate_enforced) == 0) {
            return g_original_define_class1(
                    jni_env, class_loader_class, loader, name, bytes, offset, length, protection_domain, source);
        }
        jthread thread = NULL;
        int has_thread = current_thread(jni_env, &thread);
        const char *binary_name = NULL;
        if (name != NULL) {
            binary_name = (*jni_env)->GetStringUTFChars(jni_env, name, NULL);
            if (binary_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
                clear_exception(jni_env);
                binary_name = NULL;
            }
        }
        int proxy_name_matches = binary_name != NULL && is_jdk_proxy_internal_name(binary_name, '.');
        int proxy_chain_matches = has_thread && proxy_name_matches
                && exact_jdk_proxy_builder_definition_chain(jni_env, thread);
        int authorized_proxy = proxy_chain_matches;
        if (authorized_proxy) {
            log_jdk_proxy_admitted();
        }
        int reflection_accessor_name = binary_name != NULL
                && is_jdk_reflection_accessor_name(binary_name, '.');
        int authorized_reflection_accessor = has_thread && reflection_accessor_name
                && exact_jdk_reflection_accessor_definition_chain(jni_env, thread);
        if (authorized_reflection_accessor) {
            log_jdk_reflection_accessor_admitted();
        }
        if (binary_name != NULL) {
            (*jni_env)->ReleaseStringUTFChars(jni_env, name, binary_name);
        }
        int standard_wrapper = has_thread && exact_classloader_define_wrapper(
                jni_env, thread, g_native_define_class1_method, 0);
        if (thread != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, thread);
        }
        if (!authorized_proxy && !authorized_reflection_accessor && !standard_wrapper) {
            log_classloader_definition_stack(jni_env, "ClassLoader.defineClass1", name);
            signal_runtime_violation(
                    jni_env, 0, "direct ClassLoader.defineClass1 bypassed the origin transformer");
            throw_security_exception(
                    jni_env, "direct ClassLoader.defineClass1 is not an authorized class-loading path");
            return NULL;
        }
        if (native_runtime_class_definition_rejected(
                    jni_env,
                    loader,
                    name,
                    bytes,
                    offset,
                    length,
                    protection_domain,
                    authorized_proxy || authorized_reflection_accessor)) {
            log_native_class_definition_rejection(jni_env, name);
            signal_runtime_violation(jni_env, 0, "native ClassLoader sink rejected an unplanned class definition");
            throw_class_format_error(jni_env, "class definition was rejected by the native runtime origin policy");
            return NULL;
        }
        return g_original_define_class1(
                jni_env, class_loader_class, loader, name, bytes, offset, length, protection_domain, source);
    }
    if (!trusted_classloader_definition_chain(
            jni_env, loader, name, g_native_define_class1_method, 0)
            || knot_loader != 1) {
        if (knot_loader == 1) {
            log_classloader_definition_stack(jni_env, "ClassLoader.defineClass1", name);
        }
        signal_runtime_violation(jni_env, 0, "direct ClassLoader.defineClass1 bypassed Knot class loading");
        throw_security_exception(jni_env, "direct ClassLoader.defineClass1 invocation is not an authorized Knot definition");
        return NULL;
    }
    if (native_runtime_class_definition_rejected(
                jni_env, loader, name, bytes, offset, length, protection_domain, 0)) {
        log_native_class_definition_rejection(jni_env, name);
        signal_runtime_violation(jni_env, 0, "native Knot sink rejected an unplanned class definition");
        throw_class_format_error(jni_env, "class definition was rejected by the native runtime origin policy");
        return NULL;
    }
    return g_original_define_class1(
            jni_env, class_loader_class, loader, name, bytes, 0, length, protection_domain, source);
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
    int admission = begin_definition_admission();
    if (admission < 0) {
        throw_security_exception(jni_env, "class definition was rejected after the runtime gate closed");
        return NULL;
    }
    jbyteArray caller_bytes = bytes;
    jint caller_offset = offset;
    jbyteArray snapshot = NULL;
    if (runtime_class_definition_snapshot_required()) {
        snapshot = snapshot_class_definition_slice(jni_env, bytes, offset, length);
        if (snapshot == NULL) {
            if (!(*jni_env)->ExceptionCheck(jni_env)) {
                throw_class_format_error(jni_env, "class definition bytes could not be snapshotted");
            }
            if (admission > 0) {
                end_definition_admission();
            }
            return NULL;
        }
        bytes = snapshot;
        offset = 0;
    }
    Phase8MutationContext mutation_context = {
            caller_bytes, PHASE8_MUTATION_BYTE_ARRAY, caller_offset, length};
    Phase8MutationContext *previous_mutation_context = g_phase8_mutation_context;
    if (caller_bytes != NULL && phase8_mutation_target_matches(jni_env, name)) {
        g_phase8_mutation_context = &mutation_context;
    }
    jclass result = guarded_define_class1_impl(
            jni_env,
            class_loader_class,
            loader,
            name,
            bytes,
            offset,
            length,
            protection_domain,
            source);
    g_phase8_mutation_context = previous_mutation_context;
    if (snapshot != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, snapshot);
    }
    if (admission > 0) {
        end_definition_admission();
    }
    return result;
}

static jclass JNICALL guarded_define_class2_impl(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jstring name,
        jobject byte_buffer,
        jint offset,
        jint length,
        jobject protection_domain,
        jstring source) {
    int knot_loader = is_knot_class_loader(jni_env, loader);
    if (knot_loader == 0) {
        if (atomic_load(&g_java_gate_enforced) != 0) {
            jthread thread = NULL;
            int authorized = current_thread(jni_env, &thread)
                    && exact_classloader_define_wrapper(
                            jni_env, thread, g_native_define_class2_method, 1);
            if (thread != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, thread);
            }
            if (!authorized) {
                signal_runtime_violation(
                        jni_env, 0, "direct ClassLoader.defineClass2 bypassed the origin transformer");
                throw_security_exception(
                        jni_env, "direct ClassLoader.defineClass2 is not an authorized class-loading path");
                return NULL;
            }
        }
        if (native_runtime_buffer_definition_rejected(
                    jni_env, loader, name, byte_buffer, offset, length, protection_domain)) {
            signal_runtime_violation(jni_env, 0, "native ClassLoader buffer sink rejected a class definition");
            throw_class_format_error(jni_env, "class definition was rejected by the native runtime origin policy");
            return NULL;
        }
        return g_original_define_class2(
                jni_env, class_loader_class, loader, name, byte_buffer,
                offset, length, protection_domain, source);
    }
    if (!trusted_classloader_definition_chain(
            jni_env, loader, name, g_native_define_class2_method, 1)
            || knot_loader != 1) {
        if (knot_loader == 1) {
            log_classloader_definition_stack(jni_env, "ClassLoader.defineClass2", name);
        }
        signal_runtime_violation(jni_env, 0, "direct ClassLoader.defineClass2 bypassed Knot class loading");
        throw_security_exception(jni_env, "direct ClassLoader.defineClass2 invocation is not an authorized Knot definition");
        return NULL;
    }
    if (native_runtime_buffer_definition_rejected(
                jni_env, loader, name, byte_buffer, offset, length, protection_domain)) {
        signal_runtime_violation(jni_env, 0, "native Knot buffer sink rejected a class definition");
        throw_class_format_error(jni_env, "class definition was rejected by the native runtime origin policy");
        return NULL;
    }
    return g_original_define_class2(
            jni_env, class_loader_class, loader, name, byte_buffer,
            0, length, protection_domain, source);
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
    int admission = begin_definition_admission();
    if (admission < 0) {
        throw_security_exception(jni_env, "class definition was rejected after the runtime gate closed");
        return NULL;
    }
    jobject caller_buffer = byte_buffer;
    jint caller_offset = offset;
    jobject stable_buffer = NULL;
    unsigned char *snapshot = NULL;
    if (runtime_class_definition_snapshot_required()) {
        stable_buffer = snapshot_direct_class_definition_buffer(
                jni_env, byte_buffer, offset, length, &snapshot);
        if (stable_buffer == NULL) {
            if (!(*jni_env)->ExceptionCheck(jni_env)) {
                throw_class_format_error(jni_env, "direct class definition bytes could not be snapshotted");
            }
            if (admission > 0) {
                end_definition_admission();
            }
            return NULL;
        }
        byte_buffer = stable_buffer;
        offset = 0;
    }
    Phase8MutationContext mutation_context = {
            caller_buffer, PHASE8_MUTATION_DIRECT_BUFFER, caller_offset, length};
    Phase8MutationContext *previous_mutation_context = g_phase8_mutation_context;
    if (caller_buffer != NULL && phase8_mutation_target_matches(jni_env, name)) {
        g_phase8_mutation_context = &mutation_context;
    }
    jclass result = guarded_define_class2_impl(
            jni_env,
            class_loader_class,
            loader,
            name,
            byte_buffer,
            offset,
            length,
            protection_domain,
            source);
    g_phase8_mutation_context = previous_mutation_context;
    if (stable_buffer != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, stable_buffer);
    }
    free(snapshot);
    if (admission > 0) {
        end_definition_admission();
    }
    return result;
}

static jclass JNICALL guarded_define_class0_impl(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jclass lookup_class,
        jstring name,
        jbyteArray class_bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    jthread thread = NULL;
    DefinitionTicket *ticket = current_ticket_stack(jni_env, &thread);
    int sink_chain_matches = thread != NULL && exact_native_sink_chain(jni_env, thread);

    if (atomic_load(&g_java_gate_enforced) == 0) {
        if (sink_chain_matches) {
            if (thread != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, thread);
            }
            return g_original_define_class0(
                    jni_env,
                    class_loader_class,
                    loader,
                    lookup_class,
                    name,
                    class_bytes,
                    offset,
                    length,
                    protection_domain,
                    initialize,
                    flags,
                    class_data);
        }
        signal_runtime_violation(jni_env, flags, "startup call did not use the pinned JDK path");
        if (thread != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, thread);
        }
        throw_security_exception(jni_env, "unverified startup ClassLoader.defineClass0 call");
        return NULL;
    }

    if (!sink_chain_matches || !ticket_matches_native_arguments(
                                        jni_env,
                                        ticket,
                                        loader,
                                        lookup_class,
                                        name,
                                        class_bytes,
                                        offset,
                                        length,
                                        protection_domain,
                                        initialize,
                                        flags,
                                        class_data)) {
        if (thread != NULL) {
            clear_current_ticket_stack(jni_env, thread);
            (*jni_env)->DeleteLocalRef(jni_env, thread);
        }
        signal_runtime_violation(jni_env, flags, "missing, stale, or mismatched one-shot ticket");
        throw_security_exception(
                jni_env,
                "direct ClassLoader.defineClass0 bypassed the approved ClassDefiner invocation");
        return NULL;
    }

    DefinitionTicket *remaining = ticket->next;
    if ((*g_jvmti)->SetThreadLocalStorage(g_jvmti, thread, remaining) != JVMTI_ERROR_NONE) {
        clear_current_ticket_stack(jni_env, thread);
        (*jni_env)->DeleteLocalRef(jni_env, thread);
        signal_runtime_violation(jni_env, flags, "could not consume one-shot ticket");
        throw_security_exception(jni_env, "native class-definition ticket could not be consumed");
        return NULL;
    }
    (*jni_env)->DeleteLocalRef(jni_env, thread);

    jbyteArray authorized_bytes = (*jni_env)->NewByteArray(jni_env, ticket->byte_count);
    if (authorized_bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        release_ticket(jni_env, ticket);
        return NULL;
    }
    (*jni_env)->SetByteArrayRegion(
            jni_env, authorized_bytes, 0, ticket->byte_count, ticket->byte_snapshot);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->DeleteLocalRef(jni_env, authorized_bytes);
        release_ticket(jni_env, ticket);
        return NULL;
    }

    jclass result = g_original_define_class0(
            jni_env,
            class_loader_class,
            loader,
            lookup_class,
            name,
            authorized_bytes,
            0,
            ticket->byte_count,
            protection_domain,
            initialize,
            flags,
            class_data);
    (*jni_env)->DeleteLocalRef(jni_env, authorized_bytes);
    release_ticket(jni_env, ticket);
    return result;
}

static jclass JNICALL guarded_define_class0(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jclass lookup_class,
        jstring name,
        jbyteArray class_bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data) {
    int admission = begin_definition_admission();
    if (admission < 0) {
        throw_security_exception(jni_env, "class definition was rejected after the runtime gate closed");
        return NULL;
    }
    jclass result = guarded_define_class0_impl(
            jni_env,
            class_loader_class,
            loader,
            lookup_class,
            name,
            class_bytes,
            offset,
            length,
            protection_domain,
            initialize,
            flags,
            class_data);
    if (admission > 0) {
        end_definition_admission();
    }
    return result;
}

static int property_equals(JNIEnv *jni_env, const char *name, const char *expected) {
    if (g_system_get_property_method == NULL || g_system_class == NULL) {
        return 0;
    }
    jstring key = (*jni_env)->NewStringUTF(jni_env, name);
    if (key == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    jstring value = (jstring) (*jni_env)->CallStaticObjectMethod(
            jni_env, g_system_class, g_system_get_property_method, key);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, key);
        return 0;
    }
    (*jni_env)->DeleteLocalRef(jni_env, key);
    if (value == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    const char *actual = (*jni_env)->GetStringUTFChars(jni_env, value, NULL);
    int matches = actual != NULL && strcmp(actual, expected) == 0;
    if (actual != NULL) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, value, actual);
    }
    (*jni_env)->DeleteLocalRef(jni_env, value);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return matches;
}

static int java_home_path(JNIEnv *jni_env, char *path, size_t capacity) {
    jstring key = (*jni_env)->NewStringUTF(jni_env, "java.home");
    if (key == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    jstring value = (jstring) (*jni_env)->CallStaticObjectMethod(
            jni_env, g_system_class, g_system_get_property_method, key);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, key);
        return 0;
    }
    (*jni_env)->DeleteLocalRef(jni_env, key);
    if (value == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    const char *home = (*jni_env)->GetStringUTFChars(jni_env, value, NULL);
    if (home == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, value);
        clear_exception(jni_env);
        return 0;
    }
    int length = snprintf(path, capacity, "%s/lib/libjava.so", home);
    (*jni_env)->ReleaseStringUTFChars(jni_env, value, home);
    (*jni_env)->DeleteLocalRef(jni_env, value);
    return length > 0 && (size_t) length < capacity;
}

static void *resolve_java_define_class0(JNIEnv *jni_env) {
    char expected_library[PATH_MAX];
    char expected_real_path[PATH_MAX];
    if (!java_home_path(jni_env, expected_library, sizeof(expected_library))
            || realpath(expected_library, expected_real_path) == NULL) {
        return NULL;
    }
    g_java_library = dlopen(expected_real_path, RTLD_NOW | RTLD_LOCAL);
    if (g_java_library == NULL) {
        return NULL;
    }
    void *symbol = dlsym(g_java_library, "Java_java_lang_ClassLoader_defineClass0");
    if (symbol == NULL) {
        return NULL;
    }
    Dl_info symbol_info;
    char symbol_real_path[PATH_MAX];
    if (dladdr(symbol, &symbol_info) == 0 || symbol_info.dli_fname == NULL
            || realpath(symbol_info.dli_fname, symbol_real_path) == NULL
            || strcmp(expected_real_path, symbol_real_path) != 0) {
        return NULL;
    }
    return symbol;
}

static void *resolve_java_library_symbol(const char *name) {
    if (g_java_library == NULL || g_original_define_class0 == NULL) {
        return NULL;
    }
    void *reference_symbol = (void *) g_original_define_class0;
    void *symbol = dlsym(g_java_library, name);
    Dl_info reference_info;
    Dl_info symbol_info;
    char reference_real_path[PATH_MAX];
    char symbol_real_path[PATH_MAX];
    if (symbol == NULL
            || dladdr(reference_symbol, &reference_info) == 0
            || reference_info.dli_fname == NULL
            || dladdr(symbol, &symbol_info) == 0
            || symbol_info.dli_fname == NULL
            || realpath(reference_info.dli_fname, reference_real_path) == NULL
            || realpath(symbol_info.dli_fname, symbol_real_path) == NULL
            || strcmp(reference_real_path, symbol_real_path) != 0) {
        return NULL;
    }
    return symbol;
}

static int cache_class_loader_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(
                jni_env, prepared_class, &g_class_loader_class, "java.lang.ClassLoader")) {
        return 0;
    }
    g_native_define_class0_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_class_loader_class,
            "defineClass0",
            DEFINE_CLASS0_METHOD_SIGNATURE);
    g_native_define_class1_method = (*jni_env)->GetStaticMethodID(
            jni_env, g_class_loader_class, "defineClass1", DEFINE_CLASS1_METHOD_SIGNATURE);
    g_native_define_class2_method = (*jni_env)->GetStaticMethodID(
            jni_env, g_class_loader_class, "defineClass2", DEFINE_CLASS2_METHOD_SIGNATURE);
    g_class_loader_define_bytes_method = (*jni_env)->GetMethodID(
            jni_env, g_class_loader_class, "defineClass", CLASS_LOADER_DEFINE_BYTES_METHOD_SIGNATURE);
    g_class_loader_define_buffer_method = (*jni_env)->GetMethodID(
            jni_env, g_class_loader_class, "defineClass", CLASS_LOADER_DEFINE_BUFFER_METHOD_SIGNATURE);
    g_class_loader_get_platform_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_class_loader_class,
            "getPlatformClassLoader",
            "()Ljava/lang/ClassLoader;");
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return g_native_define_class0_method != NULL && g_native_define_class1_method != NULL
            && g_native_define_class2_method != NULL && g_class_loader_define_bytes_method != NULL
            && g_class_loader_define_buffer_method != NULL
            && g_class_loader_get_platform_method != NULL;
}

static int cache_secure_class_loader_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(
                jni_env, prepared_class, &g_secure_class_loader_class, "java.security.SecureClassLoader")) {
        return 0;
    }
    g_secure_class_loader_define_bytes_method = (*jni_env)->GetMethodID(
            jni_env,
            g_secure_class_loader_class,
            "defineClass",
            SECURE_CLASS_LOADER_DEFINE_BYTES_METHOD_SIGNATURE);
    return g_secure_class_loader_define_bytes_method != NULL && !(*jni_env)->ExceptionCheck(jni_env);
}

static int cache_knot_class_loader_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_system_runtime_class(
                jni_env, prepared_class, &g_knot_class_loader_class, "KnotClassLoader")) {
        return 0;
    }
    g_knot_define_class_fwd_method = (*jni_env)->GetMethodID(
            jni_env,
            g_knot_class_loader_class,
            "defineClassFwd",
            KNOT_DEFINE_CLASS_FWD_METHOD_SIGNATURE);
    return g_knot_define_class_fwd_method != NULL && !(*jni_env)->ExceptionCheck(jni_env);
}

static int cache_knot_class_delegate(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_system_runtime_class(
                jni_env, prepared_class, &g_knot_class_delegate_class, "KnotClassDelegate")) {
        return 0;
    }
    g_knot_try_load_class_method = (*jni_env)->GetMethodID(
            jni_env,
            g_knot_class_delegate_class,
            "tryLoadClass",
            KNOT_TRY_LOAD_CLASS_METHOD_SIGNATURE);
    return g_knot_try_load_class_method != NULL && !(*jni_env)->ExceptionCheck(jni_env);
}

static int cache_thread_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(jni_env, prepared_class, &g_thread_class, "java.lang.Thread")) {
        return 0;
    }
    g_thread_start0_method = (*jni_env)->GetMethodID(jni_env, g_thread_class, "start0", "()V");
    g_thread_start_method = (*jni_env)->GetMethodID(jni_env, g_thread_class, "start", "()V");
    g_thread_run_method = (*jni_env)->GetMethodID(jni_env, g_thread_class, "run", "()V");
    g_thread_target_field = (*jni_env)->GetFieldID(
            jni_env, g_thread_class, "target", "Ljava/lang/Runnable;");
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return g_thread_start0_method != NULL && g_thread_start_method != NULL
            && g_thread_run_method != NULL
            && g_thread_target_field != NULL;
}

static int cache_class_definer_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(
                jni_env, prepared_class, &g_class_definer_class, "Lookup.ClassDefiner")) {
        return 0;
    }
    g_class_definer_define_method = (*jni_env)->GetMethodID(
            jni_env,
            g_class_definer_class,
            "defineClass",
            CLASS_DEFINER_METHOD_SIGNATURE);
    g_class_definer_simple_define_method = (*jni_env)->GetMethodID(
            jni_env,
            g_class_definer_class,
            "defineClass",
            CLASS_DEFINER_SIMPLE_METHOD_SIGNATURE);
    g_definer_lookup_field = (*jni_env)->GetFieldID(
            jni_env,
            g_class_definer_class,
            "lookup",
            "Ljava/lang/invoke/MethodHandles$Lookup;");
    g_definer_name_field = (*jni_env)->GetFieldID(
            jni_env, g_class_definer_class, "name", "Ljava/lang/String;");
    g_definer_bytes_field = (*jni_env)->GetFieldID(jni_env, g_class_definer_class, "bytes", "[B");
    g_definer_flags_field = (*jni_env)->GetFieldID(jni_env, g_class_definer_class, "classFlags", "I");
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return g_class_definer_define_method != NULL && g_class_definer_simple_define_method != NULL
            && g_definer_lookup_field != NULL
            && g_definer_name_field != NULL && g_definer_bytes_field != NULL && g_definer_flags_field != NULL;
}

static int cache_bind_caller_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!ensure_class_loader_method(jni_env)) {
        return 0;
    }
    if (!cache_bootstrap_class(
                jni_env, prepared_class, &g_bind_caller_class, "MethodHandleImpl.BindCaller")) {
        return 0;
    }
    g_bind_caller_template_field = (*jni_env)->GetStaticFieldID(
            jni_env, g_bind_caller_class, "INJECTED_INVOKER_TEMPLATE", "[B");
    g_bind_caller_make_injected_invoker_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_bind_caller_class,
            "makeInjectedInvoker",
            BIND_CALLER_INVOKER_METHOD_SIGNATURE);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return g_bind_caller_template_field != NULL && g_bind_caller_make_injected_invoker_method != NULL;
}

static int cache_bind_caller_cache_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(
                jni_env, prepared_class, &g_bind_caller_cache_class, "MethodHandleImpl.BindCaller cache")) {
        return 0;
    }
    g_bind_caller_compute_value_method = (*jni_env)->GetMethodID(
            jni_env,
            g_bind_caller_cache_class,
            "computeValue",
            BIND_CALLER_INVOKER_METHOD_SIGNATURE);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return g_bind_caller_compute_value_method != NULL;
}

static int cache_system_jla_implementation(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(
                jni_env, prepared_class, &g_system_jla_implementation_class, "System$2")) {
        return 0;
    }
    g_system_define_class_method = (*jni_env)->GetMethodID(
            jni_env,
            g_system_jla_implementation_class,
            "defineClass",
            SYSTEM_DEFINE_CLASS_METHOD_SIGNATURE);
    return g_system_define_class_method != NULL && !(*jni_env)->ExceptionCheck(jni_env);
}

static int cache_gate_class(JNIEnv *jni_env, jclass prepared_class) {
    if (!cache_bootstrap_class(jni_env, prepared_class, &g_gate_class, "RuntimeThreadStartGate")) {
        return 0;
    }
    g_gate_before_definition_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_gate_class,
            "beforeClassDefinition",
            "(Ljava/lang/Object;Ljava/lang/invoke/MethodHandles$Lookup;[BLjava/lang/String;IZLjava/lang/Object;)V");
    g_gate_after_definition_method = (*jni_env)->GetStaticMethodID(
            jni_env, g_gate_class, "afterClassDefinition", "(Ljava/lang/Object;)V");
    g_gate_before_thread_run_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            g_gate_class,
            "beforeThreadRun",
            "(Ljava/lang/Thread;Ljava/lang/Runnable;)V");
    g_gate_before_thread_start_method = (*jni_env)->GetStaticMethodID(
            jni_env, g_gate_class, "beforeThreadStart", "(Ljava/lang/Thread;Ljava/lang/Runnable;)V");
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    JNINativeMethod methods[] = {
        {"beforeThreadRun", "(Ljava/lang/Thread;Ljava/lang/Runnable;)V", (void *) native_before_thread_run}};
    if ((*jni_env)->RegisterNatives(jni_env, g_gate_class, methods, 1) != JNI_OK
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return 0;
    }
    return g_gate_before_definition_method != NULL && g_gate_after_definition_method != NULL
            && g_gate_before_thread_start_method != NULL
            && g_gate_before_thread_run_method != NULL;
}

static jboolean JNICALL native_class_definition_gate_available(JNIEnv *jni_env, jclass observer_class) {
    (void) jni_env;
    (void) observer_class;
    return atomic_load(&g_native_gate_installed) != 0
                    && atomic_load(&g_native_gate_install_failed) == 0
                    && atomic_load(&g_observer_callback_installed) != 0
                    && atomic_load(&g_native_bind_event_enabled) != 0
                    && atomic_load(&g_class_load_hook_enabled) != 0
            ? JNI_TRUE
            : JNI_FALSE;
}

static int authenticated_server_stopped_lifecycle_call(
        JNIEnv *jni_env, jclass observer_class, const char *native_method_name) {
    jthread current = NULL;
    jvmtiFrameInfo frames[64];
    jint frame_count = 0;
    jobject observer_loader = NULL;
    int authorized_caller = current_thread(jni_env, &current)
            && capture_stack_prefix(current, frames, 64, 4, &frame_count)
            && observer_class != NULL
            && (*jni_env)->IsSameObject(jni_env, observer_class, g_observer_class);
    if (authorized_caller) {
        observer_loader = (*jni_env)->CallObjectMethod(jni_env, g_observer_class, g_class_loader_method);
        authorized_caller = observer_loader != NULL && !(*jni_env)->ExceptionCheck(jni_env)
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[0],
                        OBSERVER_CLASS_SIGNATURE,
                        native_method_name,
                        "()Z",
                        observer_loader)
                && method_frame_matches_class_and_loader(
                        jni_env,
                        frames[1],
                        OBSERVER_CLASS_SIGNATURE,
                        "disarmRuntimeGuard",
                        "()V",
                        observer_loader);
    }
    int lifecycle_wrapper = -1;
    int server_stop_caller = -1;
    for (jint index = 2; authorized_caller && index < frame_count; ++index) {
        if (lifecycle_wrapper < 0 && method_frame_matches_class_and_loader(
                                             jni_env,
                                             frames[index],
                                             "Ldev/rsfabric/bridge/Phase4NativeEventBridge;",
                                             "invokeRuntimeObserverLifecycle",
                                             "(Ljava/lang/String;)V",
                                             observer_loader)) {
            lifecycle_wrapper = index;
            continue;
        }
        if (lifecycle_wrapper >= 0 && method_frame_matches_class_and_loader(
                                              jni_env,
                                              frames[index],
                                              "Ldev/rsfabric/bridge/Phase4NativeEventBridge;",
                                              "serverStopped",
                                              "(Ljava/lang/Object;)V",
                                              observer_loader)) {
            server_stop_caller = index;
            break;
        }
    }
    authorized_caller = authorized_caller && lifecycle_wrapper >= 0 && server_stop_caller > lifecycle_wrapper;
    if (observer_loader != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, observer_loader);
    }
    if (current != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, current);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        authorized_caller = 0;
    }
    return authorized_caller;
}

static jboolean JNICALL native_close_and_drain_class_definitions(JNIEnv *jni_env, jclass observer_class) {
    if (atomic_load(&g_java_gate_enforced) == 0) {
        return JNI_TRUE;
    }
    if (!authenticated_server_stopped_lifecycle_call(
                jni_env, observer_class, "nativeCloseAndDrainClassDefinitions")) {
        throw_security_exception(jni_env, "class-definition admission can only close at the authenticated SERVER_STOPPED boundary");
        return JNI_FALSE;
    }

    size_t in_flight = rs_fabric_definition_admission_active(&g_definition_admission);
    if (in_flight != 0) {
        fprintf(stderr, "RS_FABRIC_CLASS_DEFINITION_ADMISSION_DRAINING active=%zu\n", in_flight);
        fflush(stderr);
    }
    int drain_result = rs_fabric_definition_admission_close_and_drain(
            &g_definition_admission, &g_definition_admission_depth);
    if (drain_result == -1) {
        throw_security_exception(
                jni_env,
                "runtime guard disarm cannot run reentrantly inside a class-definition lease");
        return JNI_FALSE;
    }
    if (drain_result == -3) {
        size_t remaining = rs_fabric_definition_admission_active(&g_definition_admission);
        fprintf(stderr,
                "RS_FABRIC_CLASS_DEFINITION_ADMISSION_DRAIN_TIMED_OUT active=%zu; admission remains closed\n",
                remaining);
        fflush(stderr);
        throw_security_exception(
                jni_env,
                "runtime guard could not drain in-flight class definitions before the bounded shutdown deadline");
        return JNI_FALSE;
    }
    if (drain_result != 0) {
        throw_security_exception(jni_env, "runtime guard could not drain in-flight class definitions");
        return JNI_FALSE;
    }
    log_line("RS_FABRIC_CLASS_DEFINITION_ADMISSION_CLOSED_AND_DRAINED");
    return JNI_TRUE;
}

static jboolean JNICALL native_publish_terminal_class_definition_admission(
        JNIEnv *jni_env, jclass observer_class) {
    if (atomic_load(&g_java_gate_enforced) == 0) {
        return JNI_TRUE;
    }
    if (!authenticated_server_stopped_lifecycle_call(
                jni_env, observer_class, "nativePublishTerminalClassDefinitionAdmission")) {
        throw_security_exception(
                jni_env,
                "terminal class-definition admission can only publish at the authenticated SERVER_STOPPED boundary");
        return JNI_FALSE;
    }
    if (rs_fabric_definition_admission_publish_terminal(
                &g_definition_admission, &g_definition_admission_depth)
            != 0) {
        throw_security_exception(
                jni_env,
                "terminal class-definition admission requires a completed native drain");
        return JNI_FALSE;
    }
    destroy_runtime_origin_snapshot(jni_env);
    destroy_early_log4j_lambda_seed(jni_env);
    destroy_runtime_mod_class_snapshot(jni_env);
    log_line("RS_FABRIC_CLASS_DEFINITION_TERMINAL_ORIGIN_ADMISSION_PUBLISHED");
    return JNI_TRUE;
}

static jboolean JNICALL native_capture_jdk_bind_caller_template(
        JNIEnv *jni_env, jclass observer_class, jclass bind_caller_class) {
    (void) observer_class;
    if (bind_caller_class == NULL
            || !cache_bind_caller_class(jni_env, bind_caller_class)
            || g_bind_caller_template_field == NULL
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    jbyteArray template_bytes = (jbyteArray) (*jni_env)->GetStaticObjectField(
            jni_env, g_bind_caller_class, g_bind_caller_template_field);
    if (template_bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, template_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count <= 0) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, template_bytes);
        return JNI_FALSE;
    }
    jbyte *snapshot = (jbyte *) malloc((size_t) byte_count);
    if (snapshot == NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, template_bytes);
        return JNI_FALSE;
    }
    (*jni_env)->GetByteArrayRegion(jni_env, template_bytes, 0, byte_count, snapshot);
    (*jni_env)->DeleteLocalRef(jni_env, template_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        free(snapshot);
        return JNI_FALSE;
    }
    if (g_bind_caller_template_snapshot != NULL) {
        int identical = g_bind_caller_template_length == byte_count
                && memcmp(g_bind_caller_template_snapshot, snapshot, (size_t) byte_count) == 0;
        free(snapshot);
        return identical ? JNI_TRUE : JNI_FALSE;
    }
    g_bind_caller_template_snapshot = snapshot;
    g_bind_caller_template_length = byte_count;
    log_line("RS_FABRIC_JVMTI_JDK_BIND_CALLER_TEMPLATE_FROZEN");
    return JNI_TRUE;
}

static jboolean JNICALL native_enable_thread_start_gate(JNIEnv *jni_env, jclass observer_class) {
    (void) observer_class;
    if (atomic_load(&g_thread_start_gate_installed) != 0) {
        return JNI_TRUE;
    }
    if (!resolve_pinned_jvm_start_thread(jni_env)) {
        log_line("RS_FABRIC_JVMTI_THREAD_START_GATE_INSTALL_FAILED: pinned JVM_StartThread unavailable");
        return JNI_FALSE;
    }
    jclass thread_class = (*jni_env)->FindClass(jni_env, "java/lang/Thread");
    if (thread_class == NULL || (*jni_env)->ExceptionCheck(jni_env)
            || !cache_thread_class(jni_env, thread_class)) {
        clear_exception(jni_env);
        log_line("RS_FABRIC_JVMTI_THREAD_START_GATE_INSTALL_FAILED: Thread method identity unavailable");
        return JNI_FALSE;
    }
    if (g_secure_class_loader_class == NULL) {
        // JVMTI ClassPrepare can be enabled after the VM has prepared this
        // bootstrap class. Resolve it explicitly before Knot class loading
        // starts so the native defineClass wrappers have the real JDK method
        // identity even when no ClassPrepare notification can arrive.
        jclass secure_class_loader = (*jni_env)->FindClass(jni_env, "java/security/SecureClassLoader");
        if (secure_class_loader == NULL || (*jni_env)->ExceptionCheck(jni_env)
                || !cache_secure_class_loader_class(jni_env, secure_class_loader)) {
            clear_exception(jni_env);
            if (secure_class_loader != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, secure_class_loader);
            }
            (*jni_env)->DeleteLocalRef(jni_env, thread_class);
            log_line("RS_FABRIC_JVMTI_THREAD_START_GATE_INSTALL_FAILED: SecureClassLoader identity unavailable");
            return JNI_FALSE;
        }
        (*jni_env)->DeleteLocalRef(jni_env, secure_class_loader);
    }
    JNINativeMethod native_method = {"start0", "()V", (void *) guarded_thread_start0};
    if ((*jni_env)->RegisterNatives(jni_env, thread_class, &native_method, 1) != JNI_OK
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        (*jni_env)->DeleteLocalRef(jni_env, thread_class);
        log_line("RS_FABRIC_JVMTI_THREAD_START_GATE_INSTALL_FAILED: start0 replacement failed");
        return JNI_FALSE;
    }
    atomic_store(&g_thread_start_gate_installed, 1);
    (*jni_env)->DeleteLocalRef(jni_env, thread_class);
    log_line("RS_FABRIC_JVMTI_THREAD_START_GATE_INSTALLED");
    return JNI_TRUE;
}

static jboolean JNICALL native_enable_class_definition_gate(JNIEnv *jni_env, jclass observer_class) {
    (void) observer_class;
    if (g_class_definer_class == NULL || g_class_definer_define_method == NULL
            || g_definer_lookup_field == NULL || g_definer_name_field == NULL
            || g_definer_bytes_field == NULL || g_definer_flags_field == NULL) {
        jclass class_definer = (*jni_env)->FindClass(
                jni_env, "java/lang/invoke/MethodHandles$Lookup$ClassDefiner");
        if (class_definer != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
            cache_class_definer_class(jni_env, class_definer);
            (*jni_env)->DeleteLocalRef(jni_env, class_definer);
        }
    }
    if (g_system_jla_implementation_class == NULL || g_system_define_class_method == NULL) {
        jclass system_implementation = (*jni_env)->FindClass(jni_env, "java/lang/System$2");
        if (system_implementation != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
            cache_system_jla_implementation(jni_env, system_implementation);
            (*jni_env)->DeleteLocalRef(jni_env, system_implementation);
        }
    }
    if (g_bind_caller_class == NULL || g_bind_caller_template_field == NULL
            || g_bind_caller_make_injected_invoker_method == NULL) {
        jclass bind_caller = (*jni_env)->FindClass(
                jni_env, "java/lang/invoke/MethodHandleImpl$BindCaller");
        if (bind_caller != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
            cache_bind_caller_class(jni_env, bind_caller);
            (*jni_env)->DeleteLocalRef(jni_env, bind_caller);
        }
    }
    if (g_bind_caller_cache_class == NULL || g_bind_caller_compute_value_method == NULL) {
        jclass bind_caller_cache = (*jni_env)->FindClass(
                jni_env, "java/lang/invoke/MethodHandleImpl$BindCaller$1");
        if (bind_caller_cache != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
            cache_bind_caller_cache_class(jni_env, bind_caller_cache);
            (*jni_env)->DeleteLocalRef(jni_env, bind_caller_cache);
        }
    }
    if (g_gate_class == NULL || g_gate_before_definition_method == NULL
            || g_gate_after_definition_method == NULL || g_gate_before_thread_start_method == NULL) {
        jclass gate_class = (*jni_env)->FindClass(
                jni_env, "dev/rsfabric/frontend/observer/RuntimeThreadStartGate");
        if (gate_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
            cache_gate_class(jni_env, gate_class);
            (*jni_env)->DeleteLocalRef(jni_env, gate_class);
        }
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
    }
    if (atomic_load(&g_native_gate_installed) == 0
            || atomic_load(&g_observer_callback_installed) == 0
            || g_gate_before_definition_method == NULL
            || g_gate_after_definition_method == NULL
            || g_gate_before_thread_run_method == NULL
            || g_class_definer_define_method == NULL
            || g_system_define_class_method == NULL
            || g_definer_lookup_field == NULL
            || g_definer_name_field == NULL
            || g_definer_bytes_field == NULL
            || g_definer_flags_field == NULL
            || g_bind_caller_class == NULL
            || g_bind_caller_make_injected_invoker_method == NULL
            || g_bind_caller_cache_class == NULL
            || g_bind_caller_compute_value_method == NULL
            || g_bind_caller_template_field == NULL
            || g_bind_caller_template_snapshot == NULL
            || g_bind_caller_template_length <= 0
            || g_class_get_name_method == NULL
            || g_class_is_hidden_method == NULL
            || g_native_authorize_method == NULL
            || g_jdk_species_validation_method == NULL
            || g_jdk_reflection_accessor_validation_method == NULL
            || g_native_cancel_method == NULL) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_NOT_READY native=%d observer=%d gate=%d/%d class_definer=%d system=%d fields=%d/%d/%d/%d bind_caller=%d/%d cache=%d/%d template=%d/%d class_methods=%d/%d authorize=%d species=%d reflection=%d cancel=%d\n",
                atomic_load(&g_native_gate_installed),
                atomic_load(&g_observer_callback_installed),
                g_gate_before_definition_method != NULL,
                g_gate_after_definition_method != NULL,
                g_class_definer_define_method != NULL,
                g_system_define_class_method != NULL,
                g_definer_lookup_field != NULL,
                g_definer_name_field != NULL,
                g_definer_bytes_field != NULL,
                g_definer_flags_field != NULL,
                g_bind_caller_class != NULL,
                g_bind_caller_make_injected_invoker_method != NULL,
                g_bind_caller_cache_class != NULL,
                g_bind_caller_compute_value_method != NULL,
                g_bind_caller_template_field != NULL,
                g_bind_caller_template_snapshot != NULL && g_bind_caller_template_length > 0,
                g_class_get_name_method != NULL,
                g_class_is_hidden_method != NULL,
                g_native_authorize_method != NULL,
                g_jdk_species_validation_method != NULL,
                g_jdk_reflection_accessor_validation_method != NULL,
                g_native_cancel_method != NULL);
        fflush(stderr);
        return JNI_FALSE;
    }
    atomic_store(&g_java_gate_enforced, 1);
    log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_ENFORCING");
    return JNI_TRUE;
}

static void JNICALL native_authorize_class_definition(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject definer,
        jobject lookup,
        jobject loader,
        jstring name,
        jbyteArray class_bytes,
        jobject protection_domain,
        jboolean initialize,
        jint flags,
        jobject class_data,
        jboolean direct_jdk_bind_caller,
        jboolean direct_jdk_jfr_event_handler,
        jboolean direct_mixinextras_local_ref,
        jboolean direct_jdk_lambda_form,
        jboolean direct_jdk_lambda_metafactory) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0) {
        return;
    }

    jthread thread = NULL;
    DefinitionTicket *head = current_ticket_stack(jni_env, &thread);
    jvmtiFrameInfo authorization_frames[32];
    jint authorization_frame_count = 0;
    jint class_definer_frame_index = -1;
    int stack_matches = thread != NULL
            && exact_java_authorization_chain(
                    jni_env,
                    thread,
                    authorization_frames,
                    32,
                    &authorization_frame_count,
                    &class_definer_frame_index);
    jclass lookup_class = NULL;
    jclass verified_lambda_caller_class = NULL;
    if (stack_matches && lookup != NULL) {
        lookup_class = (jclass) (*jni_env)->CallObjectMethod(jni_env, lookup, g_lookup_class_method);
    }
    int definer_arguments_match = stack_matches && lookup_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)
            && verify_definer_arguments(
                    jni_env,
                    definer,
                    lookup,
                    lookup_class,
                    loader,
                    name,
                    class_bytes,
                    protection_domain,
                    initialize,
                    flags,
                    class_data);
    int arguments_match = definer_arguments_match;
    jint byte_count = 0;
    jbyte *byte_snapshot = NULL;
    jbyteArray policy_bytes = NULL;
    if (arguments_match) {
        byte_count = (*jni_env)->GetArrayLength(jni_env, class_bytes);
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            size_t byte_allocation_size = byte_count == 0 ? 1U : (size_t) byte_count;
            byte_snapshot = (jbyte *) malloc(byte_allocation_size);
            if (byte_snapshot == NULL) {
                throw_security_exception(jni_env, "native class-definition snapshot allocation failed");
            } else {
                if (byte_count > 0) {
                    (*jni_env)->GetByteArrayRegion(jni_env, class_bytes, 0, byte_count, byte_snapshot);
                }
                if (!(*jni_env)->ExceptionCheck(jni_env)) {
                    policy_bytes = (*jni_env)->NewByteArray(jni_env, byte_count);
                }
                if (policy_bytes != NULL && !(*jni_env)->ExceptionCheck(jni_env) && byte_count > 0) {
                    (*jni_env)->SetByteArrayRegion(jni_env, policy_bytes, 0, byte_count, byte_snapshot);
                }
            }
        }
        if ((*jni_env)->ExceptionCheck(jni_env) || policy_bytes == NULL) {
            if (policy_bytes != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
            }
            free(byte_snapshot);
            if (lookup_class != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, lookup_class);
            }
            if (thread != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, thread);
            }
            if (!(*jni_env)->ExceptionCheck(jni_env)) {
                throw_security_exception(jni_env, "native class-definition snapshot capture failed");
            }
            return;
        }
    }
    jint verified_exception_flags = arguments_match
            ? native_verified_definition_exception_flags(
                    jni_env,
                    thread,
                    authorization_frames,
                    authorization_frame_count,
                    class_definer_frame_index,
                    lookup_class,
                    loader,
                    name,
                    policy_bytes,
                    protection_domain,
                    initialize,
                    flags,
                    class_data,
                    &verified_lambda_caller_class)
            : 0;
    jint supplied_exception_flags = (direct_jdk_bind_caller == JNI_TRUE ? 1 : 0)
            | (direct_jdk_jfr_event_handler == JNI_TRUE ? 2 : 0)
            | (direct_mixinextras_local_ref == JNI_TRUE ? 4 : 0)
            | (direct_jdk_lambda_form == JNI_TRUE ? 8 : 0)
            | (direct_jdk_lambda_metafactory == JNI_TRUE ? 16 : 0);
    int exception_flags_match = supplied_exception_flags == verified_exception_flags;
    if (arguments_match && !exception_flags_match) {
        arguments_match = 0;
    }
    jint exception_count = ((verified_exception_flags & 1) != 0)
            + ((verified_exception_flags & 2) != 0)
            + ((verified_exception_flags & 4) != 0)
            + ((verified_exception_flags & 8) != 0)
            + ((verified_exception_flags & 16) != 0);
    if (arguments_match && exception_count > 1) {
        arguments_match = 0;
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        if (policy_bytes != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
        }
        if (verified_lambda_caller_class != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, verified_lambda_caller_class);
        }
        free(byte_snapshot);
        return;
    }
    if (!arguments_match || (*jni_env)->ExceptionCheck(jni_env)) {
        fprintf(stderr,
                "RS_FABRIC_JVMTI_AUTHORIZATION_REJECTED stack=%d fields=%d verified_exceptions=%d supplied_exceptions=%d flags_match=%d arguments=%d exception=%d\n",
                stack_matches,
                definer_arguments_match,
                verified_exception_flags,
                supplied_exception_flags,
                exception_flags_match,
                arguments_match,
                (*jni_env)->ExceptionCheck(jni_env));
        fflush(stderr);
        if (policy_bytes != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
        }
        if (verified_lambda_caller_class != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, verified_lambda_caller_class);
        }
        free(byte_snapshot);
        signal_runtime_violation(jni_env, flags, "ticket request did not originate at the instrumented ClassDefiner gate");
        throw_security_exception(jni_env, "class-definition authorization was not issued by the runtime gate");
        return;
    }

    int early_seed_admission_lease = 0;
    if (atomic_load(&g_runtime_policy_enabled) != 0) {
        if (g_runtime_transformer == NULL || g_runtime_transformer_check_class_definer_method == NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
            if (verified_lambda_caller_class != NULL) {
                (*jni_env)->DeleteLocalRef(jni_env, verified_lambda_caller_class);
            }
            free(byte_snapshot);
            signal_runtime_violation(
                    jni_env, flags, "native class-definition policy has no pinned Java policy instance");
            throw_security_exception(jni_env, "class-definition policy is unavailable at the native sink");
            return;
        }
        early_seed_admission_lease = begin_early_log4j_seed_admission() == 1;
        Phase8MutationContext mutation_context = {
                class_bytes, PHASE8_MUTATION_BYTE_ARRAY, 0, byte_count};
        Phase8MutationContext *previous_mutation_context = g_phase8_mutation_context;
        if (class_bytes != NULL && phase8_mutation_target_matches(jni_env, name)) {
            g_phase8_mutation_context = &mutation_context;
        }
        jboolean rejected = (*jni_env)->CallBooleanMethod(
                jni_env,
                g_runtime_transformer,
                g_runtime_transformer_check_class_definer_method,
                lookup,
                name,
                policy_bytes,
                flags,
                (verified_exception_flags & 8) != 0,
                (verified_exception_flags & 16) != 0,
                (verified_exception_flags & 1) != 0,
                (verified_exception_flags & 2) != 0,
                (verified_exception_flags & 4) != 0,
                verified_lambda_caller_class);
        g_phase8_mutation_context = previous_mutation_context;
        if (verified_lambda_caller_class != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, verified_lambda_caller_class);
            verified_lambda_caller_class = NULL;
        }
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
            free(byte_snapshot);
            if (early_seed_admission_lease) {
                end_early_log4j_seed_admission();
                early_seed_admission_lease = 0;
            }
            signal_runtime_violation(jni_env, flags, "native ClassDefiner policy callback failed");
            clear_exception(jni_env);
            throw_security_exception(jni_env, "native ClassDefiner policy callback failed");
            return;
        }
        if (rejected == JNI_FALSE && atomic_load(&g_runtime_policy_armed) != 0
                && verified_exception_flags == 0
                && !native_runtime_origin_rule_matches(jni_env, loader, name, policy_bytes)) {
            fprintf(stderr, "RS_FABRIC_JVMTI_RUNTIME_ORIGIN_SNAPSHOT_REJECTED class-definer=1\n");
            fflush(stderr);
            rejected = JNI_TRUE;
        }
        if (rejected == JNI_FALSE && atomic_load(&g_runtime_policy_armed) != 0
                && (verified_exception_flags & 16) != 0) {
            if (!native_runtime_origin_host_matches(jni_env, lookup_class)) {
                char *host_signature = NULL;
                jvmtiError host_signature_error = lookup_class == NULL || g_jvmti == NULL
                        ? JVMTI_ERROR_INVALID_CLASS
                        : (*g_jvmti)->GetClassSignature(g_jvmti, lookup_class, &host_signature, NULL);
                fprintf(stderr,
                        "RS_FABRIC_JVMTI_RUNTIME_ORIGIN_HOST_REJECTED class-definer=1 host=%s signature_error=%d\n",
                        host_signature_error == JVMTI_ERROR_NONE && host_signature != NULL
                                ? host_signature
                                : "<unavailable>",
                        (int) host_signature_error);
                if (host_signature != NULL && g_jvmti != NULL) {
                    (*g_jvmti)->Deallocate(g_jvmti, (unsigned char *) host_signature);
                }
                fflush(stderr);
                rejected = JNI_TRUE;
            } else if (atomic_exchange(&g_runtime_lambda_metafactory_host_reported, 1) == 0) {
                log_line("RS_FABRIC_JVMTI_RUNTIME_ORIGIN_HOST_ALLOWED class-definer=1");
            }
        }
        if (rejected == JNI_TRUE) {
            (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
            free(byte_snapshot);
            if (early_seed_admission_lease) {
                end_early_log4j_seed_admission();
                early_seed_admission_lease = 0;
            }
            signal_runtime_violation(jni_env, flags, "native ClassDefiner policy rejected an unplanned definition");
            throw_security_exception(jni_env, "class definition was rejected by the native runtime policy");
            return;
        }
    }
    /* The exact LambdaMetafactory host check below still needs lookup_class. */
    if (lookup_class != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, lookup_class);
    }
    if (verified_lambda_caller_class != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, verified_lambda_caller_class);
    }
    if (thread != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, thread);
    }
    (*jni_env)->DeleteLocalRef(jni_env, policy_bytes);
    /*
     * The Java policy check and this JNI call are separate lifecycle steps.
     * Close admission atomically here so a stop racing that gap either waits
     * for this ticket through sink return/cancel, or causes authorization to
     * fail before ClassDefiner can reach defineClass0.
     */
    int admission = begin_definition_admission();
    if (admission != 1) {
        free(byte_snapshot);
        if (early_seed_admission_lease) {
            end_early_log4j_seed_admission();
        }
        throw_security_exception(jni_env, "class-definition authorization arrived after the runtime gate closed");
        return;
    }
    DefinitionTicket *ticket = (DefinitionTicket *) calloc(1, sizeof(DefinitionTicket));
    if (ticket == NULL) {
        free(byte_snapshot);
        end_definition_admission();
        if (early_seed_admission_lease) {
            end_early_log4j_seed_admission();
        }
        throw_security_exception(jni_env, "native class-definition ticket allocation failed");
        return;
    }
    ticket->admission_lease = 1;
    ticket->early_log4j_seed_admission_lease = early_seed_admission_lease;
    early_seed_admission_lease = 0;
    ticket->definer = nullable_global_ref(jni_env, definer);
    ticket->lookup = nullable_global_ref(jni_env, lookup);
    ticket->loader = nullable_global_ref(jni_env, loader);
    lookup_class = (jclass) (*jni_env)->CallObjectMethod(jni_env, lookup, g_lookup_class_method);
    if (lookup_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        release_ticket(jni_env, ticket);
        return;
    }
    ticket->lookup_class = (jclass) nullable_global_ref(jni_env, lookup_class);
    (*jni_env)->DeleteLocalRef(jni_env, lookup_class);
    ticket->name = (jstring) nullable_global_ref(jni_env, name);
    ticket->class_bytes = (jbyteArray) nullable_global_ref(jni_env, class_bytes);
    ticket->protection_domain = nullable_global_ref(jni_env, protection_domain);
    ticket->class_data = nullable_global_ref(jni_env, class_data);
    ticket->byte_count = byte_count;
    ticket->byte_snapshot = byte_snapshot;
    byte_snapshot = NULL;
    ticket->initialize = initialize;
    ticket->flags = flags;
    if ((*jni_env)->ExceptionCheck(jni_env) || ticket->definer == NULL || ticket->lookup == NULL
            || ticket->lookup_class == NULL || ticket->class_bytes == NULL
            || ticket->byte_snapshot == NULL) {
        release_ticket(jni_env, ticket);
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            throw_security_exception(jni_env, "native class-definition ticket capture failed");
        }
        return;
    }
    jthread current = NULL;
    if (!current_thread(jni_env, &current)) {
        release_ticket(jni_env, ticket);
        signal_runtime_violation(jni_env, flags, "current Java thread was unavailable for a one-shot ticket");
        throw_security_exception(jni_env, "native class-definition ticket has no owning Java thread");
        return;
    }
    ticket->next = head;
    jvmtiError storage_error = (*g_jvmti)->SetThreadLocalStorage(g_jvmti, current, ticket);
    (*jni_env)->DeleteLocalRef(jni_env, current);
    if (storage_error != JVMTI_ERROR_NONE) {
        release_ticket(jni_env, ticket);
        signal_runtime_violation(jni_env, flags, "could not store a one-shot definition ticket");
        throw_security_exception(jni_env, "native class-definition ticket could not be stored");
    }
}

static void JNICALL native_cancel_class_definition(JNIEnv *jni_env, jclass observer_class, jobject definer) {
    (void) observer_class;
    if (atomic_load(&g_java_gate_enforced) == 0) {
        return;
    }
    jthread thread = NULL;
    DefinitionTicket *head = current_ticket_stack(jni_env, &thread);
    if (thread == NULL || head == NULL) {
        if (thread != NULL) {
            (*jni_env)->DeleteLocalRef(jni_env, thread);
        }
        return;
    }
    if (!exact_java_cancellation_chain(jni_env, thread)) {
        (*jni_env)->DeleteLocalRef(jni_env, thread);
        signal_runtime_violation(jni_env, 0, "ticket cancellation did not originate at the ClassDefiner exit");
        throw_security_exception(jni_env, "native class-definition ticket cancellation was not authorized");
        return;
    }
    if (!(*jni_env)->IsSameObject(jni_env, head->definer, definer)) {
        // An already-consumed nested definition leaves its enclosing ticket at the top.
        (*jni_env)->DeleteLocalRef(jni_env, thread);
        return;
    }
    jvmtiError storage_error = (*g_jvmti)->SetThreadLocalStorage(g_jvmti, thread, head->next);
    (*jni_env)->DeleteLocalRef(jni_env, thread);
    if (storage_error != JVMTI_ERROR_NONE) {
        signal_runtime_violation(jni_env, 0, "could not cancel an unconsumed definition ticket");
        throw_security_exception(jni_env, "native class-definition ticket could not be canceled");
        return;
    }
    release_ticket(jni_env, head);
}

static void on_thread_end(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread) {
    remove_thread_target_admission(jni_env, thread);
    void *storage = NULL;
    if ((*jvmti_env)->GetThreadLocalStorage(jvmti_env, thread, &storage) != JVMTI_ERROR_NONE
            || storage == NULL) {
        return;
    }
    (*jvmti_env)->SetThreadLocalStorage(jvmti_env, thread, NULL);
    DefinitionTicket *ticket = (DefinitionTicket *) storage;
    while (ticket != NULL) {
        DefinitionTicket *next = ticket->next;
        release_ticket(jni_env, ticket);
        ticket = next;
    }
}

static void on_class_prepare(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jthread thread,
        jclass prepared_class) {
    (void) thread;
    char *signature = NULL;
    if ((*jvmti_env)->GetClassSignature(jvmti_env, prepared_class, &signature, NULL)
            != JVMTI_ERROR_NONE) {
        return;
    }
    int is_observer = strcmp(signature, OBSERVER_CLASS_SIGNATURE) == 0;
    int is_gate = strcmp(signature, GATE_CLASS_SIGNATURE) == 0;
    int is_class_definer = strcmp(signature, CLASS_DEFINER_CLASS_SIGNATURE) == 0;
    int is_system_jla = strcmp(signature, SYSTEM_JLA_IMPLEMENTATION_SIGNATURE) == 0;
    int is_bind_caller = strcmp(signature, BIND_CALLER_CLASS_SIGNATURE) == 0;
    int is_bind_caller_cache = strcmp(signature, BIND_CALLER_CACHE_CLASS_SIGNATURE) == 0;
    int is_class_loader = strcmp(signature, CLASS_LOADER_CLASS_SIGNATURE) == 0;
    int is_secure_class_loader = strcmp(signature, "Ljava/security/SecureClassLoader;") == 0;
    int is_knot_class_loader = strcmp(signature, KNOT_CLASS_LOADER_CLASS_SIGNATURE) == 0;
    int is_knot_class_delegate = strcmp(signature, KNOT_CLASS_DELEGATE_CLASS_SIGNATURE) == 0;
    (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) signature);

    if (is_class_loader && g_class_loader_class == NULL) {
        if (!cache_class_loader_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: ClassLoader method identity unavailable");
        }
    }
    if (is_secure_class_loader && g_secure_class_loader_class == NULL) {
        if (!cache_secure_class_loader_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: SecureClassLoader identity unavailable");
        }
    }
    if (is_knot_class_loader && g_knot_class_loader_class == NULL) {
        if (!cache_knot_class_loader_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: KnotClassLoader identity unavailable");
        }
    }
    if (is_knot_class_delegate && g_knot_class_delegate_class == NULL) {
        if (!cache_knot_class_delegate(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: KnotClassDelegate identity unavailable");
        }
    }
    if (is_class_definer && g_class_definer_class == NULL) {
        if (!cache_class_definer_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: ClassDefiner identity unavailable");
        }
    }
    if (is_system_jla && g_system_jla_implementation_class == NULL) {
        if (!cache_system_jla_implementation(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: JavaLangAccess identity unavailable");
        }
    }
    if (is_bind_caller && g_bind_caller_class == NULL) {
        if (!cache_bind_caller_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: BindCaller identity unavailable");
        }
    }
    if (is_bind_caller_cache && g_bind_caller_cache_class == NULL) {
        if (!cache_bind_caller_cache_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: BindCaller cache identity unavailable");
        }
    }
    if (is_gate && g_gate_class == NULL) {
        if (!cache_gate_class(jni_env, prepared_class)) {
            clear_exception(jni_env);
            log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: bootstrap gate identity unavailable");
        }
    }
    if (!is_observer || atomic_load(&g_observer_callback_installed) != 0) {
        return;
    }

    g_native_bypass_handler = (*jni_env)->GetStaticMethodID(
            jni_env, prepared_class, "onNativeHiddenClassBypass", "()V");
    g_authorize_wrapper_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            prepared_class,
            "authorizeClassDefinition",
            AUTHORIZE_WRAPPER_METHOD_SIGNATURE);
    g_cancel_wrapper_method = (*jni_env)->GetStaticMethodID(
            jni_env, prepared_class, "cancelClassDefinition", "(Ljava/lang/Object;)V");
    if ((*jni_env)->ExceptionCheck(jni_env) || g_native_bypass_handler == NULL
            || g_authorize_wrapper_method == NULL || g_cancel_wrapper_method == NULL) {
        clear_exception(jni_env);
        return;
    }

    JNINativeMethod methods[] = {
            {"nativeClassDefinitionGateAvailable", "()Z", (void *) native_class_definition_gate_available},
            {"nativeCloseAndDrainClassDefinitions", "()Z", (void *) native_close_and_drain_class_definitions},
            {"nativePublishTerminalClassDefinitionAdmission", "()Z",
                    (void *) native_publish_terminal_class_definition_admission},
            {"nativeEnableClassDefinitionGate", "()Z", (void *) native_enable_class_definition_gate},
            {"nativeEnableThreadStartGate", "()Z", (void *) native_enable_thread_start_gate},
            {"nativePinRuntimeTransformer",
                    "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;)Z",
                    (void *) native_pin_runtime_transformer},
            {"nativeArmRuntimePolicy",
                    "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;[Ljava/lang/Object;)Z",
                    (void *) native_arm_runtime_policy},
            {"nativeFreezeEarlyLog4jLambdaSeed0",
                    "(Ljava/lang/Class;[Ljava/lang/Class;[JJLjava/lang/Class;JLjava/lang/Class;JLjava/lang/Class;JLjava/lang/Class;)Z",
                    (void *) native_freeze_early_log4j_lambda_seed},
            {"nativeExactPlatformJrtDefinitionForProbe",
                    "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)Z",
                    (void *) native_exact_platform_jrt_definition_for_probe},
            {"nativeCloseEarlyLog4jLambdaSeed0", "()Z",
                    (void *) native_close_early_log4j_lambda_seed},
            {"nativeFreezeModThreadOrigins0", "([Ljava/lang/Object;)Z",
                    (void *) native_freeze_mod_thread_origins},
            {"nativeModThreadOriginsFrozen0", "()Z", (void *) native_mod_thread_origins_frozen},
            {"nativeModThreadOriginViolation0",
                    "([Ljava/lang/Class;Ljava/lang/Thread;Ljava/lang/Runnable;)Z",
                    (void *) native_mod_thread_origin_violation},
            {"nativeRegisterUntrustedMixinMethods0",
                    "(Ldev/rsfabric/frontend/observer/PostMixinClassFileTransformer;"
                            "[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)Z",
                    (void *) native_register_untrusted_mixin_methods},
            {"nativeCurrentStackContainsUntrustedMixin0", "()Z",
                    (void *) native_current_stack_contains_untrusted_mixin},
            {"nativeRuntimeGuardActive0", "()Z", (void *) native_runtime_guard_active},
            {"nativeRuntimeGuardConfigured0", "()Z", (void *) native_runtime_guard_configured},
            {"nativeArmPhase8ByteMutationRace", "(Ljava/lang/String;)Z",
                    (void *) native_arm_phase8_byte_mutation_race},
            {"nativeClearPhase8ByteMutationRace", "()V",
                    (void *) native_clear_phase8_byte_mutation_race},
            {"nativeMutatePhase8ByteMutationRaceInput", "()Z",
                    (void *) native_mutate_phase8_byte_mutation_race_input},
            {"nativeCaptureJdkBindCallerTemplate", "(Ljava/lang/Class;)Z",
                    (void *) native_capture_jdk_bind_caller_template},
            {"nativeJdkBoundMethodHandleSpeciesDefinitionMatches", "(Ljava/lang/String;[BZ)Z",
                    (void *) native_jdk_bound_method_handle_species_definition_matches},
            {"nativeJdkReflectionAccessorDefinitionMatches",
                    "(Ljava/lang/ClassLoader;Ljava/lang/String;[BZ)Z",
                    (void *) native_jdk_reflection_accessor_definition_matches},
            {"nativeJdkJfrEventHandlerDefinitionMatches",
                    "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)Z",
                    (void *) native_jdk_jfr_event_handler_definition_matches},
            {"nativeMixinExtrasLocalRefDefinitionMatches",
                    "(Ljava/lang/ClassLoader;Ljava/lang/String;[BZ)Z",
                    (void *) native_mixinextras_local_ref_definition_matches},
            {"nativeAuthorizeClassDefinition", (char *) NATIVE_AUTHORIZE_METHOD_SIGNATURE,
                    (void *) native_authorize_class_definition},
            {"nativeCancelClassDefinition", "(Ljava/lang/Object;)V", (void *) native_cancel_class_definition},
            {"nativeRebindClassLoaderForProbe", "()Z", (void *) native_rebind_class_loader_for_probe},
            {"nativeRebindProbeStubCalled", "()Z", (void *) native_rebind_probe_stub_called},
            {"nativeArmPhase8ThreadStartFailure", "(Ljava/lang/Thread;)Z",
                    (void *) native_arm_phase8_thread_start_failure},
            {"nativeThreadTargetAdmissionPresentForProbe", "(Ljava/lang/Thread;)Z",
                    (void *) native_thread_target_admission_present_for_probe},
            {"nativeProbeDefineClassBypass",
                    "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)Ljava/lang/Class;",
                    (void *) native_probe_define_class_bypass}};
    if ((*jni_env)->RegisterNatives(
                    jni_env, prepared_class, methods, (jint) (sizeof(methods) / sizeof(methods[0]))) != JNI_OK
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: observer native methods were not registered");
        return;
    }
    g_observer_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, prepared_class);
    if (g_observer_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return;
    }
    g_native_authorize_method = (*jni_env)->GetStaticMethodID(
            jni_env, prepared_class, "nativeAuthorizeClassDefinition", NATIVE_AUTHORIZE_METHOD_SIGNATURE);
    g_native_cancel_method = (*jni_env)->GetStaticMethodID(
            jni_env, prepared_class, "nativeCancelClassDefinition", "(Ljava/lang/Object;)V");
    g_jdk_species_validation_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            prepared_class,
            "nativeJdkBoundMethodHandleSpeciesDefinitionMatches",
            "(Ljava/lang/String;[BZ)Z");
    g_jdk_reflection_accessor_validation_method = (*jni_env)->GetStaticMethodID(
            jni_env,
            prepared_class,
            "nativeJdkReflectionAccessorDefinitionMatches",
            "(Ljava/lang/ClassLoader;Ljava/lang/String;[BZ)Z");
    if ((*jni_env)->ExceptionCheck(jni_env) || g_jdk_species_validation_method == NULL
            || g_jdk_reflection_accessor_validation_method == NULL) {
        clear_exception(jni_env);
        return;
    }
    atomic_store(&g_observer_callback_installed, 1);
    log_line("RS_FABRIC_JVMTI_RUNTIME_VIOLATION_CALLBACK_INSTALLED");
}

static int supported_runtime(JNIEnv *jni_env) {
    return property_equals(jni_env, "java.runtime.version", "17.0.20.1+1")
            && property_equals(jni_env, "java.vm.vendor", "Eclipse Adoptium")
            && property_equals(jni_env, "os.name", "Linux")
            && property_equals(jni_env, "os.arch", "amd64");
}

static void JNICALL on_vm_init(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jthread thread) {
    (void) jvmti_env;
    (void) thread;
    g_system_class = (jclass) (*jni_env)->NewGlobalRef(jni_env,
            (*jni_env)->FindClass(jni_env, "java/lang/System"));
    if (g_system_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: java.lang.System unavailable");
        return;
    }
    g_system_get_property_method = (*jni_env)->GetStaticMethodID(
            jni_env, g_system_class, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;");
    jclass security_exception = (*jni_env)->FindClass(jni_env, "java/lang/SecurityException");
    if (security_exception != NULL) {
        g_security_exception_class = (jclass) (*jni_env)->NewGlobalRef(jni_env, security_exception);
        (*jni_env)->DeleteLocalRef(jni_env, security_exception);
    }
    if (g_system_get_property_method == NULL || g_security_exception_class == NULL
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: runtime property lookup unavailable");
        return;
    }

    if (!supported_runtime(jni_env)) {
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: unsupported JDK/OS/architecture");
        return;
    }

    jclass class_class = (*jni_env)->FindClass(jni_env, "java/lang/Class");
    jclass class_loader = (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader");
    if (class_class == NULL || class_loader == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: core class identity unavailable");
        return;
    }
    g_class_loader_method = (*jni_env)->GetMethodID(
            jni_env, class_class, "getClassLoader", "()Ljava/lang/ClassLoader;");
    g_class_get_module_method = (*jni_env)->GetMethodID(
            jni_env, class_class, "getModule", "()Ljava/lang/Module;");
    g_class_get_name_method = (*jni_env)->GetMethodID(
            jni_env, class_class, "getName", "()Ljava/lang/String;");
    g_class_is_hidden_method = (*jni_env)->GetMethodID(jni_env, class_class, "isHidden", "()Z");
    g_class_get_nest_host_method = (*jni_env)->GetMethodID(
            jni_env, class_class, "getNestHost", "()Ljava/lang/Class;");
    g_lookup_class_method = NULL;
    jclass lookup_class = (*jni_env)->FindClass(jni_env, "java/lang/invoke/MethodHandles$Lookup");
    if (lookup_class != NULL) {
        g_lookup_class_method = (*jni_env)->GetMethodID(
                jni_env, lookup_class, "lookupClass", "()Ljava/lang/Class;");
        (*jni_env)->DeleteLocalRef(jni_env, lookup_class);
    }
    if (g_class_loader_method == NULL || g_class_get_module_method == NULL
            || g_class_get_name_method == NULL || g_class_is_hidden_method == NULL
            || g_class_get_nest_host_method == NULL
            || g_lookup_class_method == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        atomic_store(&g_native_gate_install_failed, 1);
        fprintf(stderr,
                "RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: JDK method identity unavailable classLoader=%d classGetModule=%d classGetName=%d classIsHidden=%d lookupClass=%d\n",
                g_class_loader_method != NULL,
                g_class_get_module_method != NULL,
                g_class_get_name_method != NULL,
                g_class_is_hidden_method != NULL,
                g_lookup_class_method != NULL);
        fflush(stderr);
        return;
    }
    (*jni_env)->DeleteLocalRef(jni_env, class_class);
    (*jni_env)->DeleteLocalRef(jni_env, class_loader);

    g_original_define_class0 = (DefineClass0Function) resolve_java_define_class0(jni_env);
    if (g_original_define_class0 == NULL) {
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: pinned libjava symbol unavailable");
        return;
    }
    class_loader = (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader");
    if (class_loader == NULL || !cache_class_loader_class(jni_env, class_loader)) {
        clear_exception(jni_env);
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: ClassLoader native method unavailable");
        return;
    }
    g_original_define_class1 = (DefineClass1Function) resolve_java_library_symbol(
            "Java_java_lang_ClassLoader_defineClass1");
    g_original_define_class2 = (DefineClass2Function) resolve_java_library_symbol(
            "Java_java_lang_ClassLoader_defineClass2");
    if (g_original_define_class1 == NULL || g_original_define_class2 == NULL) {
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: defineClass1/2 libjava symbols unavailable");
        (*jni_env)->DeleteLocalRef(jni_env, class_loader);
        return;
    }
    JNINativeMethod native_methods[] = {
            {"defineClass0", (char *) DEFINE_CLASS0_METHOD_SIGNATURE, (void *) guarded_define_class0},
            {"defineClass1", (char *) DEFINE_CLASS1_METHOD_SIGNATURE, (void *) guarded_define_class1},
            {"defineClass2", (char *) DEFINE_CLASS2_METHOD_SIGNATURE, (void *) guarded_define_class2}};
    if ((*jni_env)->RegisterNatives(jni_env, class_loader, native_methods, 3) != JNI_OK
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        atomic_store(&g_native_gate_install_failed, 1);
        log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALL_FAILED: defineClass0/1/2 replacement failed");
        return;
    }
    atomic_store(&g_native_gate_installed, 1);
    log_line("RS_FABRIC_JVMTI_CLASS_DEFINITION_GATE_INSTALLED");
    (*jni_env)->DeleteLocalRef(jni_env, class_loader);
}

static void JNICALL on_native_method_bind(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jthread thread,
        jmethodID method,
        void *address,
        void **new_address_ptr) {
    (void) jvmti_env;
    (void) jni_env;
    (void) thread;
    (void) address;
    if (method == NULL || new_address_ptr == NULL) {
        return;
    }

    if (method == g_thread_start0_method && atomic_load(&g_thread_start_gate_installed) != 0) {
        void *guarded = (void *) guarded_thread_start0;
        if (*new_address_ptr != guarded) {
            *new_address_ptr = guarded;
            atomic_fetch_add(&g_native_rebind_events_observed, 1);
            log_line("RS_FABRIC_JVMTI_NATIVE_REBIND_REJECTED method=Thread.start0");
        }
        return;
    }

    if (atomic_load(&g_native_gate_installed) == 0) {
        return;
    }
    void *guarded = NULL;
    const char *method_name = NULL;
    if (method == g_native_define_class0_method) {
        guarded = (void *) guarded_define_class0;
        method_name = "ClassLoader.defineClass0";
    } else if (method == g_native_define_class1_method) {
        guarded = (void *) guarded_define_class1;
        method_name = "ClassLoader.defineClass1";
    } else if (method == g_native_define_class2_method) {
        guarded = (void *) guarded_define_class2;
        method_name = "ClassLoader.defineClass2";
    }
    if (guarded != NULL && *new_address_ptr != guarded) {
        *new_address_ptr = guarded;
        atomic_fetch_add(&g_native_rebind_events_observed, 1);
        fprintf(stderr, "RS_FABRIC_JVMTI_NATIVE_REBIND_REJECTED method=%s\n", method_name);
        fflush(stderr);
    }
}

static jclass JNICALL probe_untrusted_define_class1(
        JNIEnv *jni_env,
        jclass class_loader_class,
        jobject loader,
        jstring name,
        jbyteArray bytes,
        jint offset,
        jint length,
        jobject protection_domain,
        jstring source) {
    (void) jni_env;
    (void) class_loader_class;
    (void) loader;
    (void) name;
    (void) bytes;
    (void) offset;
    (void) length;
    (void) protection_domain;
    (void) source;
    atomic_store(&g_rebind_probe_stub_called, 1);
    return NULL;
}

static jboolean JNICALL native_rebind_class_loader_for_probe(JNIEnv *jni_env, jclass observer_class) {
    (void) observer_class;
    if (atomic_load(&g_native_gate_installed) == 0
            || atomic_load(&g_native_bind_event_enabled) == 0
            || g_class_loader_class == NULL
            || g_native_define_class1_method == NULL) {
        return JNI_FALSE;
    }
    atomic_store(&g_rebind_probe_stub_called, 0);
    jint previous_rebinds = atomic_load(&g_native_rebind_events_observed);
    JNINativeMethod method = {
            "defineClass1", (char *) DEFINE_CLASS1_METHOD_SIGNATURE, (void *) probe_untrusted_define_class1};
    if ((*jni_env)->RegisterNatives(jni_env, g_class_loader_class, &method, 1) != JNI_OK
            || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return JNI_FALSE;
    }
    return atomic_load(&g_native_rebind_events_observed) > previous_rebinds ? JNI_TRUE : JNI_FALSE;
}

static jboolean JNICALL native_rebind_probe_stub_called(JNIEnv *jni_env, jclass observer_class) {
    (void) jni_env;
    (void) observer_class;
    return atomic_load(&g_rebind_probe_stub_called) != 0 ? JNI_TRUE : JNI_FALSE;
}

static jclass JNICALL native_probe_define_class_bypass(
        JNIEnv *jni_env,
        jclass observer_class,
        jobject loader,
        jstring binary_name,
        jbyteArray class_bytes) {
    (void) observer_class;
    if (loader == NULL || binary_name == NULL || class_bytes == NULL) {
        throw_security_exception(jni_env, "direct DefineClass probe requires a loader and frozen class bytes");
        return NULL;
    }
    const char *provided_name = (*jni_env)->GetStringUTFChars(jni_env, binary_name, NULL);
    if (provided_name == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
        return NULL;
    }
    size_t name_length = strlen(provided_name);
    char *internal_name = (char *) malloc(name_length + 1);
    if (internal_name == NULL) {
        (*jni_env)->ReleaseStringUTFChars(jni_env, binary_name, provided_name);
        throw_security_exception(jni_env, "could not allocate the direct DefineClass probe name");
        return NULL;
    }
    for (size_t index = 0; index <= name_length; ++index) {
        internal_name[index] = provided_name[index] == '.' ? '/' : provided_name[index];
    }
    (*jni_env)->ReleaseStringUTFChars(jni_env, binary_name, provided_name);
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    if ((*jni_env)->ExceptionCheck(jni_env) || byte_count <= 0) {
        free(internal_name);
        clear_exception(jni_env);
        throw_security_exception(jni_env, "direct DefineClass probe received empty class bytes");
        return NULL;
    }
    jbyte *bytes = (*jni_env)->GetByteArrayElements(jni_env, class_bytes, NULL);
    if (bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        free(internal_name);
        clear_exception(jni_env);
        return NULL;
    }
    jclass result = (*jni_env)->DefineClass(jni_env, internal_name, loader, (const jbyte *) bytes, byte_count);
    (*jni_env)->ReleaseByteArrayElements(jni_env, class_bytes, bytes, JNI_ABORT);
    free(internal_name);
    return result;
}

static int trusted_knot_class_definition_stack(JNIEnv *jni_env, jthread thread, const char *class_name) {
    jvmtiFrameInfo frames[5];
    jint frame_count = 0;
    if (!capture_stack_prefix(thread, frames, 5, 3, &frame_count)) {
        return 0;
    }
    if (method_frame_is_exact(jni_env, frames[0], g_native_define_class1_method, g_class_loader_class)
            && method_frame_is_exact(jni_env, frames[1], g_class_loader_define_bytes_method, g_class_loader_class)
            && frame_count >= 5
            && method_frame_is_exact(
                    jni_env,
                    frames[2],
                    g_secure_class_loader_define_bytes_method,
                    g_secure_class_loader_class)
            && method_frame_is_exact(jni_env, frames[3], g_knot_define_class_fwd_method, g_knot_class_loader_class)
            && method_frame_is_exact(jni_env, frames[4], g_knot_try_load_class_method, g_knot_class_delegate_class)) {
        return 1;
    }
    if (trusted_jdk_proxy_builder_definition(jni_env, thread, class_name, '/')) {
        return 1;
    }
    return exact_native_sink_chain(jni_env, thread);
}

static int bootstrap_jrt_class_candidate(const char *class_name) {
    static const char *const prefixes[] = {"java/", "javax/", "jdk/", "sun/", "com/sun/", "org/"};
    if (class_name == NULL) {
        return 0;
    }
    for (size_t index = 0; index < sizeof(prefixes) / sizeof(prefixes[0]); ++index) {
        size_t prefix_length = strlen(prefixes[index]);
        if (strncmp(class_name, prefixes[index], prefix_length) == 0) {
            return 1;
        }
    }
    return 0;
}

static void reject_unadmitted_class_file_load(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        const char *class_name,
        jobject loader,
        jint *new_class_data_len,
        unsigned char **new_class_data,
        const char *reason,
        const char *marker,
        const char *security_message) {
    jclass defining_loader_class = loader == NULL ? NULL : (*jni_env)->GetObjectClass(jni_env, loader);
    char *loader_signature = NULL;
    if (defining_loader_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        (void) (*jvmti_env)->GetClassSignature(jvmti_env, defining_loader_class, &loader_signature, NULL);
    }
    if ((*jni_env)->ExceptionCheck(jni_env)) {
        clear_exception(jni_env);
    }
    fprintf(stderr,
            "RS_FABRIC_JVMTI_UNADMITTED_DEFINECLASS_CONTEXT class=%s loader=%s admission_depth=%zu reason=%s\n",
            class_name == NULL ? "<null>" : class_name,
            loader == NULL ? "<bootstrap>" : (loader_signature == NULL ? "<uninspectable>" : loader_signature),
            g_definition_admission_depth,
            reason);
    fflush(stderr);
    if (loader_signature != NULL) {
        (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) loader_signature);
    }
    if (defining_loader_class != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, defining_loader_class);
    }

    jthread current = NULL;
    jvmtiFrameInfo frames[8];
    jint frame_count = 0;
    if (current_thread(jni_env, &current)
            && capture_stack_prefix(current, frames, 8, 1, &frame_count)) {
        for (jint index = 0; index < frame_count; ++index) {
            char *method_name = NULL;
            char *class_signature = NULL;
            jclass declaring_class = NULL;
            if ((*jvmti_env)->GetMethodName(jvmti_env, frames[index].method, &method_name, NULL, NULL)
                            == JVMTI_ERROR_NONE
                    && (*jvmti_env)->GetMethodDeclaringClass(jvmti_env, frames[index].method, &declaring_class)
                            == JVMTI_ERROR_NONE
                    && declaring_class != NULL) {
                (void) (*jvmti_env)->GetClassSignature(jvmti_env, declaring_class, &class_signature, NULL);
            }
            fprintf(stderr,
                    "RS_FABRIC_JVMTI_UNADMITTED_DEFINECLASS_FRAME index=%d class=%s method=%s\n",
                    index,
                    class_signature == NULL ? "<unavailable>" : class_signature,
                    method_name == NULL ? "<unavailable>" : method_name);
            if (method_name != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) method_name);
            if (class_signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) class_signature);
            if (declaring_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
        }
    }
    if (current != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, current);
    }

    signal_runtime_violation(jni_env, 0, reason);
    if (new_class_data_len != NULL && new_class_data != NULL) {
        unsigned char *invalid_class = NULL;
        jvmtiError allocation_result = (*jvmti_env)->Allocate(jvmti_env, 1, &invalid_class);
        if (allocation_result == JVMTI_ERROR_NONE && invalid_class != NULL) {
            *new_class_data_len = 1;
            *new_class_data = invalid_class;
            invalid_class[0] = 0;
            log_line(marker);
            return;
        }
        fprintf(stderr,
                "RS_FABRIC_JVMTI_UNADMITTED_DEFINECLASS_REWRITE_FAILED jvmti_error=%d length_ptr=%d bytes_ptr=%d\n",
                allocation_result,
                new_class_data_len != NULL,
                new_class_data != NULL);
        fflush(stderr);
    }
    if (new_class_data_len != NULL) {
        *new_class_data_len = 0;
    }
    if (new_class_data != NULL) {
        *new_class_data = NULL;
    }
    throw_security_exception(jni_env, security_message);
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
    (void) protection_domain;
    if (atomic_load(&g_java_gate_enforced) == 0
            || atomic_load(&g_class_load_hook_enabled) == 0) {
        return;
    }

    if (class_being_redefined != NULL) {
        if (atomic_load(&g_runtime_policy_armed) != 0) {
            reject_unadmitted_class_file_load(
                    jvmti_env,
                    jni_env,
                    name,
                    loader,
                    new_class_data_len,
                    new_class_data,
                    "class redefinition or retransformation reached the native runtime gate",
                    "RS_FABRIC_JVMTI_RUNTIME_RETRANSFORMATION_REJECTED_BEFORE_REDEFINITION",
                    "class redefinition and retransformation are disabled by the native runtime policy");
        }
        return;
    }

    int is_exact_knot_loader = 0;
    if (loader != NULL && g_knot_class_loader_class != NULL) {
        jclass loader_class = (*jni_env)->GetObjectClass(jni_env, loader);
        if (loader_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            reject_unadmitted_class_file_load(
                    jvmti_env,
                    jni_env,
                    name,
                    loader,
                    new_class_data_len,
                    new_class_data,
                    "native class definition loader could not be inspected",
                    "RS_FABRIC_JVMTI_UNADMITTED_NATIVE_DEFINECLASS_REJECTED_BEFORE_DEFINITION",
                    "native class definition could not inspect its defining loader");
            return;
        }
        is_exact_knot_loader = (*jni_env)->IsSameObject(jni_env, loader_class, g_knot_class_loader_class);
        (*jni_env)->DeleteLocalRef(jni_env, loader_class);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            reject_unadmitted_class_file_load(
                    jvmti_env,
                    jni_env,
                    name,
                    loader,
                    new_class_data_len,
                    new_class_data,
                    "native class definition loader identity comparison failed",
                    "RS_FABRIC_JVMTI_UNADMITTED_NATIVE_DEFINECLASS_REJECTED_BEFORE_DEFINITION",
                    "native class definition could not authenticate its defining loader");
            return;
        }
    }

    /*
     * DefineClass called through JNI does not pass ClassLoader.defineClassN or
     * the instrumented Lookup.ClassDefiner ticket. Reject it before the VM can
     * publish a Class for non-bootstrap loaders. Bootstrap JRT classes still
     * reach the Java transformer, which requires byte-for-byte equality with
     * the running JDK image; a name prefix alone is never sufficient there.
     * Admitted Java/native sinks carry a lease until their original definition
     * call returns.
     */
    if (g_definition_admission_depth == 0 && loader == NULL && bootstrap_jrt_class_candidate(name)) {
        if (atomic_load(&g_runtime_policy_enabled) == 0) {
            return;
        }
        if (g_runtime_transformer == NULL || g_runtime_transformer_check_jrt_method == NULL
                || name == NULL || class_data == NULL || class_data_len <= 0) {
            reject_unadmitted_class_file_load(
                    jvmti_env,
                    jni_env,
                    name,
                    loader,
                    new_class_data_len,
                    new_class_data,
                    "bootstrap JRT class bytes could not be checked by the pinned native policy",
                    "RS_FABRIC_JVMTI_UNADMITTED_NATIVE_DEFINECLASS_REJECTED_BEFORE_DEFINITION",
                    "bootstrap class definition has no exact JRT byte proof");
            return;
        }
        jstring jni_name = (*jni_env)->NewStringUTF(jni_env, name);
        jbyteArray jni_bytes = (*jni_env)->NewByteArray(jni_env, class_data_len);
        if (jni_name == NULL || jni_bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            if (jni_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, jni_name);
            if (jni_bytes != NULL) (*jni_env)->DeleteLocalRef(jni_env, jni_bytes);
            reject_unadmitted_class_file_load(
                    jvmti_env,
                    jni_env,
                    name,
                    loader,
                    new_class_data_len,
                    new_class_data,
                    "bootstrap JRT byte snapshot allocation failed",
                    "RS_FABRIC_JVMTI_UNADMITTED_NATIVE_DEFINECLASS_REJECTED_BEFORE_DEFINITION",
                    "bootstrap class definition could not be verified");
            return;
        }
        (*jni_env)->SetByteArrayRegion(
                jni_env, jni_bytes, 0, class_data_len, (const jbyte *) class_data);
        jboolean exact_jrt = JNI_FALSE;
        if (!(*jni_env)->ExceptionCheck(jni_env)) {
            exact_jrt = (*jni_env)->CallBooleanMethod(
                    jni_env,
                    g_runtime_transformer,
                    g_runtime_transformer_check_jrt_method,
                    jni_name,
                    jni_bytes);
        }
        if (jni_name != NULL) (*jni_env)->DeleteLocalRef(jni_env, jni_name);
        if (jni_bytes != NULL) (*jni_env)->DeleteLocalRef(jni_env, jni_bytes);
        if ((*jni_env)->ExceptionCheck(jni_env)) {
            clear_exception(jni_env);
            exact_jrt = JNI_FALSE;
        }
        if (exact_jrt == JNI_TRUE) {
            return;
        }
        reject_unadmitted_class_file_load(
                jvmti_env,
                jni_env,
                name,
                loader,
                new_class_data_len,
                new_class_data,
                "bootstrap class bytes do not match the pinned JDK runtime image",
                "RS_FABRIC_JVMTI_UNADMITTED_NATIVE_DEFINECLASS_REJECTED_BEFORE_DEFINITION",
                "bootstrap class definition is not byte-for-byte equal to a JRT entry");
        return;
    }
    if (g_definition_admission_depth == 0 && !is_exact_knot_loader) {
        reject_unadmitted_class_file_load(
                jvmti_env,
                jni_env,
                name,
                loader,
                new_class_data_len,
                new_class_data,
                "direct JNI DefineClass bypassed native class-definition admission",
                "RS_FABRIC_JVMTI_UNADMITTED_NATIVE_DEFINECLASS_REJECTED_BEFORE_DEFINITION",
                "direct JNI DefineClass has no runtime admission lease");
        return;
    }

    if (!is_exact_knot_loader) {
        /* A positive depth is the one-shot ClassDefiner or wrapper lease. */
        return;
    }

    jthread current = NULL;
    if (!current_thread(jni_env, &current)) {
        reject_unadmitted_class_file_load(
                jvmti_env,
                jni_env,
                name,
                loader,
                new_class_data_len,
                new_class_data,
                "Knot class definition has no inspectable current thread",
                "RS_FABRIC_JVMTI_NATIVE_DEFINECLASS_REJECTED_BEFORE_KNOT_DEFINITION",
                "Knot class definition could not be authenticated");
        return;
    }
    int trusted = trusted_knot_class_definition_stack(jni_env, current, name);
    (*jni_env)->DeleteLocalRef(jni_env, current);
    if (trusted) {
        return;
    }

    reject_unadmitted_class_file_load(
            jvmti_env,
            jni_env,
            name,
            loader,
            new_class_data_len,
            new_class_data,
            "native DefineClass bypassed the Knot/Mixin class-loading pipeline",
            "RS_FABRIC_JVMTI_NATIVE_DEFINECLASS_REJECTED_BEFORE_KNOT_DEFINITION",
            "native DefineClass is not an authorized Knot class definition");
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *java_vm, char *options, void *reserved) {
    (void) options;
    (void) reserved;
    if (rs_fabric_definition_admission_initialize(&g_definition_admission) != 0
            || rs_fabric_definition_admission_initialize(&g_early_log4j_seed_admission) != 0) {
        log_line("RS_FABRIC_JVMTI_AGENT_LOAD_FAILED: monotonic definition admission condition unavailable");
        return JNI_ERR;
    }
    g_java_vm = java_vm;
    if ((*java_vm)->GetEnv(java_vm, (void **) &g_jvmti, JVMTI_VERSION_1_2) != JNI_OK) {
        return JNI_ERR;
    }
    jvmtiCapabilities capabilities;
    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_generate_native_method_bind_events = 1;
    capabilities.can_generate_all_class_hook_events = 1;
    if ((*g_jvmti)->AddCapabilities(g_jvmti, &capabilities) != JVMTI_ERROR_NONE) {
        log_line("RS_FABRIC_JVMTI_AGENT_LOAD_FAILED: NativeMethodBind capability unavailable");
        return JNI_ERR;
    }
    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.VMInit = on_vm_init;
    callbacks.ClassPrepare = on_class_prepare;
    callbacks.ThreadEnd = on_thread_end;
    callbacks.NativeMethodBind = on_native_method_bind;
    callbacks.ClassFileLoadHook = on_class_file_load;
    if ((*g_jvmti)->SetEventCallbacks(g_jvmti, &callbacks, sizeof(callbacks)) != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_PREPARE, NULL)
                    != JVMTI_ERROR_NONE
            || (*g_jvmti)->SetEventNotificationMode(
                       g_jvmti, JVMTI_ENABLE, JVMTI_EVENT_THREAD_END, NULL)
                    != JVMTI_ERROR_NONE) {
        return JNI_ERR;
    }
    atomic_store(&g_native_bind_event_enabled, 1);
    atomic_store(&g_class_load_hook_enabled, 1);
    log_line("RS_FABRIC_JVMTI_AGENT_LOADED");
    return JNI_OK;
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *java_vm) {
    JNIEnv *jni_env = NULL;
    if ((*java_vm)->GetEnv(java_vm, (void **) &jni_env, JNI_VERSION_1_6) != JNI_OK) {
        jni_env = NULL;
    }
    destroy_runtime_origin_snapshot(jni_env);
    destroy_early_log4j_lambda_seed(jni_env);
    destroy_runtime_mod_class_snapshot(jni_env);
    pthread_mutex_lock(&g_thread_target_lock);
    ThreadTargetAdmission *thread_admissions = g_thread_target_admissions;
    g_thread_target_admissions = NULL;
    pthread_mutex_unlock(&g_thread_target_lock);
    while (thread_admissions != NULL) {
        ThreadTargetAdmission *next = thread_admissions->next;
        if (jni_env != NULL) {
            release_thread_target_admission(jni_env, thread_admissions);
        } else {
            free(thread_admissions);
        }
        thread_admissions = next;
    }
    pthread_mutex_lock(&g_phase8_thread_start_failure_lock);
    if (g_phase8_thread_start_failure_target != NULL) {
        if (jni_env != NULL) {
            (*jni_env)->DeleteWeakGlobalRef(jni_env, g_phase8_thread_start_failure_target);
        }
        g_phase8_thread_start_failure_target = NULL;
    }
    pthread_mutex_unlock(&g_phase8_thread_start_failure_lock);
    g_java_vm = NULL;
    g_jvmti = NULL;
    g_original_define_class0 = NULL;
    free(g_bind_caller_template_snapshot);
    g_bind_caller_template_snapshot = NULL;
    g_bind_caller_template_length = 0;
    atomic_store(&g_native_gate_installed, 0);
    atomic_store(&g_native_bind_event_enabled, 0);
    atomic_store(&g_class_load_hook_enabled, 0);
    atomic_store(&g_thread_start_gate_installed, 0);
    atomic_store(&g_observer_callback_installed, 0);
    atomic_store(&g_java_gate_enforced, 0);
    atomic_store(&g_native_gate_install_failed, 0);
}
