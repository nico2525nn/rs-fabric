#ifndef RS_FABRIC_RUNTIME_ORIGIN_SNAPSHOT_H
#define RS_FABRIC_RUNTIME_ORIGIN_SNAPSHOT_H

// Snapshot structs are owning values: initialize them from {0} and destroy
// them before reuse. Build snapshots privately with one writer, finalize them,
// then publish with caller-provided synchronization. Queries are valid only
// after publication; destruction must wait until all readers have drained.
// Discard a candidate if any insertion fails.

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE 32U
#ifndef RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
#define RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH 65535U
#endif
#ifndef RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES
#define RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES (64U * 1024U * 1024U)
#endif

enum {
    RS_FABRIC_MOD_ORIGIN_SNAPSHOT_UNARMED = 0,
    RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE = 1,
    RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL = 2
};

static inline int rs_fabric_mod_thread_origin_requires_rejection(
        int class_origin_verdict, int snapshot_state_after_lookup) {
    // Terminal cleanup releases native loader identities. An unavailable native
    // verdict then belongs to Java's retained artifact/digest proof.
    return class_origin_verdict != 0
            && snapshot_state_after_lookup != RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL;
}

typedef struct RsFabricRuntimeOriginRule {
    size_t loader_index;
    uint64_t artifact_id;
    char *class_name;
    size_t class_name_length;
    unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
    uint64_t hash;
    int occupied;
} RsFabricRuntimeOriginRule;

typedef struct RsFabricRuntimeOriginHostRule {
    size_t loader_index;
    uint64_t artifact_id;
    char *class_name;
    size_t class_name_length;
    uint64_t hash;
    size_t artifact_count;
    int ambiguous;
    int occupied;
} RsFabricRuntimeOriginHostRule;

typedef struct RsFabricRuntimeOriginArtifactIdentity {
    size_t host_index;
    uint64_t artifact_id;
} RsFabricRuntimeOriginArtifactIdentity;

typedef struct RsFabricRuntimeOriginSnapshot {
    RsFabricRuntimeOriginRule *rules;
    size_t capacity;
    size_t count;
    size_t maximum_entries;
    size_t name_bytes;
    RsFabricRuntimeOriginHostRule *hosts;
    size_t host_capacity;
    size_t host_count;
    int finalized;
} RsFabricRuntimeOriginSnapshot;

typedef struct RsFabricRuntimeModClass {
    size_t loader_index;
    char *class_name;
    size_t class_name_length;
} RsFabricRuntimeModClass;

typedef struct RsFabricRuntimeModClassSnapshot {
    RsFabricRuntimeModClass *classes;
    size_t capacity;
    size_t count;
    int sorted;
    int initialized;
    int finalized;
    size_t name_bytes;
} RsFabricRuntimeModClassSnapshot;

static inline int rs_fabric_runtime_mod_class_compare(const void *left_pointer, const void *right_pointer) {
    const RsFabricRuntimeModClass *left = (const RsFabricRuntimeModClass *) left_pointer;
    const RsFabricRuntimeModClass *right = (const RsFabricRuntimeModClass *) right_pointer;
    if (left->loader_index < right->loader_index) return -1;
    if (left->loader_index > right->loader_index) return 1;
    size_t common_length = left->class_name_length < right->class_name_length
            ? left->class_name_length
            : right->class_name_length;
    int name_order = memcmp(left->class_name, right->class_name, common_length);
    if (name_order != 0) return name_order;
    if (left->class_name_length < right->class_name_length) return -1;
    if (left->class_name_length > right->class_name_length) return 1;
    return 0;
}

static inline int rs_fabric_runtime_mod_class_snapshot_initialize(
        RsFabricRuntimeModClassSnapshot *snapshot, size_t maximum_classes) {
    if (snapshot == NULL || maximum_classes > SIZE_MAX / sizeof(RsFabricRuntimeModClass)) return -1;
    // Snapshot values must start zero-initialized; refusing an occupied value
    // prevents reinitialization from losing owned allocations.
    if (snapshot->classes != NULL || snapshot->capacity != 0 || snapshot->count != 0
            || snapshot->sorted != 0 || snapshot->initialized != 0
            || snapshot->finalized != 0 || snapshot->name_bytes != 0) {
        return -1;
    }
    RsFabricRuntimeModClassSnapshot candidate = {0};
    candidate.classes = maximum_classes == 0
            ? NULL
            : (RsFabricRuntimeModClass *) calloc(maximum_classes, sizeof(RsFabricRuntimeModClass));
    if (maximum_classes != 0 && candidate.classes == NULL) return -1;
    candidate.capacity = maximum_classes;
    candidate.sorted = 1;
    candidate.initialized = 1;
    *snapshot = candidate;
    return 0;
}

