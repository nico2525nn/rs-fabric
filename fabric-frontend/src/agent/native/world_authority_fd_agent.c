#define _POSIX_C_SOURCE 200809L

#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>

static jint fail_agent_load(const char *reason, int error_number) {
    if (error_number == 0) {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=%s\n", reason);
    } else {
        fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_FAILED detail=%s errno=%d\n",
                reason, error_number);
    }
    return JNI_ERR;
}

JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *vm, char *options, void *reserved) {
    (void)vm;
    (void)reserved;

    if (options == NULL || options[0] == '\0') {
        return fail_agent_load("missing inherited descriptor number", 0);
    }
    for (const unsigned char *character = (const unsigned char *)options;
         *character != '\0'; character++) {
        if (*character < '0' || *character > '9') {
            return fail_agent_load("descriptor number is not unsigned decimal", 0);
        }
    }

    errno = 0;
    char *end = NULL;
    unsigned long parsed = strtoul(options, &end, 10);
    if (errno != 0 || end == options || *end != '\0' || parsed < 3 || parsed > INT_MAX) {
        return fail_agent_load("descriptor number is outside the supported range", errno);
    }
    int descriptor = (int)parsed;

    struct stat metadata;
    if (fstat(descriptor, &metadata) == -1) {
        return fail_agent_load("cannot inspect inherited descriptor", errno);
    }
    if (!S_ISDIR(metadata.st_mode)) {
        return fail_agent_load("inherited descriptor is not a directory", 0);
    }

    int descriptor_flags = fcntl(descriptor, F_GETFD);
    if (descriptor_flags == -1) {
        return fail_agent_load("cannot read inherited descriptor flags", errno);
    }
    if ((descriptor_flags & FD_CLOEXEC) == 0
            && fcntl(descriptor, F_SETFD, descriptor_flags | FD_CLOEXEC) == -1) {
        return fail_agent_load("cannot set close-on-exec on inherited descriptor", errno);
    }
    descriptor_flags = fcntl(descriptor, F_GETFD);
    if (descriptor_flags == -1 || (descriptor_flags & FD_CLOEXEC) == 0) {
        return fail_agent_load("close-on-exec was not retained on inherited descriptor", errno);
    }

    fprintf(stderr, "RS_FABRIC_WORLD_AUTHORITY_FD_CLOEXEC_SET fd=%d\n", descriptor);
    return JNI_OK;
}
