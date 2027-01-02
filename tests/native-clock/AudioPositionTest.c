// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>

static int64_t mono;
static int reads;
static int read_clock(clockid_t id, struct timespec *ts)
{
    assert(id == CLOCK_MONOTONIC);
    reads++;
    if (mono < 0)
        return -1;
    ts->tv_sec = mono / 1000000000;
    ts->tv_nsec = mono % 1000000000;
    return 0;
}

#define clock_gettime read_clock
#include "position.inc"

struct track {
    bool timestamp_set;
    int64_t timestamp_fetched;
    int samplerate;
};
static const struct { int PLAYSTATE_PLAYING; } AudioTrack = {1};
#define MP_JNI_GET_LONG(...) timestamp

// Include the generated branch. The sentinel represents getPlaybackHeadPosition().
static uint32_t position(struct track *p, uint32_t pos, int64_t timestamp, int state)
{
    struct track *ao = p;
    if (p->timestamp_set) {
#include "estimate.inc"
        return 73;
    }
    return pos;
}

static void fallback(uint32_t head, int64_t stamp)
{
    struct track track = {true, 123, 48000};
    assert(position(&track, head, stamp, 1) == 73);
    assert(!track.timestamp_set && !track.timestamp_fetched);
}

int main(void)
{
    mono = 10000000000LL;
    // Polling timestamps can be ahead of or behind the Android clock.
    for (int sign = -1; sign <= 1; sign += 2) {
        struct track track = {true, mono + sign * 2210000000LL, 44100};
        assert(position(&track, 2275, mono - 20000000, 1) == 3157);
        assert(track.timestamp_set && track.timestamp_fetched == mono + sign * 2210000000LL);
        track.samplerate = 48000;
        assert(position(&track, UINT32_MAX - 47, mono - 2000000, 1) == 48);
        assert(position(&track, 50, mono - 3000000000LL, 1) == 144050);
        int before = reads;
        assert(position(&track, 50, mono - 500000000, 0) == 50);
        track.timestamp_set = false;
        assert(position(&track, 50, mono, 1) == 73);
        assert(reads == before);
    }
    fallback(0, mono);
    fallback(12, 0);
    fallback(12, mono + 1);
    fallback(12, mono - 4000000001LL);
    mono = -1;
    fallback(12, 1000000);
    puts("AudioTrack timestamp tests passed");
}