static inline int rs_fabric_runtime_mod_class_snapshot_add(
        RsFabricRuntimeModClassSnapshot *snapshot,
        size_t loader_index,
        const char *class_name,
        size_t class_name_length) {
    if (snapshot == NULL || !snapshot->initialized || snapshot->finalized || snapshot->classes == NULL
            || class_name == NULL || class_name_length == 0
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
            || snapshot->name_bytes > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - snapshot->name_bytes
            || snapshot->count >= snapshot->capacity) return -1;
    char *name_copy = (char *) malloc(class_name_length);
    if (name_copy == NULL) return -1;
    memcpy(name_copy, class_name, class_name_length);
    RsFabricRuntimeModClass *entry = &snapshot->classes[snapshot->count++];
    entry->loader_index = loader_index;
    entry->class_name = name_copy;
    entry->class_name_length = class_name_length;
    snapshot->name_bytes += class_name_length;
    snapshot->sorted = 0;
    return 0;
}

static inline int rs_fabric_runtime_mod_class_snapshot_sort(RsFabricRuntimeModClassSnapshot *snapshot) {
    if (snapshot == NULL || !snapshot->initialized || snapshot->count > snapshot->capacity
            || (snapshot->count > 0 && snapshot->classes == NULL)) return -1;
    if (snapshot->finalized) return 0;
    if (snapshot->count > 1) {
        qsort(snapshot->classes, snapshot->count, sizeof(RsFabricRuntimeModClass),
                rs_fabric_runtime_mod_class_compare);
    }
    snapshot->sorted = 1;
    return 0;
}

static inline int rs_fabric_runtime_mod_class_snapshot_finalize(RsFabricRuntimeModClassSnapshot *snapshot) {
    if (snapshot == NULL || !snapshot->initialized) return -1;
    if (snapshot->finalized) return 0;
    if (snapshot->count > snapshot->capacity
            || (snapshot->count > 0 && snapshot->classes == NULL)) return -1;
    size_t stored_name_bytes = 0;
    for (size_t index = 0; index < snapshot->count; ++index) {
        const RsFabricRuntimeModClass *entry = &snapshot->classes[index];
        if (entry->class_name == NULL || entry->class_name_length == 0
                || entry->class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
                || entry->class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - stored_name_bytes) {
            return -1;
        }
        stored_name_bytes += entry->class_name_length;
    }
    if (stored_name_bytes != snapshot->name_bytes) return -1;
    if (rs_fabric_runtime_mod_class_snapshot_sort(snapshot) != 0) return -1;
    snapshot->finalized = 1;
    return 0;
}

static inline int rs_fabric_runtime_mod_class_snapshot_contains(
        const RsFabricRuntimeModClassSnapshot *snapshot,
        size_t loader_index,
        const char *class_name,
        size_t class_name_length) {
    if (snapshot == NULL || !snapshot->initialized || class_name == NULL || class_name_length == 0
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
            || !snapshot->sorted || !snapshot->finalized) return -1;
    if (snapshot->count == 0) return 0;
    if (snapshot->classes == NULL) return -1;
    size_t lower = 0;
    size_t upper = snapshot->count;
    while (lower < upper) {
        size_t middle = lower + (upper - lower) / 2U;
        const RsFabricRuntimeModClass *entry = &snapshot->classes[middle];
        int order;
        if (entry->loader_index < loader_index) {
            order = -1;
        } else if (entry->loader_index > loader_index) {
            order = 1;
        } else {
            size_t common_length = entry->class_name_length < class_name_length
                    ? entry->class_name_length
                    : class_name_length;
            order = memcmp(entry->class_name, class_name, common_length);
            if (order == 0 && entry->class_name_length < class_name_length) order = -1;
            if (order == 0 && entry->class_name_length > class_name_length) order = 1;
        }
        if (order == 0) return 1;
        if (order < 0) lower = middle + 1U;
        else upper = middle;
    }
    return 0;
}

