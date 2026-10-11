#define _POSIX_C_SOURCE 200809L

#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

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

typedef struct CancelLeaseWork {
    RsFabricDefinitionAdmission *admission;
    atomic_int entered;
    atomic_int release;
    atomic_int cleanup_completed;
} CancelLeaseWork;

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

static int report_wait_error(
        pthread_cond_t *condition,
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        void *opaque) {
    (void) condition;
    (void) mutex;
    (void) deadline;
    (void) opaque;
    return EIO;
}

static void wait_for_atomic_flag(atomic_int *flag) {
    const struct timespec pause = {.tv_sec = 0, .tv_nsec = 1000000};
    for (size_t attempt = 0; attempt < 5000; ++attempt) {
        if (atomic_load(flag) != 0) return;
        nanosleep(&pause, NULL);
    }
    assert(atomic_load(flag) != 0);
}

static int cancellable_timed_wait(
        pthread_cond_t *condition,
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        void *opaque) {
    CancelWaitWork *work = (CancelWaitWork *) opaque;
    atomic_store(&work->wait_entered, 1);
    return pthread_cond_timedwait(condition, mutex, deadline);
}

static void *cancelled_wait_thread(void *opaque) {
    CancelWaitWork *work = (CancelWaitWork *) opaque;
    work->result = rs_fabric_definition_admission_test_wait_until_drained_with(
            work->admission, &work->deadline, cancellable_timed_wait, work);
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
    assert(rs_fabric_definition_admission_try_is_closed(&admission) == -1);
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
    assert(rs_fabric_definition_admission_begin_draining(&admission, NULL) == -1);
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
    assert(rs_fabric_definition_admission_test_wait_until_drained_with(
                    &admission, &valid_deadline, report_wait_error, NULL) == -2);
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

typedef struct TimedWaitReleaseContext {
    LeaseWork *lease;
    pthread_t holder;
    int holder_joined;
    struct timespec observed_deadline;
    struct timespec observed_monotonic_now;
} TimedWaitReleaseContext;

static int release_last_lease_then_report_timeout(
        pthread_cond_t *condition,
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        void *opaque) {
    (void) condition;
    (void) deadline;
    TimedWaitReleaseContext *context = (TimedWaitReleaseContext *) opaque;
    atomic_store(&context->lease->release, 1);
    assert(pthread_mutex_unlock(mutex) == 0);
    assert(pthread_join(context->holder, NULL) == 0);
    context->holder_joined = 1;
    assert(pthread_mutex_lock(mutex) == 0);
    return ETIMEDOUT;
}

static int record_effective_deadline_then_timeout(
        pthread_cond_t *condition,
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        void *opaque) {
    (void) condition;
    (void) mutex;
    TimedWaitReleaseContext *context = (TimedWaitReleaseContext *) opaque;
    context->observed_deadline = *deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &context->observed_monotonic_now) == 0);
    return ETIMEDOUT;
}

static int compare_timespec(const struct timespec *left, const struct timespec *right) {
    if (left->tv_sec != right->tv_sec) return left->tv_sec < right->tv_sec ? -1 : 1;
    if (left->tv_nsec != right->tv_nsec) return left->tv_nsec < right->tv_nsec ? -1 : 1;
    return 0;
}

static void timeout_race_rechecks_drained_predicate_after_reacquiring_mutex(void) {
    RsFabricDefinitionAdmission admission = RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER;
    assert(rs_fabric_definition_admission_initialize(&admission) == 0);
    LeaseWork lease = {.admission = &admission, .result = 99};
    atomic_init(&lease.entered, 0);
    atomic_init(&lease.release, 0);
    TimedWaitReleaseContext context = {.lease = &lease, .holder_joined = 0};
    assert(pthread_create(&context.holder, NULL, held_lease_thread, &lease) == 0);
    wait_for_atomic_flag(&lease.entered);

    RsFabricDefinitionAdmissionThreadState closer =
            RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    assert(rs_fabric_definition_admission_begin_draining(&admission, &closer) == 1);
    struct timespec deadline;
    assert(clock_gettime(CLOCK_MONOTONIC, &deadline) == 0);
    deadline.tv_sec += 1;
    assert(rs_fabric_definition_admission_test_wait_until_drained_with(
                    &admission, &deadline, release_last_lease_then_report_timeout, &context) == 0);
    assert(context.holder_joined);
    assert(lease.result == 1);
    assert(rs_fabric_definition_admission_active(&admission) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &closer) == 0);
    destroy_thread_state(&closer);
}

