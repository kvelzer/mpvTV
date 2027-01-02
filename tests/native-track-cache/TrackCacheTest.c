// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
// Deterministic host C regression tests for demux/demux.c passive track-cache
// helpers extracted directly from scripts/native/embed-sub-overlay.py.

#include <assert.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MP_NOPTS_VALUE (-0x1p63)
#define SEEK_HR 32
#define MPMAX(a, b) ((a) > (b) ? (a) : (b))
#define MPMIN(a, b) ((a) < (b) ? (a) : (b))
#define MP_PTS_MIN(a, b) ((a) == MP_NOPTS_VALUE ? (b) : ((b) == MP_NOPTS_VALUE ? (a) : MPMIN((a), (b))))
#define MP_VERBOSE(in, ...) ((void)(in))

enum stream_type {
    STREAM_VIDEO = 0,
    STREAM_AUDIO = 1,
    STREAM_SUB = 2,
};

struct demuxer_desc {
    const char *name;
    void (*seek)(void *demuxer, double pts, int flags);
};

static void stub_seek(void *demuxer, double pts, int flags) {
    (void)demuxer; (void)pts; (void)flags;
}

static const struct demuxer_desc demuxer_desc_matroska = { .name = "mkv", .seek = stub_seek };
static const struct demuxer_desc demuxer_desc_unseekable = { .name = "raw", .seek = NULL };

struct demuxer {
    const struct demuxer_desc *desc;
    bool seekable;
    bool partially_seekable;
};

struct sh_stream {
    int index;
    int demuxer_id;
    enum stream_type type;
    double seek_preroll;
    struct demux_stream *ds;
};

struct demux_packet {
    struct demux_packet *next;
    uint8_t *buffer;
    size_t len;
    double pts;
    double dts;
    double duration;
    int64_t pos;
    uint64_t cum_pos;
    bool keyframe;
    bool track_restart;
};

struct index_entry {
    double pts;
    struct demux_packet *pkt;
};

struct demux_cached_range;
struct demux_internal;

struct demux_queue {
    struct demux_stream *ds;
    struct demux_cached_range *range;
    struct demux_packet *head;
    struct demux_packet *tail;
    uint64_t tail_cum_pos;
    bool sub_pruned;
    bool track_gap;
    bool track_capped;
    bool track_resuming;
    double sub_lost_end;
    double capped_ts;
    double max_sub_reorder;
    bool correct_dts;
    bool correct_pos;
    int64_t last_pos;
    double last_dts;
    double last_ts;
    struct demux_packet *keyframe_latest;
    struct demux_packet *keyframe_first;
    double seek_start, seek_end, last_pruned;
    bool is_bof, is_eof;
    struct index_entry *index;
    size_t index_size, index0, num_index;
};

#define QUEUE_INDEX_SIZE_MASK(queue) ((queue)->index_size - 1)
#define QUEUE_INDEX_ENTRY(queue, idx) \
    ((queue)->index[((queue)->index0 + (idx)) & QUEUE_INDEX_SIZE_MASK(queue)])

struct demux_cached_range {
    struct demux_queue **streams;
    int num_streams;
    double seek_start, seek_end;
    bool is_bof, is_eof;
};

struct demux_stream {
    struct demux_internal *in;
    struct sh_stream *sh;
    enum stream_type type;
    int index;
    enum { KEEP_NONE, KEEP_TEXT, KEEP_PGS, KEEP_DVB, KEEP_DVD,
           KEEP_STATEFUL, KEEP_AUDIO } retention;
    bool selected;
    bool eager;
    bool eof;
    bool refreshing;
    struct demux_queue *queue;
    struct demux_packet *reader_head;
    double base_ts;
    int64_t last_ret_pos;
    double last_ret_dts;
};

struct demux_internal {
    struct demuxer *d_thread;
    struct sh_stream **streams;
    int num_streams;
    struct demux_cached_range **ranges;
    int num_ranges;
    struct demux_cached_range *current_range;
    struct demux_stream *passive[64];
    int retained_tracks;
    int text_tracks;
    int audio_tracks;
    int bitmap_tracks;
    bool seekable_cache;
    bool back_demuxing;
    bool seeking;
    int seek_flags;
    double seek_pts;
    double seeking_in_progress;
    bool after_seek_to_start;
    bool eof;
    double demux_ts;
    uint64_t max_bytes_bw;
    uint64_t total_bytes;
    int wakeup;
    int wakeup_signals;
    int refresh_seek_calls;
};

static void mp_cond_signal(int *cond) {
    (*cond)++;
}

static void talloc_free(void *p) {
    free(p);
}

static bool mpvtv_mkv_sub_gap(struct demuxer *d, int track, double now) {
    (void)d; (void)track; (void)now;
    return false;
}

