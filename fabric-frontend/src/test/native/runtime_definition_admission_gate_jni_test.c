#include <jni.h>

static jclass define_class_from_bytes(
        JNIEnv *jni_env, jobject loader, const char *name, jbyteArray class_bytes) {
    if (class_bytes == NULL) return NULL;
    jsize length = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    jbyte *bytes = (*jni_env)->GetByteArrayElements(jni_env, class_bytes, NULL);
    if (bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) return NULL;
    jclass defined = (*jni_env)->DefineClass(jni_env, name, loader, bytes, length);
    (*jni_env)->ReleaseByteArrayElements(jni_env, class_bytes, bytes, JNI_ABORT);
    return defined;
}

JNIEXPORT jclass JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeDefinitionAdmissionGateIntegrationTest_nativeDefineDirect(
        JNIEnv *jni_env,
        jclass test_class,
        jobject loader,
        jstring internal_name,
        jbyteArray class_bytes) {
    (void) test_class;
    const char *name = internal_name == NULL
            ? NULL
            : (*jni_env)->GetStringUTFChars(jni_env, internal_name, NULL);
    if (internal_name != NULL && (name == NULL || (*jni_env)->ExceptionCheck(jni_env))) return NULL;
    jclass defined = define_class_from_bytes(jni_env, loader, name, class_bytes);
    if (name != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, internal_name, name);
    return defined;
}

JNIEXPORT jclass JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeDefinitionAdmissionTransformingTestAgent_nativeDefineClassWithNullName(
        JNIEnv *jni_env, jclass test_class, jobject loader, jbyteArray class_bytes) {
    (void) test_class;
    return define_class_from_bytes(jni_env, loader, NULL, class_bytes);
}