static void cancellation_during_condwait_releases_admission_mutex(void) {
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

static void thread_records_release_stack_admissions_and_reuse_storage(void) {
    size_t records_before_count = rs_fabric_definition_admission_test_thread_record_count();
    assert(records_before_count != SIZE_MAX);

    RsFabricDefinitionAdmission admissions[64];
    RsFabricDefinitionAdmissionThreadState state = RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER;
    for (size_t index = 0; index < 64; ++index) {
        memset(&admissions[index], 0, sizeof(admissions[index]));
        assert(pthread_mutex_init(&admissions[index].mutex, NULL) == 0);
        assert(pthread_cond_init(&admissions[index].drained, NULL) == 0);
        admissions[index].phase = RS_FABRIC_DEFINITION_ADMISSION_OPEN;
        admissions[index].clock_id = CLOCK_REALTIME;
        assert(rs_fabric_definition_admission_initialize(&admissions[index]) == 0);
        assert(rs_fabric_definition_admission_enter(&admissions[index], &state) == 1);
        assert(rs_fabric_definition_admission_leave(&admissions[index], &state) == 0);

        assert(rs_fabric_definition_admission_test_thread_record_count() <= records_before_count + 1);
        assert(rs_fabric_definition_admission_test_thread_records_are_inactive());
        assert(rs_fabric_definition_admission_close_and_drain(&admissions[index], &state) == 0);
        assert(rs_fabric_definition_admission_publish_terminal(&admissions[index], &state) == 0);
        assert(pthread_cond_destroy(&admissions[index].drained) == 0);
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

    struct timespec realtime_deadline;
    assert(clock_gettime(CLOCK_REALTIME, &realtime_deadline) == 0);
    realtime_deadline.tv_sec += 3600;
    LeaseWork captured = {.admission = &admission, .result = -1};
    TimedWaitReleaseContext context = {.lease = &captured, .holder_joined = 0};
    assert(rs_fabric_definition_admission_test_wait_until_drained_with(
                    &admission, &realtime_deadline, record_effective_deadline_then_timeout, &context) == -3);

    struct timespec latest_allowed_deadline = context.observed_monotonic_now;
    latest_allowed_deadline.tv_sec += 30;
    assert(compare_timespec(&context.observed_deadline, &latest_allowed_deadline) <= 0);
    assert(rs_fabric_definition_admission_active(&admission) == 1);
    assert(rs_fabric_definition_admission_leave(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_close_and_drain(&admission, &owner) == 0);
    assert(rs_fabric_definition_admission_publish_terminal(&admission, &owner) == 0);
    destroy_thread_state(&owner);
}

int main(void) {
    initialization_is_single_and_invalid_calls_fail_closed();
    close_waits_for_leases_and_rejects_new_threads();
    reentrant_close_fails_closed_without_deadlock();
    timed_out_close_stays_closed_until_existing_leases_drain();
    distinct_thread_leases_drain_in_either_release_order();
    cross_admission_cross_thread_borrow_is_synchronized_and_rejected();
    clock_failure_leaves_admission_closed();
    missing_deadline_never_turns_drain_into_an_unbounded_wait();
    wait_errors_preserve_closed_state_and_lease_accounting();
    timeout_race_rechecks_drained_predicate_after_reacquiring_mutex();
    cancellation_during_condwait_releases_admission_mutex();
    cancelled_lease_worker_releases_before_thread_state_expires();
    caller_deadline_is_capped_to_the_monotonic_wait_bound();
    thread_records_release_stack_admissions_and_reuse_storage();
    dynamic_thread_state_can_be_reinitialized_after_destroy();
    puts("runtime definition admission tests passed");
    return 0;
}
