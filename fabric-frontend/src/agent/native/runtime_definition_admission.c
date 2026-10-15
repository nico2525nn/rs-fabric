#define _POSIX_C_SOURCE 200809L

#include "runtime_definition_admission.h"

#include <errno.h>
#include <stdint.h>
#include <stdlib.h>

#define RS_FABRIC_DEFINITION_ADMISSION_MAX_WAIT_SECONDS 30

typedef struct RsFabricDefinitionAdmissionThreadRecord {
    const RsFabricDefinitionAdmission *admission;
    RsFabricDefinitionAdmissionThreadState *state;
    size_t depth;
    struct RsFabricDefinitionAdmissionThreadRecord *next;
} RsFabricDefinitionAdmissionThreadRecord;

static pthread_key_t g_thread_records_key;
static pthread_once_t g_thread_records_key_once = PTHREAD_ONCE_INIT;
static int g_thread_records_key_result = -1;
static atomic_uint_fast64_t g_next_owner_token = ATOMIC_VAR_INIT(1);
static _Thread_local uint_fast64_t g_owner_token;
#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
static void (*g_after_active_reservation_hook)(void *);
static void *g_after_active_reservation_hook_context;
static void (*g_after_close_latch_load_hook)(void *);
static void *g_after_close_latch_load_hook_context;

void rs_fabric_definition_admission_test_set_after_active_reservation_hook(
        void (*hook)(void *),
        void *context) {
    g_after_active_reservation_hook = hook;
    g_after_active_reservation_hook_context = context;
}

static void test_after_active_reservation(void) {
    if (g_after_active_reservation_hook != NULL) {
        g_after_active_reservation_hook(g_after_active_reservation_hook_context);
    }
}

void rs_fabric_definition_admission_test_set_after_close_latch_load_hook(
        void (*hook)(void *),
        void *context) {
    g_after_close_latch_load_hook = hook;
    g_after_close_latch_load_hook_context = context;
}

static void test_after_close_latch_load(void) {
    if (g_after_close_latch_load_hook != NULL) {
        g_after_close_latch_load_hook(g_after_close_latch_load_hook_context);
    }
}
#else
static void test_after_active_reservation(void) {}
static void test_after_close_latch_load(void) {}
#endif

static uint_fast64_t owner_token_for_current_thread(void) {
    if (g_owner_token != 0) return g_owner_token;
    uint_fast64_t token = atomic_load_explicit(&g_next_owner_token, memory_order_relaxed);
    for (;;) {
        if (token == 0 || token == UINT_FAST64_MAX) return 0;
        if (atomic_compare_exchange_weak_explicit(
                    &g_next_owner_token, &token, token + 1,
                    memory_order_relaxed, memory_order_relaxed)) break;
    }
    g_owner_token = token;
    return token;
}

static void destroy_thread_records(void *opaque) {
    RsFabricDefinitionAdmissionThreadRecord *record =
            (RsFabricDefinitionAdmissionThreadRecord *) opaque;
    while (record != NULL) {
        RsFabricDefinitionAdmissionThreadRecord *next = record->next;
        free(record);
        record = next;
    }
}

static void create_thread_records_key(void) {
    g_thread_records_key_result = pthread_key_create(&g_thread_records_key, destroy_thread_records);
}

static int get_thread_records(RsFabricDefinitionAdmissionThreadRecord **records) {
    if (records == NULL || pthread_once(&g_thread_records_key_once, create_thread_records_key) != 0
            || g_thread_records_key_result != 0) {
        return -1;
    }
    *records = (RsFabricDefinitionAdmissionThreadRecord *) pthread_getspecific(g_thread_records_key);
    return 0;
}

static RsFabricDefinitionAdmissionThreadRecord *find_admission_record(
        RsFabricDefinitionAdmissionThreadRecord *records,
        const RsFabricDefinitionAdmission *admission) {
    for (RsFabricDefinitionAdmissionThreadRecord *record = records;
            record != NULL;
            record = record->next) {
        if (record->depth != 0 && record->admission == admission) return record;
    }
    return NULL;
}

