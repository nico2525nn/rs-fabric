#define _POSIX_C_SOURCE 200809L

#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>

#include "../../agent/native/runtime_definition_admission.h"

typedef struct CloseWork {
    RsFabricDefinitionAdmission *admission;
    int result;
    size_t depth;
} CloseWork;

typedef struct EnterWork {
    RsFabricDefinitionAdmission *admission;
    RsFabricDefinitionAdmissionThreadState *borrowed_state;
    int result;
} EnterWork;

typedef struct LeaseWork {
    RsFabricDefinitionAdmission *admission;
    atomic_int entered;
    atomic_int release;
    int result;
} LeaseWork;

static void *close_thread(void *opaque) {
    CloseWork *work = (CloseWork *) opaque;
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    work->result = rs_fabric_definition_admission_close_and_drain(work->admission, &state);
    work->depth = state.depth;
    return NULL;
}

static void *newcomer_thread(void *opaque) {
    EnterWork *work = (EnterWork *) opaque;
    RsFabricDefinitionAdmissionThreadState local_state =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState *state = work->borrowed_state == NULL
            ? &local_state
            : work->borrowed_state;
    work->result = rs_fabric_definition_admission_enter(work->admission, state);
    if (work->result == 1) {
        assert(rs_fabric_definition_admission_leave(work->admission, state) == 0);
    }
    return NULL;
}

static void *borrowed_leave_thread(void *opaque) {
    EnterWork *work = (EnterWork *) opaque;
    work->result = rs_fabric_definition_admission_leave(work->admission, work->borrowed_state);
    return NULL;
}

static void *held_lease_thread(void *opaque) {
    LeaseWork *work = (LeaseWork *) opaque;
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    work->result = rs_fabric_definition_admission_enter(work->admission, &state);
    if (work->result == 1) {
        atomic_store(&work->entered, 1);
        while (atomic_load(&work->release) == 0) sched_yield();
        assert(rs_fabric_definition_admission_leave(work->admission, &state) == 0);
    }
    return NULL;
}

static int fail_clock_read(clockid_t clock_id, struct timespec *time) {
    (void) clock_id;
    (void) time;
    errno = EIO;
    return -1;
}

static void wait_for_atomic_flag(atomic_int *flag) {
    const struct timespec pause = {.tv_sec = 0, .tv_nsec = 1000000};
    for (size_t attempt = 0; attempt < 5000; ++attempt) {
        if (atomic_load(flag) != 0) return;
        nanosleep(&pause, NULL);
    }
    assert(atomic_load(flag) != 0);
}

static void initialization_is_single_and_invalid_calls_fail_closed(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(!admission.initialized);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_active(&admission) == SIZE_MAX);
    assert(rs_fabric_definition_admission_initialize(NULL) == -1);
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    assert(admission.initialized);
    assert(admission.clock_id == CLOCK_MONOTONIC);
    assert(rs_fabric_definition_admission_initialize(&admission) == -1);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == 1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_enter(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_leave(&admission, &state) == 0);
    assert(rs_fabric_definition_admission_leave(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_begin_draining(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_wait_until_drained(NULL, NULL) == -1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, NULL) == -1);
    state.depth = SIZE_MAX;
    state.admission = &admission;
    state.owner = pthread_self();
    state.bound = 1;
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
}

