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
    return state->depth == 0 && !state->bound && state->admission == NULL;
}

static int unlock_state(RsFabricDefinitionAdmissionThreadState *state, int result) {
    return pthread_mutex_unlock(&state->mutex) == 0 ? result : -1;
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
            && state->admission == admission && pthread_equal(state->owner, pthread_self());
}

static int current_thread_has_active_record(
        const RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadRecord *records) {
    RsFabricDefinitionAdmissionThreadRecord *record = find_admission_record(records, admission);
    return record != NULL && record->depth != 0;
}

int rs_fabric_definition_admission_thread_state_initialize(
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (thread_state == NULL || pthread_mutex_init(&thread_state->mutex, NULL) != 0) return -1;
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
            || admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN || admission->active != 0) {
        return -1;
    }
    RsFabricDefinitionAdmissionThreadRecord *ignored_records;
    if (get_thread_records(&ignored_records) != 0) return -1;

    pthread_condattr_t attributes;
    if (pthread_condattr_init(&attributes) != 0) return -1;
    if (pthread_condattr_setclock(&attributes, CLOCK_MONOTONIC) != 0) {
        pthread_condattr_destroy(&attributes);
        return -1;
    }
    if (pthread_cond_destroy(&admission->drained) != 0) {
        pthread_condattr_destroy(&attributes);
        return -1;
    }
    if (pthread_cond_init(&admission->drained, &attributes) != 0) {
        pthread_condattr_destroy(&attributes);
        admission->phase = RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
        return -1;
    }
    pthread_condattr_destroy(&attributes);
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
    if (pthread_mutex_lock(&thread_state->mutex) != 0) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return unlock_state(thread_state, -1);
    RsFabricDefinitionAdmissionThreadRecord *record = find_admission_record(records, admission);
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        return unlock_state_and_admission(admission, thread_state, -1);
    }

    if (record == NULL) {
        if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN || !state_is_clean(thread_state)) {
            return unlock_state_and_admission(admission, thread_state, -1);
        }
        RsFabricDefinitionAdmissionThreadRecord *same_state = find_state_record(records, thread_state);
        if (same_state != NULL && same_state->depth != 0) {
            return unlock_state_and_admission(admission, thread_state, -1);
        }
        record = find_inactive_record(records);
        if (record == NULL) {
            RsFabricDefinitionAdmissionThreadRecord *candidate =
                    (RsFabricDefinitionAdmissionThreadRecord *) calloc(1, sizeof(*candidate));
            if (candidate == NULL) {
                return unlock_state_and_admission(admission, thread_state, -1);
            }
            candidate->next = records;
            /* The pthread-key destructor owns candidate after successful registration. */
            if (pthread_setspecific(g_thread_records_key, candidate) != 0) {
                pthread_mutex_unlock(&admission->mutex);
                pthread_mutex_unlock(&thread_state->mutex);
                free(candidate);
                return -1;
            }
            records = candidate;
            record = candidate;
        }
    } else if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN
            && admission->phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING) {
        return unlock_state_and_admission(admission, thread_state, -1);
    }

    if (record->depth != 0 && !record_owns_state(record, admission, thread_state)) {
        return unlock_state_and_admission(admission, thread_state, -1);
    }
    if (record->depth == SIZE_MAX || admission->active == SIZE_MAX
            || thread_state->depth == SIZE_MAX) {
        return unlock_state_and_admission(admission, thread_state, -1);
    }
    if (record->depth == 0) {
        thread_state->owner = pthread_self();
        thread_state->admission = admission;
        thread_state->bound = 1;
        record->admission = admission;
        record->state = thread_state;
    }
    ++record->depth;
    ++thread_state->depth;
    ++admission->active;
    return unlock_state_and_admission(admission, thread_state, 1);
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
    if (pthread_mutex_lock(&thread_state->mutex) != 0) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return unlock_state(thread_state, -1);
    RsFabricDefinitionAdmissionThreadRecord *record = find_admission_record(records, admission);
    if (admission->active == 0 || !record_owns_state(record, admission, thread_state)) {
        return unlock_state_and_admission(admission, thread_state, -1);
    }
    --record->depth;
    --thread_state->depth;
    --admission->active;
    if (record->depth == 0) {
        thread_state->admission = NULL;
        thread_state->bound = 0;
        record->admission = NULL;
        record->state = NULL;
    }
    int broadcast_result = admission->active == 0
            ? pthread_cond_broadcast(&admission->drained)
            : 0;
    return unlock_state_and_admission(admission, thread_state, broadcast_result == 0 ? 0 : -1);
}

int rs_fabric_definition_admission_begin_draining(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    RsFabricDefinitionAdmissionThreadRecord *records;
    if (get_thread_records(&records) != 0) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return -1;
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    admission->phase = RS_FABRIC_DEFINITION_ADMISSION_DRAINING;
    int broadcast_result = pthread_cond_broadcast(&admission->drained);
    if (current_thread_has_active_record(admission, records)) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    pthread_mutex_unlock(&admission->mutex);
    return broadcast_result == 0 ? 1 : -1;
}

typedef int (*RsFabricDefinitionAdmissionWaitOperation)(
        pthread_cond_t *, pthread_mutex_t *, const struct timespec *, void *);