static inline void rs_fabric_runtime_mod_class_snapshot_destroy(RsFabricRuntimeModClassSnapshot *snapshot) {
    if (snapshot == NULL) return;
    for (size_t index = 0; index < snapshot->count; ++index) free(snapshot->classes[index].class_name);
    free(snapshot->classes);
    snapshot->classes = NULL;
    snapshot->capacity = 0;
    snapshot->count = 0;
    snapshot->sorted = 0;
    snapshot->initialized = 0;
    snapshot->finalized = 0;
    snapshot->name_bytes = 0;
}

static inline uint32_t rs_fabric_sha256_rotate_right(uint32_t value, unsigned int amount) {
    return (value >> amount) | (value << (32U - amount));
}

static inline void rs_fabric_sha256_transform(uint32_t state[8], const unsigned char block[64]) {
    static const uint32_t constants[64] = {
        0x428a2f98U, 0x71374491U, 0xb5c0fbcfU, 0xe9b5dba5U, 0x3956c25bU, 0x59f111f1U, 0x923f82a4U,
        0xab1c5ed5U, 0xd807aa98U, 0x12835b01U, 0x243185beU, 0x550c7dc3U, 0x72be5d74U, 0x80deb1feU,
        0x9bdc06a7U, 0xc19bf174U, 0xe49b69c1U, 0xefbe4786U, 0x0fc19dc6U, 0x240ca1ccU, 0x2de92c6fU,
        0x4a7484aaU, 0x5cb0a9dcU, 0x76f988daU, 0x983e5152U, 0xa831c66dU, 0xb00327c8U, 0xbf597fc7U,
        0xc6e00bf3U, 0xd5a79147U, 0x06ca6351U, 0x14292967U, 0x27b70a85U, 0x2e1b2138U, 0x4d2c6dfcU,
        0x53380d13U, 0x650a7354U, 0x766a0abbU, 0x81c2c92eU, 0x92722c85U, 0xa2bfe8a1U, 0xa81a664bU,
        0xc24b8b70U, 0xc76c51a3U, 0xd192e819U, 0xd6990624U, 0xf40e3585U, 0x106aa070U, 0x19a4c116U,
        0x1e376c08U, 0x2748774cU, 0x34b0bcb5U, 0x391c0cb3U, 0x4ed8aa4aU, 0x5b9cca4fU, 0x682e6ff3U,
        0x748f82eeU, 0x78a5636fU, 0x84c87814U, 0x8cc70208U, 0x90befffaU, 0xa4506cebU, 0xbef9a3f7U,
        0xc67178f2U
    };
    uint32_t words[64];
    for (size_t index = 0; index < 16; ++index) {
        size_t offset = index * 4U;
        words[index] = ((uint32_t) block[offset] << 24U)
                | ((uint32_t) block[offset + 1U] << 16U)
                | ((uint32_t) block[offset + 2U] << 8U)
                | (uint32_t) block[offset + 3U];
    }
    for (size_t index = 16; index < 64; ++index) {
        uint32_t left = words[index - 15U];
        uint32_t right = words[index - 2U];
        uint32_t sigma0 = rs_fabric_sha256_rotate_right(left, 7U)
                ^ rs_fabric_sha256_rotate_right(left, 18U) ^ (left >> 3U);
        uint32_t sigma1 = rs_fabric_sha256_rotate_right(right, 17U)
                ^ rs_fabric_sha256_rotate_right(right, 19U) ^ (right >> 10U);
        words[index] = words[index - 16U] + sigma0 + words[index - 7U] + sigma1;
    }

    uint32_t a = state[0];
    uint32_t b = state[1];
    uint32_t c = state[2];
    uint32_t d = state[3];
    uint32_t e = state[4];
    uint32_t f = state[5];
    uint32_t g = state[6];
    uint32_t h = state[7];
    for (size_t index = 0; index < 64; ++index) {
        uint32_t upper_e = rs_fabric_sha256_rotate_right(e, 6U)
                ^ rs_fabric_sha256_rotate_right(e, 11U) ^ rs_fabric_sha256_rotate_right(e, 25U);
        uint32_t choose = (e & f) ^ ((~e) & g);
        uint32_t first = h + upper_e + choose + constants[index] + words[index];
        uint32_t upper_a = rs_fabric_sha256_rotate_right(a, 2U)
                ^ rs_fabric_sha256_rotate_right(a, 13U) ^ rs_fabric_sha256_rotate_right(a, 22U);
        uint32_t majority = (a & b) ^ (a & c) ^ (b & c);
        uint32_t second = upper_a + majority;
        h = g;
        g = f;
        f = e;
        e = d + first;
        d = c;
        c = b;
        b = a;
        a = first + second;
    }
    state[0] += a;
    state[1] += b;
    state[2] += c;
    state[3] += d;
    state[4] += e;
    state[5] += f;
    state[6] += g;
    state[7] += h;
}

