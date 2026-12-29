// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
/* Private CLOCK_MONOTONIC_RAW retry wrapper for broken vDSO readings. */
#include "mpvtv_clock.h"
#include <errno.h>
#include <stdatomic.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

extern int __real_clock_gettime(clockid_t clock_id, struct timespec *output);
static _Atomic uint32_t retry_count, retry_errors;

__attribute__((visibility("hidden")))
int __wrap_clock_gettime(clockid_t clock_id, struct timespec *output) {
    int result = __real_clock_gettime(clock_id, output);
    if (result != 0 || clock_id != CLOCK_MONOTONIC_RAW || output == NULL
        || (unsigned long)output->tv_nsec < 1000000000UL)
        return result;
    int original_errno = errno;
    atomic_fetch_add_explicit(&retry_count, 1, memory_order_relaxed);
    long retried = syscall(SYS_clock_gettime, clock_id, output);
    if (retried != 0) {
        atomic_fetch_add_explicit(&retry_errors, 1, memory_order_relaxed);
        return (int)retried;
    }
    if ((unsigned long)output->tv_nsec >= 1000000000UL) {
        atomic_fetch_add_explicit(&retry_errors, 1, memory_order_relaxed);
        errno = EIO;
        return -1;
    }
    errno = original_errno;
    return 0;
}

uint32_t mpvtv_clock_retry_count(void) {
    return atomic_load_explicit(&retry_count, memory_order_relaxed);
}
uint32_t mpvtv_clock_retry_errors(void) {
    return atomic_load_explicit(&retry_errors, memory_order_relaxed);
}