static void update_seek_ranges(struct demux_cached_range *range) {
    range->seek_start = range->seek_end = MP_NOPTS_VALUE;
    range->is_bof = true;
    range->is_eof = true;
    for (int n = 0; n < range->num_streams; n++) {
        struct demux_queue *q = range->streams[n];
        if (q->ds->selected && q->ds->eager) {
            range->is_bof &= q->is_bof;
            range->is_eof &= q->is_eof;
            if (q->seek_start != MP_NOPTS_VALUE)
                range->seek_start = range->seek_start == MP_NOPTS_VALUE
                    ? q->seek_start : MPMAX(range->seek_start, q->seek_start);
            if (q->seek_end != MP_NOPTS_VALUE)
                range->seek_end = range->seek_end == MP_NOPTS_VALUE
                    ? q->seek_end : MPMIN(range->seek_end, q->seek_end);
        }
    }
}

static void ds_clear_reader_queue_state(struct demux_stream *ds) {
    ds->reader_head = NULL;
    ds->base_ts = MP_NOPTS_VALUE;
    ds->refreshing = false;
    ds->eof = false;
}

static void mark_stream_eof(struct demux_stream *ds) {
    ds->eof = true;
}

static void clear_queue(struct demux_queue *q) {
    if (q->head)
        q->ds->in->total_bytes -= q->tail_cum_pos - q->head->cum_pos;
    if (q->index) {
        q->ds->in->total_bytes -= q->index_size * sizeof(*q->index);
        free(q->index);
        q->index = NULL;
        q->index_size = q->index0 = q->num_index = 0;
    }
    struct demux_packet *dp = q->head;
    while (dp) {
        struct demux_packet *dn = dp->next;
        assert(q->ds->reader_head != dp);
        free(dp);
        dp = dn;
    }
    q->head = q->tail = NULL;
    q->tail_cum_pos = 0;
    q->sub_pruned = false;
    q->track_gap = false;
    q->track_capped = false;
    q->track_resuming = false;
    q->sub_lost_end = MP_NOPTS_VALUE;
    q->capped_ts = MP_NOPTS_VALUE;
    q->max_sub_reorder = 0;
    q->keyframe_first = q->keyframe_latest = NULL;
    q->seek_start = q->seek_end = q->last_pruned = MP_NOPTS_VALUE;
    q->correct_dts = q->correct_pos = true;
    q->last_pos = -1;
    q->last_ts = q->last_dts = MP_NOPTS_VALUE;
    q->is_eof = q->is_bof = false;
}

static void remove_head_packet(struct demux_queue *q) {
    struct demux_packet *dp = q->head;
    assert(dp && q->ds->reader_head != dp);
    if (q->keyframe_first == dp) q->keyframe_first = NULL;
    if (q->keyframe_latest == dp) q->keyframe_latest = NULL;
    q->is_bof = false;
    uint64_t end_pos = dp->next ? dp->next->cum_pos : q->tail_cum_pos;
    q->ds->in->total_bytes -= end_pos - dp->cum_pos;
    if (q->num_index && q->index[q->index0].pkt == dp) {
        q->index0 = (q->index0 + 1) & QUEUE_INDEX_SIZE_MASK(q);
        q->num_index -= 1;
    }
    if (q->ds->retention == KEEP_TEXT) {
        double end = dp->pts != MP_NOPTS_VALUE && dp->duration > 0
                   ? dp->pts + dp->duration : INFINITY;
        q->sub_lost_end = MPMAX(q->sub_lost_end, end);
    } else if (q->ds->retention && q->ds->type == STREAM_SUB) {
        q->sub_pruned = true;
    }
    q->head = dp->next;
    if (!q->head) q->tail = NULL;
    free(dp);
}

static struct demux_packet *compute_keyframe_times(struct demux_packet *pkt,
                                                   double *min_pts, double *max_pts) {
    if (!pkt) {
        if (min_pts) *min_pts = MP_NOPTS_VALUE;
        if (max_pts) *max_pts = MP_NOPTS_VALUE;
        return NULL;
    }
    if (min_pts) *min_pts = pkt->pts;
    if (max_pts) *max_pts = pkt->pts;
    return pkt->next;
}

static struct demux_packet *find_seek_target(struct demux_queue *q, double pts, int flags) {
    (void)flags;
    struct demux_packet *target = NULL;
    for (struct demux_packet *dp = q->head; dp; dp = dp->next) {
        if (!dp->keyframe || dp->pts == MP_NOPTS_VALUE)
            continue;
        if (target && dp->pts > pts)
            break;
        target = dp;
    }
    return target;
}

