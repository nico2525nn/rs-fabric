#define _GNU_SOURCE

#include <fcntl.h>
#include <link.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int process_is_jdk_java(void) {
    char executable[4096];
    ssize_t length = readlink("/proc/self/exe", executable, sizeof(executable) - 1);
    if (length <= 0 || (size_t)length >= sizeof(executable)) {
        return 0;
    }
    executable[length] = '\0';
    const char *basename = strrchr(executable, '/');
    basename = basename == NULL ? executable : basename + 1;
    return strcmp(basename, "java") == 0;
}

__attribute__((constructor)) static void record_jdk_java_preload(void) {
    const char *marker = getenv("RS_FABRIC_LD_PROBE_MARKER");
    if (marker == NULL || !process_is_jdk_java()) {
        return;
    }
    int descriptor = open(marker, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
    if (descriptor == -1) {
        return;
    }
    char record[64];
    int length = snprintf(record, sizeof(record), "pid=%ld\n", (long)getpid());
    if (length > 0 && (size_t)length < sizeof(record)) {
        (void)write(descriptor, record, (size_t)length);
    }
    close(descriptor);
}

unsigned int la_version(unsigned int version) {
    return version < LAV_CURRENT ? version : LAV_CURRENT;
}

unsigned int la_objopen(struct link_map *map, Lmid_t namespace_id, uintptr_t *cookie) {
    (void)namespace_id;
    *cookie = (uintptr_t)map;
    return LA_FLG_BINDTO | LA_FLG_BINDFROM;
}
