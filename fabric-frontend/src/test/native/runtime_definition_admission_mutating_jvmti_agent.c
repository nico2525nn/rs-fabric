#include <jni.h>
#include <jvmti.h>
#include <stdio.h>
#include <stdint.h>
#include <stdatomic.h>
#include <string.h>

static const char *TARGET_CLASS =
        "dev/rsfabric/frontend/observer/GateNativeTransformedFixture";
static const unsigned char ORIGINAL_MARKER[] = "original";
static const unsigned char MUTATED_MARKER[] = "mutated!";
typedef jclass(JNICALL *ClassLoaderDefineClass1Function)(
        JNIEnv *, jclass, jobject, jstring, jbyteArray, jint, jint, jobject, jstring);
static _Atomic(ClassLoaderDefineClass1Function) g_original_class_loader_define_class1;

static jclass JNICALL define_class_loader_one_without_gate(
        JNIEnv *jni_env,
        jclass test_class,
        jobject loader,
        jstring internal_name,
        jbyteArray class_bytes) {
    (void) test_class;
    ClassLoaderDefineClass1Function original = atomic_load_explicit(
            &g_original_class_loader_define_class1, memory_order_acquire);
    if (original == NULL) {
        jclass exception = (*jni_env)->FindClass(jni_env, "java/lang/IllegalStateException");
        if (exception != NULL) {
            (*jni_env)->ThrowNew(jni_env, exception,
                    "original ClassLoader.defineClass1 target was not captured");
            (*jni_env)->DeleteLocalRef(jni_env, exception);
        }
        return NULL;
    }
    if (internal_name == NULL || class_bytes == NULL) return NULL;
    jsize byte_count = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    jclass class_loader_class = (*jni_env)->FindClass(jni_env, "java/lang/ClassLoader");
    jclass defined = NULL;
    if (class_loader_class != NULL && !(*jni_env)->ExceptionCheck(jni_env)) {
        defined = original(jni_env, class_loader_class, loader, internal_name,
                class_bytes, 0, byte_count, NULL, NULL);
    }
    if (class_loader_class != NULL) (*jni_env)->DeleteLocalRef(jni_env, class_loader_class);
    return defined;
}

static void JNICALL mutate_target_class(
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
    (void) jni_env;
    (void) class_being_redefined;
    (void) loader;
    (void) protection_domain;
    if (name == NULL || strcmp(name, TARGET_CLASS) != 0 || class_data == NULL
            || new_class_data_len == NULL || new_class_data == NULL || class_data_len <= 0) return;

    size_t marker_length = sizeof(ORIGINAL_MARKER) - 1;
    size_t marker_offset = SIZE_MAX;
    for (size_t offset = 0; offset + marker_length <= (size_t) class_data_len; ++offset) {
        if (memcmp(class_data + offset, ORIGINAL_MARKER, marker_length) != 0) continue;
        if (marker_offset != SIZE_MAX) return;
        marker_offset = offset;
    }
    if (marker_offset == SIZE_MAX) return;

    unsigned char *copy = NULL;
    if ((*jvmti_env)->Allocate(jvmti_env, class_data_len, &copy) != JVMTI_ERROR_NONE || copy == NULL) return;
    memcpy(copy, class_data, (size_t) class_data_len);
    memcpy(copy + marker_offset, MUTATED_MARKER, marker_length);
    *new_class_data_len = class_data_len;
    *new_class_data = copy;
}

