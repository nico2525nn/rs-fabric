#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#include "../../agent/native/runtime_origin_snapshot.h"

static unsigned char hex_digit_value(char digit) {
    if (digit >= '0' && digit <= '9') return (unsigned char) (digit - '0');
    if (digit >= 'a' && digit <= 'f') return (unsigned char) (digit - 'a' + 10);
    assert(0 && "invalid hexadecimal test vector");
    return 0;
}

static void assert_sha256_vector(const unsigned char *bytes, size_t length, const char *expected_hex) {
    unsigned char actual[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
    rs_fabric_sha256(bytes, length, actual);
    for (size_t index = 0; index < sizeof(actual); ++index) {
        unsigned char expected = (unsigned char) ((hex_digit_value(expected_hex[index * 2U]) << 4U)
                | hex_digit_value(expected_hex[index * 2U + 1U]));
        assert(actual[index] == expected);
    }
}

static void sha256_matches_padding_and_block_boundary_vectors(void) {
    static const char *const vectors[] = {
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        "9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318",
        "b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a",
        "7d3e74a05d7db15bce4ad9ec0658ea98e3f06eeecf16b4c6fff2da457ddc2f34",
        "ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb",
        "635361c48bb9eab14198e76ea8ab7f1a41685d6ad62aa9146d301d4f17eb0ae0",
        "6836cf13bac400e9105071cd6af47084dfacad4e5e302c94bfed24e013afb73e",
        "c12cb024a2e5551cca0e08fce8f1c5e314555cc3fef6329ee994a3db752166ae"
    };
    static const size_t lengths[] = {0, 55, 56, 63, 64, 65, 128, 129};
    unsigned char input[129];
    memset(input, 'a', sizeof(input));
    for (size_t index = 0; index < sizeof(lengths) / sizeof(lengths[0]); ++index) {
        assert_sha256_vector(input, lengths[index], vectors[index]);
    }
}

static void class_admission_is_bound_to_loader_name_and_exact_bytes(void) {
    static const unsigned char original_bytes[] = {0xca, 0xfe, 0xba, 0xbe, 0x01, 0x02, 0x03};
    static const unsigned char changed_bytes[] = {0xca, 0xfe, 0xba, 0xbe, 0x01, 0x02, 0x04};
    unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
    unsigned char changed_digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
    rs_fabric_sha256(original_bytes, sizeof(original_bytes), digest);
    rs_fabric_sha256(changed_bytes, sizeof(changed_bytes), changed_digest);

    RsFabricRuntimeOriginSnapshot snapshot = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 4) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 0, 101, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 1, 102, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, digest));
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 1, "dev/example/Target", 18, digest));
    assert(!rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, changed_digest));
    assert(!rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 2, "dev/example/Target", 18, digest));
    assert(!rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Other", 17, digest));

    uint64_t artifact_id = 0;
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/example/Target", 18, &artifact_id));
    assert(artifact_id == 101);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 1, "dev/example/Target", 18, &artifact_id));
    assert(artifact_id == 102);
    assert(rs_fabric_runtime_origin_snapshot_add_host(
            &snapshot, 0, 103, "dev/example/Target", 18) == 0);
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/example/Target", 18, &artifact_id));
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
    assert(snapshot.rules == NULL && snapshot.hosts == NULL && snapshot.count == 0);
}

static void invalid_or_uninitialized_snapshot_calls_fail_closed(void) {
    RsFabricRuntimeOriginSnapshot snapshot = {0};
    uint64_t artifact_id = 0;
    assert(rs_fabric_runtime_origin_snapshot_add_host(&snapshot, 0, 1, "x", 1) == -1);
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(&snapshot, 0, "x", 1, &artifact_id));
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 0) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 1, "x", 1, (const unsigned char[32]) {0})
            == -1);
    assert(rs_fabric_runtime_origin_snapshot_add_host(&snapshot, 0, 1, NULL, 1) == -1);
    assert(rs_fabric_runtime_origin_snapshot_add_host(&snapshot, 0, 1, "", 0) == -1);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);

    RsFabricRuntimeOriginSnapshot oversized = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&oversized, SIZE_MAX) == -1);
    assert(oversized.rules == NULL && oversized.hosts == NULL && oversized.capacity == 0);
    rs_fabric_runtime_origin_snapshot_destroy(&oversized);

    RsFabricRuntimeOriginSnapshot bounded_hosts = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&bounded_hosts, 1) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add_host(&bounded_hosts, 0, 1, "HostA", 5) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add_host(&bounded_hosts, 0, 1, "HostA", 5) == 0);
    assert(bounded_hosts.host_count == 1);
    assert(rs_fabric_runtime_origin_snapshot_add_host(&bounded_hosts, 0, 2, "HostB", 5) == -1);
    assert(bounded_hosts.host_count == 1);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &bounded_hosts, 0, "HostA", 5, &artifact_id));
    assert(artifact_id == 1);
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &bounded_hosts, 0, "HostB", 5, &artifact_id));
    rs_fabric_runtime_origin_snapshot_destroy(&bounded_hosts);
}