static RsFabricDefinitionAdmissionThreadRecord *find_state_record(
        RsFabricDefinitionAdmissionThreadRecord *records,
        const RsFabricDefinitionAdmissionThreadState *state) {
    for (RsFabricDefinitionAdmissionThreadRecord *record = records;
            record != NULL;
            record = record->next) {
        if (record->depth != 0 && record->state == state) return record;
    }
    return NULL;
}

static RsFabricDefinitionAdmissionThreadRecord *find_inactive_record(
        RsFabricDefinitionAdmissionThreadRecord *records) {
    for (RsFabricDefinitionAdmissionThreadRecord *record = records;
            record != NULL;
            record = record->next) {
        if (record->depth == 0 && record->admission == NULL && record->state == NULL) return record;
    }
    return NULL;
}

static int state_is_clean(const RsFabricDefinitionAdmissionThreadState *state) {
    return state->depth == 0 && !state->bound && state->admission == NULL
            && atomic_load_explicit(&state->owner_token, memory_order_acquire) == 0;
}

static int unlock_state(RsFabricDefinitionAdmissionThreadState *state, int result) {
    return pthread_mutex_unlock(&state->mutex) == 0 ? result : -1;
}

static int restore_cancellation_state(int previous_state, int result) {
    if (pthread_setcancelstate(previous_state, NULL) != 0) return -1;
    if (previous_state == PTHREAD_CANCEL_ENABLE) pthread_testcancel();
    return result;
}

#if defined(__GNUC__) && !defined(__clang__)
/* The registry node escapes through pthread-key storage, whose destructor GCC's analyzer does not model. */
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wanalyzer-malloc-leak"
#endif
static int unlock_state_and_admission(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *state,
        int result) {
    int admission_unlock_result = pthread_mutex_unlock(&admission->mutex);
    int state_unlock_result = pthread_mutex_unlock(&state->mutex);
    return admission_unlock_result == 0 && state_unlock_result == 0 ? result : -1;
}
#if defined(__GNUC__) && !defined(__clang__)
#pragma GCC diagnostic pop
#endif

static int record_owns_state(
        const RsFabricDefinitionAdmissionThreadRecord *record,
        const RsFabricDefinitionAdmission *admission,
        const RsFabricDefinitionAdmissionThreadState *state) {
    return record != NULL && record->admission == admission && record->state == state
            && record->depth != 0 && record->depth == state->depth && state->bound
            && state->admission == admission && pthread_equal(state->owner, pthread_self())
            && atomic_load_explicit(&state->owner_token, memory_order_acquire)
                    == owner_token_for_current_thread();
}

static int current_thread_has_active_record(
        const RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadRecord *records) {
    RsFabricDefinitionAdmissionThreadRecord *record = find_admission_record(records, admission);
    return record != NULL && record->depth != 0;
}

static int timespec_compare(const struct timespec *left, const struct timespec *right) {
    if (left->tv_sec < right->tv_sec) return -1;
    if (left->tv_sec > right->tv_sec) return 1;
    if (left->tv_nsec < right->tv_nsec) return -1;
    if (left->tv_nsec > right->tv_nsec) return 1;
    return 0;
}

static void add_maximum_wait(struct timespec *deadline) {
    deadline->tv_sec += RS_FABRIC_DEFINITION_ADMISSION_MAX_WAIT_SECONDS;
}

/* Unlike pthread_mutex_lock, this keeps mutex acquisition inside the drain deadline. */
static int mutex_trylock_until_with_clock(
        pthread_mutex_t *mutex,
        clockid_t clock_id,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *)) {
    if (mutex == NULL || deadline == NULL || read_clock == NULL) return -1;
    for (;;) {
        int lock_result = pthread_mutex_trylock(mutex);
        if (lock_result == 0) {
            struct timespec now;
            if (read_clock(clock_id, &now) != 0) {
                pthread_mutex_unlock(mutex);
                return -1;
            }
            if (timespec_compare(&now, deadline) >= 0) {
                pthread_mutex_unlock(mutex);
                return -2;
            }
            return 0;
        }
        if (lock_result != EBUSY) return -1;

        struct timespec now;
        if (read_clock(clock_id, &now) != 0) return -1;
        if (timespec_compare(&now, deadline) >= 0) return -2;

        struct timespec pause = {0, 1000000};
        struct timespec remaining = {
            .tv_sec = deadline->tv_sec - now.tv_sec,
            .tv_nsec = deadline->tv_nsec - now.tv_nsec
        };
        if (remaining.tv_nsec < 0) {
            --remaining.tv_sec;
            remaining.tv_nsec += 1000000000L;
        }
        if (remaining.tv_sec == 0 && remaining.tv_nsec < pause.tv_nsec) pause = remaining;
        while (nanosleep(&pause, &pause) != 0) {
            if (errno != EINTR) return -1;
        }
    }
}