static void JNICALL capture_class_loader_define_class1(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jthread thread,
        jmethodID method,
        void *address,
        void **new_address_ptr) {
    (void) jni_env;
    (void) thread;
    (void) new_address_ptr;
    char *name = NULL;
    char *signature = NULL;
    char *class_signature = NULL;
    jclass declaring_class = NULL;
    if ((*jvmti_env)->GetMethodName(jvmti_env, method, &name, &signature, NULL)
                    != JVMTI_ERROR_NONE
            || (*jvmti_env)->GetMethodDeclaringClass(jvmti_env, method, &declaring_class)
                    != JVMTI_ERROR_NONE
            || declaring_class == NULL
            || (*jvmti_env)->GetClassSignature(
                       jvmti_env, declaring_class, &class_signature, NULL)
                    != JVMTI_ERROR_NONE) goto done;
    if (name != NULL && signature != NULL && class_signature != NULL
            && strcmp(class_signature, "Ljava/lang/ClassLoader;") == 0
            && strcmp(name, "defineClass1") == 0
            && strcmp(signature,
                       "(Ljava/lang/ClassLoader;Ljava/lang/String;[BIILjava/security/ProtectionDomain;Ljava/lang/String;)Ljava/lang/Class;")
                    == 0) {
        atomic_store_explicit(
                &g_original_class_loader_define_class1,
                (ClassLoaderDefineClass1Function) address,
                memory_order_release);
    }

done:
    if (name != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) name);
    if (signature != NULL) (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) signature);
    if (class_signature != NULL) {
        (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *) class_signature);
    }
    if (declaring_class != NULL && jni_env != NULL) {
        (*jni_env)->DeleteLocalRef(jni_env, declaring_class);
    }
}

static void JNICALL register_unwrapped_definition_probe(
        jvmtiEnv *jvmti_env,
        JNIEnv *jni_env,
        jthread thread) {
    (void) jvmti_env;
    (void) thread;
    jclass test_class = (*jni_env)->FindClass(
            jni_env, "dev/rsfabric/frontend/observer/RuntimeDefinitionAdmissionGateIntegrationTest");
    if (test_class == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if ((*jni_env)->ExceptionCheck(jni_env)) (*jni_env)->ExceptionClear(jni_env);
        return;
    }
    JNINativeMethod method = {
        "nativeDefineClassLoaderOneUnwrapped",
        "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)Ljava/lang/Class;",
        (void *) define_class_loader_one_without_gate
    };
    if ((*jni_env)->RegisterNatives(jni_env, test_class, &method, 1) != JNI_OK
            && (*jni_env)->ExceptionCheck(jni_env)) {
        (*jni_env)->ExceptionClear(jni_env);
    }
    (*jni_env)->DeleteLocalRef(jni_env, test_class);
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *java_vm, char *options, void *reserved) {
    (void) options;
    (void) reserved;
    jvmtiEnv *jvmti_env = NULL;
    if ((*java_vm)->GetEnv(java_vm, (void **) &jvmti_env, JVMTI_VERSION_1_2) != JNI_OK
            || jvmti_env == NULL) return JNI_ERR;

    jvmtiCapabilities capabilities;
    memset(&capabilities, 0, sizeof(capabilities));
    capabilities.can_generate_all_class_hook_events = 1;
    capabilities.can_retransform_classes = 1;
    capabilities.can_generate_native_method_bind_events = 1;
    if ((*jvmti_env)->AddCapabilities(jvmti_env, &capabilities) != JVMTI_ERROR_NONE) return JNI_ERR;

    jvmtiEventCallbacks callbacks;
    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.ClassFileLoadHook = mutate_target_class;
    callbacks.NativeMethodBind = capture_class_loader_define_class1;
    callbacks.VMInit = register_unwrapped_definition_probe;
    if ((*jvmti_env)->SetEventCallbacks(jvmti_env, &callbacks, (jint) sizeof(callbacks))
                    != JVMTI_ERROR_NONE
            || (*jvmti_env)->SetEventNotificationMode(
                       jvmti_env, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL)
                    != JVMTI_ERROR_NONE
            || (*jvmti_env)->SetEventNotificationMode(
                       jvmti_env, JVMTI_ENABLE, JVMTI_EVENT_NATIVE_METHOD_BIND, NULL)
                    != JVMTI_ERROR_NONE
            || (*jvmti_env)->SetEventNotificationMode(
                       jvmti_env, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL)
                    != JVMTI_ERROR_NONE) return JNI_ERR;
    return JNI_OK;
}