// Mirrors upstream demux.c initiate_refresh_seek() verbatim for normal_seek and refusal paths.
static void initiate_refresh_seek(struct demux_internal *in,
                                  struct demux_stream *stream,
                                  double start_ts)
{
    in->refresh_seek_calls++;
    struct demuxer *demux = in->d_thread;
    bool seekable = demux->desc->seek && demux->seekable &&
                    !demux->partially_seekable;
    bool normal_seek = true;
    bool refresh_possible = true;
    for (int n = 0; n < in->num_streams; n++) {
        struct demux_stream *ds = in->streams[n]->ds;
        if (!ds->selected)
            continue;
        if (ds->type == STREAM_VIDEO || ds->type == STREAM_AUDIO)
            start_ts = MP_PTS_MIN(start_ts, ds->base_ts);
        normal_seek &= stream == ds;
        refresh_possible &= ds->queue->correct_dts || ds->queue->correct_pos;
    }
    if (start_ts == MP_NOPTS_VALUE || !seekable)
        return;
    if (!normal_seek) {
        if (!refresh_possible)
            return;
        for (int n = 0; n < in->num_streams; n++) {
            struct demux_stream *ds = in->streams[n]->ds;
            bool correct_pos = ds->queue->correct_pos;
            bool correct_dts = ds->queue->correct_dts;
            ds_clear_reader_queue_state(ds);
            clear_queue(ds->queue);
            if (ds->selected && (ds->last_ret_pos != -1 || ds->last_ret_dts != MP_NOPTS_VALUE)) {
                ds->refreshing = true;
                ds->queue->correct_dts = correct_dts;
                ds->queue->correct_pos = correct_pos;
                ds->queue->last_pos = ds->last_ret_pos;
                ds->queue->last_dts = ds->last_ret_dts;
            }
            update_seek_ranges(in->current_range);
        }
        start_ts -= 1.0;
    }
    in->seeking = true;
    in->seek_flags = SEEK_HR;
    in->seek_pts = start_ts;
}

// Include the exact production helpers extracted from scripts/native/embed-sub-overlay.py.
#include "track_cache_helpers.inc"