static int mutex_trylock_until(
        pthread_mutex_t *mutex,
        clockid_t clock_id,
        const struct timespec *deadline) {
    return mutex_trylock_until_with_clock(mutex, clock_id, deadline, clock_gettime);
}

static int deadline_after_maximum_wait(clockid_t clock_id, struct timespec *deadline) {
    if (deadline == NULL || clock_gettime(clock_id, deadline) != 0) return -1;
    add_maximum_wait(deadline);
    return 0;
}

static int bounded_deadline(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *requested,
        struct timespec *bounded,
        int (*read_clock)(clockid_t, struct timespec *)) {
    struct timespec now;
    if (read_clock(admission->clock_id, &now) != 0) return -1;
    struct timespec maximum = now;
    add_maximum_wait(&maximum);
    *bounded = timespec_compare(requested, &maximum) > 0 ? maximum : *requested;
    return 0;
}

int rs_fabric_definition_admission_thread_state_initialize(
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (thread_state == NULL || pthread_mutex_init(&thread_state->mutex, NULL) != 0) return -1;
    atomic_init(&thread_state->owner_token, 0);
    thread_state->owner = pthread_self();
    thread_state->admission = NULL;
    thread_state->depth = 0;
    thread_state->bound = 0;
    return 0;
}

int rs_fabric_definition_admission_thread_state_destroy(
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (thread_state == NULL || pthread_mutex_lock(&thread_state->mutex) != 0) return -1;
    int clean = state_is_clean(thread_state);
    int unlock_result = pthread_mutex_unlock(&thread_state->mutex);
    if (!clean || unlock_result != 0) return -1;
    return pthread_mutex_destroy(&thread_state->mutex) == 0 ? 0 : -1;
}

int rs_fabric_definition_admission_initialize(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || admission->initialized
            || admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN) {
        return -1;
    }
    atomic_init(&admission->active, 0);
    atomic_init(&admission->close_requested, 0);
    atomic_init(&admission->phase, RS_FABRIC_DEFINITION_ADMISSION_OPEN);
    admission->transferable_lease_generation = 0;
    admission->active_transferable_lease_generation = 0;
    RsFabricDefinitionAdmissionThreadRecord *ignored_records;
    if (get_thread_records(&ignored_records) != 0) return -1;
    admission->clock_id = CLOCK_MONOTONIC;
    admission->initialized = 1;
    return 0;
}