// `bytes` must address `length` readable bytes and `digest` must address 32
// writable bytes. A NULL `bytes` pointer is valid only when length is zero.
static inline void rs_fabric_sha256(const unsigned char *bytes, size_t length, unsigned char digest[32]) {
    uint32_t state[8] = {
        0x6a09e667U, 0xbb67ae85U, 0x3c6ef372U, 0xa54ff53aU,
        0x510e527fU, 0x9b05688cU, 0x1f83d9abU, 0x5be0cd19U
    };
    size_t complete_blocks = length / 64U;
    for (size_t index = 0; index < complete_blocks; ++index) {
        rs_fabric_sha256_transform(state, bytes + index * 64U);
    }
    unsigned char tail[128] = {0};
    size_t remainder = length % 64U;
    if (remainder != 0) {
        memcpy(tail, bytes + complete_blocks * 64U, remainder);
    }
    tail[remainder] = 0x80U;
    size_t tail_length = remainder < 56U ? 64U : 128U;
    uint64_t bit_length = (uint64_t) length * 8U;
    for (size_t index = 0; index < 8; ++index) {
        tail[tail_length - 1U - index] = (unsigned char) (bit_length >> (index * 8U));
    }
    rs_fabric_sha256_transform(state, tail);
    if (tail_length == 128U) {
        rs_fabric_sha256_transform(state, tail + 64U);
    }
    for (size_t index = 0; index < 8; ++index) {
        digest[index * 4U] = (unsigned char) (state[index] >> 24U);
        digest[index * 4U + 1U] = (unsigned char) (state[index] >> 16U);
        digest[index * 4U + 2U] = (unsigned char) (state[index] >> 8U);
        digest[index * 4U + 3U] = (unsigned char) state[index];
    }
}

static inline uint64_t rs_fabric_runtime_origin_rule_hash(
        size_t loader_index,
        const char *class_name,
        size_t class_name_length,
        uint64_t artifact_id) {
    uint64_t hash = 1469598103934665603ULL;
    for (size_t index = 0; index < sizeof(loader_index); ++index) {
        hash ^= (unsigned char) (loader_index >> (index * 8U));
        hash *= 1099511628211ULL;
    }
    for (size_t index = 0; index < class_name_length; ++index) {
        hash ^= (unsigned char) class_name[index];
        hash *= 1099511628211ULL;
    }
    for (size_t index = 0; index < sizeof(artifact_id); ++index) {
        hash ^= (unsigned char) (artifact_id >> (index * 8U));
        hash *= 1099511628211ULL;
    }
    return hash;
}

static inline uint64_t rs_fabric_runtime_origin_host_hash(
        size_t loader_index, const char *class_name, size_t class_name_length) {
    uint64_t hash = 1469598103934665603ULL;
    for (size_t index = 0; index < sizeof(loader_index); ++index) {
        hash ^= (unsigned char) (loader_index >> (index * 8U));
        hash *= 1099511628211ULL;
    }
    for (size_t index = 0; index < class_name_length; ++index) {
        hash ^= (unsigned char) class_name[index];
        hash *= 1099511628211ULL;
    }
    return hash;
}

