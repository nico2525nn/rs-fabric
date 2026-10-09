#define _POSIX_C_SOURCE 200809L

#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdio.h>

#include "../../agent/native/runtime_definition_admission.h"
#include "../../agent/native/runtime_log4j_lambda_policy.h"
#include "../../agent/native/runtime_origin_snapshot.h"

typedef struct CloseWork {
    RsFabricDefinitionAdmission *admission;
    int result;
    size_t depth;
} CloseWork;

typedef struct EnterWork {
    RsFabricDefinitionAdmission *admission;
    int result;
    size_t depth;
} EnterWork;

typedef struct LeaseWork {
    RsFabricDefinitionAdmission *admission;
    atomic_int entered;
    atomic_int release;
    int result;
    size_t depth;
} LeaseWork;

typedef struct EarlySeedDefinitionRace {
    RsFabricDefinitionAdmission *admission;
    atomic_int java_callback_authorized;
    atomic_int allow_ticket_sink;
    atomic_int ticket_sink_completed;
    atomic_int close_returned;
    int lease_result;
    int nested_lease_result;
    int close_result;
    size_t depth;
    size_t close_depth;
} EarlySeedDefinitionRace;

typedef struct ModOriginTerminalRace {
    atomic_int snapshot_state;
    atomic_int lookup_may_start;
    atomic_int active_state_observed;
    int initial_state;
    int class_origin_verdict;
    int final_state;
    int native_rejection;
} ModOriginTerminalRace;

static void *close_thread(void *opaque) {
    CloseWork *work = (CloseWork *) opaque;
    work->result = rs_fabric_definition_admission_close_and_drain(work->admission, &work->depth);
    return NULL;
}

static void *newcomer_thread(void *opaque) {
    EnterWork *work = (EnterWork *) opaque;
    work->result = rs_fabric_definition_admission_enter(work->admission, &work->depth);
    if (work->result == 1) {
        assert(rs_fabric_definition_admission_leave(work->admission, &work->depth) == 0);
    }
    return NULL;
}

static void *held_lease_thread(void *opaque) {
    LeaseWork *work = (LeaseWork *) opaque;
    work->result = rs_fabric_definition_admission_enter(work->admission, &work->depth);
    if (work->result == 1) {
        atomic_store(&work->entered, 1);
        while (atomic_load(&work->release) == 0) {
            sched_yield();
        }
        assert(rs_fabric_definition_admission_leave(work->admission, &work->depth) == 0);
    }
    return NULL;
}

static void *early_seed_definition_thread(void *opaque) {
    EarlySeedDefinitionRace *race = (EarlySeedDefinitionRace *) opaque;
    race->lease_result = rs_fabric_definition_admission_enter(race->admission, &race->depth);
    if (race->lease_result != 1) {
        return NULL;
    }

    /* The native lease begins before the Java seed policy callback. */
    atomic_store(&race->java_callback_authorized, 1);
    while (atomic_load(&race->allow_ticket_sink) == 0) {
        sched_yield();
    }

    /* A same-thread nested definition remains part of the admitted operation. */
    race->nested_lease_result =
            rs_fabric_definition_admission_enter(race->admission, &race->depth);
    if (race->nested_lease_result == 1) {
        assert(rs_fabric_definition_admission_leave(race->admission, &race->depth) == 0);
    }
    atomic_store(&race->ticket_sink_completed, 1);
    assert(rs_fabric_definition_admission_leave(race->admission, &race->depth) == 0);
    return NULL;
}

static void *close_early_seed_definition_admission_thread(void *opaque) {
    EarlySeedDefinitionRace *race = (EarlySeedDefinitionRace *) opaque;
    race->close_result =
            rs_fabric_definition_admission_close_and_drain(race->admission, &race->close_depth);
    atomic_store(&race->close_returned, 1);
    return NULL;
}

static void *terminal_mod_origin_lookup_race(void *opaque) {
    ModOriginTerminalRace *race = (ModOriginTerminalRace *) opaque;
    race->initial_state = atomic_load(&race->snapshot_state);
    atomic_store(&race->active_state_observed, 1);
    while (atomic_load(&race->lookup_may_start) == 0) {
        sched_yield();
    }

    /* Snapshot destruction wins the lock before this simulated per-class lookup. */
    race->class_origin_verdict = -1;
    race->final_state = atomic_load(&race->snapshot_state);
    race->native_rejection = rs_fabric_mod_thread_origin_requires_rejection(
            race->class_origin_verdict, race->final_state);
    return NULL;
}

static int fail_clock_read(clockid_t clock_id, struct timespec *time) {
    (void) clock_id;
    (void) time;
    errno = EIO;
    return -1;
}