#if defined(__GNUC__) && !defined(__clang__)
/* GCC -fanalyzer does not model pthread-key destructor ownership. */
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wanalyzer-malloc-leak"
#endif
int rs_fabric_definition_admission_enter(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;

    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0) return -1;
    uint_fast64_t owner_token = owner_token_for_current_thread();
    if (owner_token == 0) return -1;
    uint_fast64_t bound_owner = atomic_load_explicit(
            &thread_state->owner_token, memory_order_acquire);
    if (bound_owner != 0 && bound_owner != owner_token) return -1;
    if (pthread_mutex_trylock(&thread_state->mutex) != 0) return -1;
    RsFabricDefinitionAdmissionThreadRecord *record = find_admission_record(records, admission);
    int phase = atomic_load_explicit(&admission->phase, memory_order_seq_cst);
    if (phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        return unlock_state(thread_state, -1);
    }
    if (phase == RS_FABRIC_DEFINITION_ADMISSION_DRAINING
            && !record_owns_state(record, admission, thread_state)) {
        return unlock_state(thread_state, -1);
    }

    if (record == NULL) {
        if (phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN
                || atomic_load_explicit(&admission->close_requested, memory_order_seq_cst) != 0
                || !state_is_clean(thread_state)) {
            return unlock_state(thread_state, -1);
        }
        RsFabricDefinitionAdmissionThreadRecord *same_state = find_state_record(records, thread_state);
        if (same_state != NULL && same_state->depth != 0) {
            return unlock_state(thread_state, -1);
        }
        record = find_inactive_record(records);
        if (record == NULL) {
            RsFabricDefinitionAdmissionThreadRecord *candidate =
                    (RsFabricDefinitionAdmissionThreadRecord *) calloc(1, sizeof(*candidate));
            if (candidate == NULL) {
                return unlock_state(thread_state, -1);
            }
            candidate->next = records;
            /* The pthread-key destructor owns candidate after successful registration. */
            if (pthread_setspecific(g_thread_records_key, candidate) != 0) {
                pthread_mutex_unlock(&thread_state->mutex);
                free(candidate);
                return -1;
            }
            records = candidate;
            record = candidate;
        }
    } else if (phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN
            && phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING) {
        return unlock_state(thread_state, -1);
    }

    if (record->depth != 0 && !record_owns_state(record, admission, thread_state)) {
        return unlock_state(thread_state, -1);
    }
    if (record->depth == SIZE_MAX || thread_state->depth == SIZE_MAX) {
        return unlock_state(thread_state, -1);
    }
    size_t active = atomic_load_explicit(&admission->active, memory_order_seq_cst);
    for (;;) {
        if (active == SIZE_MAX) return unlock_state(thread_state, -1);
        if (atomic_compare_exchange_weak_explicit(
                    &admission->active, &active, active + 1,
                    memory_order_seq_cst, memory_order_seq_cst)) break;
    }
    test_after_active_reservation();
    if (record->depth == 0) {
        /*
         * Keep reservation, close latch, phase publication, and drain
         * snapshots in one sequentially consistent order. This CAS precedes
         * both post-reservation observations. If request_close lands after
         * this close-latch load but before DRAINING is published, phase may
         * still be OPEN and the entrant may finish as an in-flight lease. Its
         * reservation is nevertheless before the close store, so the later
         * DRAINING publication and terminal active snapshot must follow it.
         * Without an intervening leave, that snapshot cannot be zero. If the
         * latch is observed set or DRAINING is observed, the entrant rolls
         * back. Weakening only part of this protocol recreates the
         * cross-atomic store-buffering race; any change needs a new proof (or a
         * single combined admission gate state) and a targeted regression test.
         */
        int close_requested = atomic_load_explicit(
                &admission->close_requested, memory_order_seq_cst);
        test_after_close_latch_load();
        if (close_requested != 0
                || atomic_load_explicit(&admission->phase, memory_order_seq_cst)
                        != RS_FABRIC_DEFINITION_ADMISSION_OPEN) {
            atomic_fetch_sub_explicit(&admission->active, 1, memory_order_seq_cst);
            return unlock_state(thread_state, -1);
        }
    }
    if (record->depth == 0) {
        thread_state->owner = pthread_self();
        thread_state->admission = admission;
        thread_state->bound = 1;
        atomic_store_explicit(&thread_state->owner_token, owner_token, memory_order_release);
        record->admission = admission;
        record->state = thread_state;
    }
    ++record->depth;
    ++thread_state->depth;
    return unlock_state(thread_state, 1);
}
#if defined(__GNUC__) && !defined(__clang__)
#pragma GCC diagnostic pop
#endif

int rs_fabric_definition_admission_leave(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0) return -1;
    uint_fast64_t owner_token = owner_token_for_current_thread();
    if (owner_token == 0
            || atomic_load_explicit(&thread_state->owner_token, memory_order_acquire) != owner_token) {
        return -1;
    }
    if (pthread_mutex_trylock(&thread_state->mutex) != 0) return -1;
    RsFabricDefinitionAdmissionThreadRecord *record = find_admission_record(records, admission);
    if (atomic_load_explicit(&admission->active, memory_order_seq_cst) == 0
            || !record_owns_state(record, admission, thread_state)) {
        return unlock_state(thread_state, -1);
    }
    --record->depth;
    --thread_state->depth;
    atomic_fetch_sub_explicit(&admission->active, 1, memory_order_seq_cst);
    if (record->depth == 0) {
        thread_state->admission = NULL;
        thread_state->bound = 0;
        record->admission = NULL;
        record->state = NULL;
        atomic_store_explicit(&thread_state->owner_token, 0, memory_order_release);
    }
    return unlock_state(thread_state, 0);
}

