#ifndef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H
#define RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H

#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdatomic.h>
#include <time.h>

typedef struct RsFabricDefinitionAdmission {
    pthread_mutex_t mutex;
    atomic_size_t active;
    uint64_t transferable_lease_generation;
    uint64_t active_transferable_lease_generation;
    atomic_int phase;
    clockid_t clock_id;
    int initialized;
    atomic_int close_requested;
} RsFabricDefinitionAdmission;

typedef struct RsFabricDefinitionAdmissionThreadState {
    pthread_mutex_t mutex;
    pthread_t owner;
    const RsFabricDefinitionAdmission *admission;
    size_t depth;
    int bound;
    atomic_uint_fast64_t owner_token;
} RsFabricDefinitionAdmissionThreadState;

typedef struct RsFabricDefinitionAdmissionTransferableLease {
    const RsFabricDefinitionAdmission *admission;
    uint64_t generation;
} RsFabricDefinitionAdmissionTransferableLease;

/*
 * Initialize with this macro, keep the state at a stable address, and never
 * copy it. The state mutex is acquired without waiting by lease entry/exit,
 * and the native implementation verifies the exact address in a private
 * per-thread registry, so copying the fields cannot copy the lease identity.
 * Dynamically allocated states use the initialize function instead. Destroy
 * a clean state before ending its storage lifetime or reinitializing it, and
 * do not race destruction with any other operation on the state.
 * Keep pthread cancellation in deferred mode while calling this API;
 * asynchronous cancellation can interrupt a state transition between its
 * synchronization steps and is unsupported.
 */
#define RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER \
    { .mutex = PTHREAD_MUTEX_INITIALIZER, .active = ATOMIC_VAR_INIT(0), \
      .transferable_lease_generation = 0, .active_transferable_lease_generation = 0, \
      .phase = RS_FABRIC_DEFINITION_ADMISSION_OPEN, .clock_id = CLOCK_REALTIME, \
      .initialized = 0, .close_requested = ATOMIC_VAR_INIT(0) }
#define RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER \
    { .mutex = PTHREAD_MUTEX_INITIALIZER, .owner_token = ATOMIC_VAR_INIT(0) }
#define RS_FABRIC_DEFINITION_ADMISSION_TRANSFERABLE_LEASE_INITIALIZER \
    { .admission = NULL, .generation = 0 }

enum {
    RS_FABRIC_DEFINITION_ADMISSION_OPEN = 0,
    RS_FABRIC_DEFINITION_ADMISSION_DRAINING = 1,
    RS_FABRIC_DEFINITION_ADMISSION_TERMINAL = 2
};

/* Initialize exactly once before publishing the admission to worker threads. */
int rs_fabric_definition_admission_initialize(RsFabricDefinitionAdmission *admission);

/* Initialize/destroy dynamically allocated thread state; never copy an initialized state. */
int rs_fabric_definition_admission_thread_state_initialize(
        RsFabricDefinitionAdmissionThreadState *thread_state);
int rs_fabric_definition_admission_thread_state_destroy(
        RsFabricDefinitionAdmissionThreadState *thread_state);

/*
 * Returns 1 for a lease and -1 after closure, contention, or invalid state.
 * An entry that reserved active state and observed close_requested == 0 before
 * the close latch may finish as an in-flight lease after request_close returns;
 * it remains active and blocks drain/terminal publication until leave. An entry
 * that observes the close latch or DRAINING rolls its reservation back.
 * Lease entry/exit never wait for the shared admission mutex; active counts
 * and phase checks are atomic, while state contention fails closed.
 */
int rs_fabric_definition_admission_enter(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state);

/*
 * Every successful enter must be paired with leave on the same thread. If the
 * leased operation can end through pthread cancellation or pthread_exit, push
 * a pthread cleanup handler immediately after enter succeeds; it must call
 * leave before thread_state storage ends. Use deferred cancellation while a
 * lease is held. This API deliberately does not reclaim leases in the thread
 * key destructor, so violating this contract keeps draining fail-closed.
 * Returns 0 when balanced and -1 if a caller attempts to over-release.
 */
int rs_fabric_definition_admission_leave(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state);

/*
 * A transferable lease keeps admission active across an external lifecycle
 * boundary. One may be outstanding per admission. Initialize its handle with
 * RS_FABRIC_DEFINITION_ADMISSION_TRANSFERABLE_LEASE_INITIALIZER. Unlike a
 * definition lease, it may be released by a supervisor after the owner thread
 * has terminated. Move or copy the handle between threads only with caller
 * synchronization. Its generation rejects stale copies after release/reacquire.
 * Retain it until the lifecycle proof is complete; close/drain counts it active.
 */
int rs_fabric_definition_admission_acquire_transferable_lease(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionTransferableLease *lease);
int rs_fabric_definition_admission_release_transferable_lease(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionTransferableLease *lease);

/* Latch closure without per-thread state, before any fallible close setup. */
int rs_fabric_definition_admission_request_close(RsFabricDefinitionAdmission *admission);

/* Close admission first; fail if this thread is itself holding an admission lease. */
int rs_fabric_definition_admission_begin_draining(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state);

/* The absolute deadline is capped to a monotonic 30-second maximum. */
int rs_fabric_definition_admission_wait_until_drained(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline);

/*
 * A clock, lock, or wait failure never reopens admission. If the admission
 * mutex could not be acquired, close_requested still rejects new outer leases
 * while phase publication remains pending.
 */
int rs_fabric_definition_admission_close_and_drain_with_clock(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state,
        int (*read_clock)(clockid_t, struct timespec *));

/* Production close uses CLOCK_MONOTONIC and is always bounded. */
int rs_fabric_definition_admission_close_and_drain(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state);

int rs_fabric_definition_admission_is_closed(RsFabricDefinitionAdmission *admission);
/* Returns the atomic closure snapshot (or -1 for an invalid/uninitialized admission). */
int rs_fabric_definition_admission_try_is_closed(RsFabricDefinitionAdmission *admission);
int rs_fabric_definition_admission_publish_terminal(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state);
int rs_fabric_definition_admission_is_terminal(RsFabricDefinitionAdmission *admission);
size_t rs_fabric_definition_admission_active(RsFabricDefinitionAdmission *admission);

#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
int rs_fabric_definition_admission_test_begin_draining_until(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state,
        const struct timespec *deadline);
int rs_fabric_definition_admission_test_mutex_trylock_until(
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *));
#endif

#endif
