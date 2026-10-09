#ifndef RS_FABRIC_RUNTIME_LOG4J_LAMBDA_POLICY_H
#define RS_FABRIC_RUNTIME_LOG4J_LAMBDA_POLICY_H

#include <stdint.h>
#include <string.h>

enum {
    RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED = -1,
    RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET = 0,
    RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED = 1
};

static inline int rs_fabric_log4j_warmup_self_pair_decision(
        int same_class_identity,
        const char *class_signature,
        int seed_open,
        int captured_class_identity,
        uint64_t captured_artifact_id,
        uint64_t caller_artifact_id) {
    if (!same_class_identity || class_signature == NULL
            || (strcmp(class_signature, "Lorg/apache/logging/log4j/util/PropertiesUtil$Environment;") != 0
                    && strcmp(class_signature,
                                      "Lorg/apache/logging/log4j/message/ParameterFormatter;")
                            != 0)) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET;
    }
    if (seed_open && captured_class_identity && captured_artifact_id > 0
            && captured_artifact_id == caller_artifact_id) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    }
    return RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED;
}

static inline int rs_fabric_log4j_seeded_lookup_self_pair_decision(
        int same_class_identity,
        int seed_open,
        int captured_class_identity,
        uint64_t captured_artifact_id) {
    if (!same_class_identity) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET;
    }
    if (seed_open && captured_class_identity && captured_artifact_id > 0) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    }
    return RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED;
}

static inline int rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
        int same_class_identity,
        const char *class_signature,
        int seed_open,
        int captured_class_identity,
        uint64_t captured_artifact_id) {
    static const char shutdown_cancellable_signature[] =
            "Lorg/apache/logging/log4j/core/util/DefaultShutdownCallbackRegistry$RegisteredCancellable;";
    if (!same_class_identity || class_signature == NULL
            || strcmp(class_signature, shutdown_cancellable_signature) != 0) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET;
    }
    if (seed_open && captured_class_identity && captured_artifact_id > 0) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    }
    return RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED;
}

static inline int rs_fabric_log4j_seeded_artifact_self_pair_decision(
        int same_class_identity,
        int seed_open,
        int pinned_logger_class,
        int same_seed_loader_and_module,
        int captured_artifact_matches) {
    if (!same_class_identity) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET;
    }
    if (seed_open && pinned_logger_class && same_seed_loader_and_module && captured_artifact_matches) {
        return RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED;
    }
    return RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED;
}

static inline int rs_fabric_log4j_service_loader_lookup_pair_rejected(
        int service_loader_caller, int exact_seeded_pair) {
    return service_loader_caller && !exact_seeded_pair;
}

#endif