int rs_fabric_definition_admission_acquire_transferable_lease(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionTransferableLease *lease) {
    if (admission == NULL || lease == NULL || !admission->initialized
            || lease->admission != NULL || lease->generation != 0
            || pthread_mutex_lock(&admission->mutex) != 0) return -1;
    size_t active = atomic_load_explicit(&admission->active, memory_order_seq_cst);
    if (atomic_load_explicit(&admission->phase, memory_order_seq_cst)
                    != RS_FABRIC_DEFINITION_ADMISSION_OPEN
            || atomic_load_explicit(&admission->close_requested, memory_order_seq_cst) != 0
            || admission->active_transferable_lease_generation != 0
            || admission->transferable_lease_generation == UINT64_MAX) {
        (void) pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    for (;;) {
        if (active == SIZE_MAX) {
            (void) pthread_mutex_unlock(&admission->mutex);
            return -1;
        }
        if (atomic_compare_exchange_weak_explicit(
                    &admission->active, &active, active + 1,
                    memory_order_seq_cst, memory_order_seq_cst)) break;
    }
    test_after_active_reservation();
    if (atomic_load_explicit(&admission->close_requested, memory_order_seq_cst) != 0
            || atomic_load_explicit(&admission->phase, memory_order_seq_cst)
                    != RS_FABRIC_DEFINITION_ADMISSION_OPEN) {
        atomic_fetch_sub_explicit(&admission->active, 1, memory_order_seq_cst);
        (void) pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    uint64_t generation = ++admission->transferable_lease_generation;
    admission->active_transferable_lease_generation = generation;
    lease->admission = admission;
    lease->generation = generation;
    return pthread_mutex_unlock(&admission->mutex) == 0 ? 0 : -1;
}

int rs_fabric_definition_admission_release_transferable_lease(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionTransferableLease *lease) {
    if (admission == NULL || lease == NULL || !admission->initialized
            || lease->admission != admission || lease->generation == 0
            || pthread_mutex_lock(&admission->mutex) != 0) return -1;
    size_t active = atomic_load_explicit(&admission->active, memory_order_seq_cst);
    if (admission->active_transferable_lease_generation != lease->generation || active == 0) {
        (void) pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    admission->active_transferable_lease_generation = 0;
    lease->admission = NULL;
    lease->generation = 0;
    atomic_fetch_sub_explicit(&admission->active, 1, memory_order_seq_cst);
    return pthread_mutex_unlock(&admission->mutex) == 0 ? 0 : -1;
}

static int mark_draining_locked(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadRecord *records) {
    if (atomic_load_explicit(&admission->phase, memory_order_seq_cst)
            == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    atomic_store_explicit(
            &admission->phase, RS_FABRIC_DEFINITION_ADMISSION_DRAINING, memory_order_seq_cst);
    if (current_thread_has_active_record(admission, records)) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    pthread_mutex_unlock(&admission->mutex);
    return 1;
}

static int begin_draining_until(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state,
        const struct timespec *deadline) {
    if (admission == NULL || deadline == NULL || !admission->initialized) return -1;
    if (rs_fabric_definition_admission_request_close(admission) != 0 || thread_state == NULL) return -1;
    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0) return -1;
    int lock_result = mutex_trylock_until(&admission->mutex, admission->clock_id, deadline);
    if (lock_result != 0) return -2;
    return mark_draining_locked(admission, records);
}

int rs_fabric_definition_admission_request_close(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return -1;
    atomic_store_explicit(&admission->close_requested, 1, memory_order_seq_cst);
    return 0;
}

int rs_fabric_definition_admission_begin_draining(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || !admission->initialized) return -1;
    if (rs_fabric_definition_admission_request_close(admission) != 0 || thread_state == NULL) return -1;
    struct timespec deadline;
    if (deadline_after_maximum_wait(admission->clock_id, &deadline) == 0) {
        return begin_draining_until(admission, thread_state, &deadline);
    }

    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0 || pthread_mutex_trylock(&admission->mutex) != 0) return -2;
    return mark_draining_locked(admission, records);
}

static int wait_until_drained_with_clock(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *));

