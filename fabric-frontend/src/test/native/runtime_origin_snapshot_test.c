#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static size_t allocation_call_count;
static size_t failed_allocation_call = SIZE_MAX;

static void *snapshot_test_malloc(size_t size) {
    if (allocation_call_count++ == failed_allocation_call) return NULL;
    return malloc(size);
}

static void *snapshot_test_calloc(size_t count, size_t size) {
    if (allocation_call_count++ == failed_allocation_call) return NULL;
    return calloc(count, size);
}

static void snapshot_test_free(void *allocation) {
    free(allocation);
}

#define malloc snapshot_test_malloc
#define calloc snapshot_test_calloc
#define free snapshot_test_free

#define RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH 256U
#define RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES 1024U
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
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, digest) == -1);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 0, 101, "dev/example/Target", 18, changed_digest) == -1);
    assert(snapshot.count == 1 && snapshot.host_count == 1 && snapshot.name_bytes == 36);
    RsFabricRuntimeOriginHostRule *singleHost = NULL;
    for (size_t index = 0; index < snapshot.host_capacity; ++index) {
        if (snapshot.hosts[index].occupied) singleHost = &snapshot.hosts[index];
    }
    assert(singleHost != NULL && singleHost->artifact_count == 1 && !singleHost->ambiguous);
    singleHost->artifact_count = 0;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == -1);
    singleHost->artifact_count = 1;
    singleHost->artifact_id = 999;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == -1);
    singleHost->artifact_id = 101;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, digest) == 1);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 0, 101, "dev/example/Target", 18, digest) == -1);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);

    snapshot = (RsFabricRuntimeOriginSnapshot) {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 4) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 0, 101, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 1, 102, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &snapshot, 0, 103, "dev/example/Target", 18, digest) == 0);
    RsFabricRuntimeOriginHostRule *ambiguousHost = NULL;
    for (size_t index = 0; index < snapshot.host_capacity; ++index) {
        if (snapshot.hosts[index].occupied && snapshot.hosts[index].loader_index == 0) {
            ambiguousHost = &snapshot.hosts[index];
        }
    }
    assert(ambiguousHost != NULL && ambiguousHost->artifact_count == 2 && ambiguousHost->ambiguous);
    ambiguousHost->ambiguous = 0;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == -1);
    ambiguousHost->ambiguous = 1;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 1, "dev/example/Target", 18, digest) == 1);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, changed_digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 2, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Other", 17, digest) == 0);

    uint64_t artifact_id = 0;
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/example/Target", 18, &artifact_id) == 0);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 1, "dev/example/Target", 18, &artifact_id) == 1);
    assert(artifact_id == 102);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
    assert(snapshot.rules == NULL && snapshot.hosts == NULL && snapshot.count == 0
            && snapshot.name_bytes == 0 && snapshot.finalized == 0);
}

static void finalize_rederives_artifact_counts_for_each_host(void) {
    static const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {0x42};
    RsFabricRuntimeOriginSnapshot snapshot = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 8) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 11, "HostA", 5, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 21, "HostB", 5, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 22, "HostB", 5, digest) == 0);

    RsFabricRuntimeOriginHostRule *host_a = NULL;
    RsFabricRuntimeOriginHostRule *host_b = NULL;
    for (size_t index = 0; index < snapshot.host_capacity; ++index) {
        RsFabricRuntimeOriginHostRule *host = &snapshot.hosts[index];
        if (!host->occupied) continue;
        if (host->class_name_length == 5 && memcmp(host->class_name, "HostA", 5) == 0) host_a = host;
        if (host->class_name_length == 5 && memcmp(host->class_name, "HostB", 5) == 0) host_b = host;
    }
    assert(host_a != NULL && host_b != NULL);
    assert(snapshot.count == 3 && host_a->artifact_count + host_b->artifact_count == 3);

    // Preserve the global sum while moving one artifact count to the wrong host.
    host_a->artifact_count = 2;
    host_a->ambiguous = 1;
    host_b->artifact_count = 1;
    host_b->ambiguous = 0;
    assert(host_a->artifact_count + host_b->artifact_count == snapshot.count);
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == -1);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
}