static void native_log4j_warmup_pair_policy_is_identity_and_lifetime_bound(void) {
    static const char *const environment_signature =
            "Lorg/apache/logging/log4j/util/PropertiesUtil$Environment;";
    static const char *const parameter_formatter_signature =
            "Lorg/apache/logging/log4j/message/ParameterFormatter;";
    static const char *const shutdown_cancellable_signature =
            "Lorg/apache/logging/log4j/core/util/DefaultShutdownCallbackRegistry$RegisteredCancellable;";
    static const char *const unrelated_signature = "Lorg/apache/logging/log4j/util/ServiceLoaderUtil;";

    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    1, environment_signature, 1, 1, 91, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED);
    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    1, parameter_formatter_signature, 1, 1, 91, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED);
    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    1, parameter_formatter_signature, 0, 1, 91, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    1, parameter_formatter_signature, 1, 0, 91, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    1, parameter_formatter_signature, 1, 1, 92, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    0, parameter_formatter_signature, 1, 1, 91, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET);
    assert(rs_fabric_log4j_warmup_self_pair_decision(
                    1, unrelated_signature, 1, 1, 91, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET);
    assert(rs_fabric_log4j_seeded_lookup_self_pair_decision(1, 1, 1, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED);
    assert(rs_fabric_log4j_seeded_lookup_self_pair_decision(1, 0, 1, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_lookup_self_pair_decision(1, 1, 0, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_lookup_self_pair_decision(1, 1, 1, 0)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_lookup_self_pair_decision(0, 1, 1, 91)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET);
    assert(rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                    1, shutdown_cancellable_signature, 1, 1, 92)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED);
    assert(rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                    1, shutdown_cancellable_signature, 0, 1, 92)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                    1, shutdown_cancellable_signature, 1, 0, 92)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                    1, shutdown_cancellable_signature, 1, 1, 0)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                    0, shutdown_cancellable_signature, 1, 1, 92)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET);
    assert(rs_fabric_log4j_shutdown_cancellable_self_pair_decision(
                    1, unrelated_signature, 1, 1, 92)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET);
    assert(rs_fabric_log4j_seeded_artifact_self_pair_decision(1, 1, 1, 1, 1)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_ALLOWED);
    assert(rs_fabric_log4j_seeded_artifact_self_pair_decision(1, 0, 1, 1, 1)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_artifact_self_pair_decision(1, 1, 0, 1, 1)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_artifact_self_pair_decision(1, 1, 1, 0, 1)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_artifact_self_pair_decision(1, 1, 1, 1, 0)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_REJECTED);
    assert(rs_fabric_log4j_seeded_artifact_self_pair_decision(0, 1, 1, 1, 1)
            == RS_FABRIC_LOG4J_WARMUP_PAIR_NOT_TARGET);
    assert(!rs_fabric_log4j_service_loader_lookup_pair_rejected(1, 1));
    assert(rs_fabric_log4j_service_loader_lookup_pair_rejected(1, 0));
    assert(!rs_fabric_log4j_service_loader_lookup_pair_rejected(0, 0));
}

