#define _POSIX_C_SOURCE 200809L

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

int main(int argument_count, char **arguments) {
    if (argument_count != 6) {
        fprintf(stderr, "usage: %s java native-agent authority-directory exec-probe classpath\n",
                arguments[0]);
        return 64;
    }

    int descriptor = open(arguments[3], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (descriptor == -1) {
        perror("open authority test directory");
        return 1;
    }
    int descriptor_flags = fcntl(descriptor, F_GETFD);
    if (descriptor_flags == -1
            || fcntl(descriptor, F_SETFD, descriptor_flags & ~FD_CLOEXEC) == -1) {
        perror("prepare inherited authority test descriptor");
        close(descriptor);
        return 1;
    }

    char descriptor_property[64];
    int property_length = snprintf(descriptor_property, sizeof(descriptor_property),
            "-Drsfabric.test.worldAuthority.fd=%d", descriptor);
    if (property_length < 0 || (size_t)property_length >= sizeof(descriptor_property)) {
        fprintf(stderr, "authority descriptor property exceeded its bounded buffer\n");
        close(descriptor);
        return 1;
    }
    char authority_root_property[PATH_MAX + 64];
    int root_length = snprintf(authority_root_property, sizeof(authority_root_property),
            "-Drsfabric.test.worldAuthority.root=%s", arguments[3]);
    if (root_length < 0 || (size_t)root_length >= sizeof(authority_root_property)) {
        fprintf(stderr, "authority root property exceeded its bounded buffer\n");
        close(descriptor);
        return 1;
    }
    if (strchr(arguments[2], '=') != NULL) {
        fprintf(stderr, "native agent path cannot contain '='\n");
        close(descriptor);
        return 64;
    }

    char native_agent_option[PATH_MAX + 48];
    int agent_length = snprintf(native_agent_option, sizeof(native_agent_option),
            "-agentpath:%s=%d", arguments[2], descriptor);
    if (agent_length < 0 || (size_t)agent_length >= sizeof(native_agent_option)) {
        fprintf(stderr, "native agent option exceeded its bounded buffer\n");
        close(descriptor);
        return 1;
    }
    char library_property[PATH_MAX + 64];
    int library_length = snprintf(library_property, sizeof(library_property),
            "-Drsfabric.test.worldAuthority.execProbe=%s", arguments[4]);
    if (library_length < 0 || (size_t)library_length >= sizeof(library_property)) {
        fprintf(stderr, "native exec probe property exceeded its bounded buffer\n");
        close(descriptor);
        return 1;
    }

    char *const java_arguments[] = {
        arguments[1],
        native_agent_option,
        descriptor_property,
        authority_root_property,
        library_property,
        "-cp",
        arguments[5],
        "dev.rsfabric.frontend.observer.WorldAuthorityFdExecInheritanceProbe",
        NULL,
    };
    execv(arguments[1], java_arguments);
    perror("exec Java descriptor inheritance probe");
    close(descriptor);
    return 127;
}
