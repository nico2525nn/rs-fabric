#ifndef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H
#define RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H

#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <errno.h>
#include <time.h>

typedef struct RsFabricDefinitionAdmissionThreadState RsFabricDefinitionAdmissionThreadState;

typedef struct RsFabricDefinitionAdmission {
    pthread_mutex_t mutex;
    pthread_cond_t drained;
    size_t active;
    int phase;
    clockid_t clock_id;
    int initialized;
    RsFabricDefinitionAdmissionThreadState *threads;
} RsFabricDefinitionAdmission;

struct RsFabricDefinitionAdmissionThreadState {
    pthread_t owner;
    const RsFabricDefinitionAdmission *admission;
    size_t depth;
    int bound;
    RsFabricDefinitionAdmissionThreadState *next;
};

#define RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER \
    { PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, 0, 0, CLOCK_REALTIME, 0, NULL }
#define RS_FABRIC_DEFINITION_ADMISSION_THREAD_STATE_INITIALIZER {0}

enum {
    RS_FABRIC_DEFINITION_ADMISSION_OPEN = 0,
    RS_FABRIC_DEFINITION_ADMISSION_DRAINING = 1,
    RS_FABRIC_DEFINITION_ADMISSION_TERMINAL = 2
};

// Use one stable, zero-initialized state per thread and admission object. Do not
// copy or move it while active. Registration by address, owner, and admission
// identity prevents a copied or borrowed state from extending another lease.
static inline int rs_fabric_definition_admission_has_thread_locked(
        const RsFabricDefinitionAdmission *admission,
        const RsFabricDefinitionAdmissionThreadState *thread_state) {
    for (const RsFabricDefinitionAdmissionThreadState *entry = admission->threads;
            entry != NULL;
            entry = entry->next) {
        if (entry == thread_state) return 1;
    }
    return 0;
}

static inline int rs_fabric_definition_admission_thread_owns(
        const RsFabricDefinitionAdmission *admission,
        const RsFabricDefinitionAdmissionThreadState *thread_state) {
    return thread_state->depth != 0 && thread_state->bound
            && thread_state->admission == admission
            && pthread_equal(thread_state->owner, pthread_self())
            && rs_fabric_definition_admission_has_thread_locked(admission, thread_state);
}

/* Reconfigure the statically initialized condition variable before first use. */
static inline int rs_fabric_definition_admission_initialize(
        RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || admission->initialized
            || admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN || admission->active != 0
            || admission->threads != NULL) {
        return -1;
    }
    // Call once before publishing the admission object to worker threads.
    pthread_condattr_t attributes;
    if (pthread_condattr_init(&attributes) != 0) {
        return -1;
    }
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
        // The statically initialized condition variable has already been
        // destroyed. Keep the still-valid mutex in a terminal, unusable state.
        admission->phase = RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
        return -1;
    }
    pthread_condattr_destroy(&attributes);
    admission->clock_id = CLOCK_MONOTONIC;
    admission->initialized = 1;
    return 0;
}

/* Returns 1 for a lease and -1 after closure. */
static inline int rs_fabric_definition_admission_enter(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return -1;
    if (thread_state->depth == 0 && (thread_state->bound || thread_state->next != NULL)) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    if (thread_state->depth != 0 && !rs_fabric_definition_admission_thread_owns(admission, thread_state)) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN && thread_state->depth == 0) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    if (admission->active == SIZE_MAX || thread_state->depth == SIZE_MAX) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    if (thread_state->depth == 0) {
        thread_state->owner = pthread_self();
        thread_state->admission = admission;
        thread_state->bound = 1;
        thread_state->next = admission->threads;
        admission->threads = thread_state;
    }
    ++admission->active;
    ++thread_state->depth;
    pthread_mutex_unlock(&admission->mutex);
    return 1;
}