static void close_waits_for_leases_and_rejects_new_threads(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    assert(admission.clock_id == CLOCK_MONOTONIC);
    size_t owner_depth = 0;
    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == 1);
    assert(owner_depth == 1);

    CloseWork close = {.admission = &admission, .result = 99, .depth = 0};
    pthread_t closer;
    assert(pthread_create(&closer, NULL, close_thread, &close) == 0);
    pthread_mutex_lock(&admission.mutex);
    while (admission.phase == RS_FABRIC_DEFINITION_ADMISSION_OPEN) {
        pthread_cond_wait(&admission.drained, &admission.mutex);
    }
    assert(admission.active == 1);
    pthread_mutex_unlock(&admission.mutex);

    EnterWork newcomer = {.admission = &admission, .result = 99, .depth = 0};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    /* A nested definition belongs to the already admitted operation. */
    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == 1);
    assert(owner_depth == 2);
    assert(rs_fabric_definition_admission_active(&admission) == 2);
    assert(rs_fabric_definition_admission_leave(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    /* Releasing this lease also models a canceled, unconsumed ticket. */
    assert(rs_fabric_definition_admission_leave(&admission, &owner_depth) == 0);
    assert(pthread_join(closer, NULL) == 0);
    assert(close.result == 0);
    assert(owner_depth == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == -1);
}

static void early_seed_close_waits_from_java_callback_through_ticket_sink(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    EarlySeedDefinitionRace race = {.admission = &admission, .depth = 0, .close_depth = 0};
    atomic_init(&race.java_callback_authorized, 0);
    atomic_init(&race.allow_ticket_sink, 0);
    atomic_init(&race.ticket_sink_completed, 0);
    atomic_init(&race.close_returned, 0);

    pthread_t definition;
    assert(pthread_create(&definition, NULL, early_seed_definition_thread, &race) == 0);
    while (atomic_load(&race.java_callback_authorized) == 0) {
        sched_yield();
    }

    pthread_t closer;
    assert(pthread_create(&closer, NULL, close_early_seed_definition_admission_thread, &race) == 0);
    while (!rs_fabric_definition_admission_is_closed(&admission)) {
        sched_yield();
    }
    assert(atomic_load(&race.close_returned) == 0);
    assert(atomic_load(&race.ticket_sink_completed) == 0);

    EnterWork late_definition = {.admission = &admission, .result = 99, .depth = 0};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &late_definition) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(late_definition.result == -1);
    assert(atomic_load(&race.close_returned) == 0);

    atomic_store(&race.allow_ticket_sink, 1);
    assert(pthread_join(definition, NULL) == 0);
    assert(pthread_join(closer, NULL) == 0);
    assert(race.lease_result == 1);
    assert(race.nested_lease_result == 1);
    assert(atomic_load(&race.ticket_sink_completed) == 1);
    assert(race.close_result == 0);
    assert(atomic_load(&race.close_returned) == 1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
}

static void reentrant_close_fails_without_deadlock_and_stays_closed(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    size_t owner_depth = 0;
    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == 1);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner_depth) == -1);
    assert(rs_fabric_definition_admission_is_closed(&admission));

    EnterWork newcomer = {.admission = &admission, .result = 99, .depth = 0};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_leave(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == -1);
}

static void timed_out_close_fails_closed_until_the_lease_drains(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    size_t owner_depth = 0;
    LeaseWork lease = {.admission = &admission, .result = 99, .depth = 0};
    atomic_init(&lease.entered, 0);
    atomic_init(&lease.release, 0);
    pthread_t holder;
    assert(pthread_create(&holder, NULL, held_lease_thread, &lease) == 0);
    while (atomic_load(&lease.entered) == 0) {
        sched_yield();
    }

    struct timespec expired_deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &expired_deadline) == 0);
    --expired_deadline.tv_sec;
    assert(rs_fabric_definition_admission_close_and_drain_until(
                    &admission, &owner_depth, &expired_deadline)
            == -3);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    EnterWork newcomer = {.admission = &admission, .result = 99, .depth = 0};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    atomic_store(&lease.release, 1);
    assert(pthread_join(holder, NULL) == 0);
    assert(lease.result == 1);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
}

static void clock_failure_leaves_admission_closed(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    size_t owner_depth = 0;
    assert(rs_fabric_definition_admission_close_and_drain_with_clock(
                    &admission, &owner_depth, fail_clock_read)
            == -2);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(admission.phase == RS_FABRIC_DEFINITION_ADMISSION_DRAINING);
    assert(rs_fabric_definition_admission_enter(&admission, &owner_depth) == -1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner_depth) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
}