#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
int rs_fabric_definition_admission_test_begin_draining_until(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state,
        const struct timespec *deadline) {
    return begin_draining_until(admission, thread_state, deadline);
}

int rs_fabric_definition_admission_test_mutex_trylock_until(
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *)) {
    return mutex_trylock_until_with_clock(mutex, CLOCK_MONOTONIC, deadline, read_clock);
}

int rs_fabric_definition_admission_test_bounded_deadline(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *requested,
        struct timespec *bounded,
        int (*read_clock)(clockid_t, struct timespec *)) {
    if (admission == NULL || requested == NULL || bounded == NULL || read_clock == NULL
            || !admission->initialized) return -1;
    return bounded_deadline(admission, requested, bounded, read_clock);
}

int rs_fabric_definition_admission_test_wait_until_drained_with_clock(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *)) {
    return wait_until_drained_with_clock(admission, deadline, read_clock);
}
#endif

static int wait_until_drained_with_clock(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *)) {
    if (admission == NULL || deadline == NULL || read_clock == NULL || !admission->initialized
            || deadline->tv_nsec < 0 || deadline->tv_nsec >= 1000000000L) {
        return -1;
    }
    struct timespec bounded;
    if (bounded_deadline(admission, deadline, &bounded, read_clock) != 0) return -2;
    int lock_result = mutex_trylock_until_with_clock(
            &admission->mutex, admission->clock_id, &bounded, read_clock);
    if (lock_result == -2) return -3;
    if (lock_result != 0) return -2;

    int phase = atomic_load_explicit(&admission->phase, memory_order_seq_cst);
    if (pthread_mutex_unlock(&admission->mutex) != 0) return -2;
    if (phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        struct timespec now;
        if (read_clock(admission->clock_id, &now) != 0) return -2;
        return timespec_compare(&now, &bounded) < 0 ? 0 : -3;
    }
    if (phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING) return -1;

    for (;;) {
        struct timespec now;
        if (read_clock(admission->clock_id, &now) != 0) return -2;
        if (timespec_compare(&now, &bounded) >= 0) return -3;

        size_t active = atomic_load_explicit(&admission->active, memory_order_seq_cst);

        /* Recheck after the lock-free snapshot so a late zero cannot mask timeout. */
        if (read_clock(admission->clock_id, &now) != 0) return -2;
        if (timespec_compare(&now, &bounded) >= 0) return -3;
        if (active == 0) return 0;

        struct timespec pause = {0, 1000000};
        struct timespec remaining = {
            .tv_sec = bounded.tv_sec - now.tv_sec,
            .tv_nsec = bounded.tv_nsec - now.tv_nsec
        };
        if (remaining.tv_nsec < 0) {
            --remaining.tv_sec;
            remaining.tv_nsec += 1000000000L;
        }
        if (remaining.tv_sec == 0 && remaining.tv_nsec < pause.tv_nsec) pause = remaining;
        while (nanosleep(&pause, &pause) != 0) {
            if (errno != EINTR) return -2;
        }
    }
}

int rs_fabric_definition_admission_wait_until_drained(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline) {
    return wait_until_drained_with_clock(admission, deadline, clock_gettime);
}

#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
size_t rs_fabric_definition_admission_test_thread_record_count(void) {
    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0) return SIZE_MAX;
    size_t count = 0;
    for (RsFabricDefinitionAdmissionThreadRecord *record = records;
            record != NULL;
            record = record->next) {
        ++count;
    }
    return count;
}

int rs_fabric_definition_admission_test_thread_records_are_inactive(void) {
    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0) return 0;
    for (RsFabricDefinitionAdmissionThreadRecord *record = records;
            record != NULL;
            record = record->next) {
        if (record->depth != 0 || record->admission != NULL || record->state != NULL) return 0;
    }
    return 1;
}
#endif

