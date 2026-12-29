/* SPDX-License-Identifier: GPL-3.0-or-later
 * Copyright (C) 2026 kvelzer and contributors */
/* LLVM18.1.8 charconv sources name a newer assertion category than NDKr27c
   libc++ headers. Preserve the domain check using Android's C assertion API;
   do not pull a prebuilt C++ diagnostic/runtime library into the player. */
#include <assert.h>
#ifndef _LIBCPP_ASSERT_ARGUMENT_WITHIN_DOMAIN
#define _LIBCPP_ASSERT_ARGUMENT_WITHIN_DOMAIN(condition, message) assert(condition)
#endif
