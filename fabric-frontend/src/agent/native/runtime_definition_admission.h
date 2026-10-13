#ifndef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H
#define RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H

#include <pthread.h>
#include <stddef.h>
#include <stdatomic.h>
#include <time.h>

typedef struct RsFabricDefinitionAdmission {
    pthread_mutex_t mutex;
    atomic_size_t active;
    int phase;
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
} RsFabricDefinitionAdmissionThreadState;

/*
 * Initialize with this macro, keep the state at a stable address, and never
 * copy it. Its mutex serializes even invalid cross-thread/cross-admission
 * attempts before the owner and lease fields are inspected. The native
 * implementation also verifies the exact address in a private per-thread
 * registry, so copying the fields cannot copy the lease identity.
 * Dynamically allocated states use the initialize function instead. Destroy
 * a clean state before ending its storage lifetime or reinitializing it, and
 * do not race destruction with any other operation on the state.
 * Keep pthread cancellation in deferred mode while calling this API;
 * asynchronous cancellation can interrupt a state transition between its
 * synchronization steps and is unsupported.
 */
#define RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER \
    { .mutex = PTHREAD_MUTEX_INITIALIZER, .active = ATOMIC_VAR_INIT(0), \
      .phase = RS_FABRIC_DEFINITION_ADMISSION_OPEN, .clock_id = CLOCK_REALTIME, \
      .initialized = 0, .close_requested = ATOMIC_VAR_INIT(0) }
#define RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER \
    { .mutex = PTHREAD_MUTEX_INITIALIZER }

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

/* Returns 1 for a lease and -1 after closure or on invalid state. */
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
/* Returns 0/1 for the snapshot or -1 immediately if it cannot be obtained. */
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
