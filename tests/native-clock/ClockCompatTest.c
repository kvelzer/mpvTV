// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
/* Contract tests compile the actual private wrapper with controlled libc/kernel results. */
#include <errno.h>
#include <limits.h>
#include <stdarg.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <time.h>
#include "mpvtv_clock.h"

extern int __wrap_clock_gettime(clockid_t, struct timespec *);
static int original_result, original_errno, kernel_result, kernel_errno;
static long original_nsec, kernel_nsec;
static int original_calls, kernel_calls, checks, cases;
static clockid_t original_id, kernel_id;
static struct timespec *original_pointer, *kernel_pointer;

int __real_clock_gettime(clockid_t id, struct timespec *output) {
    original_calls++; original_id=id; original_pointer=output;
    if (output) { output->tv_sec=123;output->tv_nsec=original_nsec; }
    errno=original_errno;return original_result;
}
long probe_syscall(long number, ...) {
    if (number!=SYS_clock_gettime) { errno=ENOSYS;return -1; }
    va_list arguments;va_start(arguments,number);
    kernel_id=va_arg(arguments,clockid_t);kernel_pointer=va_arg(arguments,struct timespec *);
    va_end(arguments);kernel_calls++;
    if(kernel_pointer){kernel_pointer->tv_sec=456;kernel_pointer->tv_nsec=kernel_nsec;}
    errno=kernel_errno;return kernel_result;
}
#define CHECK(condition) do { checks++;if(!(condition)){fprintf(stderr,"case%d line%d failed\n",cases,__LINE__);return 1;} } while(0)
static void setup(long nsec, int result, int error) {
    cases++;original_nsec=nsec;original_result=result;original_errno=error;
    kernel_result=0;kernel_errno=EPERM;kernel_nsec=42;
    original_calls=kernel_calls=0;original_pointer=kernel_pointer=NULL;
}
int main(void) {
    struct timespec output;
    setup(0,0,EAGAIN);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==0);
    CHECK(output.tv_sec==123 && output.tv_nsec==0 && errno==EAGAIN && kernel_calls==0);
    CHECK(original_calls==1 && original_pointer==&output && original_id==CLOCK_MONOTONIC_RAW);
    setup(999999999,0,EDOM);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==0);
    CHECK(output.tv_nsec==999999999 && errno==EDOM && kernel_calls==0);
    setup(-1,0,EINVAL);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC,&output)==0);
    CHECK(output.tv_sec==123 && output.tv_nsec==-1 && errno==EINVAL && kernel_calls==0);
    setup(LONG_MAX,-1,EACCES);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==-1);
    CHECK(errno==EACCES && kernel_calls==0);
    setup(-1,-1,EFAULT);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,NULL)==-1);
    CHECK(original_pointer==NULL && original_calls==1 && errno==EFAULT && kernel_calls==0);
    setup(-1,0,EDOM);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,NULL)==0);
    CHECK(original_pointer==NULL && errno==EDOM && kernel_calls==0);
    setup(-1,0,EAGAIN);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==0);
    CHECK(kernel_calls==1 && kernel_id==CLOCK_MONOTONIC_RAW && kernel_pointer==&output);
    CHECK(output.tv_sec==456 && output.tv_nsec==42 && errno==EAGAIN);
    setup(1000000000,0,EDOM);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==0);
    CHECK(kernel_id==CLOCK_MONOTONIC_RAW && output.tv_sec==456 && errno==EDOM);
    setup(LONG_MAX,0,EINVAL);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==0);
    CHECK(output.tv_nsec==42 && errno==EINVAL && kernel_calls==1);
    setup(-1,0,EAGAIN);kernel_result=-1;kernel_errno=ENOSYS;
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==-1);
    CHECK(errno==ENOSYS && kernel_calls==1);
    setup(-1,0,EDOM);kernel_result=-1;kernel_errno=EINTR;
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==-1);
    CHECK(errno==EINTR);
    setup(1000000000,0,EAGAIN);kernel_nsec=1000000000;
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==-1);
    CHECK(errno==EIO);
    setup(-1,0,EAGAIN);kernel_nsec=-1;
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==-1);
    CHECK(errno==EIO);
    setup(-1,0,EDOM);
    CHECK(__wrap_clock_gettime((clockid_t)-7,&output)==0);
    CHECK(original_id==-7 && errno==EDOM && kernel_calls==0);
    setup(-1,7,EAGAIN);
    CHECK(__wrap_clock_gettime(CLOCK_MONOTONIC_RAW,&output)==7);
    CHECK(errno==EAGAIN && kernel_calls==0);
    CHECK(mpvtv_clock_retry_count()==7 && mpvtv_clock_retry_errors()==4);
    printf("{\"result\":\"pass\",\"cases\":%d,\"checks\":%d}\n",cases,checks);
    return 0;
}
