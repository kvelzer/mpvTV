// Exercise the generated AudioTrack writer with deterministic short writes.
// Simulated pause is delivered while the mutex is released, before write returns.
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

struct priv {
    bool thread_terminate, writing, paused, audiotrack;
    int pending_bytes, chunksize, written_frames;
    unsigned char *chunk;
};
struct ao { struct priv *priv; int sstride, samplerate; };
static const struct { int PLAYSTATE_PAUSED, PLAYSTATE_PLAYING; } AudioTrack = {0, 1};
static const struct { int ERROR_DEAD_OBJECT; } AudioManager = {-6};
static int calls, accepted, waits, reads, pauses;
static const unsigned char original[] = "abcdefghijklmnop";
#define MP_JNI_CALL_INT(...) 1
#define mp_time_ns() 0
#define MP_TIME_S_TO_NS(x) 0
#define mp_mutex_lock(x) ((void)0)
#define mp_mutex_unlock(x) ((void)0)
#define mp_cond_broadcast(x) ((void)0)
#define mp_cond_timedwait(c,l,t) do { if (p->paused) { pauses++; p->paused=false; } else waits++; } while(0)
#define MP_WARN(...) assert(false)
#define MP_ERR(...) assert(false)
#define AudioTrack_Recreate(x) (-1)

static int read_data(struct ao *ao) {
    if (reads++) {
        assert(accepted == 16);
        ao->priv->thread_terminate = true;
        return 0;
    }
    memcpy(ao->priv->chunk, original, 16);
    return 16 / ao->sstride;
}
#define ao_read_data(ao,...) read_data(ao)
static int AudioTrack_write(struct ao *ao, int requested) {
    const int results[] = {0, 2, 4, 0, 10};
    struct priv *p = ao->priv;
    assert(p->writing && calls < 5 && requested == 16 - accepted);
    assert(!memcmp(p->chunk, original + accepted, requested));
    assert(p->written_frames == accepted / ao->sstride);
    if (calls == 1) p->paused = true;
    int n = results[calls++];
    accepted += n;
    return n;
}
static void exercise(struct ao *ao) {
    struct priv *p = ao->priv;
#include "writer.inc"
}
int main(void) {
    for (int stride = 4; stride <= 16; stride *= 2) {
        unsigned char data[16];
        struct priv p = {.audiotrack=true, .chunksize=16, .chunk=data};
        struct ao ao = {&p, stride, 48000};
        calls = accepted = waits = reads = pauses = 0;
        exercise(&ao);
        assert(calls == 5 && pauses == 1 && waits == 3 && reads == 2);
        assert(!p.pending_bytes && !p.writing && p.written_frames == 16 / stride);
    }
    puts("AudioTrack: zero, split frame, short write and pause passed at 3 strides");
}