static inline RsFabricRuntimeOriginHostRule *rs_fabric_runtime_origin_snapshot_find_host(
        RsFabricRuntimeOriginSnapshot *snapshot,
        size_t loader_index,
        const char *class_name,
        size_t class_name_length) {
    uint64_t hash = rs_fabric_runtime_origin_host_hash(loader_index, class_name, class_name_length);
    size_t position = (size_t) hash & (snapshot->host_capacity - 1U);
    for (size_t probe = 0; probe < snapshot->host_capacity; ++probe) {
        RsFabricRuntimeOriginHostRule *host = &snapshot->hosts[position];
        if (!host->occupied) return host;
        if (host->hash == hash && host->loader_index == loader_index
                && host->class_name_length == class_name_length
                && memcmp(host->class_name, class_name, class_name_length) == 0) return host;
        position = (position + 1U) & (snapshot->host_capacity - 1U);
    }
    return NULL;
}

static inline int rs_fabric_runtime_origin_snapshot_initialize(
        RsFabricRuntimeOriginSnapshot *snapshot, size_t maximum_entries) {
    if (snapshot == NULL || maximum_entries > (SIZE_MAX - 1U) / 2U) {
        return -1;
    }
    // Callers pass a zero-initialized value and destroy it before reuse.
    // Refusing an occupied snapshot keeps both arrays transactionally owned.
    if (snapshot->rules != NULL || snapshot->capacity != 0 || snapshot->count != 0
            || snapshot->maximum_entries != 0 || snapshot->name_bytes != 0 || snapshot->hosts != NULL
            || snapshot->host_capacity != 0 || snapshot->host_count != 0 || snapshot->finalized != 0) {
        return -1;
    }
    size_t minimum_capacity = maximum_entries * 2U + 1U;
    size_t capacity = 1U;
    while (capacity < minimum_capacity) {
        if (capacity > SIZE_MAX / 2U) {
            return -1;
        }
        capacity *= 2U;
    }
    if (capacity > SIZE_MAX / sizeof(RsFabricRuntimeOriginRule)
            || capacity > SIZE_MAX / sizeof(RsFabricRuntimeOriginHostRule)) {
        return -1;
    }
    RsFabricRuntimeOriginRule *rules = (RsFabricRuntimeOriginRule *) calloc(
            capacity, sizeof(RsFabricRuntimeOriginRule));
    RsFabricRuntimeOriginHostRule *hosts = (RsFabricRuntimeOriginHostRule *) calloc(
            capacity, sizeof(RsFabricRuntimeOriginHostRule));
    if (rules == NULL || hosts == NULL) {
        free(rules);
        free(hosts);
        return -1;
    }
    snapshot->rules = rules;
    snapshot->capacity = capacity;
    snapshot->count = 0;
    snapshot->maximum_entries = maximum_entries;
    snapshot->name_bytes = 0;
    snapshot->hosts = hosts;
    snapshot->host_capacity = capacity;
    snapshot->host_count = 0;
    snapshot->finalized = 0;
    return 0;
}

static inline int rs_fabric_runtime_origin_artifact_identity_compare(
        const void *left_pointer, const void *right_pointer) {
    const RsFabricRuntimeOriginArtifactIdentity *left =
            (const RsFabricRuntimeOriginArtifactIdentity *) left_pointer;
    const RsFabricRuntimeOriginArtifactIdentity *right =
            (const RsFabricRuntimeOriginArtifactIdentity *) right_pointer;
    if (left->host_index < right->host_index) return -1;
    if (left->host_index > right->host_index) return 1;
    if (left->artifact_id < right->artifact_id) return -1;
    if (left->artifact_id > right->artifact_id) return 1;
    return 0;
}

