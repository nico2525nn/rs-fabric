#include <jni.h>

JNIEXPORT jclass JNICALL
Java_dev_rsfabric_frontend_observer_RuntimeDefinitionAdmissionGateIntegrationTest_nativeDefineDirect(
        JNIEnv *jni_env,
        jclass test_class,
        jobject loader,
        jstring internal_name,
        jbyteArray class_bytes) {
    (void) test_class;
    if (class_bytes == NULL) return NULL;
    const char *name = internal_name == NULL
            ? NULL
            : (*jni_env)->GetStringUTFChars(jni_env, internal_name, NULL);
    if (internal_name != NULL && (name == NULL || (*jni_env)->ExceptionCheck(jni_env))) return NULL;
    jsize length = (*jni_env)->GetArrayLength(jni_env, class_bytes);
    jbyte *bytes = (*jni_env)->GetByteArrayElements(jni_env, class_bytes, NULL);
    if (bytes == NULL || (*jni_env)->ExceptionCheck(jni_env)) {
        if (name != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, internal_name, name);
        return NULL;
    }
    jclass defined = (*jni_env)->DefineClass(jni_env, name, loader, bytes, length);
    (*jni_env)->ReleaseByteArrayElements(jni_env, class_bytes, bytes, JNI_ABORT);
    if (name != NULL) (*jni_env)->ReleaseStringUTFChars(jni_env, internal_name, name);
    return defined;
}