/* Returns 0 when balanced and -1 if a caller attempts to over-release. */
static inline int rs_fabric_definition_admission_leave(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return -1;
    if (admission->active == 0 || !rs_fabric_definition_admission_thread_owns(admission, thread_state)) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    --admission->active;
    --thread_state->depth;
    if (thread_state->depth == 0) {
        RsFabricDefinitionAdmissionThreadState **link = &admission->threads;
        while (*link != NULL && *link != thread_state) link = &(*link)->next;
        if (*link == NULL) {
            // The active count and owner registry must agree. A mismatch fails
            // closed even though the current lease count has already changed.
            ++admission->active;
            ++thread_state->depth;
            pthread_mutex_unlock(&admission->mutex);
            return -1;
        }
        *link = thread_state->next;
        thread_state->admission = NULL;
        thread_state->bound = 0;
        thread_state->next = NULL;
    }
    int broadcast_result = admission->active == 0
            ? pthread_cond_broadcast(&admission->drained)
            : 0;
    pthread_mutex_unlock(&admission->mutex);
    return broadcast_result == 0 ? 0 : -1;
}

/* Close admission before any clock operation or wait can fail. */
static inline int rs_fabric_definition_admission_begin_draining(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return -1;
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    admission->phase = RS_FABRIC_DEFINITION_ADMISSION_DRAINING;
    int broadcast_result = pthread_cond_broadcast(&admission->drained);
    if (thread_state->depth != 0
            && !rs_fabric_definition_admission_thread_owns(admission, thread_state)) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    if (thread_state->depth != 0) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    pthread_mutex_unlock(&admission->mutex);
    return broadcast_result == 0 ? 1 : -1;
}

/*
 * Waits after admission is closed. A timeout or pthread error leaves it in
 * DRAINING, so no definition can enter even when the lifecycle transition fails.
 * Returns -2 if the pthread condition wait itself fails and -3 on timeout.
 */
static inline int rs_fabric_definition_admission_wait_until_drained(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline) {
    if (admission == NULL || deadline == NULL || !admission->initialized) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return -2;
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    while (admission->active != 0) {
        int wait_result = pthread_cond_timedwait(&admission->drained, &admission->mutex, deadline);
        if (wait_result == ETIMEDOUT) {
            pthread_mutex_unlock(&admission->mutex);
            return -3;
        }
        if (wait_result != 0) {
            pthread_mutex_unlock(&admission->mutex);
            return -2;
        }
    }
    pthread_mutex_unlock(&admission->mutex);
    return 0;
}

/* Atomically closes admission, then performs a bounded drain using the supplied clock. */
static inline int rs_fabric_definition_admission_close_and_drain_with_clock(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state,
        int (*read_clock)(clockid_t, struct timespec *)) {
    int begin_result = rs_fabric_definition_admission_begin_draining(admission, thread_state);
    if (begin_result <= 0) {
        return begin_result;
    }
    struct timespec deadline;
    if (read_clock == NULL || read_clock(admission->clock_id, &deadline) != 0) {
        return -2;
    }
    deadline.tv_sec += 30;
    return rs_fabric_definition_admission_wait_until_drained(admission, &deadline);
}

/* Production close is bounded; a clock error leaves admission closed in DRAINING. */
static inline int rs_fabric_definition_admission_close_and_drain(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    return rs_fabric_definition_admission_close_and_drain_with_clock(
            admission, thread_state, clock_gettime);
}

static inline int rs_fabric_definition_admission_is_closed(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return 1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return 1;
    int closed = admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN;
    pthread_mutex_unlock(&admission->mutex);
    return closed;
}

static inline int rs_fabric_definition_admission_publish_terminal(
        RsFabricDefinitionAdmission *admission,
        RsFabricDefinitionAdmissionThreadState *thread_state) {
    if (admission == NULL || thread_state == NULL || !admission->initialized) return -1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return -1;
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING
            || admission->active != 0 || admission->threads != NULL
            || thread_state->depth != 0 || thread_state->bound || thread_state->next != NULL) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    admission->phase = RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
    pthread_cond_broadcast(&admission->drained);
    pthread_mutex_unlock(&admission->mutex);
    return 0;
}

static inline int rs_fabric_definition_admission_is_terminal(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return 1;
    if (pthread_mutex_lock(&admission->mutex) != 0) return 1;
    int terminal = admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
    pthread_mutex_unlock(&admission->mutex);
    return terminal;
}

static inline size_t rs_fabric_definition_admission_active(RsFabricDefinitionAdmission *admission) {
    if (admission == NULL || !admission->initialized) return SIZE_MAX;
    if (pthread_mutex_lock(&admission->mutex) != 0) return SIZE_MAX;
    size_t active = admission->active;
    pthread_mutex_unlock(&admission->mutex);
    return active;
}

#endif
