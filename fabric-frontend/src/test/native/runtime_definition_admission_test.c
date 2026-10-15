#define _POSIX_C_SOURCE 200809L

#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "../../agent/native/runtime_definition_admission.h"
#include "runtime_definition_admission_test_hooks.h"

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

typedef struct TransferableLeaseWork {
    RsFabricDefinitionAdmission *admission;
    RsFabricDefinitionAdmissionTransferableLease lease;
    int result;
} TransferableLeaseWork;

typedef struct CrossAdmissionBorrowWork {
    RsFabricDefinitionAdmission *owner_admission;
    RsFabricDefinitionAdmission *borrower_admission;
    RsFabricDefinitionAdmissionThreadState *shared_state;
    atomic_int owner_started;
    atomic_int borrower_finished;
    int owner_success;
    int borrower_rejections;
} CrossAdmissionBorrowWork;

typedef struct CancelWaitWork {
    RsFabricDefinitionAdmission *admission;
    struct timespec deadline;
    atomic_int wait_entered;
    int result;
} CancelWaitWork;

typedef struct CancelPublishWork {
    RsFabricDefinitionAdmission *admission;
    RsFabricDefinitionAdmissionThreadState *thread_state;
    atomic_int started;
    int result;
} CancelPublishWork;

typedef struct AdmissionDeadlineWork {
    RsFabricDefinitionAdmission *admission;
    RsFabricDefinitionAdmissionThreadState *thread_state;
    struct timespec deadline;
    atomic_int started;
    atomic_int finished;
    int result;
} AdmissionDeadlineWork;

typedef struct CancelLeaseWork {
    RsFabricDefinitionAdmission *admission;
    atomic_int entered;
    atomic_int release;
    atomic_int cleanup_completed;
} CancelLeaseWork;

typedef struct ReservationRaceWork {
    RsFabricDefinitionAdmission *admission;
    atomic_int reservation_paused;
    atomic_int release_reservation;
    atomic_int lease_entered;
    atomic_int release_lease;
    int keep_lease;
    int enter_result;
} ReservationRaceWork;

static void destroy_thread_state(RsFabricDefinitionAdmissionThreadState *state) {
    assert(rs_fabric_definition_admission_thread_state_destroy(state) == 0);
}

static void *close_thread(void *opaque) {
    CloseWork *work = (CloseWork *) opaque;
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    work->result = rs_fabric_definition_admission_close_and_drain(work->admission, &state);
    work->depth = state.depth;
    destroy_thread_state(&state);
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
    destroy_thread_state(&local_state);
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
    destroy_thread_state(&state);
    return NULL;
}

static void *acquire_transferable_lease_thread(void *opaque) {
    TransferableLeaseWork *work = (TransferableLeaseWork *) opaque;
    work->result = rs_fabric_definition_admission_acquire_transferable_lease(
            work->admission, &work->lease);
    return NULL;
}

static void *cross_admission_owner_thread(void *opaque) {
    CrossAdmissionBorrowWork *work = (CrossAdmissionBorrowWork *) opaque;
    work->owner_success = rs_fabric_definition_admission_enter(
            work->owner_admission, work->shared_state) == 1;
    atomic_store(&work->owner_started, 1);
    if (work->owner_success) {
        for (size_t index = 0; index < 10000; ++index) {
            if (rs_fabric_definition_admission_enter(work->owner_admission, work->shared_state) != 1
                    || rs_fabric_definition_admission_leave(work->owner_admission, work->shared_state) != 0) {
                work->owner_success = 0;
                break;
            }
        }
        while (atomic_load(&work->borrower_finished) == 0) sched_yield();
        if (rs_fabric_definition_admission_leave(work->owner_admission, work->shared_state) != 0) {
            work->owner_success = 0;
        }
    }
    return NULL;
}

static void *cross_admission_borrower_thread(void *opaque) {
    CrossAdmissionBorrowWork *work = (CrossAdmissionBorrowWork *) opaque;
    while (atomic_load(&work->owner_started) == 0) sched_yield();
    for (size_t index = 0; index < 10000; ++index) {
        int result = rs_fabric_definition_admission_enter(work->borrower_admission, work->shared_state);
        if (result != -1 || rs_fabric_definition_admission_active(work->borrower_admission) != 0) {
            work->borrower_rejections = -1;
            break;
        }
        ++work->borrower_rejections;
    }
    atomic_store(&work->borrower_finished, 1);
    return NULL;
}

static int fail_clock_read(clockid_t clock_id, struct timespec *time) {
    (void) clock_id;
    (void) time;
    errno = EIO;
    return -1;
}

static atomic_int g_clock_reads_before_failure;
static struct timespec g_fixed_clock_time;

