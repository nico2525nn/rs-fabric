#ifndef RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TEST_HOOKS_H
#define RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_TEST_HOOKS_H

#include "../../agent/native/runtime_definition_admission.h"

#include <stddef.h>

typedef int (*RsFabricDefinitionAdmissionTestWaitOperation)(
        pthread_cond_t *, pthread_mutex_t *, const struct timespec *, void *);

int rs_fabric_definition_admission_test_wait_until_drained_with(
        RsFabricDefinitionAdmission *admission,
        const struct timespec *deadline,
        RsFabricDefinitionAdmissionTestWaitOperation wait_operation,
        void *wait_context);
size_t rs_fabric_definition_admission_test_thread_record_count(void);
int rs_fabric_definition_admission_test_thread_records_are_inactive(void);

#endif