static void close_waits_for_leases_and_rejects_new_threads(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState owner = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(owner.depth == 1);
    RsFabricDefinitionAdmissionThreadState copied_owner = owner;
    assert(rs_fabric_definition_admission_enter(&admission, &copied_owner) == -1);
    assert(rs_fabric_definition_admission_leave(&admission, &copied_owner) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    RsFabricDefinitionAdmission other = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&other) == 0);
    assert(rs_fabric_definition_admission_enter(&other, &owner) == -1);
    assert(rs_fabric_definition_admission_leave(&other, &owner) == -1);
    assert(rs_fabric_definition_admission_active(&other) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    EnterWork stolen_release = {.admission = &admission, .borrowed_state = &owner, .result = 99};
    pthread_t thief_thread;
    assert(pthread_create(&thief_thread, NULL, borrowed_leave_thread, &stolen_release) == 0);
    assert(pthread_join(thief_thread, NULL) == 0);
    assert(stolen_release.result == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    CloseWork close = {.admission = &admission, .result = 99, .depth = 0};
    pthread_t closer;
    assert(pthread_create(&closer, NULL, close_thread, &close) == 0);
    struct timespec phase_deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &phase_deadline) == 0);
    phase_deadline.tv_sec += 5;
    assert(pthread_mutex_lock(&admission.mutex) == 0);
    while (admission.phase == RS_FABRIC_DEFINITION_ADMISSION_OPEN) {
        assert(pthread_cond_timedwait(&admission.drained, &admission.mutex, &phase_deadline) == 0);
    }
    assert(admission.phase == RS_FABRIC_DEFINITION_ADMISSION_DRAINING);
    assert(admission.active == 1);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);

    EnterWork newcomer = {.admission = &admission, .borrowed_state = NULL, .result = 99};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    EnterWork borrowed = {.admission = &admission, .borrowed_state = &owner, .result = 99};
    pthread_t borrower_thread;
    assert(pthread_create(&borrower_thread, NULL, newcomer_thread, &borrowed) == 0);
    assert(pthread_join(borrower_thread, NULL) == 0);
    assert(borrowed.result == -1);

    // A nested definition remains covered by the already admitted operation.
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(owner.depth == 2);
    assert(rs_fabric_definition_admission_active(&admission) == 2);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(pthread_join(closer, NULL) == 0);
    assert(close.result == 0);
    assert(owner.depth == 0 && !owner.bound);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == -1);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == 0);
}

static void reentrant_close_fails_closed_without_deadlock(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState owner = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == -1);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner) == -1);

    EnterWork newcomer = {.admission = &admission, .borrowed_state = NULL, .result = 99};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
}

static void timed_out_close_stays_closed_until_existing_leases_drain(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState close_state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    LeaseWork lease = {.admission = &admission, .result = 99};
    atomic_init(&lease.entered, 0);
    atomic_init(&lease.release, 0);
    pthread_t holder;
    assert(pthread_create(&holder, NULL, held_lease_thread, &lease) == 0);
    wait_for_atomic_flag(&lease.entered);

    struct timespec expired_deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &expired_deadline) == 0);
    --expired_deadline.tv_sec;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &close_state) == 1);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &expired_deadline) == -3);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    EnterWork newcomer = {.admission = &admission, .borrowed_state = NULL, .result = 99};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    atomic_store(&lease.release, 1);
    assert(pthread_join(holder, NULL) == 0);
    assert(lease.result == 1);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &close_state) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &close_state) == 0);
}

static void clock_failure_leaves_admission_closed(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_close_and_drain_with_clock(
                    &admission, &state, fail_clock_read) == -2);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(admission.phase == RS_FABRIC_DEFINITION_ADMISSION_DRAINING);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
}

static void missing_deadline_never_turns_drain_into_an_unbounded_wait(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &state) == 1);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == 0);
}

static void wait_errors_preserve_closed_state_and_lease_accounting(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState owner = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(rs_fabric_definition_admission_begin_draining(&admission, &owner) == -1);

    struct timespec invalid_deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &invalid_deadline) == 0);
    invalid_deadline.tv_nsec = 1000000000L;
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &invalid_deadline) == -2);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    EnterWork newcomer = {.admission = &admission, .borrowed_state = NULL, .result = 99};
    pthread_t late_thread;
    assert(pthread_create(&late_thread, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(late_thread, NULL) == 0);
    assert(newcomer.result == -1);

    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner) == 0);
}

int main(void) {
    initialization_is_single_and_invalid_calls_fail_closed();
    close_waits_for_leases_and_rejects_new_threads();
    reentrant_close_fails_closed_without_deadlock();
    timed_out_close_stays_closed_until_existing_leases_drain();
    clock_failure_leaves_admission_closed();
    missing_deadline_never_turns_drain_into_an_unbounded_wait();
    wait_errors_preserve_closed_state_and_lease_accounting();
    puts("runtime definition admission tests passed");
    return 0;
}