static int fail_clock_after_configured_reads(clockid_t clock_id, struct timespec *time) {
    int remaining = atomic_fetch_sub(&g_clock_reads_before_failure, 1);
    if (remaining <= 0) {
        errno = EIO;
        return -1;
    }
    return clock_gettime(clock_id, time);
}

static int read_fixed_clock(clockid_t clock_id, struct timespec *time) {
    (void) clock_id;
    *time = g_fixed_clock_time;
    return 0;
}

static void wait_for_atomic_flag(atomic_int *flag) {
    const struct timespec pause = {.tv_sec = 0, .tv_nsec = 1000000};
    for (size_t attempt = 0; attempt < 5000; ++attempt) {
        if (atomic_load(flag) != 0) return;
        nanosleep(&pause, NULL);
    }
    assert(atomic_load(flag) != 0);
}

static int wait_for_atomic_flag_before_timeout(atomic_int *flag, long timeout_milliseconds) {
    const struct timespec pause = {.tv_sec = 0, .tv_nsec = 1000000};
    for (long attempt = 0; attempt < timeout_milliseconds; ++attempt) {
        if (atomic_load(flag) != 0) return 1;
        nanosleep(&pause, NULL);
    }
    return atomic_load(flag) != 0;
}

static void *cancelled_wait_thread(void *opaque) {
    CancelWaitWork *work = (CancelWaitWork *) opaque;
    atomic_store(&work->wait_entered, 1);
    work->result = rs_fabric_definition_admission_wait_until_drained(
            work->admission, &work->deadline);
    return NULL;
}

static void *cancelled_publish_thread(void *opaque) {
    CancelPublishWork *work = (CancelPublishWork *) opaque;
    atomic_store(&work->started, 1);
    work->result = rs_fabric_definition_admission_publish_terminal(
            work->admission, work->thread_state);
    return NULL;
}

static void pause_reservation_until_released(void *opaque) {
    ReservationRaceWork *work = (ReservationRaceWork *) opaque;
    atomic_store(&work->reservation_paused, 1);
    while (atomic_load(&work->release_reservation) == 0) sched_yield();
}

static void pause_after_active_reservation(void *opaque) {
    pause_reservation_until_released(opaque);
}

static void pause_after_close_latch_load(void *opaque) {
    pause_reservation_until_released(opaque);
}

static void *reservation_race_entrant_thread(void *opaque) {
    ReservationRaceWork *work = (ReservationRaceWork *) opaque;
    RsFabricDefinitionAdmissionThreadState state =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    work->enter_result = rs_fabric_definition_admission_enter(work->admission, &state);
    if (work->enter_result == 1) {
        atomic_store(&work->lease_entered, 1);
        while (work->keep_lease && atomic_load(&work->release_lease) == 0) sched_yield();
        assert(rs_fabric_definition_admission_leave(work->admission, &state) == 0);
    }
    destroy_thread_state(&state);
    return NULL;
}

static void *deadline_wait_thread(void *opaque) {
    AdmissionDeadlineWork *work = (AdmissionDeadlineWork *) opaque;
    atomic_store(&work->started, 1);
    work->result = rs_fabric_definition_admission_wait_until_drained(
            work->admission, &work->deadline);
    atomic_store(&work->finished, 1);
    return NULL;
}

static void *deadline_begin_thread(void *opaque) {
    AdmissionDeadlineWork *work = (AdmissionDeadlineWork *) opaque;
    atomic_store(&work->started, 1);
    work->result = rs_fabric_definition_admission_test_begin_draining_until(
            work->admission, work->thread_state, &work->deadline);
    atomic_store(&work->finished, 1);
    return NULL;
}

typedef struct CancelLeaseCleanup {
    CancelLeaseWork *work;
    RsFabricDefinitionAdmissionThreadState *state;
} CancelLeaseCleanup;

static void leave_and_destroy_cancelled_lease(void *opaque) {
    CancelLeaseCleanup *cleanup = (CancelLeaseCleanup *) opaque;
    assert(rs_fabric_definition_admission_leave(cleanup->work->admission, cleanup->state) == 0);
    assert(rs_fabric_definition_admission_thread_state_destroy(cleanup->state) == 0);
    atomic_store(&cleanup->work->cleanup_completed, 1);
}

static void *cancelled_lease_worker(void *opaque) {
    CancelLeaseWork *work = (CancelLeaseWork *) opaque;
    RsFabricDefinitionAdmissionThreadState state =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    if (rs_fabric_definition_admission_enter(work->admission, &state) != 1) {
        destroy_thread_state(&state);
        return NULL;
    }

    CancelLeaseCleanup cleanup = {.work = work, .state = &state};
    pthread_cleanup_push(leave_and_destroy_cancelled_lease, &cleanup);
    atomic_store(&work->entered, 1);
    while (atomic_load(&work->release) == 0) pthread_testcancel();
    pthread_cleanup_pop(1);
    return NULL;
}