static void finalize_rejects_duplicate_host_artifact_identity(void) {
    static const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {0x73};
    RsFabricRuntimeOriginSnapshot snapshot = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 4) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 31, "DuplicateHost", 13, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 32, "DuplicateHost", 13, digest) == 0);

    RsFabricRuntimeOriginRule *first_rule = NULL;
    RsFabricRuntimeOriginRule *second_rule = NULL;
    for (size_t index = 0; index < snapshot.capacity; ++index) {
        RsFabricRuntimeOriginRule *rule = &snapshot.rules[index];
        if (!rule->occupied) continue;
        if (first_rule == NULL) first_rule = rule;
        else second_rule = rule;
    }
    assert(first_rule != NULL && second_rule != NULL && first_rule->artifact_id != second_rule->artifact_id);

    // Keep each rule's own hash internally consistent while duplicating the
    // host/artifact identity. Finalization must reject the identity collision.
    second_rule->artifact_id = first_rule->artifact_id;
    second_rule->hash = rs_fabric_runtime_origin_rule_hash(
            second_rule->loader_index, second_rule->class_name,
            second_rule->class_name_length, second_rule->artifact_id);
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == -1);
    assert(!snapshot.finalized);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
}

static void finalize_allocation_failure_is_retryable(void) {
    static const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {0x84};
    RsFabricRuntimeOriginSnapshot snapshot = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 4) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 41, "RetryHost", 9, digest) == 0);

    failed_allocation_call = allocation_call_count;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == -1);
    assert(!snapshot.finalized);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "RetryHost", 9, digest) == -1);

    failed_allocation_call = SIZE_MAX;
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "RetryHost", 9, digest) == 1);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
}

static void invalid_or_uninitialized_snapshot_calls_fail_closed(void) {
    RsFabricRuntimeOriginSnapshot snapshot = {0};
    uint64_t artifact_id = 0;
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "x", 1, &artifact_id) == -1);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "x", 1, (const unsigned char[32]) {0}) == -1);
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 0) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 1, "x", 1, (const unsigned char[32]) {0})
            == -1);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 1, "", 0, (const unsigned char[32]) {0})
            == -1);
    assert(rs_fabric_runtime_origin_snapshot_finalize(&snapshot) == 0);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "x", 1, &artifact_id) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "", 0, (const unsigned char[32]) {0}) == -1);
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);

    RsFabricRuntimeOriginSnapshot oversized = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&oversized, SIZE_MAX) == -1);
    assert(oversized.rules == NULL && oversized.hosts == NULL && oversized.capacity == 0);
    rs_fabric_runtime_origin_snapshot_destroy(&oversized);

}

static void terminal_snapshot_state_uses_retained_java_artifact_proof(void) {
    assert(rs_fabric_mod_thread_origin_requires_rejection(
            1, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_UNARMED) == 1);
    assert(rs_fabric_mod_thread_origin_requires_rejection(
            1, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE) == 1);
    assert(rs_fabric_mod_thread_origin_requires_rejection(
            1, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL) == 0);
    assert(rs_fabric_mod_thread_origin_requires_rejection(
            0, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE) == 0);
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
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&raw, 0, "mod/Target", 10) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&raw, 0, "", 0) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_finalize(&raw) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&raw, 0, "mod/Target", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&raw, 0, "", 0) == -1);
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
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Target", 10) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_finalize(&snapshot) == 0);

    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/Worker", 10) == 1);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Worker", 10) == 1);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Target", 10) == 1);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/Target", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 2, "mod/Worker", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/WorkerX", 11) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 0, "mod/AfterSort", 13) == -1);
    assert(rs_fabric_runtime_mod_class_snapshot_finalize(&snapshot) == 0);

    rs_fabric_runtime_mod_class_snapshot_destroy(&snapshot);
    assert(snapshot.classes == NULL && snapshot.count == 0 && snapshot.sorted == 0
            && snapshot.finalized == 0 && snapshot.name_bytes == 0);
}

