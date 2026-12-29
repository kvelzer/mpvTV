// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
/* Bounded read-only regular-file region stream interface. */
#ifndef MPVTV_REGION_H
#define MPVTV_REGION_H
#include <stdint.h>
typedef struct MpvTvRegion MpvTvRegion;
typedef struct MpvTvRegionStream MpvTvRegionStream;
typedef struct {
    int64_t start, length, configured, active, opens, closes, reads, seeks;
    int64_t bytes_read, min_read_offset, max_read_end, clamped_reads;
} MpvTvRegionStats;
#if defined(__GNUC__)
#pragma GCC visibility push(hidden)
#endif
MpvTvRegion *mpvtv_region_new(void);
/* fd=-1,start=length=0 clears registration; streams already opened keep their own fd. */
int64_t mpvtv_region_set(MpvTvRegion *, int fd, int64_t start, int64_t length);
MpvTvRegionStream *mpvtv_region_open(MpvTvRegion *, int64_t token);
int64_t mpvtv_region_read(MpvTvRegionStream *, char *bytes, uint64_t size);
int64_t mpvtv_region_seek(MpvTvRegionStream *, int64_t offset);
int64_t mpvtv_region_size(MpvTvRegionStream *);
void mpvtv_region_cancel(MpvTvRegionStream *);
void mpvtv_region_close(MpvTvRegionStream *);
void mpvtv_region_stats(MpvTvRegion *, MpvTvRegionStats *);
/* The owner must first terminate the mpv core, which closes all stream cookies. */
void mpvtv_region_free(MpvTvRegion *);
#if defined(__GNUC__)
#pragma GCC visibility pop
#endif
#endif