static void initialization_is_single_and_invalid_calls_fail_closed(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(!admission.initialized);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == SIZE_MAX);
    assert(rs_fabric_definition_admission_initialize(NULL) == -1);
    assert(rs_fabric_definition_admission_thread_state_initialize(NULL) == -1);
    assert(rs_fabric_definition_admission_thread_state_destroy(NULL) == -1);
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    assert(admission.initialized);
    assert(admission.clock_id == CLOCK_MONOTONIC);
    assert(pthread_mutex_lock(&admission.mutex) == 0);
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == 0);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == 0);
    assert(rs_fabric_definition_admission_initialize(&admission) == -1);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == 1);
    assert(rs_fabric_definition_admission_thread_state_destroy(&state) == -1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_enter(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_leave(&admission, &state) == 0);
    assert(rs_fabric_definition_admission_leave(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_wait_until_drained(NULL, NULL) == -1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, NULL) == -1);
    state.depth = SIZE_MAX;
    state.admission = &admission;
    state.owner = pthread_self();
    state.bound = 1;
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_thread_state_destroy(&state) == -1);
    state.depth = 0;
    state.admission = NULL;
    state.bound = 0;
    destroy_thread_state(&state);
}

static void definition_leases_do_not_wait_for_the_shared_admission_mutex(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);

    /* A blocking regression must fail this executable within five seconds. */
    alarm(5);
    assert(pthread_mutex_lock(&admission.mutex) == 0);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &state) == 0);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);

    assert(pthread_mutex_lock(&state.mutex) == 0);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(pthread_mutex_unlock(&state.mutex) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &state) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == 0);
    destroy_thread_state(&state);
    alarm(0);
}

static void terminal_publication_waits_for_a_reserved_outer_lease(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    ReservationRaceWork work = {.admission = &admission, .enter_result = 99};
    atomic_init(&work.reservation_paused, 0);
    atomic_init(&work.release_reservation, 0);
    atomic_init(&work.lease_entered, 0);
    atomic_init(&work.release_lease, 0);
    rs_fabric_definition_admission_test_set_after_active_reservation_hook(
            pause_after_active_reservation, &work);

    pthread_t entrant;
    assert(pthread_create(&entrant, NULL, reservation_race_entrant_thread, &work) == 0);
    wait_for_atomic_flag(&work.reservation_paused);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    assert(rs_fabric_definition_admission_request_close(&admission) == 0);
    assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == -1);

    atomic_store(&work.release_reservation, 1);
    assert(pthread_join(entrant, NULL) == 0);
    rs_fabric_definition_admission_test_set_after_active_reservation_hook(NULL, NULL);
    assert(work.enter_result == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
}

static void close_between_rechecks_keeps_the_reserved_lease_active(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    ReservationRaceWork work = {.admission = &admission, .keep_lease = 1, .enter_result = 99};
    atomic_init(&work.reservation_paused, 0);
    atomic_init(&work.release_reservation, 0);
    atomic_init(&work.lease_entered, 0);
    atomic_init(&work.release_lease, 0);
    rs_fabric_definition_admission_test_set_after_close_latch_load_hook(
            pause_after_close_latch_load, &work);

    pthread_t entrant;
    assert(pthread_create(&entrant, NULL, reservation_race_entrant_thread, &work) == 0);
    wait_for_atomic_flag(&work.reservation_paused);
    assert(rs_fabric_definition_admission_active(&admission) == 1);
    assert(rs_fabric_definition_admission_request_close(&admission) == 0);

    /* request_close is latched, but DRAINING has not yet been published. */
    atomic_store(&work.release_reservation, 1);
    wait_for_atomic_flag(&work.lease_entered);
    assert(work.enter_result == 1);
    assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == -1);

    atomic_store(&work.release_lease, 1);
    assert(pthread_join(entrant, NULL) == 0);
    rs_fabric_definition_admission_test_set_after_close_latch_load_hook(NULL, NULL);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
}