static inline int rs_fabric_runtime_origin_snapshot_finalize(RsFabricRuntimeOriginSnapshot *snapshot) {
    if (snapshot == NULL || snapshot->rules == NULL || snapshot->hosts == NULL
            || snapshot->capacity == 0 || snapshot->host_capacity == 0
            || snapshot->count > snapshot->maximum_entries
            || snapshot->host_count > snapshot->host_capacity / 2U
            || snapshot->count > SIZE_MAX / sizeof(RsFabricRuntimeOriginArtifactIdentity)) return -1;
    RsFabricRuntimeOriginArtifactIdentity *identities = snapshot->count == 0
            ? NULL
            : (RsFabricRuntimeOriginArtifactIdentity *) malloc(
                    snapshot->count * sizeof(RsFabricRuntimeOriginArtifactIdentity));
    if (snapshot->count > 0 && identities == NULL) return -1;

    size_t rule_count = 0;
    size_t host_count = 0;
    size_t stored_name_bytes = 0;
    int valid = 1;
    for (size_t index = 0; index < snapshot->capacity; ++index) {
        const RsFabricRuntimeOriginRule *rule = &snapshot->rules[index];
        if (!rule->occupied) continue;
        if (rule_count >= snapshot->count || rule->class_name == NULL || rule->class_name_length == 0
                || rule->class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
                || stored_name_bytes > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES
                || rule->class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - stored_name_bytes
                || rule->hash != rs_fabric_runtime_origin_rule_hash(
                        rule->loader_index, rule->class_name, rule->class_name_length, rule->artifact_id)) {
            valid = 0;
            break;
        }
        RsFabricRuntimeOriginHostRule *host = rs_fabric_runtime_origin_snapshot_find_host(
                snapshot, rule->loader_index, rule->class_name, rule->class_name_length);
        if (host == NULL || !host->occupied) {
            valid = 0;
            break;
        }
        identities[rule_count] = (RsFabricRuntimeOriginArtifactIdentity) {
            .host_index = (size_t) (host - snapshot->hosts),
            .artifact_id = rule->artifact_id
        };
        ++rule_count;
        stored_name_bytes += rule->class_name_length;
    }
    if (!valid || rule_count != snapshot->count) {
        free(identities);
        return -1;
    }

    for (size_t index = 0; index < snapshot->host_capacity; ++index) {
        const RsFabricRuntimeOriginHostRule *host = &snapshot->hosts[index];
        if (!host->occupied) continue;
        if (host->class_name == NULL || host->class_name_length == 0
                || host->class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
                || stored_name_bytes > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES
                || host->class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - stored_name_bytes
                || host->hash != rs_fabric_runtime_origin_host_hash(
                        host->loader_index, host->class_name, host->class_name_length)) {
            valid = 0;
            break;
        }
        ++host_count;
        stored_name_bytes += host->class_name_length;
    }
    if (!valid || host_count != snapshot->host_count || stored_name_bytes != snapshot->name_bytes) {
        free(identities);
        return -1;
    }

    if (rule_count > 1U) {
        qsort(identities, rule_count, sizeof(RsFabricRuntimeOriginArtifactIdentity),
                rs_fabric_runtime_origin_artifact_identity_compare);
    }
    size_t identity_index = 0;
    size_t identity_host_count = 0;
    while (identity_index < rule_count) {
        size_t group_start = identity_index;
        size_t host_index = identities[group_start].host_index;
        uint64_t first_artifact_id = identities[group_start].artifact_id;
        ++identity_index;
        while (identity_index < rule_count && identities[identity_index].host_index == host_index) {
            if (identities[identity_index].artifact_id == identities[identity_index - 1U].artifact_id) {
                free(identities);
                return -1;
            }
            ++identity_index;
        }
        if (host_index >= snapshot->host_capacity || !snapshot->hosts[host_index].occupied) {
            free(identities);
            return -1;
        }
        const RsFabricRuntimeOriginHostRule *host = &snapshot->hosts[host_index];
        size_t distinct_artifact_count = identity_index - group_start;
        if (host->artifact_count != distinct_artifact_count
                || host->ambiguous != (distinct_artifact_count > 1U)
                || (distinct_artifact_count == 1U && host->artifact_id != first_artifact_id)) {
            free(identities);
            return -1;
        }
        ++identity_host_count;
    }
    free(identities);
    if (identity_host_count != host_count) return -1;
    snapshot->finalized = 1;
    return 0;
}