static void native_origin_snapshot_hashes_exact_definition_bytes(void) {
    static const unsigned char expected_abc_digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE] = {
        0xba, 0x78, 0x16, 0xbf, 0x8f, 0x01, 0xcf, 0xea, 0x41, 0x41, 0x40, 0xde, 0x5d, 0xae, 0x22, 0x23,
        0xb0, 0x03, 0x61, 0xa3, 0x96, 0x17, 0x7a, 0x9c, 0xb4, 0x10, 0xff, 0x61, 0xf2, 0x00, 0x15, 0xad
    };
    static const unsigned char class_bytes[] = {0xca, 0xfe, 0xba, 0xbe, 0x01, 0x02, 0x03};
    unsigned char digest[RS_FABRIC_RUNTIME_ORIGIN_DIGEST_SIZE];
    rs_fabric_sha256((const unsigned char *) "abc", 3, digest);
    assert(memcmp(digest, expected_abc_digest, sizeof(digest)) == 0);

    rs_fabric_sha256(class_bytes, sizeof(class_bytes), digest);
    RsFabricRuntimeOriginSnapshot snapshot = {0};
    assert(rs_fabric_runtime_origin_snapshot_initialize(&snapshot, 2) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 0, 101, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add(&snapshot, 1, 102, "dev/example/Target", 18, digest) == 0);
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, digest));
    assert(rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 1, "dev/example/Target", 18, digest));
    uint64_t artifact_id = 0;
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/example/Target", 18, &artifact_id));
    assert(artifact_id == 101);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 1, "dev/example/Target", 18, &artifact_id));
    assert(artifact_id == 102);
    assert(rs_fabric_runtime_origin_snapshot_add_host(
            &snapshot, 0, 201, "dev/rsfabric/bridge/Phase4NativeEventBridge", 43) == 0);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/rsfabric/bridge/Phase4NativeEventBridge", 43, &artifact_id));
    assert(artifact_id == 201);
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 1, "dev/rsfabric/bridge/Phase4NativeEventBridge", 43, &artifact_id));
    assert(rs_fabric_runtime_origin_snapshot_add_host(
            &snapshot, SIZE_MAX, UINT64_MAX, "java/lang/String", 16) == 0);
    assert(rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, SIZE_MAX, "java/lang/String", 16, &artifact_id));
    assert(artifact_id == UINT64_MAX);
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "java/lang/String", 16, &artifact_id));
    assert(!rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 2, "dev/example/Target", 18, digest));
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 2, "dev/example/Target", 18, &artifact_id));
    assert(!rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Other", 17, digest));
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/example/Other", 17, &artifact_id));
    assert(rs_fabric_runtime_origin_snapshot_add_host(
            &snapshot, 0, 103, "dev/example/Ambiguous", 21) == 0);
    assert(rs_fabric_runtime_origin_snapshot_add_host(
            &snapshot, 0, 104, "dev/example/Ambiguous", 21) == 0);
    assert(!rs_fabric_runtime_origin_snapshot_host_artifact_id(
            &snapshot, 0, "dev/example/Ambiguous", 21, &artifact_id));
    digest[0] ^= 0xff;
    assert(!rs_fabric_runtime_origin_snapshot_matches(
            &snapshot, 0, "dev/example/Target", 18, digest));
    rs_fabric_runtime_origin_snapshot_destroy(&snapshot);
    assert(snapshot.rules == NULL && snapshot.count == 0);
}

static void native_mod_class_snapshot_binds_membership_to_loader_and_name(void) {
    RsFabricRuntimeModClassSnapshot snapshot = {0};
    assert(rs_fabric_runtime_mod_class_snapshot_initialize(&snapshot, 3) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 0, "mod/Worker", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 1, "mod/Worker", 10) == 0);
    assert(rs_fabric_runtime_mod_class_snapshot_add(&snapshot, 1, "mod/Target", 10) == 0);
    rs_fabric_runtime_mod_class_snapshot_sort(&snapshot);

    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/Worker", 10));
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Worker", 10));
    assert(rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 1, "mod/Target", 10));
    assert(!rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 0, "mod/Target", 10));
    assert(!rs_fabric_runtime_mod_class_snapshot_contains(&snapshot, 2, "mod/Worker", 10));

    rs_fabric_runtime_mod_class_snapshot_destroy(&snapshot);
    assert(snapshot.classes == NULL && snapshot.count == 0);
}

static void terminal_mod_snapshot_race_defers_trusted_thread_to_java_inventory(void) {
    ModOriginTerminalRace race = {0};
    atomic_init(&race.snapshot_state, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE);
    atomic_init(&race.lookup_may_start, 0);
    atomic_init(&race.active_state_observed, 0);
    pthread_t checker;
    assert(pthread_create(&checker, NULL, terminal_mod_origin_lookup_race, &race) == 0);
    while (atomic_load(&race.active_state_observed) == 0) {
        sched_yield();
    }

    assert(race.initial_state == RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE);
    atomic_store(&race.snapshot_state, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL);
    atomic_store(&race.lookup_may_start, 1);
    assert(pthread_join(checker, NULL) == 0);

    assert(race.class_origin_verdict == -1);
    assert(race.final_state == RS_FABRIC_MOD_ORIGIN_SNAPSHOT_TERMINAL);
    assert(race.native_rejection == 0);
    assert(rs_fabric_mod_thread_origin_requires_rejection(
            1, RS_FABRIC_MOD_ORIGIN_SNAPSHOT_ACTIVE) == 1);
}

int main(void) {
    native_log4j_warmup_pair_policy_is_identity_and_lifetime_bound();
    close_waits_for_leases_and_rejects_new_threads();
    early_seed_close_waits_from_java_callback_through_ticket_sink();
    reentrant_close_fails_without_deadlock_and_stays_closed();
    timed_out_close_fails_closed_until_the_lease_drains();
    clock_failure_leaves_admission_closed();
    native_origin_snapshot_hashes_exact_definition_bytes();
    native_mod_class_snapshot_binds_membership_to_loader_and_name();
    terminal_mod_snapshot_race_defers_trusted_thread_to_java_inventory();
    puts("runtime definition admission and origin snapshot tests passed");
    return 0;
}