static void missing_drain_thread_state_still_closes_admission(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState state =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;

    assert(rs_fabric_definition_admission_begin_draining(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == 1);
    assert(rs_fabric_definition_admission_enter(&admission, &state) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    destroy_thread_state(&state);
}

static void close_waits_for_leases_and_rejects_new_threads(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState owner = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(owner.depth == 1);
    RsFabricDefinitionAdmissionThreadState copied_owner =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    copied_owner.owner = owner.owner;
    copied_owner.admission = owner.admission;
    copied_owner.depth = owner.depth;
    copied_owner.bound = owner.bound;
    assert(rs_fabric_definition_admission_enter(&admission, &copied_owner) == -1);
    assert(rs_fabric_definition_admission_leave(&admission, &copied_owner) == -1);
    copied_owner.owner = pthread_self();
    copied_owner.admission = &admission;
    copied_owner.depth = owner.depth;
    copied_owner.bound = 1;
    assert(rs_fabric_definition_admission_enter(&admission, &copied_owner) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    RsFabricDefinitionAdmission other = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&other) == 0);
    assert(rs_fabric_definition_admission_enter(&other, &owner) == -1);
    assert(rs_fabric_definition_admission_leave(&other, &owner) == -1);
    assert(rs_fabric_definition_admission_active(&other) == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    EnterWork borrowed_while_open = {.admission = &admission, .borrowed_state = &owner, .result = 99};
    pthread_t open_borrower_thread;
    assert(pthread_create(&open_borrower_thread, NULL, newcomer_thread, &borrowed_while_open) == 0);
    assert(pthread_join(open_borrower_thread, NULL) == 0);
    assert(borrowed_while_open.result == -1);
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
    for (size_t attempt = 0; attempt < 5000
            && rs_fabric_definition_admission_try_is_closed(&admission) != 1; ++attempt) {
        sched_yield();
    }
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == 1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);
    assert(rs_fabric_definition_admission_enter(&admission, &copied_owner) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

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
    assert(rs_fabric_definition_admission_enter(&admission, &copied_owner) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == 0);
    copied_owner.depth = 0;
    copied_owner.admission = NULL;
    copied_owner.bound = 0;
    destroy_thread_state(&copied_owner);
    destroy_thread_state(&owner);
}

static void draining_rejects_reentry_from_a_thread_with_an_inactive_tls_record(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState previous_owner =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &previous_owner) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &previous_owner) == 0);
    assert(previous_owner.depth == 0 && !previous_owner.bound
            && previous_owner.admission == NULL);

    CloseWork close = {.admission = &admission, .result = 99, .depth = SIZE_MAX};
    pthread_t closer;
    assert(pthread_create(&closer, NULL, close_thread, &close) == 0);
    assert(pthread_join(closer, NULL) == 0);
    assert(close.result == 0 && close.depth == 0);

    assert(rs_fabric_definition_admission_enter(&admission, &previous_owner) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &previous_owner) == 0);
    destroy_thread_state(&previous_owner);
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
    destroy_thread_state(&owner);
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
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == 1);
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
    destroy_thread_state(&close_state);
}

static void distinct_thread_leases_drain_in_either_release_order(void) {
    for (int reverse_release = 0; reverse_release < 2; ++reverse_release) {
        RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
        assert(rs_fabric_definition_admission_initialize(&admission) == 0);
        LeaseWork first = {.admission = &admission, .result = 99};
        LeaseWork second = {.admission = &admission, .result = 99};
        atomic_init(&first.entered, 0);
        atomic_init(&first.release, 0);
        atomic_init(&second.entered, 0);
        atomic_init(&second.release, 0);
        pthread_t first_thread;
        pthread_t second_thread;
        assert(pthread_create(&first_thread, NULL, held_lease_thread, &first) == 0);
        assert(pthread_create(&second_thread, NULL, held_lease_thread, &second) == 0);
        wait_for_atomic_flag(&first.entered);
        wait_for_atomic_flag(&second.entered);
        assert(rs_fabric_definition_admission_active(&admission) == 2);

        RsFabricDefinitionAdmissionThreadState closer =
                RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
        assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);
        LeaseWork *first_to_release = reverse_release ? &second : &first;
        LeaseWork *second_to_release = reverse_release ? &first : &second;
        pthread_t first_to_join = reverse_release ? second_thread : first_thread;
        pthread_t second_to_join = reverse_release ? first_thread : second_thread;

        atomic_store(&first_to_release->release, 1);
        assert(pthread_join(first_to_join, NULL) == 0);
        assert(rs_fabric_definition_admission_active(&admission) == 1);
        assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == -1);

        atomic_store(&second_to_release->release, 1);
        assert(pthread_join(second_to_join, NULL) == 0);
        assert(first.result == 1 && second.result == 1);
        struct timespec deadline;
        assert(clock_gettime(CLOCK_MONOTONIC, &deadline) == 0);
        deadline.tv_sec += 5;
        assert(rs_fabric_definition_admission_wait_until_drained(&admission, &deadline) == 0);
        assert(rs_fabric_definition_admission_active(&admission) == 0);
        assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
        destroy_thread_state(&closer);
    }
}