int rs_fabric_definition_admission_close_and_drain_with_clock(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state,
        int (*read_clock)(clockid_t, struct timespec *)) {
    if (admission == NULL || !admission->initialized) return -1;
    if (rs_fabric_definition_admission_request_close(admission) != 0 || thread_state == NULL) return -1;
    struct timespec deadline;
    if (read_clock == NULL || read_clock(admission->clock_id, &deadline) != 0
            || deadline.tv_nsec < 0 || deadline.tv_nsec >= 1000000000L) {
        int begin_result = rs_fabric_definition_admission_begin_draining(admission, thread_state);
        return begin_result <= 0 ? begin_result : -2;
    }
    add_maximum_wait(&deadline);
    int begin_result = begin_draining_until(admission, thread_state, &deadline);
    if (begin_result <= 0) return begin_result;
    return rs_fabric_definition_admission_wait_until_drained(admission, &deadline);
}

int rs_fabric_definition_admission_close_and_drain(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    return rs_fabric_definition_admission_close_and_drain_with_clock(
            admission, thread_state, clock_gettime);
}

int rs_fabric_definition_admission_is_closed(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return 1;
    if (atomic_load_explicit(&admission->close_requested, memory_order_seq_cst) != 0) return 1;
    return atomic_load_explicit(&admission->phase, memory_order_seq_cst)
            != RS_FABRIC_DEFINITION_ADMISSION_OPEN;
}

int rs_fabric_definition_admission_try_is_closed(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return -1;
    if (atomic_load_explicit(&admission->close_requested, memory_order_seq_cst) != 0) return 1;
    return atomic_load_explicit(&admission->phase, memory_order_seq_cst)
            != RS_FABRIC_DEFINITION_ADMISSION_OPEN;
}

int rs_fabric_definition_admission_publish_terminal(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    int previous_cancel_state;
    if (pthread_setcancelstate(PTHREAD_CANCEL_DISABLE, &previous_cancel_state) != 0) return -1;
    if (atomic_load_explicit(&admission->close_requested, memory_order_seq_cst) == 0) {
        return restore_cancellation_state(previous_cancel_state, -1);
    }
    struct timespec deadline;
    if (deadline_after_maximum_wait(admission->clock_id, &deadline) != 0) {
        if (pthread_mutex_trylock(&thread_state->mutex) != 0) {
            return restore_cancellation_state(previous_cancel_state, -1);
        }
        if (pthread_mutex_trylock(&admission->mutex) != 0) {
            int result = unlock_state(thread_state, -1);
            return restore_cancellation_state(previous_cancel_state, result);
        }
    } else {
        if (mutex_trylock_until(&thread_state->mutex, admission->clock_id, &deadline) != 0) {
            return restore_cancellation_state(previous_cancel_state, -1);
        }
        if (mutex_trylock_until(&admission->mutex, admission->clock_id, &deadline) != 0) {
            int result = unlock_state(thread_state, -1);
            return restore_cancellation_state(previous_cancel_state, result);
        }
    }
    int result;
    int phase = atomic_load_explicit(&admission->phase, memory_order_seq_cst);
    if (phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        result = unlock_state_and_admission(admission, thread_state, 0);
    } else if (phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING
            || atomic_load_explicit(&admission->active, memory_order_seq_cst) != 0
            || thread_state->depth != 0 || thread_state->bound
            || thread_state->admission != NULL) {
        result = unlock_state_and_admission(admission, thread_state, -1);
    } else {
        atomic_store_explicit(
                &admission->phase, RS_FABRIC_DEFINITION_ADMISSION_TERMINAL, memory_order_seq_cst);
        result = unlock_state_and_admission(admission, thread_state, 0);
    }
    return restore_cancellation_state(previous_cancel_state, result);
}

int rs_fabric_definition_admission_is_terminal(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return 1;
    return atomic_load_explicit(&admission->phase, memory_order_seq_cst)
            == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
}

size_t rs_fabric_definition_admission_active(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return SIZE_MAX;
    return atomic_load_explicit(&admission->active, memory_order_seq_cst);
}