static inline int rs_fabric_runtime_origin_snapshot_add(
        RsFabricRuntimeOriginSnapshot *snapshot,
        size_t loader_index,
        uint64_t artifact_id,
        const char *class_name,
        size_t class_name_length,
        const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE]) {
    if (snapshot == NULL || snapshot->rules == NULL || snapshot->hosts == NULL || snapshot->finalized
            || snapshot->capacity == 0 || snapshot->host_capacity == 0
            || class_name == NULL || class_name_length == 0
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH || digest == NULL) {
        return -1;
    }
    uint64_t hash = rs_fabric_runtime_origin_rule_hash(
            loader_index, class_name, class_name_length, artifact_id);
    size_t position = (size_t) hash & (snapshot->capacity - 1U);
    RsFabricRuntimeOriginRule *empty_rule = NULL;
    for (size_t probe = 0; probe < snapshot->capacity; ++probe) {
        RsFabricRuntimeOriginRule *rule = &snapshot->rules[position];
        if (!rule->occupied) {
            empty_rule = rule;
            break;
        }
        if (rule->hash == hash && rule->loader_index == loader_index
                && rule->class_name_length == class_name_length
                && memcmp(rule->class_name, class_name, class_name_length) == 0
                && rule->artifact_id == artifact_id) {
            return memcmp(rule->digest, digest, RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE) == 0 ? 0 : -1;
        }
        position = (position + 1U) & (snapshot->capacity - 1U);
    }
    if (empty_rule == NULL || snapshot->count >= snapshot->maximum_entries
            || snapshot->count >= snapshot->capacity / 2U) {
        return -1;
    }
    RsFabricRuntimeOriginHostRule *host = rs_fabric_runtime_origin_snapshot_find_host(
            snapshot, loader_index, class_name, class_name_length);
    if (host == NULL) return -1;
    int new_host = !host->occupied;
    int new_artifact = !new_host && host->artifact_id != artifact_id;
    if (new_artifact && host->artifact_count == SIZE_MAX) return -1;
    if (new_host && (snapshot->host_count >= snapshot->maximum_entries
            || snapshot->host_count >= snapshot->host_capacity / 2U)) return -1;
    if (snapshot->name_bytes > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - snapshot->name_bytes) {
        return -1;
    }
    size_t additional_name_bytes = class_name_length;
    if (new_host) {
        if (class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - additional_name_bytes) {
            return -1;
        }
        additional_name_bytes += class_name_length;
    }
    if (additional_name_bytes > RS_FABRIC_RUNTIME_ORIGIN_MAX_TOTAL_CLASS_NAME_BYTES - snapshot->name_bytes) {
        return -1;
    }

    // Allocate every owned string before changing either index. If allocation
    // fails, both the host and digest indexes remain unchanged.
    char *rule_name_copy = (char *) malloc(class_name_length);
    char *host_name_copy = new_host ? (char *) malloc(class_name_length) : NULL;
    if (rule_name_copy == NULL || (new_host && host_name_copy == NULL)) {
        free(rule_name_copy);
        free(host_name_copy);
        return -1;
    }
    memcpy(rule_name_copy, class_name, class_name_length);
    if (new_host) memcpy(host_name_copy, class_name, class_name_length);

    if (new_host) {
        host->loader_index = loader_index;
        host->artifact_id = artifact_id;
        host->class_name = host_name_copy;
        host->class_name_length = class_name_length;
        host->hash = rs_fabric_runtime_origin_host_hash(loader_index, class_name, class_name_length);
        host->artifact_count = 1;
        host->occupied = 1;
        ++snapshot->host_count;
        snapshot->name_bytes += class_name_length;
    } else if (new_artifact) {
        ++host->artifact_count;
        host->ambiguous = 1;
    }
    empty_rule->loader_index = loader_index;
    empty_rule->artifact_id = artifact_id;
    empty_rule->class_name = rule_name_copy;
    empty_rule->class_name_length = class_name_length;
    memcpy(empty_rule->digest, digest, RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE);
    empty_rule->hash = hash;
    empty_rule->occupied = 1;
    ++snapshot->count;
    snapshot->name_bytes += class_name_length;
    return 0;
}