static void transferable_shutdown_lease_survives_owner_thread_exit_and_releases_cross_thread(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    TransferableLeaseWork owner = {
        .admission = &admission,
        .lease = RS_FABRIC_DEFINITION_ADMISSION_TRANSFERABLE_LEASE_INITIALIZER,
        .result = -99
    };
    RsFabricDefinitionAdmissionTransferableLease stale_first =
            RS_FABRIC_DEFINITION_ADMISSION_TRANSFERABLE_LEASE_INITIALIZER;
    RsFabricDefinitionAdmissionTransferableLease duplicate_second =
            RS_FABRIC_DEFINITION_ADMISSION_TRANSFERABLE_LEASE_INITIALIZER;
    RsFabricDefinitionAdmissionTransferableLease second_lease =
            RS_FABRIC_DEFINITION_ADMISSION_TRANSFERABLE_LEASE_INITIALIZER;
    pthread_t owner_thread;
    assert(pthread_create(&owner_thread, NULL, acquire_transferable_lease_thread, &owner) == 0);
    assert(pthread_join(owner_thread, NULL) == 0);
    assert(owner.result == 0);
    stale_first = owner.lease;
    assert(rs_fabric_definition_admission_active(&admission) == 1);
    assert(rs_fabric_definition_admission_acquire_transferable_lease(
            &admission, &second_lease) == -1);
    assert(rs_fabric_definition_admission_release_transferable_lease(
            &admission, &owner.lease) == 0);
    assert(owner.lease.admission == NULL && owner.lease.generation == 0);
    assert(rs_fabric_definition_admission_active(&admission) == 0);

    owner.result = -99;
    assert(pthread_create(&owner_thread, NULL, acquire_transferable_lease_thread, &owner) == 0);
    assert(pthread_join(owner_thread, NULL) == 0);
    assert(owner.result == 0);
    duplicate_second = owner.lease;
    assert(stale_first.generation != duplicate_second.generation);
    assert(rs_fabric_definition_admission_release_transferable_lease(
            &admission, &stale_first) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    RsFabricDefinitionAdmissionThreadState supervisor =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_request_close(&admission) == 0);
    assert(rs_fabric_definition_admission_begin_draining(&admission, &supervisor) == 1);
    assert(rs_fabric_definition_admission_acquire_transferable_lease(
            &admission, &second_lease) == -1);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &supervisor) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 1);

    assert(rs_fabric_definition_admission_release_transferable_lease(
            &admission, &owner.lease) == 0);
    assert(rs_fabric_definition_admission_release_transferable_lease(
            &admission, &duplicate_second) == -1);
    assert(rs_fabric_definition_admission_release_transferable_lease(
            &admission, &stale_first) == -1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &supervisor) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &supervisor) == 0);
    destroy_thread_state(&supervisor);
}

static void cross_admission_cross_thread_borrow_is_synchronized_and_rejected(void) {
    RsFabricDefinitionAdmission owner_admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    RsFabricDefinitionAdmission borrower_admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&owner_admission) == 0);
    assert(rs_fabric_definition_admission_initialize(&borrower_admission) == 0);
    RsFabricDefinitionAdmissionThreadState shared_state =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    CrossAdmissionBorrowWork work = {
        .owner_admission = &owner_admission,
        .borrower_admission = &borrower_admission,
        .shared_state = &shared_state,
        .owner_success = 0,
        .borrower_rejections = 0
    };
    atomic_init(&work.owner_started, 0);
    atomic_init(&work.borrower_finished, 0);
    pthread_t owner_thread;
    pthread_t borrower_thread;
    assert(pthread_create(&owner_thread, NULL, cross_admission_owner_thread, &work) == 0);
    assert(pthread_create(&borrower_thread, NULL, cross_admission_borrower_thread, &work) == 0);
    assert(pthread_join(owner_thread, NULL) == 0);
    assert(pthread_join(borrower_thread, NULL) == 0);
    assert(work.owner_success);
    assert(work.borrower_rejections == 10000);
    assert(rs_fabric_definition_admission_active(&owner_admission) == 0);
    assert(rs_fabric_definition_admission_active(&borrower_admission) == 0);

    RsFabricDefinitionAdmissionThreadState owner_closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState borrower_closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_close_and_drain(&owner_admission, &owner_closer) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&borrower_admission, &borrower_closer) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&owner_admission, &owner_closer) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&borrower_admission, &borrower_closer) == 0);
    destroy_thread_state(&shared_state);
    destroy_thread_state(&owner_closer);
    destroy_thread_state(&borrower_closer);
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
    destroy_thread_state(&state);
}