static int pthread_timed_wait(
        pthread_cond_t *condition,
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        void *unused) {
    (void) unused;
    return pthread_cond_timedwait(condition, mutex, deadline);
}

static void unlock_admission_mutex_cleanup(void *opaque) {
    pthread_mutex_t *mutex = (pthread_mutex_t *) opaque;
    pthread_mutex_unlock(mutex);
}

static int timespec_compare(const struct timespec *left, const struct timespec *right) {
    if (left->tv_sec < right->tv_sec) return -1;
    if (left->tv_sec > right->tv_sec) return 1;
    if (left->tv_nsec < right->tv_nsec) return -1;
    if (left->tv_nsec > right->tv_nsec) return 1;
    return 0;
}

/* Called with admission->mutex held; the caller owns unlocking on every exit. */
static int wait_until_drained_locked(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        RsFabricDefinitionAdmissionWaitOperation wait_operation,
        void *wait_context) {
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        return 0;
    }
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING) {
        return -1;
    }
    if (admission->active == 0) {
        return 0;
    }

    struct timespec now;
    if (clock_gettime(admission->clock_id, &now) != 0) {
        return -2;
    }
    struct timespec maximum_deadline = now;
    maximum_deadline.tv_sec += RS_FABRIC_DEFINITION_ADMISSION_MAX_WAIT_SECONDS;
    const struct timespec *bounded_deadline = deadline;
    if (timespec_compare(deadline, &maximum_deadline) > 0) {
        bounded_deadline = &maximum_deadline;
    }

    while (admission->active != 0) {
        int wait_result = wait_operation(&admission->drained, &admission->mutex,
                bounded_deadline, wait_context);
        if (wait_result == ETIMEDOUT) {
            // The wait returns with mutex reacquired; a final leave may have
            // satisfied the predicate while this thread was reacquiring it.
            if (admission->active == 0) {
                return 0;
            }
            return -3;
        }
        if (wait_result != 0) {
            return -2;
        }
    }
    return 0;
}

static int wait_until_drained_with(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        RsFabricDefinitionAdmissionWaitOperation wait_operation,
        void *wait_context) {
    if (admission == NULL || deadline == NULL || wait_operation == NULL || !admission->initialized
            || deadline->tv_nsec < 0 || deadline->tv_nsec >= 1000000000L) {
        return -1;
    }
    if (pthread_mutex_lock(&admission->mutex) != 0) return -2;

    int result;
    /* POSIX reacquires the mutex before cancellation exits cond_timedwait. */
    pthread_cleanup_push(unlock_admission_mutex_cleanup, &admission->mutex);
    result = wait_until_drained_locked(admission, deadline, wait_operation, wait_context);
    pthread_cleanup_pop(1);
    return result;
}

int rs_fabric_definition_admission_wait_until_drained(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline) {
    return wait_until_drained_with(admission, deadline, pthread_timed_wait, NULL);
}

#ifdef RS_FABRIC_DEFINITION_ADMISSION_TESTING
int rs_fabric_definition_admission_test_wait_until_drained_with(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        RsFabricDefinitionAdmissionWaitOperation wait_operation,
        void *wait_context) {
    return wait_until_drained_with(admission, deadline, wait_operation, wait_context);
}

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
    int begin_result = rs_fabric_definition_admission_begin_draining(admission, thread_state);
    if (begin_result <= 0) return begin_result;
    struct timespec deadline;
    if (read_clock == NULL || read_clock(admission->clock_id, &deadline) != 0) return -2;
    deadline.tv_sec += RS_FABRIC_DEFINITION_ADMISSION_MAX_WAIT_SECONDS;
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
    if (pthread_mutex_lock(&admission->mutex) != 0) return 1;
    int closed = admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN;
    pthread_mutex_unlock(&admission->mutex);
    return closed;
}

int rs_fabric_definition_admission_try_is_closed(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized
            || pthread_mutex_trylock(&admission->mutex) != 0) {
        return -1;
    }
    int closed = admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN;
    return pthread_mutex_unlock(&admission->mutex) == 0 ? closed : -1;
}

int rs_fabric_definition_admission_publish_terminal(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    if (pthread_mutex_lock(&thread_state->mutex) != 0) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return unlock_state(thread_state, -1);
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        return unlock_state_and_admission(admission, thread_state, 0);
    }
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING
            || admission->active != 0 || thread_state->depth != 0 || thread_state->bound
            || thread_state->admission != NULL) {
        return unlock_state_and_admission(admission, thread_state, -1);
    }
    admission->phase = RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
    pthread_cond_broadcast(&admission->drained);
    return unlock_state_and_admission(admission, thread_state, 0);
}

int rs_fabric_definition_admission_is_terminal(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return 1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return 1;
    int terminal = admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
    pthread_mutex_unlock(&admission->mutex);
    return terminal;
}

size_t rs_fabric_definition_admission_active(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return SIZE_MAX;
    if (pthread_mutex_lock(&admission->mutex) != 0) return SIZE_MAX;
    size_t active = admission->active;
    pthread_mutex_unlock(&admission->mutex);
    return active;
}