static void class_name_storage_is_bounded_before_either_index_changes(void) {
    char class_name[200];
    char too_long[RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH + 1U];
    memset(class_name, 'x', sizeof(class_name));
    memset(too_long, 'y', sizeof(too_long));
    static const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {0x5a};

    RsFabricRuntimeOriginSnapshot origins = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 8) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(
            &origins, 0, 1, too_long, sizeof(too_long), digest) == -1);
    assert(origins.count == 0 && origins.host_count == 0 && origins.name_bytes == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 0, 1, class_name, sizeof(class_name), digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 1, 2, class_name, sizeof(class_name), digest) == 0);
    assert(origins.count == 2 && origins.host_count == 2 && origins.name_bytes == 800);
    assert(rs_fabric_runtime_origin_snapshot_add(&origins, 2, 3, class_name, sizeof(class_name), digest) == -1);
    assert(origins.count == 2 && origins.host_count == 2 && origins.name_bytes == 800);
    assert(rs_fabric_runtime_origin_snapshot_finalize(&origins) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &origins, 1, class_name, sizeof(class_name), digest) == 1);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &origins, 2, class_name, sizeof(class_name), digest) == 0);
    rs_fabric_runtime_origin_snapshot_destroy(&origins);

    RsFabricRuntimeModClassSnapshot classes = {0};
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&classes, 8) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(
            &classes, 0, too_long, sizeof(too_long)) == -1);
    assert(classes.count == 0 && classes.name_bytes == 0);
    for (size_t index = 0; index < 5; ++index) {
        assert(rs_fabric_runtime_mod_class_snapshot_add(
                &classes, index, class_name, sizeof(class_name)) == 0);
    }
    assert(classes.count == 5 && classes.name_bytes == 1000);
    assert(rs_fabric_runtime_mod_class_snapshot_add(
            &classes, 5, class_name, sizeof(class_name)) == -1);
    assert(classes.count == 5 && classes.name_bytes == 1000);
    assert(rs_fabric_runtime_mod_class_snapshot_finalize(&classes) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_contains(
            &classes, 4, class_name, sizeof(class_name)) == 1);
    rs_fabric_runtime_mod_class_snapshot_destroy(&classes);
}

static void allocation_failures_leave_snapshots_unchanged(void) {
    static const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {0xa5};
    const char class_name[] = "dev/example/AllocationFailure";

    RsFabricRuntimeOriginSnapshot origins = {0};
    failed_allocation_call = allocation_call_count;
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 4) == -1);
    assert(origins.rules == NULL && origins.hosts == NULL && origins.capacity == 0
            && origins.count == 0 && origins.name_bytes == 0);
    failed_allocation_call = allocation_call_count + 1U;
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 4) == -1);
    assert(origins.rules == NULL && origins.hosts == NULL && origins.capacity == 0
            && origins.count == 0 && origins.name_bytes == 0);
    failed_allocation_call = SIZE_MAX;
    assert(rs_fabric_runtime_origin_snapshot_initialize(&origins, 4) == 0);
    failed_allocation_call = allocation_call_count;
    assert(rs_fabric_runtime_origin_snapshot_add(
            &origins, 0, 11, class_name, sizeof(class_name) - 1U, digest) == -1);
    assert(origins.count == 0 && origins.host_count == 0 && origins.name_bytes == 0);

    failed_allocation_call = allocation_call_count + 1U;
    assert(rs_fabric_runtime_origin_snapshot_add(
            &origins, 0, 11, class_name, sizeof(class_name) - 1U, digest) == -1);
    assert(origins.count == 0 && origins.host_count == 0 && origins.name_bytes == 0);

    failed_allocation_call = SIZE_MAX;
    assert(rs_fabric_runtime_origin_snapshot_add(
            &origins, 0, 11, class_name, sizeof(class_name) - 1U, digest) == 0);
    assert(origins.count == 1 && origins.host_count == 1
            && origins.name_bytes == 2U * (sizeof(class_name) - 1U));
    rs_fabric_runtime_origin_snapshot_destroy(&origins);

    RsFabricRuntimeModClassSnapshot classes = {0};
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&classes, 1) == 0);
    failed_allocation_call = allocation_call_count;
    assert(rs_fabric_runtime_mod_class_snapshot_add(
            &classes, 0, class_name, sizeof(class_name) - 1U) == -1);
    assert(classes.count == 0 && classes.name_bytes == 0);
    failed_allocation_call = SIZE_MAX;
    assert(rs_fabric_runtime_mod_class_snapshot_add(
            &classes, 0, class_name, sizeof(class_name) - 1U) == 0);
    assert(classes.count == 1 && classes.name_bytes == sizeof(class_name) - 1U);
    rs_fabric_runtime_mod_class_snapshot_destroy(&classes);
}

int main(void) {
    sha256_matches_padding_and_block_boundary_vectors();
    class_admission_is_bound_to_loader_name_and_exact_bytes();
    finalize_rederives_artifact_counts_for_each_host();
    finalize_rejects_duplicate_host_artifact_identity();
    finalize_allocation_failure_is_retryable();
    invalid_or_uninitialized_snapshot_calls_fail_closed();
    terminal_snapshot_state_uses_retained_java_artifact_proof();
    snapshot_initialization_is_single_owner_and_reusable_after_destroy();
    mod_class_membership_requires_a_sorted_snapshot();
    class_name_storage_is_bounded_before_either_index_changes();
    allocation_failures_leave_snapshots_unchanged();
    puts("runtime origin snapshot tests passed");
    return 0;
}