static void missing_deadline_never_turns_drain_into_an_unbounded_wait(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &state) == 1);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, NULL) == -1);
    assert(rs_fabric_definition_admission_is_closed(&admission));
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == 0);
    destroy_thread_state(&state);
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
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &invalid_deadline) == -1);
    struct timespec valid_deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &valid_deadline) == 0);
    valid_deadline.tv_sec += 1;
    atomic_store(&g_clock_reads_before_failure, 2);
    assert(rs_fabric_definition_admission_test_wait_until_drained_with_clock(
                    &admission, &valid_deadline, fail_clock_after_configured_reads) == -2);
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
    destroy_thread_state(&owner);
}

static int compare_timespec(const struct timespec *left, const struct timespec *right) {
    if (left->tv_sec != right->tv_sec) return left->tv_sec < right->tv_sec ? -1 : 1;
    if (left->tv_nsec != right->tv_nsec) return left->tv_nsec < right->tv_nsec ? -1 : 1;
    return 0;
}

static void mutex_acquisition_at_deadline_is_rejected_and_unlocked(void) {
    pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
    struct timespec deadline = {.tv_sec = 10, .tv_nsec = 0};
    g_fixed_clock_time = deadline;
    assert(rs_fabric_definition_admission_test_mutex_trylock_until(
                    &mutex, &deadline, read_fixed_clock) == -2);
    assert(pthread_mutex_trylock(&mutex) == 0);
    assert(pthread_mutex_unlock(&mutex) == 0);
    assert(pthread_mutex_destroy(&mutex) == 0);
}

static void drain_timeout_never_reports_success_after_its_deadline(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    LeaseWork lease = {.admission = &admission, .result = 99};
    atomic_init(&lease.entered, 0);
    atomic_init(&lease.release, 0);
    pthread_t holder;
    assert(pthread_create(&holder, NULL, held_lease_thread, &lease) == 0);
    wait_for_atomic_flag(&lease.entered);

    RsFabricDefinitionAdmissionThreadState closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);
    struct timespec deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &deadline) == 0);
    deadline.tv_nsec += 50000000L;
    if (deadline.tv_nsec >= 1000000000L) {
        ++deadline.tv_sec;
        deadline.tv_nsec -= 1000000000L;
    }
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &deadline) == -3);
    assert(rs_fabric_definition_admission_active(&admission) == 1);
    atomic_store(&lease.release, 1);
    assert(pthread_join(holder, NULL) == 0);
    assert(lease.result == 1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &deadline) == -3);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &closer) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
}

static void cancellation_during_poll_releases_no_admission_mutex(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);

    LeaseWork lease = {.admission = &admission, .result = 99};
    atomic_init(&lease.entered, 0);
    atomic_init(&lease.release, 0);
    pthread_t holder;
    assert(pthread_create(&holder, NULL, held_lease_thread, &lease) == 0);
    wait_for_atomic_flag(&lease.entered);

    RsFabricDefinitionAdmissionThreadState closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);

    CancelWaitWork waiter = {.admission = &admission, .result = 99};
    atomic_init(&waiter.wait_entered, 0);
    assert(clock_gettime(CLOCK_MONOTONIC, &waiter.deadline) == 0);
    waiter.deadline.tv_sec += 5;
    pthread_t waiter_thread;
    assert(pthread_create(&waiter_thread, NULL, cancelled_wait_thread, &waiter) == 0);
    wait_for_atomic_flag(&waiter.wait_entered);
    assert(pthread_cancel(waiter_thread) == 0);
    void *waiter_result = NULL;
    assert(pthread_join(waiter_thread, &waiter_result) == 0);
    assert(waiter_result == PTHREAD_CANCELED);
    assert(pthread_mutex_trylock(&admission.mutex) == 0);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);

    atomic_store(&lease.release, 1);
    assert(pthread_join(holder, NULL) == 0);
    assert(lease.result == 1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &waiter.deadline) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
}

static void cancellation_during_terminal_publication_releases_thread_state_mutex(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState state =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &state) == 1);
    assert(pthread_mutex_lock(&admission.mutex) == 0);

    CancelPublishWork work = {
        .admission = &admission,
        .thread_state = &state,
        .result = 99
    };
    atomic_init(&work.started, 0);
    pthread_t worker;
    assert(pthread_create(&worker, NULL, cancelled_publish_thread, &work) == 0);
    wait_for_atomic_flag(&work.started);

    int state_mutex_busy = 0;
    for (size_t attempt = 0; attempt < 5000; ++attempt) {
        int result = pthread_mutex_trylock(&state.mutex);
        if (result == EBUSY) {
            state_mutex_busy = 1;
            break;
        }
        assert(result == 0);
        assert(pthread_mutex_unlock(&state.mutex) == 0);
        const struct timespec pause = {.tv_sec = 0, .tv_nsec = 1000000L};
        (void) nanosleep(&pause, NULL);
    }
    assert(state_mutex_busy);
    assert(pthread_cancel(worker) == 0);
    const struct timespec contention_window = {.tv_sec = 0, .tv_nsec = 20000000L};
    (void) nanosleep(&contention_window, NULL);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);

    void *worker_result = NULL;
    assert(pthread_join(worker, &worker_result) == 0);
    assert(worker_result == PTHREAD_CANCELED);
    assert(pthread_mutex_trylock(&state.mutex) == 0);
    assert(pthread_mutex_unlock(&state.mutex) == 0);
    assert(rs_fabric_definition_admission_is_terminal(&admission));
    destroy_thread_state(&state);
}

