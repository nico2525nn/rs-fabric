#ifndef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TEST_HOOKS_H
#define RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TEST_HOOKS_H

#include "../../agent/native/runtime_definition_admission.h"

#include <stddef.h>

void rs_fabric_definition_admission_test_set_after_active_reservation_hook(
        void (*hook)(void *),
        void *context);
void rs_fabric_definition_admission_test_set_after_close_latch_load_hook(
        void (*hook)(void *),
        void *context);

int rs_fabric_definition_admission_test_mutex_trylock_until(
        pthread_mutex_t *mutex,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *));
int rs_fabric_definition_admission_test_bounded_deadline(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *requested,
        struct timespec *bounded,
        int (*read_clock)(clockid_t, struct timespec *));
int rs_fabric_definition_admission_test_wait_until_drained_with_clock(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        int (*read_clock)(clockid_t, struct timespec *));
size_t rs_fabric_definition_admission_test_thread_record_count(void);
int rs_fabric_definition_admission_test_thread_records_are_inactive(void);

#endif
