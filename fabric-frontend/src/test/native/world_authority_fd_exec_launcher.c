#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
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
    int readiness_pipe[2];
    if (pipe2(readiness_pipe, O_CLOEXEC | O_NONBLOCK) == -1) {
        perror("create readiness pipe");
        close(descriptor);
        return 1;
    }
    close(readiness_pipe[0]);
    int config_descriptor = memfd_create(
            "rs-fabric-test-config", MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (config_descriptor == -1) {
        perror("create sealed config descriptor");
        close(descriptor);
        close(readiness_pipe[1]);
        return 1;
    }
    const char config_contents[] = "sealed loom config";
    if (write(config_descriptor, config_contents, sizeof(config_contents) - 1)
            != (ssize_t)(sizeof(config_contents) - 1)) {
        perror("write sealed config descriptor");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    const int config_seals = F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL;
    if (fcntl(config_descriptor, F_ADD_SEALS, config_seals) == -1) {
        perror("seal config descriptor");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    int descriptor_flags = fcntl(descriptor, F_GETFD);
    if (descriptor_flags == -1
            || fcntl(descriptor, F_SETFD, descriptor_flags & ~FD_CLOEXEC) == -1) {
        perror("prepare inherited authority test descriptor");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    int readiness_flags = fcntl(readiness_pipe[1], F_GETFD);
    if (readiness_flags == -1
            || fcntl(readiness_pipe[1], F_SETFD, readiness_flags & ~FD_CLOEXEC) == -1) {
        perror("prepare inherited readiness test descriptor");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }

    char descriptor_property[64];
    int property_length = snprintf(descriptor_property, sizeof(descriptor_property),
            "-Drsfabric.test.worldAuthority.fd=%d", descriptor);
    if (property_length < 0 || (size_t)property_length >= sizeof(descriptor_property)) {
        fprintf(stderr, "authority descriptor property exceeded its bounded buffer\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    int config_flags = fcntl(config_descriptor, F_GETFD);
    if (config_flags == -1
            || fcntl(config_descriptor, F_SETFD, config_flags & ~FD_CLOEXEC) == -1) {
        perror("prepare inherited config test descriptor");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    char readiness_property[64];
    int readiness_property_length = snprintf(readiness_property, sizeof(readiness_property),
            "-Drsfabric.test.worldAuthority.readinessFd=%d", readiness_pipe[1]);
    if (readiness_property_length < 0
            || (size_t)readiness_property_length >= sizeof(readiness_property)) {
        fprintf(stderr, "readiness descriptor property exceeded its bounded buffer\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    char authority_root_property[PATH_MAX + 64];
    int root_length = snprintf(authority_root_property, sizeof(authority_root_property),
            "-Drsfabric.test.worldAuthority.root=%s", arguments[3]);
    if (root_length < 0 || (size_t)root_length >= sizeof(authority_root_property)) {
        fprintf(stderr, "authority root property exceeded its bounded buffer\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    if (strchr(arguments[2], '=') != NULL) {
        fprintf(stderr, "native agent path cannot contain '='\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 64;
    }

    char expected_properties_digest[65];
    memset(expected_properties_digest, '0', 64);
    expected_properties_digest[64] = '\0';
    char native_agent_option[PATH_MAX + 160];
    int agent_length = snprintf(native_agent_option, sizeof(native_agent_option),
            "-agentpath:%s=%d,%d,%d,%s", arguments[2], descriptor,
            readiness_pipe[1], config_descriptor, expected_properties_digest);
    if (agent_length < 0 || (size_t)agent_length >= sizeof(native_agent_option)) {
        fprintf(stderr, "native agent option exceeded its bounded buffer\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    char config_property[64];
    int config_property_length = snprintf(config_property, sizeof(config_property),
            "-Drsfabric.test.worldAuthority.configFd=%d", config_descriptor);
    if (config_property_length < 0
            || (size_t)config_property_length >= sizeof(config_property)) {
        fprintf(stderr, "config descriptor property exceeded its bounded buffer\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }
    char library_property[PATH_MAX + 64];
    int library_length = snprintf(library_property, sizeof(library_property),
            "-Drsfabric.test.worldAuthority.execProbe=%s", arguments[4]);
    if (library_length < 0 || (size_t)library_length >= sizeof(library_property)) {
        fprintf(stderr, "native exec probe property exceeded its bounded buffer\n");
        close(descriptor);
        close(readiness_pipe[1]);
        close(config_descriptor);
        return 1;
    }

    char *const java_arguments[] = {
        arguments[1],
        native_agent_option,
        descriptor_property,
        readiness_property,
        config_property,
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
    close(readiness_pipe[1]);
    close(config_descriptor);
    return 127;
}