static void cancelled_lease_worker_releases_before_thread_state_expires(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    CancelLeaseWork worker = {.admission = &admission};
    atomic_init(&worker.entered, 0);
    atomic_init(&worker.release, 0);
    atomic_init(&worker.cleanup_completed, 0);
    pthread_t worker_thread;
    assert(pthread_create(&worker_thread, NULL, cancelled_lease_worker, &worker) == 0);
    wait_for_atomic_flag(&worker.entered);

    RsFabricDefinitionAdmissionThreadState closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);
    assert(pthread_cancel(worker_thread) == 0);
    void *worker_result = NULL;
    assert(pthread_join(worker_thread, &worker_result) == 0);
    assert(worker_result == PTHREAD_CANCELED);
    assert(atomic_load(&worker.cleanup_completed) == 1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);

    struct timespec deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &deadline) == 0);
    deadline.tv_sec += 1;
    assert(rs_fabric_definition_admission_wait_until_drained(&admission, &deadline) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
}

static void drain_deadlines_bound_mutex_acquisition(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &state) == 1);

    assert(pthread_mutex_lock(&admission.mutex) == 0);
    AdmissionDeadlineWork wait_work = {
        .admission = &admission,
        .thread_state = &state,
        .result = 99
    };
    atomic_init(&wait_work.started, 0);
    atomic_init(&wait_work.finished, 0);
    assert(clock_gettime(CLOCK_MONOTONIC, &wait_work.deadline) == 0);
    wait_work.deadline.tv_nsec += 100000000L;
    if (wait_work.deadline.tv_nsec >= 1000000000L) {
        ++wait_work.deadline.tv_sec;
        wait_work.deadline.tv_nsec -= 1000000000L;
    }
    pthread_t waiter;
    assert(pthread_create(&waiter, NULL, deadline_wait_thread, &wait_work) == 0);
    wait_for_atomic_flag(&wait_work.started);
    int finished_before_release = wait_for_atomic_flag_before_timeout(&wait_work.finished, 2000);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);
    assert(pthread_join(waiter, NULL) == 0);
    assert(finished_before_release);
    assert(wait_work.result == -3);
    assert(rs_fabric_definition_admission_wait_until_drained(
                    &admission, &(struct timespec) {
                        .tv_sec = wait_work.deadline.tv_sec + 1,
                        .tv_nsec = wait_work.deadline.tv_nsec
                    }) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &state) == 0);
    destroy_thread_state(&state);
}

static void close_deadline_closes_before_waiting_for_a_contended_mutex(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState owner = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    RsFabricDefinitionAdmissionThreadState closer = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);

    assert(pthread_mutex_lock(&admission.mutex) == 0);
    AdmissionDeadlineWork close_work = {
        .admission = &admission,
        .thread_state = &closer,
        .result = 99
    };
    atomic_init(&close_work.started, 0);
    atomic_init(&close_work.finished, 0);
    assert(clock_gettime(CLOCK_MONOTONIC, &close_work.deadline) == 0);
    close_work.deadline.tv_nsec += 100000000L;
    if (close_work.deadline.tv_nsec >= 1000000000L) {
        ++close_work.deadline.tv_sec;
        close_work.deadline.tv_nsec -= 1000000000L;
    }
    pthread_t closer_thread;
    assert(pthread_create(&closer_thread, NULL, deadline_begin_thread, &close_work) == 0);
    wait_for_atomic_flag(&close_work.started);
    for (size_t attempt = 0; attempt < 5000
            && rs_fabric_definition_admission_try_is_closed(&admission) != 1; ++attempt) {
        sched_yield();
    }
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == 1);
    int finished_before_release = wait_for_atomic_flag_before_timeout(&close_work.finished, 2000);
    assert(pthread_mutex_unlock(&admission.mutex) == 0);
    assert(pthread_join(closer_thread, NULL) == 0);
    assert(finished_before_release);
    assert(close_work.result == -2);

    EnterWork newcomer = {.admission = &admission, .borrowed_state = NULL, .result = 99};
    pthread_t newcomer_thread_id;
    assert(pthread_create(&newcomer_thread_id, NULL, newcomer_thread, &newcomer) == 0);
    assert(pthread_join(newcomer_thread_id, NULL) == 0);
    assert(newcomer.result == -1);

    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &closer) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
    destroy_thread_state(&owner);
}

