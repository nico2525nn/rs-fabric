#ifndef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H
#define RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_H

#include <pthread.h>
#include <stddef.h>
#include <errno.h>
#include <time.h>

typedef struct RsFabricDefinitionAdmission {
    pthread_mutex_t mutex;
    pthread_cond_t drained;
    size_t active;
    int phase;
    clockid_t clock_id;
} RsFabricDefinitionAdmission;

#define RS_FABRIC_DEFINITION_ADMISSION_INITIALIZER \
    { PTHREAD_MUTEX_INITIALIZER, PTHREAD_COND_INITIALIZER, 0, 0, CLOCK_REALTIME }

enum {
    RS_FABRIC_DEFINITION_ADMISSION_OPEN = 0,
    RS_FABRIC_DEFINITION_ADMISSION_DRAINING = 1,
    RS_FABRIC_DEFINITION_ADMISSION_TERMINAL = 2
};

/* Reconfigure the statically initialized condition variable before first use. */
static inline int rs_fabric_definition_admission_initialize(
        RsFabricDefinitionAdmission *admission) {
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
        return -1;
    }
    pthread_condattr_destroy(&attributes);
    admission->clock_id = CLOCK_MONOTONIC;
    return 0;
}

/* Returns 1 for a lease and -1 after closure. */
static inline int rs_fabric_definition_admission_enter(
        RsFabricDefinitionAdmission *admission,
        size_t *thread_depth) {
    pthread_mutex_lock(&admission->mutex);
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN && *thread_depth == 0) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    ++admission->active;
    ++*thread_depth;
    pthread_mutex_unlock(&admission->mutex);
    return 1;
}

/* Returns 0 when balanced and -1 if a caller attempts to over-release. */
static inline int rs_fabric_definition_admission_leave(
        RsFabricDefinitionAdmission *admission,
        size_t *thread_depth) {
    pthread_mutex_lock(&admission->mutex);
    if (admission->active == 0 || *thread_depth == 0) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    --admission->active;
    --*thread_depth;
    if (admission->active == 0) {
        pthread_cond_broadcast(&admission->drained);
    }
    pthread_mutex_unlock(&admission->mutex);
    return 0;
}

/* Close admission before any clock operation or wait can fail. */
static inline int rs_fabric_definition_admission_begin_draining(
        RsFabricDefinitionAdmission *admission,
        size_t *thread_depth) {
    pthread_mutex_lock(&admission->mutex);
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    admission->phase = RS_FABRIC_DEFINITION_ADMISSION_DRAINING;
    pthread_cond_broadcast(&admission->drained);
    if (*thread_depth != 0) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    pthread_mutex_unlock(&admission->mutex);
    return 1;
}

/*
 * Waits after admission is closed. A timeout or pthread error leaves it in
 * DRAINING, so no definition can enter even when the lifecycle transition fails.
 * Returns -2 if the pthread condition wait itself fails and -3 on timeout.
 */
static inline int rs_fabric_definition_admission_wait_until_drained(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline) {
    pthread_mutex_lock(&admission->mutex);
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    while (admission->active != 0) {
        int wait_result = deadline == NULL
                ? pthread_cond_wait(&admission->drained, &admission->mutex)
                : pthread_cond_timedwait(&admission->drained, &admission->mutex, deadline);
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
        size_t *thread_depth,
        int (*read_clock)(clockid_t, struct timespec *)) {
    int begin_result = rs_fabric_definition_admission_begin_draining(admission, thread_depth);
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

/* Deterministic deadline helper for tests; it still closes admission first. */
static inline int rs_fabric_definition_admission_close_and_drain_until(
        RsFabricDefinitionAdmission *admission,
        size_t *thread_depth,
        const struct timespec *deadline) {
    int begin_result = rs_fabric_definition_admission_begin_draining(admission, thread_depth);
    if (begin_result <= 0) {
        return begin_result;
    }
    return rs_fabric_definition_admission_wait_until_drained(admission, deadline);
}

/* Production close is bounded; a clock error leaves admission closed in DRAINING. */
static inline int rs_fabric_definition_admission_close_and_drain(
        RsFabricDefinitionAdmission *admission,
        size_t *thread_depth) {
    return rs_fabric_definition_admission_close_and_drain_with_clock(
            admission, thread_depth, clock_gettime);
}

static inline int rs_fabric_definition_admission_is_closed(RsFabricDefinitionAdmission *admission) {
    pthread_mutex_lock(&admission->mutex);
    int closed = admission->phase != RS_FABRIC_DEFINITION_ADMISSION_OPEN;
    pthread_mutex_unlock(&admission->mutex);
    return closed;
}

static inline int rs_fabric_definition_admission_publish_terminal(
        RsFabricDefinitionAdmission *admission,
        size_t *thread_depth) {
    pthread_mutex_lock(&admission->mutex);
    if (admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL) {
        pthread_mutex_unlock(&admission->mutex);
        return 0;
    }
    if (admission->phase != RS_FABRIC_DEFINITION_ADMISSION_DRAINING
            || admission->active != 0 || *thread_depth != 0) {
        pthread_mutex_unlock(&admission->mutex);
        return -1;
    }
    admission->phase = RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
    pthread_cond_broadcast(&admission->drained);
    pthread_mutex_unlock(&admission->mutex);
    return 0;
}

static inline int rs_fabric_definition_admission_is_terminal(RsFabricDefinitionAdmission *admission) {
    pthread_mutex_lock(&admission->mutex);
    int terminal = admission->phase == RS_FABRIC_DEFINITION_ADMISSION_TERMINAL;
    pthread_mutex_unlock(&admission->mutex);
    return terminal;
}

static inline size_t rs_fabric_definition_admission_active(RsFabricDefinitionAdmission *admission) {
    pthread_mutex_lock(&admission->mutex);
    size_t active = admission->active;
    pthread_mutex_unlock(&admission->mutex);
    return active;
}

#endif