// Queries return -1 for invalid/unfinalized state, 0 for no unique matching
// origin, and 1 for a unique match. The caller must publish finalized snapshots
// with synchronization before concurrent readers query them.
static inline int rs_fabric_runtime_origin_snapshot_host_artifact_id(
        const RsFabricRuntimeOriginSnapshot *snapshot,
        size_t loader_index,
        const char *class_name,
        size_t class_name_length,
        uint64_t *artifact_id);

static inline int rs_fabric_runtime_origin_snapshot_matches(
        const RsFabricRuntimeOriginSnapshot *snapshot,
        size_t loader_index,
        const char *class_name,
        size_t class_name_length,
        const unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE]) {
    if (snapshot == NULL || !snapshot->finalized || snapshot->rules == NULL
            || snapshot->hosts == NULL || class_name == NULL || class_name_length == 0
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH || digest == NULL
            || snapshot->capacity == 0) return -1;
    uint64_t artifact_id;
    int host_result = rs_fabric_runtime_origin_snapshot_host_artifact_id(
            snapshot, loader_index, class_name, class_name_length, &artifact_id);
    if (host_result < 0) return -1;
    if (host_result == 0) return 0;
    uint64_t hash = rs_fabric_runtime_origin_rule_hash(
            loader_index, class_name, class_name_length, artifact_id);
    size_t position = (size_t) hash & (snapshot->capacity - 1U);
    for (size_t probe = 0; probe < snapshot->capacity; ++probe) {
        const RsFabricRuntimeOriginRule *rule = &snapshot->rules[position];
        if (!rule->occupied) {
            return 0;
        }
        if (rule->hash == hash && rule->loader_index == loader_index
                && rule->class_name_length == class_name_length
                && memcmp(rule->class_name, class_name, class_name_length) == 0
                && rule->artifact_id == artifact_id) {
            return memcmp(rule->digest, digest, RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE) == 0 ? 1 : 0;
        }
        position = (position + 1U) & (snapshot->capacity - 1U);
    }
    return 0;
}

static inline int rs_fabric_runtime_origin_snapshot_host_artifact_id(
        const RsFabricRuntimeOriginSnapshot *snapshot,
        size_t loader_index,
        const char *class_name,
        size_t class_name_length,
        uint64_t *artifact_id) {
    if (snapshot == NULL || !snapshot->finalized || snapshot->hosts == NULL
            || class_name == NULL || class_name_length == 0
            || class_name_length > RS_FABRIC_RUNTIME_ORIGIN_MAX_CLASS_NAME_LENGTH
            || snapshot->host_capacity == 0) return -1;
    uint64_t hash = rs_fabric_runtime_origin_host_hash(loader_index, class_name, class_name_length);
    size_t position = (size_t) hash & (snapshot->host_capacity - 1U);
    for (size_t probe = 0; probe < snapshot->host_capacity; ++probe) {
        const RsFabricRuntimeOriginHostRule *host = &snapshot->hosts[position];
        if (!host->occupied) return 0;
        if (host->hash == hash && host->loader_index == loader_index
                && host->class_name_length == class_name_length
                && memcmp(host->class_name, class_name, class_name_length) == 0) {
            if (host->ambiguous) return 0;
            if (artifact_id == NULL) return -1;
            *artifact_id = host->artifact_id;
            return 1;
        }
        position = (position + 1U) & (snapshot->host_capacity - 1U);
    }
    return 0;
}

static inline void rs_fabric_runtime_origin_snapshot_destroy(RsFabricRuntimeOriginSnapshot *snapshot) {
    if (snapshot == NULL) {
        return;
    }
    if (snapshot->rules != NULL) {
        for (size_t index = 0; index < snapshot->capacity; ++index) {
            free(snapshot->rules[index].class_name);
        }
    }
    if (snapshot->hosts != NULL) {
        for (size_t index = 0; index < snapshot->host_capacity; ++index) {
            free(snapshot->hosts[index].class_name);
        }
    }
    free(snapshot->rules);
    free(snapshot->hosts);
    snapshot->rules = NULL;
    snapshot->capacity = 0;
    snapshot->count = 0;
    snapshot->maximum_entries = 0;
    snapshot->name_bytes = 0;
    snapshot->hosts = NULL;
    snapshot->host_capacity = 0;
    snapshot->host_count = 0;
    snapshot->finalized = 0;
}

#endif