static void thread_records_release_stack_admissions_and_reuse_storage(void) {
    size_t records_before_count = rs_fabric_definition_admission_test_thread_record_count();
    assert(records_before_count != SIZE_MAX);

    RsFabricDefinitionAdmission admissions[64];
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    for (size_t index = 0; index < 64; ++index) {
        memset(&admissions[index], 0, sizeof(admissions[index]));
        assert(pthread_mutex_init(&admissions[index].mutex, NULL) == 0);
        admissions[index].phase = RS_FABRIC_DEFINITION_ADMISSION_OPEN;
        admissions[index].clock_id = CLOCK_REALTIME;
        assert(rs_fabric_definition_admission_initialize(&admissions[index]) == 0);
        assert(rs_fabric_definition_admission_enter(&admissions[index], &state) == 1);
        assert(rs_fabric_definition_admission_leave(&admissions[index], &state) == 0);

        assert(rs_fabric_definition_admission_test_thread_record_count() <= records_before_count + 1);
        assert(rs_fabric_definition_admission_test_thread_records_are_inactive());
        assert(rs_fabric_definition_admission_close_and_drain(&admissions[index], &state) == 0);
        assert(rs_fabric_definition_admission_publish_terminal(&admissions[index], &state) == 0);
        assert(pthread_mutex_destroy(&admissions[index].mutex) == 0);
    }
    destroy_thread_state(&state);
}

static void dynamic_thread_state_can_be_reinitialized_after_destroy(void) {
    RsFabricDefinitionAdmissionThreadState state;
    for (size_t index = 0; index < 64; ++index) {
        assert(rs_fabric_definition_admission_thread_state_initialize(&state) == 0);
        assert(rs_fabric_definition_admission_thread_state_destroy(&state) == 0);
    }
}

static void caller_deadline_is_capped_to_the_monotonic_wait_bound(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    RsFabricDefinitionAdmissionThreadState owner = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_enter(&admission, &owner) == 1);
    assert(rs_fabric_definition_admission_begin_draining(&admission, &owner) == -1);

    struct timespec before;
    assert(clock_gettime(CLOCK_MONOTONIC, &before) == 0);
    struct timespec far_future_deadline = before;
    far_future_deadline.tv_sec += 3600;
    struct timespec bounded;
    assert(rs_fabric_definition_admission_test_bounded_deadline(
                    &admission, &far_future_deadline, &bounded, clock_gettime) == 0);
    struct timespec latest_allowed_deadline = before;
    latest_allowed_deadline.tv_sec += 31;
    assert(compare_timespec(&bounded, &latest_allowed_deadline) <= 0);
    assert(bounded.tv_sec >= before.tv_sec + 29);
    assert(rs_fabric_definition_admission_active(&admission) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner) == 0);
    destroy_thread_state(&owner);
}

int main(void) {
    initialization_is_single_and_invalid_calls_fail_closed();
    definition_leases_do_not_wait_for_the_shared_admission_mutex();
    terminal_publication_waits_for_a_reserved_outer_lease();
    close_between_rechecks_keeps_the_reserved_lease_active();
    missing_drain_thread_state_still_closes_admission();
    close_waits_for_leases_and_rejects_new_threads();
    draining_rejects_reentry_from_a_thread_with_an_inactive_tls_record();
    reentrant_close_fails_closed_without_deadlock();
    timed_out_close_stays_closed_until_existing_leases_drain();
    distinct_thread_leases_drain_in_either_release_order();
    transferable_shutdown_lease_survives_owner_thread_exit_and_releases_cross_thread();
    cross_admission_cross_thread_borrow_is_synchronized_and_rejected();
    clock_failure_leaves_admission_closed();
    missing_deadline_never_turns_drain_into_an_unbounded_wait();
    wait_errors_preserve_closed_state_and_lease_accounting();
    drain_timeout_never_reports_success_after_its_deadline();
    cancellation_during_poll_releases_no_admission_mutex();
    cancellation_during_terminal_publication_releases_thread_state_mutex();
    cancelled_lease_worker_releases_before_thread_state_expires();
    drain_deadlines_bound_mutex_acquisition();
    close_deadline_closes_before_waiting_for_a_contended_mutex();
    caller_deadline_is_capped_to_the_monotonic_wait_bound();
    mutex_acquisition_at_deadline_is_rejected_and_unlocked();
    thread_records_release_stack_admissions_and_reuse_storage();
    dynamic_thread_state_can_be_reinitialized_after_destroy();
    puts("runtime definition admission tests passed");
    return 0;
}