// --- Test fixture helpers ---
static int g_checks = 0;
#define CHECK(cond) do { \
    g_checks++; \
    if (!(cond)) { \
        fprintf(stderr, "FAIL at %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)

typedef struct {
    struct demuxer demux;
    struct demux_internal in;
    struct sh_stream *shs[8];
    struct demux_stream *dss[8];
    struct demux_cached_range *ranges[4];
} TestEnv;

static void env_init(TestEnv *e, int n_streams, int n_ranges, uint64_t bw_bytes) {
    memset(e, 0, sizeof(*e));
    e->demux.desc = &demuxer_desc_matroska;
    e->demux.seekable = true;
    e->in.d_thread = &e->demux;
    e->in.streams = e->shs;
    e->in.num_streams = n_streams;
    e->in.ranges = e->ranges;
    e->in.num_ranges = n_ranges;
    e->in.seekable_cache = true;
    e->in.max_bytes_bw = bw_bytes;
    e->in.seeking_in_progress = MP_NOPTS_VALUE;
    e->in.demux_ts = MP_NOPTS_VALUE;

    for (int s = 0; s < n_streams; s++) {
        e->shs[s] = calloc(1, sizeof(struct sh_stream));
        e->dss[s] = calloc(1, sizeof(struct demux_stream));
        e->shs[s]->index = s;
        e->shs[s]->demuxer_id = s + 1;
        e->shs[s]->ds = e->dss[s];
        e->dss[s]->in = &e->in;
        e->dss[s]->sh = e->shs[s];
        e->dss[s]->index = s;
        e->dss[s]->base_ts = MP_NOPTS_VALUE;
        e->dss[s]->last_ret_pos = -1;
        e->dss[s]->last_ret_dts = MP_NOPTS_VALUE;
    }
    for (int r = 0; r < n_ranges; r++) {
        e->ranges[r] = calloc(1, sizeof(struct demux_cached_range));
        e->ranges[r]->num_streams = n_streams;
        e->ranges[r]->streams = calloc(n_streams, sizeof(struct demux_queue *));
        e->ranges[r]->seek_start = MP_NOPTS_VALUE;
        e->ranges[r]->seek_end = MP_NOPTS_VALUE;
        for (int s = 0; s < n_streams; s++) {
            struct demux_queue *q = calloc(1, sizeof(struct demux_queue));
            q->ds = e->dss[s];
            q->range = e->ranges[r];
            clear_queue(q);
            e->ranges[r]->streams[s] = q;
        }
    }
    e->in.current_range = e->ranges[n_ranges - 1];
    for (int s = 0; s < n_streams; s++)
        e->dss[s]->queue = e->in.current_range->streams[s];
}

static void env_register_passive(TestEnv *e, int idx, enum stream_type type, int retention) {
    e->shs[idx]->type = type;
    e->dss[idx]->type = type;
    e->dss[idx]->retention = retention;
    e->in.passive[e->in.retained_tracks++] = e->dss[idx];
    if (retention == KEEP_AUDIO) e->in.audio_tracks++;
    else if (retention == KEEP_TEXT) e->in.text_tracks++;
    else if (retention != KEEP_NONE) e->in.bitmap_tracks++;
}

static struct demux_packet *append_pkt(struct demux_queue *q, double pts, double dur,
                                       int64_t pos, size_t bytes, bool kf, bool restart) {
    struct demux_packet *dp = calloc(1, sizeof(*dp));
    dp->pts = pts;
    dp->dts = pts;
    dp->duration = dur;
    dp->pos = pos;
    dp->keyframe = kf;
    dp->track_restart = restart;
    dp->cum_pos = q->tail_cum_pos;
    q->tail_cum_pos += bytes;
    q->ds->in->total_bytes += bytes;
    if (q->tail) q->tail->next = dp;
    else q->head = dp;
    q->tail = dp;
    if (kf) {
        if (!q->keyframe_first) q->keyframe_first = dp;
        q->keyframe_latest = dp;
        if (q->seek_start == MP_NOPTS_VALUE && pts != MP_NOPTS_VALUE)
            q->seek_start = pts;
        if (pts != MP_NOPTS_VALUE)
            q->seek_end = q->seek_end == MP_NOPTS_VALUE ? pts : MPMAX(q->seek_end, pts);
        if (!q->index) {
            q->index_size = 128;
            q->index = calloc(q->index_size, sizeof(*q->index));
            q->ds->in->total_bytes += q->index_size * sizeof(*q->index);
        }
        if (q->num_index < q->index_size) {
            QUEUE_INDEX_ENTRY(q, q->num_index) = (struct index_entry){ .pts = pts, .pkt = dp };
            q->num_index++;
        }
    }
    if (pts != MP_NOPTS_VALUE)
        q->last_ts = q->last_ts == MP_NOPTS_VALUE ? pts : MPMAX(q->last_ts, pts);
    q->last_pos = pos;
    q->last_dts = pts;
    return dp;
}

static void assert_queue_consistent(TestEnv *e) {
    uint64_t sum = 0;
    for (int r = 0; r < e->in.num_ranges; r++) {
        for (int s = 0; s < e->in.num_streams; s++) {
            struct demux_queue *q = e->ranges[r]->streams[s];
            uint64_t qsum = 0;
            size_t idx = 0;
            bool kf1 = false, kfl = false;
            for (struct demux_packet *dp = q->head; dp; dp = dp->next) {
                uint64_t end_c = dp->next ? dp->next->cum_pos : q->tail_cum_pos;
                CHECK(end_c > dp->cum_pos);
                qsum += end_c - dp->cum_pos;
                if (!dp->next) CHECK(q->tail == dp);
                if (dp == q->keyframe_first) kf1 = true;
                if (dp == q->keyframe_latest) kfl = true;
                if (idx < q->num_index && QUEUE_INDEX_ENTRY(q, idx).pkt == dp)
                    idx++;
            }
            if (!q->head) CHECK(!q->tail);
            CHECK(idx == q->num_index);
            if (q->keyframe_first) CHECK(kf1);
            if (q->keyframe_latest) CHECK(kfl && q->keyframe_latest->keyframe);
            sum += qsum + q->index_size * sizeof(*q->index);
        }
    }
    CHECK(e->in.total_bytes == sum);
}

static void env_free(TestEnv *e) {
    for (int r = 0; r < e->in.num_ranges; r++) {
        for (int s = 0; s < e->in.num_streams; s++) {
            e->dss[s]->reader_head = NULL;
            clear_queue(e->ranges[r]->streams[s]);
            free(e->ranges[r]->streams[s]);
        }
        free(e->ranges[r]->streams);
        free(e->ranges[r]);
    }
    for (int s = 0; s < e->in.num_streams; s++) {
        free(e->shs[s]);
        free(e->dss[s]);
    }
}

// 1. Normal multi-stream capped continuation
static void test_capped_continuation_normal_multistream(void) {
    TestEnv e;
    env_init(&e, 2, 1, 10 * 1024 * 1024);
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = true; e.dss[0]->eager = true; e.dss[0]->base_ts = 80.5;
    e.dss[0]->last_ret_pos = 1000;
    env_register_passive(&e, 1, STREAM_AUDIO, KEEP_AUDIO);
    e.dss[1]->selected = true; e.dss[1]->eager = true; e.dss[1]->base_ts = 80.5;
    e.dss[1]->last_ret_pos = 1020;
    struct demux_packet *p = append_pkt(e.dss[1]->queue, 80.5, 0.02, 1020, 1024, true, false);
    e.dss[1]->reader_head = p;
    e.dss[1]->queue->track_capped = true;
    e.dss[1]->queue->capped_ts = 85.0;

    CHECK(continue_capped_tracks(&e.in) == true);
    CHECK(e.in.seeking == true);
    CHECK(e.in.seek_flags == SEEK_HR);
    CHECK(fabs(e.in.seek_pts - 79.5) < 1e-6);
    CHECK(e.dss[1]->queue->track_capped == false);
    CHECK(e.dss[1]->refreshing == true);
    CHECK(e.dss[0]->refreshing == true);
    // Simulate seek completion: must not loop again.
    e.in.seeking = false;
    e.dss[1]->refreshing = false;
    CHECK(continue_capped_tracks(&e.in) == false);
    assert_queue_consistent(&e);
    env_free(&e);
}

// 2. Single-stream normal_seek path (e.g. video disabled, only capped audio selected)
static void test_capped_continuation_single_stream_normal_seek(void) {
    TestEnv e;
    env_init(&e, 2, 1, 10 * 1024 * 1024);
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = false; e.dss[0]->eager = false; // video disabled
    env_register_passive(&e, 1, STREAM_AUDIO, KEEP_AUDIO);
    e.dss[1]->selected = true; e.dss[1]->eager = true; e.dss[1]->base_ts = 80.5;
    struct demux_packet *p = append_pkt(e.dss[1]->queue, 80.5, 0.02, 2000, 1024, true, false);
    e.dss[1]->reader_head = p;
    e.dss[1]->queue->track_capped = true;
    e.dss[1]->queue->capped_ts = 85.0;

    CHECK(continue_capped_tracks(&e.in) == true);
    CHECK(e.in.seeking == true);
    CHECK(e.dss[1]->queue->track_capped == false);
    CHECK(e.dss[1]->queue->capped_ts == MP_NOPTS_VALUE);
    CHECK(e.dss[1]->queue->head == NULL);
    CHECK(e.dss[1]->reader_head == NULL);
    // After seek finishes, no repeated seek loop and incoming packets won't be dropped.
    e.in.seeking = false;
    CHECK(continue_capped_tracks(&e.in) == false);
    assert_queue_consistent(&e);
    env_free(&e);
}

// 3. Refusal path (!refresh_possible because another selected stream lacks correct_dts & correct_pos)
static void test_capped_continuation_refusal_fallback(void) {
    TestEnv e;
    env_init(&e, 2, 1, 10 * 1024 * 1024);
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = true; e.dss[0]->eager = true; e.dss[0]->base_ts = 80.5;
    e.dss[0]->queue->correct_dts = false;
    e.dss[0]->queue->correct_pos = false; // forces initiate_refresh_seek() refusal!
    append_pkt(e.dss[0]->queue, 80.5, 0.04, 1000, 4096, true, false);
    env_register_passive(&e, 1, STREAM_AUDIO, KEEP_AUDIO);
    e.dss[1]->selected = true; e.dss[1]->eager = true; e.dss[1]->base_ts = 80.5;
    struct demux_packet *p = append_pkt(e.dss[1]->queue, 80.5, 0.02, 1020, 1024, true, false);
    e.dss[1]->reader_head = p;
    e.dss[1]->queue->track_capped = true;
    e.dss[1]->queue->capped_ts = 85.0;

    CHECK(continue_capped_tracks(&e.in) == true);
    CHECK(e.in.refresh_seek_calls == 1);
    // Fail-safe must have cleared capped state and scheduled a bounded HR fresh seek.
    CHECK(e.in.seeking == true);
    CHECK(e.in.seek_flags == SEEK_HR);
    CHECK(fabs(e.in.seek_pts - 79.5) < 1e-6);
    CHECK(e.dss[1]->queue->track_capped == false);
    CHECK(e.dss[1]->queue->head == NULL);
    CHECK(e.dss[0]->queue->head == NULL);
    e.in.seeking = false;
    CHECK(continue_capped_tracks(&e.in) == false);
    assert_queue_consistent(&e);
    env_free(&e);
}

// 4. Unseekable defensive fallback: must clear capped state and propagate EOF
static void test_capped_continuation_unseekable_failsafe(void) {
    TestEnv e;
    env_init(&e, 2, 1, 10 * 1024 * 1024);
    e.demux.desc = &demuxer_desc_unseekable;
    e.demux.seekable = false;
    e.in.eof = true;
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = true; e.dss[0]->eager = true; e.dss[0]->base_ts = 80.5;
    env_register_passive(&e, 1, STREAM_AUDIO, KEEP_AUDIO);
    e.dss[1]->selected = true; e.dss[1]->eager = true; e.dss[1]->base_ts = 80.5;
    e.dss[1]->queue->track_capped = true;
    e.dss[1]->queue->capped_ts = 85.0;

    CHECK(continue_capped_tracks(&e.in) == true);
    CHECK(e.in.seeking == false);
    CHECK(e.dss[1]->queue->track_capped == false);
    CHECK(e.dss[1]->eof == true);
    CHECK(continue_capped_tracks(&e.in) == false);
    env_free(&e);
}

// 5. Subtitle capped_ts conservative bounding with out-of-order refused & later omitted cues
static void test_subtitle_cap_ooo_conservative(void) {
    TestEnv e;
    env_init(&e, 2, 1, 10 * 1024 * 1024);
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = true; e.dss[0]->eager = true; e.dss[0]->base_ts = 10.0;
    e.dss[0]->queue->is_bof = true;
    append_pkt(e.dss[0]->queue, 0.0, 1.0, 100, 4096, true, false);
    append_pkt(e.dss[0]->queue, 60.0, 1.0, 2000, 4096, true, false);
    update_seek_ranges(e.in.current_range);
    e.in.demux_ts = 60.0;

    env_register_passive(&e, 1, STREAM_SUB, KEEP_TEXT);
    append_pkt(e.dss[1]->queue, 5.0, 1.0, 200, 512, true, false);
    append_pkt(e.dss[1]->queue, 59.5, 1.0, 1900, 512, true, false);

    // Refused out-of-order ASS cue at pts=55.0 (earlier than demux_ts=60.0 and last_ts=59.5)
    struct demux_packet refused = { .pts = 55.0, .duration = 1.0, .pos = 1950 };
    cap_or_discard_passive_packet(e.dss[1], &refused);
    CHECK(e.dss[1]->queue->track_capped == true);
    CHECK(fabs(e.dss[1]->queue->capped_ts - 55.0) < 1e-6);
    CHECK(fabs(e.dss[1]->queue->max_sub_reorder - 4.5) < 1e-6);
    // Must NOT claim coverage near 55.0 (or within reorder window 55.0 - 1.0 - 4.5 = 49.5)
    CHECK(track_coverage(e.dss[1]->queue, 54.0, NULL) == false);
    CHECK(track_coverage(e.dss[1]->queue, 50.0, NULL) == false);
    // Already-renderable prefix well before omitted cue stays preserved!
    CHECK(track_coverage(e.dss[1]->queue, 30.0, NULL) == true);

    // Later omitted packet arrives with even earlier pts=48.0 -> tightens cap and reorder bound
    struct demux_packet later_earlier = { .pts = 48.0, .duration = 1.0, .pos = 2100 };
    handle_omitted_capped_packet(e.dss[1], &later_earlier);
    CHECK(e.dss[1]->queue->track_capped == true);
    CHECK(fabs(e.dss[1]->queue->capped_ts - 48.0) < 1e-6);
    CHECK(fabs(e.dss[1]->queue->max_sub_reorder - 11.5) < 1e-6);
    // 48.0 - 1.0 - 11.5 = 35.5 -> 36.0 must miss, 30.0 still covered
    CHECK(track_coverage(e.dss[1]->queue, 36.0, NULL) == false);
    CHECK(track_coverage(e.dss[1]->queue, 30.0, NULL) == true);

    // Selected capped subtitle getting earlier omitted packet signals wakeup & tightens cap
    e.dss[1]->selected = true;
    int wakes_before = e.in.wakeup;
    struct demux_packet sel_earlier = { .pts = 40.0, .duration = 1.0, .pos = 2200 };
    handle_omitted_capped_packet(e.dss[1], &sel_earlier);
    CHECK(fabs(e.dss[1]->queue->capped_ts - 40.0) < 1e-6);
    CHECK(e.in.wakeup > wakes_before);
    e.dss[1]->selected = false;

    // Untimed later omitted subtitle -> conservative discard (track_gap=true)
    struct demux_packet untimed = { .pts = MP_NOPTS_VALUE, .pos = 2300 };
    handle_omitted_capped_packet(e.dss[1], &untimed);
    CHECK(e.dss[1]->queue->track_gap == true);
    CHECK(e.dss[1]->queue->head == NULL);

    // Untimed first refused subtitle -> conservative discard
    clear_queue(e.dss[1]->queue);
    append_pkt(e.dss[1]->queue, 5.0, 1.0, 200, 512, true, false);
    cap_or_discard_passive_packet(e.dss[1], &untimed);
    CHECK(e.dss[1]->queue->track_gap == true);
    CHECK(e.dss[1]->queue->head == NULL);
    assert_queue_consistent(&e);
    env_free(&e);
}

// 6. Multi-range trim_passive_all() including empty current queue and bw=0
static void test_trim_passive_all_multirange(void) {
    // 6a: Old range exceeds 6.25 MiB cap while current range is completely empty (0 B)
    TestEnv e;
    env_init(&e, 4, 2, 10 * 1024 * 1024); // audio pool = 6.25 MiB (no bitmap tracks)
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = true; e.dss[0]->eager = true; e.dss[0]->base_ts = 50.0;
    env_register_passive(&e, 1, STREAM_AUDIO, KEEP_AUDIO);
    e.dss[1]->selected = true; e.dss[1]->eager = true; e.dss[1]->base_ts = 50.0;
    env_register_passive(&e, 2, STREAM_AUDIO, KEEP_AUDIO);
    env_register_passive(&e, 3, STREAM_AUDIO, KEEP_AUDIO);

    // Put 4 MiB in range[0] for track 2 and 3 MiB in range[0] for track 3; range[1] (current) is EMPTY!
    append_pkt(e.ranges[0]->streams[2], 10.0, 1.0, 100, 4 * 1024 * 1024, true, false);
    append_pkt(e.ranges[0]->streams[3], 10.0, 1.0, 200, 3 * 1024 * 1024, true, false);
    CHECK(track_bytes(e.dss[2]->queue) == 0);
    CHECK(track_bytes(e.dss[3]->queue) == 0);

    trim_passive_all(&e.in);
    uint64_t total = 0;
    uint64_t limit = passive_budget_info(e.dss[2]->queue, 0, &total);
    CHECK(total <= limit);
    assert_queue_consistent(&e);

    // 6b: max_bytes_bw = 0 with empty current range and 2 non-empty tracks in range[0]
    // Must clear ALL passive tracks across ALL ranges without getting stuck on the first 0-byte current queue!
    clear_queue(e.ranges[0]->streams[2]);
    clear_queue(e.ranges[0]->streams[3]);
    append_pkt(e.ranges[0]->streams[2], 10.0, 1.0, 100, 512 * 1024, true, false);
    append_pkt(e.ranges[0]->streams[3], 10.0, 1.0, 200, 512 * 1024, true, false);
    e.in.max_bytes_bw = 0;
    trim_passive_all(&e.in);
    CHECK(track_total_bytes(e.dss[2]) == 0);
    CHECK(track_total_bytes(e.dss[3]) == 0);
    CHECK(e.ranges[0]->streams[2]->track_gap == true);
    CHECK(e.ranges[0]->streams[3]->track_gap == true);
    assert_queue_consistent(&e);
    env_free(&e);
}

// 7. Behind-playback head pruning, audio tail-trim, audio/bitmap reservation floor & BOF startup sub
static void test_pruning_tail_trim_reservation_and_bof(void) {
    TestEnv e;
    env_init(&e, 4, 1, 10 * 1024 * 1024); // share = 1.25 MiB, audio_cap = 3.75 MiB, bitmap_cap = 2.5 MiB
    e.shs[0]->type = STREAM_VIDEO; e.dss[0]->type = STREAM_VIDEO;
    e.dss[0]->selected = true; e.dss[0]->eager = true; e.dss[0]->base_ts = 25.0;
    e.dss[0]->queue->is_bof = true;
    env_register_passive(&e, 1, STREAM_AUDIO, KEEP_AUDIO);
    e.dss[1]->selected = true; e.dss[1]->eager = true; e.dss[1]->base_ts = 25.0;
    e.dss[1]->queue->is_bof = true;
    env_register_passive(&e, 2, STREAM_AUDIO, KEEP_AUDIO);
    env_register_passive(&e, 3, STREAM_SUB, KEEP_PGS);

    // 7a: Audio/bitmap reservation floor when bitmap_tracks > 0:
    // pool = 6.25 MiB, bitmap reserve = 2.5 MiB / 4 = 640 KiB -> audio limit = 5.625 MiB
    uint64_t a_limit = passive_budget_info(e.dss[2]->queue, 0, NULL);
    CHECK(a_limit == (uint64_t)(6.25 * 1024 * 1024) - (uint64_t)(640 * 1024));
    // And bitmap gets at least 640 KiB even if audio completely fills its 5.625 MiB limit!
    append_pkt(e.dss[2]->queue, 0.0, 1.0, 100, a_limit - 128 * sizeof(struct index_entry), true, false);
    uint64_t b_limit = passive_budget_info(e.dss[3]->queue, 0, NULL);
    CHECK(b_limit == (uint64_t)(640 * 1024));

    // 7b: Behind-playback head pruning preserves [play_ts - 2.0 .. tail]
    clear_queue(e.dss[2]->queue);
    for (int i = 0; i < 60; i++)
        append_pkt(e.dss[2]->queue, (double)i, 1.0, 1000 + i * 100, 100 * 1024, true, false);
    uint64_t freed = prune_passive_head(e.dss[2]->queue, 25.0, 2 * 1024 * 1024);
    CHECK(freed >= 2 * 1024 * 1024);
    CHECK(e.dss[2]->queue->head->pts <= 23.0);
    CHECK(audio_coverage(e.dss[2]->queue, 25.0, NULL) == true);
    assert_queue_consistent(&e);

    // 7c: trim_passive_tail trims far future and preserves queue consistency + coverage at play_ts
    CHECK(trim_passive_tail(e.dss[2]->queue, 2 * 1024 * 1024, 25.0) == true);
    CHECK(e.dss[2]->queue->track_capped == true);
    CHECK(track_bytes(e.dss[2]->queue) <= 2 * 1024 * 1024);
    CHECK(audio_coverage(e.dss[2]->queue, 25.0, NULL) == true);
    CHECK(audio_coverage(e.dss[2]->queue, e.dss[2]->queue->capped_ts - 0.5, NULL) == false);
    assert_queue_consistent(&e);

    // 7d: BOF startup subtitle coverage succeeds when range->seek_start == MP_NOPTS_VALUE & is_bof=true
    CHECK(e.in.current_range->seek_start == MP_NOPTS_VALUE);
    CHECK(range_started_at_bof(e.in.current_range) == true);
    CHECK(track_coverage(e.dss[3]->queue, 0.2, NULL) == true);
    // Non-BOF must NOT claim coverage before seek_start is known
    e.dss[0]->queue->is_bof = false;
    CHECK(range_started_at_bof(e.in.current_range) == false);
    CHECK(track_coverage(e.dss[3]->queue, 0.2, NULL) == false);
    env_free(&e);
}

// 8. Capped track_joinable rejection, resume_range_stream safety, and bitmap_restart detection
static void test_joinable_resume_and_bitmap_restart(void) {
    TestEnv e;
    env_init(&e, 2, 2, 10 * 1024 * 1024);
    env_register_passive(&e, 0, STREAM_AUDIO, KEEP_AUDIO);
    env_register_passive(&e, 1, STREAM_SUB, KEEP_PGS);

    struct demux_queue *l = e.ranges[0]->streams[0];
    struct demux_queue *r = e.ranges[1]->streams[0];
    append_pkt(l, 10.0, 1.0, 1000, 512, true, false);
    append_pkt(r, 10.0, 1.0, 1000, 512, true, false);
    CHECK(track_joinable(l, r) == true);
    l->track_capped = true;
    CHECK(track_joinable(l, r) == false);
    l->track_capped = false;
    r->track_capped = true;
    CHECK(track_joinable(l, r) == false);

    // resume_range_stream must not set track_resuming on a capped queue
    e.dss[0]->selected = true;
    resume_range_stream(e.dss[0]);
    CHECK(e.dss[0]->queue->track_resuming == false);
    CHECK(e.dss[0]->refreshing == true);
    e.dss[0]->queue->track_capped = false;
    resume_range_stream(e.dss[0]);
    CHECK(e.dss[0]->queue->track_resuming == true);
    CHECK(e.dss[0]->refreshing == false);

    // bitmap_restart recognizes PGS epoch/acquisition start (state != 0) vs normal (0)
    uint8_t pgs_start[14] = { 0x16, 0x00, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0x80, 0, 0, 0 };
    uint8_t pgs_normal[14] = { 0x16, 0x00, 0x0b, 0, 0, 0, 0, 0, 0, 0, 0x00, 0, 0, 0 };
    struct demux_packet dp1 = { .buffer = pgs_start, .len = sizeof(pgs_start) };
    struct demux_packet dp2 = { .buffer = pgs_normal, .len = sizeof(pgs_normal) };
    CHECK(bitmap_restart(e.dss[1], &dp1) == true);
    CHECK(bitmap_restart(e.dss[1], &dp2) == false);
    env_free(&e);
}

int main(void) {
    test_capped_continuation_normal_multistream();
    test_capped_continuation_single_stream_normal_seek();
    test_capped_continuation_refusal_fallback();
    test_capped_continuation_unseekable_failsafe();
    test_subtitle_cap_ooo_conservative();
    test_trim_passive_all_multirange();
    test_pruning_tail_trim_reservation_and_bof();
    test_joinable_resume_and_bitmap_restart();
    printf("NativeTrackCacheTest PASS (%d checks)\n", g_checks);
    return 0;
}