static void snapshot_initialization_is_single_owner_and_reusable_after_destroy(void) {
    static const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {1};
    RsFabricRuntimeOriginSnapshot origins = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 4) == 0);
    RsFabricRuntimeOriginRule *rules = origins.rules;
    RsFabricRuntimeOriginHostRule *hosts = origins.hosts;
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 8) == -1);
    assert(origins.rules == rules && origins.hosts == hosts && origins.maximum_entries == 4);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 1, "a", 1, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 2, "b", 1, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 3, "c", 1, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 4, "d", 1, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 1, "a", 1, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 5, "e", 1, digest) == -1);
    assert(origins.count == 4 && origins.host_count == 4);
    rs_fabric_runtime_origin_snapshot_destroy(&origins);
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 4) == 0);
    rs_fabric_runtime_origin_snapshot_destroy(&origins);

    RsFabricRuntimeModClassSnapshot classes = {0};
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&classes, 1) == 0);
    RsFabricRuntimeModClass *entries = classes.classes;
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&classes, 8) == -1);
    assert(classes.classes == entries && classes.capacity == 1);
    rs_fabric_runtime_mod_class_snapshot_destroy(&classes);
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&classes, 1) == 0);
    rs_fabric_runtime_mod_class_snapshot_destroy(&classes);
}

static void mod_class_membership_requires_a_sorted_snapshot(void) {
    RsFabricRuntimeModClassSnapshot raw = {0};
    assert(rs_fabric_runtime_mod_class_snapshot_sort(&raw) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&raw, 0, "mod/Target", 10) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&raw, 0) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_sort(&raw) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&raw, 0, "mod/Target", 10) == 0);
    rs_fabric_runtime_mod_class_snapshot_destroy(&raw);
    assert(rs_fabric_runtime_mod_class_snapshot_sort(&raw) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&raw, 0, "mod/Target", 10) == -1);

    RsFabricRuntimeModClassSnapshot snapshot = {0};
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&snapshot, 4) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 0, "mod/Worker", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 1, "mod/Worker", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 1, "mod/Target", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Target", 10) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_sort(&snapshot) == 0);

    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/Worker", 10));
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Worker", 10));
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Target", 10));
    assert(!rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/Target", 10));
    assert(!rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 2, "mod/Worker", 10));
    assert(!rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/WorkerX", 11));
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 0, "mod/AfterSort", 13) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/AfterSort", 13) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_sort(&snapshot) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/AfterSort", 13));

    rs_fabric_runtime_mod_class_snapshot_destroy(&snapshot);
    assert(snapshot.classes == NULL && snapshot.count == 0 && snapshot.sorted == 0);
}

static void terminal_snapshot_cleanup_requires_java_inventory_fallback(void) {
    assert(!rs_fabric_mod_thread_origin_requires_rejection(0, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE));
    assert(!rs_fabric_mod_thread_origin_requires_rejection(0, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL));
    assert(!rs_fabric_mod_thread_origin_requires_rejection(1, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL));
    assert(rs_fabric_mod_thread_origin_requires_rejection(1, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE));
}

int main(void) {
    sha256_matches_padding_and_block_boundary_vectors();
    class_admission_is_bound_to_loader_name_and_exact_bytes();
    invalid_or_uninitialized_snapshot_calls_fail_closed();
    snapshot_initialization_is_single_owner_and_reusable_after_destroy();
    mod_class_membership_requires_a_sorted_snapshot();
    terminal_snapshot_cleanup_requires_java_inventory_fallback();
    puts("runtime origin snapshot tests passed");
    return 0;
}
