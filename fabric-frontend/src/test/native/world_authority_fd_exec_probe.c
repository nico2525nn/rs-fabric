#define _POSIX_C_SOURCE 200809L

#include <jni.h>

#include <errno.h>
#include <sys/types.h>
#include <unistd.h>

JNIEXPORT jlong JNICALL
Java_dev_rsfabric_frontend_observer_WorldAuthorityFdExecInheritanceProbe_forkAndExecSleep(
        JNIEnv *environment, jclass probe_class) {
    (void)probe_class;

    pid_t child = fork();
    if (child == -1) {
        int fork_error = errno;
        jclass exception_class = (*environment)->FindClass(environment, "java/lang/IllegalStateException");
        if (exception_class != NULL) {
            (*environment)->ThrowNew(environment, exception_class, "fork failed in descriptor inheritance probe");
        }
        return (jlong)-fork_error;
    }
    if (child == 0) {
        char *const arguments[] = {"/usr/bin/sleep", "600", NULL};
        char *const environment_variables[] = {NULL};
        execve(arguments[0], arguments, environment_variables);
        _exit(127);
    }
    return (jlong)child;
}

JNIEXPORT jlong JNICALL
Java_dev_rsfabric_noop_WorldAuthorityExecInheritanceProbe_forkAndExecSleep(
        JNIEnv *environment, jclass probe_class) {
    return Java_dev_rsfabric_frontend_observer_WorldAuthorityFdExecInheritanceProbe_forkAndExecSleep(
            environment, probe_class);
}
