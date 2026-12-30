# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
# Upstream mpv v0.39.0 files patched by this script retain their original
# mpv copyright notices and LGPL-2.1-or-later / GPL-2.0-or-later terms
# (see licenses/mpv/Copyright, LICENSE.LGPL, and LICENSE.GPL).
"""Derive mpv Android TV fixes over the SPDIF passthrough overlay:
1. vo_mediacodec_embed.c: zero-copy HW video + synchronized RGBA_8888 subtitle
   overlay with video-rect margin mapping, 16.16 fixed-point bilinear scaling,
   dirty-row clearing, and VOCTRL_RESET support.
2. vo.c: clear request_redraw under VO_CAP_NORETAIN and refresh subtitle overlay
   while paused without CPU spin.
3. ao_audiotrack.c: lock-safe stop()/set_pause(), 0-byte underrun wait, and
   8-channel HBR IEC61937 channel mask for TrueHD / DTS-HD MA.
4. ao_opensles.c: reject SPDIF passthrough formats early.
5. demux.c: reuse bounded subtitle queues on network Matroska input.
"""

import hashlib
import json
from pathlib import Path
import shutil

DIRECTORY = "mpv-embed-sub-overlay"
RECORD = "mpvtv-embed-sub-overlay.json"
UPSTREAM = {
    "demux/demux.c": "3b670e1553f90362e11368c05a4d55b202ac86ae1b5895c67dbd6847fe2511b3",
    "video/out/vo_mediacodec_embed.c": "2c7012de990767e1751342d9b140c1029c8fcee1b28da395a5d9d42dced8d4b5",
    "video/out/vo.c": "4403dc852498403a79569489bcd15feaeb13774b882178895f09f241ea6e6ea6",
    "audio/out/ao_audiotrack.c": "e8505eeb407fed8ae2faed383e36787fb4fceeeaf6dfbe7b82997a2fc68dcb86",
    "audio/out/ao_opensles.c": "f5ce157894b8a7d88e20b8f207b1f26afbeb51609692c5a6b1a7e77ce35c2bef",
}

VO_EMBED_HEADER = """#include <libavcodec/mediacodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_mediacodec.h>
#include <android/native_window.h>
#include <math.h>
#include <pthread.h>
#include <string.h>

#include "common/common.h"
#include "sub/osd.h"
#include "vo.h"
#include "video/mp_image.h"
#include "video/hwdec.h"

static pthread_mutex_t g_sub_win_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_sub_idle_cond = PTHREAD_COND_INITIALIZER;
static ANativeWindow *g_sub_win = NULL;
static uint64_t g_sub_win_gen = 0;
static int g_sub_in_use = 0;
static int g_vid_left = 0, g_vid_top = 0, g_vid_right = 0, g_vid_bottom = 0;
static int g_root_w = 0, g_root_h = 0;
static uint64_t g_sub_rect_gen = 0;

void mpvtv_set_embed_sub_window(void *native_window)
{
    ANativeWindow *next = (ANativeWindow *)native_window;
    if (next)
        ANativeWindow_acquire(next);
    pthread_mutex_lock(&g_sub_win_mutex);
    ANativeWindow *prev = g_sub_win;
    g_sub_win = next;
    g_sub_win_gen++;
    if (!next) {
        while (g_sub_in_use > 0)
            pthread_cond_wait(&g_sub_idle_cond, &g_sub_win_mutex);
    }
    pthread_mutex_unlock(&g_sub_win_mutex);
    if (prev)
        ANativeWindow_release(prev);
}

void mpvtv_set_embed_sub_video_rect(int left, int top, int right, int bottom, int root_w, int root_h)
{
    pthread_mutex_lock(&g_sub_win_mutex);
    if (g_vid_left != left || g_vid_top != top || g_vid_right != right || g_vid_bottom != bottom
        || g_root_w != root_w || g_root_h != root_h) {
        g_vid_left = left;
        g_vid_top = top;
        g_vid_right = right;
        g_vid_bottom = bottom;
        g_root_w = root_w;
        g_root_h = root_h;
        g_sub_rect_gen++;
    }
    pthread_mutex_unlock(&g_sub_win_mutex);
}

static inline uint32_t blend_premul_rgba(uint32_t dst, unsigned sr, unsigned sg, unsigned sb, unsigned sa)
{
    if (sa == 0)
        return dst;
    if (sa == 255)
        return (sr & 0xFFu) | ((sg & 0xFFu) << 8) | ((sb & 0xFFu) << 16) | (255u << 24);
    unsigned inv = 255u - sa;
    unsigned dr = dst & 0xFFu;
    unsigned dg = (dst >> 8) & 0xFFu;
    unsigned db = (dst >> 16) & 0xFFu;
    unsigned da = (dst >> 24) & 0xFFu;
    unsigned or_ = sr + ((dr * inv + 127u) / 255u);
    unsigned og  = sg + ((dg * inv + 127u) / 255u);
    unsigned ob  = sb + ((db * inv + 127u) / 255u);
    unsigned oa  = sa + ((da * inv + 127u) / 255u);
    if (or_ > 255u) or_ = 255u;
    if (og  > 255u) og  = 255u;
    if (ob  > 255u) ob  = 255u;
    if (oa  > 255u) oa  = 255u;
    return or_ | (og << 8) | (ob << 16) | (oa << 24);
}

static void draw_part_bgra(uint32_t *dst_bits, int dst_stride_px, int dst_w, int dst_h,
                           const struct sub_bitmap *part)
{
    int sw = part->w, sh = part->h;
    int dw = part->dw > 0 ? part->dw : sw;
    int dh = part->dh > 0 ? part->dh : sh;
    if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0 || !part->bitmap)
        return;
    int x0 = part->x < 0 ? 0 : part->x;
    int y0 = part->y < 0 ? 0 : part->y;
    int x1 = part->x + dw > dst_w ? dst_w : part->x + dw;
    int y1 = part->y + dh > dst_h ? dst_h : part->y + dh;
    if (x0 >= x1 || y0 >= y1)
        return;
    const uint8_t *src_base = (const uint8_t *)part->bitmap;
    if (dw == sw && dh == sh) {
        for (int dy = y0; dy < y1; dy++) {
            const uint32_t *src = (const uint32_t *)(src_base + (size_t)(dy - part->y) * (size_t)part->stride);
            uint32_t *dst = dst_bits + (size_t)dy * (size_t)dst_stride_px;
            for (int dx = x0; dx < x1; dx++) {
                uint32_t px = src[dx - part->x];
                unsigned sa = (px >> 24) & 0xFFu;
                if (!sa) continue;
                unsigned sr = (px >> 16) & 0xFFu;
                unsigned sg = (px >> 8) & 0xFFu;
                unsigned sb = px & 0xFFu;
                dst[dx] = blend_premul_rgba(dst[dx], sr, sg, sb, sa);
            }
        }
    } else {
        uint32_t step_x = (uint32_t)((((uint64_t)sw) << 16) / (uint64_t)dw);
        uint32_t step_y = (uint32_t)((((uint64_t)sh) << 16) / (uint64_t)dh);
        uint32_t acc_y = (uint32_t)(y0 - part->y) * step_y;
        uint32_t start_acc_x = (uint32_t)(x0 - part->x) * step_x;
        for (int dy = y0; dy < y1; dy++, acc_y += step_y) {
            int sy0 = (int)(acc_y >> 16);
            if (sy0 >= sh) sy0 = sh - 1;
            int sy1 = sy0 + 1 < sh ? sy0 + 1 : sy0;
            unsigned fy = (acc_y >> 8) & 0xFFu;
            unsigned ify = 256u - fy;
            const uint32_t *row0 = (const uint32_t *)(src_base + (size_t)sy0 * (size_t)part->stride);
            const uint32_t *row1 = (const uint32_t *)(src_base + (size_t)sy1 * (size_t)part->stride);
            uint32_t *dst = dst_bits + (size_t)dy * (size_t)dst_stride_px;
            uint32_t acc_x = start_acc_x;
            for (int dx = x0; dx < x1; dx++, acc_x += step_x) {
                int sx0 = (int)(acc_x >> 16);
                if (sx0 >= sw) sx0 = sw - 1;
                int sx1 = sx0 + 1 < sw ? sx0 + 1 : sx0;
                uint32_t p00 = row0[sx0], p01 = row0[sx1];
                uint32_t p10 = row1[sx0], p11 = row1[sx1];
                if (!((p00 | p01 | p10 | p11) & 0xFF000000u))
                    continue;
                unsigned fx = (acc_x >> 8) & 0xFFu;
                unsigned ifx = 256u - fx;
                unsigned w00 = ifx * ify;
                unsigned w01 = fx * ify;
                unsigned w10 = ifx * fy;
                unsigned w11 = fx * fy;
                unsigned sa = (((p00 >> 24) & 0xFFu) * w00 + ((p01 >> 24) & 0xFFu) * w01
                             + ((p10 >> 24) & 0xFFu) * w10 + ((p11 >> 24) & 0xFFu) * w11 + 32768u) >> 16;
                if (!sa) continue;
                unsigned sr = (((p00 >> 16) & 0xFFu) * w00 + ((p01 >> 16) & 0xFFu) * w01
                             + ((p10 >> 16) & 0xFFu) * w10 + ((p11 >> 16) & 0xFFu) * w11 + 32768u) >> 16;
                unsigned sg = (((p00 >> 8) & 0xFFu) * w00 + ((p01 >> 8) & 0xFFu) * w01
                             + ((p10 >> 8) & 0xFFu) * w10 + ((p11 >> 8) & 0xFFu) * w11 + 32768u) >> 16;
                unsigned sb = ((p00 & 0xFFu) * w00 + (p01 & 0xFFu) * w01
                             + (p10 & 0xFFu) * w10 + (p11 & 0xFFu) * w11 + 32768u) >> 16;
                dst[dx] = blend_premul_rgba(dst[dx], sr, sg, sb, sa);
            }
        }
    }
}

static void draw_part_libass(uint32_t *dst_bits, int dst_stride_px, int dst_w, int dst_h,
                             const struct sub_bitmap *part)
{
    int w = part->w, h = part->h;
    if (w <= 0 || h <= 0 || !part->bitmap)
        return;
    int x0 = part->x < 0 ? 0 : part->x;
    int y0 = part->y < 0 ? 0 : part->y;
    int x1 = part->x + w > dst_w ? dst_w : part->x + w;
    int y1 = part->y + h > dst_h ? dst_h : part->y + h;
    if (x0 >= x1 || y0 >= y1)
        return;
    uint32_t color = part->libass.color;
    unsigned cr = (color >> 24) & 0xFFu;
    unsigned cg = (color >> 16) & 0xFFu;
    unsigned cb = (color >> 8) & 0xFFu;
    unsigned ca = 255u - (color & 0xFFu);
    if (!ca)
        return;
    const uint8_t *src_base = (const uint8_t *)part->bitmap;
    for (int dy = y0; dy < y1; dy++) {
        const uint8_t *src = src_base + (size_t)(dy - part->y) * (size_t)part->stride;
        uint32_t *dst = dst_bits + (size_t)dy * (size_t)dst_stride_px;
        for (int dx = x0; dx < x1; dx++) {
            unsigned mask = src[dx - part->x];
            if (!mask) continue;
            unsigned sa = (ca * mask + 127u) / 255u;
            if (!sa) continue;
            unsigned sr = (cr * sa + 127u) / 255u;
            unsigned sg = (cg * sa + 127u) / 255u;
            unsigned sb = (cb * sa + 127u) / 255u;
            dst[dx] = blend_premul_rgba(dst[dx], sr, sg, sb, sa);
        }
    }
}

static void clear_sub_window(ANativeWindow *win)
{
    if (!win)
        return;
    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(win, &buf, NULL) >= 0) {
        if (buf.bits && buf.height > 0 && buf.width > 0 && buf.stride >= buf.width
            && (buf.format == WINDOW_FORMAT_RGBA_8888 || buf.format == WINDOW_FORMAT_RGBX_8888))
            memset(buf.bits, 0, (size_t)buf.stride * (size_t)buf.height * 4u);
        ANativeWindow_unlockAndPost(win);
    }
}"""

PRIV_OLD = """struct priv {
    struct mp_image *next_image;
    struct mp_hwdec_ctx hwctx;
};"""

PRIV_NEW = """#define SUB_DIRTY_RING 4

struct priv {
    struct mp_image *next_image;
    struct mp_hwdec_ctx hwctx;
    int64_t last_sub_change_id;
    int last_sub_w;
    int last_sub_h;
    uint64_t last_sub_gen;
    uint64_t last_rect_gen;
    double last_pts;
    bool has_drawn_sub;
    int full_clears_left;
    int dirty_y0[SUB_DIRTY_RING];
    int dirty_y1[SUB_DIRTY_RING];
    int dirty_slot;
};"""

PREINIT_OLD = """    hwdec_devices_add(vo->hwdec_devs, &p->hwctx);
    return 0;"""

PREINIT_NEW = """    p->last_pts = MP_NOPTS_VALUE;
    p->full_clears_left = SUB_DIRTY_RING;
    hwdec_devices_add(vo->hwdec_devs, &p->hwctx);
    return 0;"""

DRAW_OLD = """static void draw_frame(struct vo *vo, struct vo_frame *frame)
{
    struct priv *p = vo->priv;

    mp_image_t *mpi = NULL;
    if (!frame->redraw && !frame->repeat)
        mpi = mp_image_new_ref(frame->current);

    talloc_free(p->next_image);
    p->next_image = mpi;
}"""

DRAW_NEW = """static void render_sub_overlay(struct vo *vo, struct priv *p, double pts)
{
    if (!vo->osd || pts == MP_NOPTS_VALUE)
        return;
    pthread_mutex_lock(&g_sub_win_mutex);
    ANativeWindow *win = g_sub_win;
    uint64_t gen = g_sub_win_gen;
    uint64_t rect_gen = g_sub_rect_gen;
    int vl = g_vid_left, vt = g_vid_top, vr = g_vid_right, vb = g_vid_bottom;
    int rw = g_root_w, rh = g_root_h;
    if (win) {
        ANativeWindow_acquire(win);
        g_sub_in_use++;
    }
    pthread_mutex_unlock(&g_sub_win_mutex);
    if (!win)
        return;

    int ow = ANativeWindow_getWidth(win);
    int oh = ANativeWindow_getHeight(win);
    if (ow <= 0 || oh <= 0)
        goto done;

    struct mp_osd_res res = {
        .w = ow,
        .h = oh,
        .display_par = 1.0,
    };
    if (rw > 0 && rh > 0 && vr > vl && vb > vt) {
        res.ml = (int)llround((double)vl * (double)ow / (double)rw);
        res.mr = (int)llround((double)(rw - vr) * (double)ow / (double)rw);
        res.mt = (int)llround((double)vt * (double)oh / (double)rh);
        res.mb = (int)llround((double)(rh - vb) * (double)oh / (double)rh);
    }

    static const bool formats[SUBBITMAP_COUNT] = {
        [SUBBITMAP_BGRA] = true,
        [SUBBITMAP_LIBASS] = true,
    };
    struct sub_bitmap_list *list = osd_render(vo->osd, res, pts, OSD_DRAW_SUB_ONLY, formats);
    if (!list)
        goto done;

    bool geom_changed = !p->has_drawn_sub || ow != p->last_sub_w || oh != p->last_sub_h
        || gen != p->last_sub_gen || rect_gen != p->last_rect_gen;
    if (!geom_changed && list->change_id == p->last_sub_change_id) {
        talloc_free(list);
        goto done;
    }
    if (geom_changed)
        p->full_clears_left = SUB_DIRTY_RING;

    ANativeWindow_Buffer buf;
    if (ANativeWindow_lock(win, &buf, NULL) >= 0) {
        if (buf.bits && buf.height > 0 && buf.width > 0 && buf.stride >= buf.width
            && (buf.format == WINDOW_FORMAT_RGBA_8888 || buf.format == WINDOW_FORMAT_RGBX_8888)) {
            int cur_y0 = buf.height, cur_y1 = 0;
            for (int i = 0; i < list->num_items; i++) {
                struct sub_bitmaps *sbs = list->items[i];
                if (!sbs || sbs->num_parts <= 0)
                    continue;
                for (int j = 0; j < sbs->num_parts; j++) {
                    const struct sub_bitmap *part = &sbs->parts[j];
                    int ph = (sbs->format == SUBBITMAP_BGRA && part->dh > 0) ? part->dh : part->h;
                    int py0 = part->y < 0 ? 0 : part->y;
                    int py1 = part->y + ph > buf.height ? buf.height : part->y + ph;
                    if (py0 < py1) {
                        if (py0 < cur_y0) cur_y0 = py0;
                        if (py1 > cur_y1) cur_y1 = py1;
                    }
                }
            }
            if (p->full_clears_left > 0) {
                memset(buf.bits, 0, (size_t)buf.stride * (size_t)buf.height * 4u);
                p->full_clears_left--;
            } else {
                int clr_y0 = cur_y0, clr_y1 = cur_y1;
                for (int k = 0; k < SUB_DIRTY_RING; k++) {
                    if (p->dirty_y0[k] < p->dirty_y1[k]) {
                        if (p->dirty_y0[k] < clr_y0) clr_y0 = p->dirty_y0[k];
                        if (p->dirty_y1[k] > clr_y1) clr_y1 = p->dirty_y1[k];
                    }
                }
                if (clr_y0 < 0) clr_y0 = 0;
                if (clr_y1 > buf.height) clr_y1 = buf.height;
                if (clr_y0 < clr_y1) {
                    uint8_t *row_ptr = (uint8_t *)buf.bits + (size_t)clr_y0 * (size_t)buf.stride * 4u;
                    memset(row_ptr, 0, (size_t)(clr_y1 - clr_y0) * (size_t)buf.stride * 4u);
                }
            }
            uint32_t *bits = (uint32_t *)buf.bits;
            for (int i = 0; i < list->num_items; i++) {
                struct sub_bitmaps *sbs = list->items[i];
                if (!sbs || sbs->num_parts <= 0)
                    continue;
                for (int j = 0; j < sbs->num_parts; j++) {
                    if (sbs->format == SUBBITMAP_BGRA)
                        draw_part_bgra(bits, buf.stride, buf.width, buf.height, &sbs->parts[j]);
                    else if (sbs->format == SUBBITMAP_LIBASS)
                        draw_part_libass(bits, buf.stride, buf.width, buf.height, &sbs->parts[j]);
                }
            }
            p->dirty_y0[p->dirty_slot] = cur_y0 < cur_y1 ? cur_y0 : 0;
            p->dirty_y1[p->dirty_slot] = cur_y0 < cur_y1 ? cur_y1 : 0;
            p->dirty_slot = (p->dirty_slot + 1) % SUB_DIRTY_RING;
        }
        ANativeWindow_unlockAndPost(win);
        p->last_sub_change_id = list->change_id;
        p->last_sub_w = ow;
        p->last_sub_h = oh;
        p->last_sub_gen = gen;
        p->last_rect_gen = rect_gen;
        p->has_drawn_sub = true;
    }

    talloc_free(list);
done:
    pthread_mutex_lock(&g_sub_win_mutex);
    g_sub_in_use--;
    if (g_sub_in_use == 0)
        pthread_cond_broadcast(&g_sub_idle_cond);
    pthread_mutex_unlock(&g_sub_win_mutex);
    ANativeWindow_release(win);
}

static void draw_frame(struct vo *vo, struct vo_frame *frame)
{
    struct priv *p = vo->priv;

    mp_image_t *mpi = NULL;
    if (!frame->redraw && !frame->repeat)
        mpi = mp_image_new_ref(frame->current);

    if (frame->current && frame->current->pts != MP_NOPTS_VALUE)
        p->last_pts = frame->current->pts;

    render_sub_overlay(vo, p, p->last_pts);

    if (!frame->redraw) {
        talloc_free(p->next_image);
        p->next_image = mpi;
    }
}"""

CONTROL_OLD = """static int control(struct vo *vo, uint32_t request, void *data)
{
    return VO_NOTIMPL;
}"""

CONTROL_NEW = """static int control(struct vo *vo, uint32_t request, void *data)
{
    struct priv *p = vo->priv;
    if (request == VOCTRL_RESET) {
        pthread_mutex_lock(&g_sub_win_mutex);
        ANativeWindow *win = g_sub_win;
        if (win) {
            ANativeWindow_acquire(win);
            g_sub_in_use++;
        }
        pthread_mutex_unlock(&g_sub_win_mutex);
        if (win) {
            clear_sub_window(win);
            pthread_mutex_lock(&g_sub_win_mutex);
            g_sub_in_use--;
            if (g_sub_in_use == 0)
                pthread_cond_broadcast(&g_sub_idle_cond);
            pthread_mutex_unlock(&g_sub_win_mutex);
            ANativeWindow_release(win);
        }
        p->has_drawn_sub = false;
        p->full_clears_left = SUB_DIRTY_RING;
        return VO_TRUE;
    }
    return VO_NOTIMPL;
}"""

UNINIT_OLD = """static void uninit(struct vo *vo)
{
    struct priv *p = vo->priv;
    mp_image_unrefp(&p->next_image);

    hwdec_devices_remove(vo->hwdec_devs, &p->hwctx);
    av_buffer_unref(&p->hwctx.av_device_ref);
}"""

UNINIT_NEW = """static void uninit(struct vo *vo)
{
    struct priv *p = vo->priv;
    mp_image_unrefp(&p->next_image);

    pthread_mutex_lock(&g_sub_win_mutex);
    ANativeWindow *win = g_sub_win;
    if (win) {
        ANativeWindow_acquire(win);
        g_sub_in_use++;
    }
    pthread_mutex_unlock(&g_sub_win_mutex);
    if (win) {
        clear_sub_window(win);
        pthread_mutex_lock(&g_sub_win_mutex);
        g_sub_in_use--;
        if (g_sub_in_use == 0)
            pthread_cond_broadcast(&g_sub_idle_cond);
        pthread_mutex_unlock(&g_sub_win_mutex);
        ANativeWindow_release(win);
    }

    hwdec_devices_remove(vo->hwdec_devs, &p->hwctx);
    av_buffer_unref(&p->hwctx.av_device_ref);
}"""

VO_C_OLD = """static void do_redraw(struct vo *vo)
{
    struct vo_internal *in = vo->in;

    if (!vo->config_ok || (vo->driver->caps & VO_CAP_NORETAIN))
        return;

    mp_mutex_lock(&in->lock);
    in->request_redraw = false;"""

VO_C_NEW = """static void do_redraw(struct vo *vo)
{
    struct vo_internal *in = vo->in;

    mp_mutex_lock(&in->lock);
    in->request_redraw = false;
    if (!vo->config_ok) {
        mp_mutex_unlock(&in->lock);
        return;
    }
    if (vo->driver->caps & VO_CAP_NORETAIN) {
        mp_mutex_unlock(&in->lock);
        struct vo_frame dummy = {0};
        dummy.redraw = true;
        dummy.still = true;
        dummy.pts = 0;
        dummy.duration = -1;
        vo->driver->draw_frame(vo, &dummy);
        return;
    }"""

AUDIOTRACK_PRIV_OLD = """    bool thread_terminate;
    bool thread_created;"""

AUDIOTRACK_PRIV_NEW = """    bool paused;
    int pending_bytes;
    bool writing;
    bool thread_terminate;
    bool thread_created;"""

AUDIOTRACK_THREAD_OLD = """    while (!p->thread_terminate) {
        int state = AudioTrack.PLAYSTATE_PAUSED;
        if (p->audiotrack) {
            state = MP_JNI_CALL_INT(p->audiotrack, AudioTrack.getPlayState);
        }
        if (state == AudioTrack.PLAYSTATE_PLAYING) {
            int read_samples = p->chunksize / ao->sstride;
            int64_t ts = mp_time_ns();
            ts += MP_TIME_S_TO_NS(read_samples / (double)(ao->samplerate));
            ts += MP_TIME_S_TO_NS(AudioTrack_getLatency(ao));
            int samples = ao_read_data(ao, &p->chunk, read_samples, ts, NULL, false, false);
            int ret = AudioTrack_write(ao, samples * ao->sstride);
            if (ret >= 0) {
                p->written_frames += ret / ao->sstride;
            } else if (ret == AudioManager.ERROR_DEAD_OBJECT) {
                MP_WARN(ao, "AudioTrack.write failed with ERROR_DEAD_OBJECT. Recreating AudioTrack...\\n");
                if (AudioTrack_Recreate(ao) < 0) {
                    MP_ERR(ao, "AudioTrack_Recreate failed\\n");
                }
            } else {
                MP_ERR(ao, "AudioTrack.write failed with %d\\n", ret);
            }
        } else {
            mp_cond_timedwait(&p->wakeup, &p->lock, MP_TIME_MS_TO_NS(300));
        }
    }"""

AUDIOTRACK_THREAD_NEW = """    while (!p->thread_terminate) {
        int state = AudioTrack.PLAYSTATE_PAUSED;
        if (!p->paused && p->audiotrack) {
            state = MP_JNI_CALL_INT(p->audiotrack, AudioTrack.getPlayState);
        }
        if (!p->paused && state == AudioTrack.PLAYSTATE_PLAYING) {
            // The direct ByteBuffer always starts at p->chunk. Only compact on
            // a short write. Never pull another chunk over a paused remainder.
            if (!p->pending_bytes) {
                int read_samples = p->chunksize / ao->sstride;
                int64_t ts = mp_time_ns();
                ts += MP_TIME_S_TO_NS(read_samples / (double)(ao->samplerate));
                ts += MP_TIME_S_TO_NS(AudioTrack_getLatency(ao));
                int samples = ao_read_data(ao, &p->chunk, read_samples, ts, NULL, false, false);
                if (samples <= 0) {
                    mp_cond_timedwait(&p->wakeup, &p->lock, MP_TIME_MS_TO_NS(10));
                    continue;
                }
                p->pending_bytes = samples * ao->sstride;
            }
            int requested = p->pending_bytes;
            p->writing = true;
            mp_mutex_unlock(&p->lock);
            int ret = AudioTrack_write(ao, requested);
            mp_mutex_lock(&p->lock);
            p->writing = false;
            mp_cond_broadcast(&p->wakeup);
            if (p->thread_terminate)
                break;
            if (ret > 0 && ret <= requested) {
                int left = requested - ret;
                // Count complete frames even across split writes and pause.
                p->written_frames += (requested + ao->sstride - 1) / ao->sstride
                                   - (left + ao->sstride - 1) / ao->sstride;
                if (left)
                    memmove(p->chunk, (uint8_t *)p->chunk + ret, left);
                p->pending_bytes = left;
            } else if (ret == 0) {
                mp_cond_timedwait(&p->wakeup, &p->lock, MP_TIME_MS_TO_NS(10));
            } else if (ret == AudioManager.ERROR_DEAD_OBJECT) {
                MP_WARN(ao, "AudioTrack.write failed with ERROR_DEAD_OBJECT. Recreating AudioTrack...\\n");
                if (AudioTrack_Recreate(ao) < 0) {
                    MP_ERR(ao, "AudioTrack_Recreate failed\\n");
                }
            } else {
                MP_ERR(ao, "AudioTrack.write failed with %d\\n", ret);
                mp_cond_timedwait(&p->wakeup, &p->lock, MP_TIME_MS_TO_NS(10));
            }
        } else {
            mp_cond_timedwait(&p->wakeup, &p->lock, MP_TIME_MS_TO_NS(300));
        }
    }"""

AUDIOTRACK_HBR_OLD = """    if (p->format == AudioFormat.ENCODING_IEC61937) {
        p->channel_config = AudioFormat.CHANNEL_OUT_STEREO;
    } else {"""

AUDIOTRACK_HBR_NEW = """    if (p->format == AudioFormat.ENCODING_IEC61937) {
        p->channel_config = ao->channels.num == 8
            ? AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            : AudioFormat.CHANNEL_OUT_STEREO;
    } else {"""

AUDIOTRACK_CTRL_OLD = """static void stop(struct ao *ao)
{
    struct priv *p = ao->priv;
    if (!p->audiotrack) {
        MP_ERR(ao, "AudioTrack does not exist to stop!\\n");
        return;
    }

    JNIEnv *env = MP_JNI_GET_ENV(ao);
    MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.pause);
    MP_JNI_EXCEPTION_LOG(ao);
    MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.flush);
    MP_JNI_EXCEPTION_LOG(ao);

    p->playhead_offset = 0;
    p->reset_pending = true;
    p->written_frames = 0;
    p->timestamp_fetched = 0;
    p->timestamp_set = false;
}

static void start(struct ao *ao)
{
    struct priv *p = ao->priv;
    if (!p->audiotrack) {
        MP_ERR(ao, "AudioTrack does not exist to start!\\n");
        return;
    }

    JNIEnv *env = MP_JNI_GET_ENV(ao);
    MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.play);
    MP_JNI_EXCEPTION_LOG(ao);

    mp_cond_signal(&p->wakeup);
}

#define OPT_BASE_STRUCT struct priv

const struct ao_driver audio_out_audiotrack = {
    .description = "Android AudioTrack audio output",
    .name      = "audiotrack",
    .init      = init,
    .uninit    = uninit,
    .reset     = stop,
    .start     = start,"""

AUDIOTRACK_CTRL_NEW = """static void stop(struct ao *ao)
{
    struct priv *p = ao->priv;
    if (!p->audiotrack) {
        MP_ERR(ao, "AudioTrack does not exist to stop!\\n");
        return;
    }

    JNIEnv *env = MP_JNI_GET_ENV(ao);
    // Unblock any in-flight WRITE_BLOCKING on ao_thread before locking.
    MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.pause);
    MP_JNI_EXCEPTION_LOG(ao);

    mp_mutex_lock(&p->lock);
    p->paused = true;
    // Pause interrupts WRITE_BLOCKING. Drain its result before flushing,
    // so a completed old write cannot reappear after a seek.
    while (p->writing)
        mp_cond_wait(&p->wakeup, &p->lock);
    p->pending_bytes = 0;
    MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.flush);
    MP_JNI_EXCEPTION_LOG(ao);

    p->playhead_offset = 0;
    p->reset_pending = true;
    p->written_frames = 0;
    p->timestamp_fetched = 0;
    p->timestamp_set = false;
    mp_cond_signal(&p->wakeup);
    mp_mutex_unlock(&p->lock);
}

static bool set_pause(struct ao *ao, bool paused)
{
    struct priv *p = ao->priv;
    if (!p->audiotrack)
        return false;
    JNIEnv *env = MP_JNI_GET_ENV(ao);
    if (paused) {
        MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.pause);
        MP_JNI_EXCEPTION_LOG(ao);
        mp_mutex_lock(&p->lock);
        p->paused = true;
        mp_cond_signal(&p->wakeup);
        mp_mutex_unlock(&p->lock);
    } else {
        mp_mutex_lock(&p->lock);
        p->paused = false;
        MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.play);
        MP_JNI_EXCEPTION_LOG(ao);
        mp_cond_signal(&p->wakeup);
        mp_mutex_unlock(&p->lock);
    }
    return true;
}

static void start(struct ao *ao)
{
    struct priv *p = ao->priv;
    if (!p->audiotrack) {
        MP_ERR(ao, "AudioTrack does not exist to start!\\n");
        return;
    }

    JNIEnv *env = MP_JNI_GET_ENV(ao);
    mp_mutex_lock(&p->lock);
    p->paused = false;
    MP_JNI_CALL_VOID(p->audiotrack, AudioTrack.play);
    MP_JNI_EXCEPTION_LOG(ao);
    mp_cond_signal(&p->wakeup);
    mp_mutex_unlock(&p->lock);
}

#define OPT_BASE_STRUCT struct priv

const struct ao_driver audio_out_audiotrack = {
    .description = "Android AudioTrack audio output",
    .name      = "audiotrack",
    .init      = init,
    .uninit    = uninit,
    .reset     = stop,
    .start     = start,
    .set_pause = set_pause,"""

OPENSLES_OLD = """static int init(struct ao *ao)
{
    struct priv *p = ao->priv;"""

OPENSLES_NEW = """static int init(struct ao *ao)
{
    if (af_fmt_is_spdif(ao->format))
        return -1;
    struct priv *p = ao->priv;"""


def digest(data):
    return hashlib.sha256(data).hexdigest()


def replace_once(data, old, new, path):
    old_bytes = old.encode()
    if data.count(old_bytes) != 1:
        raise RuntimeError("Embed sub overlay patch anchor differs: " + path)
    return data.replace(old_bytes, new.encode(), 1)


def patch_subtitle_cache(original):
    """Reuse mpv's sparse packet queues for unselected network MKV text tracks."""
    data = b"/* Modified 2026-12-30 by kvelzer for mpvTV: bounded subtitle track switching. */\n" + original

    def change(old, new):
        nonlocal data
        data = replace_once(data, old, new, "demux/demux.c: " + old.splitlines()[0])

    change("    bool using_network_cache_opts;", """    bool using_network_cache_opts;
    int retained_subs;""")
    change("    bool selected;          // user wants packets from this stream", """    bool retain_sub;        // passive packet collection, never a decoder request
    bool selected;          // user wants packets from this stream""")
    change("    uint64_t tail_cum_pos;  // cumulative size including tail packet", """    uint64_t tail_cum_pos;  // cumulative size including tail packet
    bool sub_gap;           // incomplete coverage until a fresh range
    double sub_lost_end;    // latest end of any evicted subtitle""")
    change("    queue->head = dp->next;", """    if (queue->ds->retain_sub) {
        double end = dp->pts != MP_NOPTS_VALUE && dp->duration > 0
                   ? dp->pts + dp->duration : INFINITY;
        queue->sub_lost_end = MPMAX(queue->sub_lost_end, end);
    }
    queue->head = dp->next;""")
    change("    queue->head = queue->tail = NULL;", """    queue->head = queue->tail = NULL;
    queue->sub_gap = false;
    queue->sub_lost_end = MP_NOPTS_VALUE;""")

    anchor = "static void update_stream_selection_state(struct demux_internal *in,"
    change(anchor, """// Passive packets have no reader_head. They count against the existing
// back buffer and can be evicted by prune_old_packets like any other data.
static bool sub_fits(struct demux_queue *q, size_t extra)
{
    struct demux_internal *in = q->ds->in;
    if (!q->ds->retain_sub || q->sub_gap || !in->seekable_cache ||
        in->back_demuxing || q->range != in->current_range)
        return false;
    size_t limit = MPMIN(in->max_bytes_bw / 8, 1024 * 1024) / in->retained_subs;
    uint64_t bytes = q->head ? q->tail_cum_pos - q->head->cum_pos : 0;
    return bytes + q->index_size * sizeof(*q->index) + extra <= limit;
}

static void discard_passive_sub(struct demux_queue *q)
{
    clear_queue(q);
    q->sub_gap = true;
}

""" + anchor)
    change("""    ds->eof = false;
    ds->refreshing = false;

    // We still have""", """    if (ds->retain_sub && ds->refreshing)
        ds->queue->sub_gap = true;
    ds->eof = false;
    ds->refreshing = false;

    // We still have""")
    change("""        if (!ds->selected)
            clear_queue(range->streams[ds->index]);""", """        if (!ds->selected) {
            struct demux_queue *q = range->streams[ds->index];
            if (!ds->retain_sub)
                clear_queue(q);
            else if (!sub_fits(q, 0))
                discard_passive_sub(q);
        }""")
    # Keep inactive tracks out of range joins and resume seeks. A join can
    # bridge a hole in a sparse queue without a matching overlap packet.
    change("""        if (!ds->global_correct_pos && !ds->global_correct_dts) {""", """        if (ds->retain_sub && !ds->selected)
            continue;
        if (!ds->global_correct_pos && !ds->global_correct_dts) {""")
    change("        // First new packet that is appended to the current range.", """        if (ds->retain_sub && !ds->selected) {
            discard_passive_sub(q1);
            continue;
        }
        if (ds->retain_sub)
            q1->sub_gap = true;
        // First new packet that is appended to the current range.""")
    change("            // Remove all packets which cannot be involved in seeking.", """            if (queue->ds->retain_sub && !queue->ds->selected)
                discard_passive_sub(queue);
            // Remove all packets which cannot be involved in seeking.""")
    change("        struct demux_packet *target = find_seek_target(queue, pts, flags);", """        if (ds->retain_sub && !ds->selected)
            continue;
        struct demux_packet *target = find_seek_target(queue, pts, flags);""")

    change("    // In case the cache was reduced in size.", """    // Apply live buffer reductions to idle tracks as well.
    if (in->retained_subs) {
        for (int n = 0; n < in->num_streams; n++) {
            struct demux_stream *ds = in->streams[n]->ds;
            if (ds->retain_sub && !ds->selected && !sub_fits(ds->queue, 0))
                discard_passive_sub(ds->queue);
        }
    }

    // In case the cache was reduced in size.""")
    # The MKV reader consults this under the lock for each block and also
    # when computing seek preroll. Do not change the latter or user seeks.
    change("    r = stream->ds->selected;", """    struct demux_stream *ds = stream->ds;
    r = ds->selected || (ds->retain_sub && !ds->queue->sub_gap &&
                         ds->in->seeking_in_progress == MP_NOPTS_VALUE);""")
    change("""        update_opts(demuxer);

        demux_update(demuxer, MP_NOPTS_VALUE);""", """        update_opts(demuxer);

        // Only independent text cues in top-level seekable network MKV.
        // Never start extra streams, decoders, or bitmap decompression.
        if (desc == &demuxer_desc_matroska && demuxer->is_network &&
            demuxer->seekable && !demuxer->partially_seekable &&
            in->can_cache && in->seekable_cache && in->max_bytes_bw) {
            for (int n = 0; n < in->num_streams && in->retained_subs < 8; n++) {
                struct sh_stream *sh = in->streams[n];
                if (sh->type != STREAM_SUB)
                    continue;
                const char *c = sh->codec->codec;
                if (strcmp(c, "subrip") && strcmp(c, "ass") &&
                    strcmp(c, "webvtt") && strcmp(c, "webvtt-webm"))
                    continue;
                sh->ds->retain_sub = true;
                in->retained_subs++;
            }
        }

        demux_update(demuxer, MP_NOPTS_VALUE);""")

    # Add only to the cache. Don't advance demux_ts, signal a reader, write
    # a disk cache file or touch the recorder on behalf of an inactive track.
    change("""    in->after_seek = false;
    in->after_seek_to_start = false;

    double ts = dp->dts""", """    if (ds->retain_sub && !ds->selected) {
        struct demux_queue *q = ds->queue;
        size_t bytes = demux_packet_estimate_total_size(dp);
        if (in->seeking || q->sub_gap) {
            talloc_free(dp);
            return;
        }
        if (!dp->keyframe || dp->pts == MP_NOPTS_VALUE || dp->pos < 0 ||
            (q->tail && dp->pos <= q->last_pos) ||
            !sub_fits(q, bytes) || (q->tail && dp->pts < q->tail->pts)) {
            discard_passive_sub(q);
            talloc_free(dp);
            return;
        }
        dp->cum_pos = q->tail_cum_pos;
        q->tail_cum_pos += bytes;
        in->total_bytes += bytes;
        if (q->tail)
            q->tail->next = dp;
        else
            q->head = dp;
        q->tail = dp;
        q->last_ts = dp->pts;
        q->last_pos = dp->pos;
        q->last_dts = dp->dts;
        q->correct_dts = false; // Matroska subtitle DTS is typically unset.
        adjust_seek_range_on_packet(ds, dp);
        if (!sub_fits(q, 0)) // index growth is charged to the same budget
            discard_passive_sub(q);
        else
            prune_old_packets(in);
        return;
    }

    in->after_seek = false;
    in->after_seek_to_start = false;

    double ts = dp->dts""")

    anchor = "// Called locked.\nstatic void refresh_track("
    change(anchor, """// player/loadfile.c subtracts 10 s for subtitle preroll. Rewind only
// the subtitle reader. A short range after a seek is usable if the cue
// at the playback position is already present. Otherwise require coverage
// of the preroll, including when there are no cues in the interval.
static bool resume_cached_sub(struct demux_stream *ds, double ref_pts)
{
    struct demux_internal *in = ds->in;
    struct demux_queue *q = ds->queue;
    if (!ds->retain_sub || !sub_fits(q, 0) || in->seeking || in->after_seek ||
        ds->eager || ref_pts == MP_NOPTS_VALUE ||
        q->range->seek_start == MP_NOPTS_VALUE)
        return false;

    double now = ref_pts + 10.0;
    if (q->sub_lost_end > now || now < q->range->seek_start)
        return false;
    bool covered = q->range->is_bof || q->range->seek_start <= ref_pts;
    struct demux_packet *first = NULL;
    for (struct demux_packet *p = q->head; p; p = p->next) {
        if (!first && (p->pts >= ref_pts || p->duration <= 0 ||
                       p->pts + p->duration > now))
            first = p;
        if (p->pts > now)
            break;
        if (p->pts + p->duration > now)
            covered = true;
    }
    if (!covered)
        return false;
    ds->reader_head = first;
    ds->base_ts = first ? first->pts : MP_NOPTS_VALUE;
    MP_VERBOSE(in, "using cached subtitle track %d\\n", ds->index);
    return true;
}

""" + anchor)
    change("    if (in->back_demuxing)\n        ds->back_seek_pos = ref_pts;", """    if (resume_cached_sub(ds, ref_pts))
        return;

    if (in->back_demuxing)
        ds->back_seek_pos = ref_pts;""")
    return data


def expected(source):
    spdif_record = json.loads((source / "mpvtv-spdif-passthrough.json").read_bytes())
    expected_upstream = dict(UPSTREAM)
    expected_upstream["audio/out/ao_audiotrack.c"] = spdif_record["derived_files"]["audio/out/ao_audiotrack.c"]
    originals = {name: (source / name).read_bytes() for name in expected_upstream}
    for name, checksum in expected_upstream.items():
        if digest(originals[name]) != checksum:
            raise RuntimeError("Pinned embed sub overlay input differs: " + name)

    vo_embed = b"/* Modified 2026-12-29 by kvelzer for mpvTV: MediaCodec embed RGBA subtitle overlay. */\n" + originals["video/out/vo_mediacodec_embed.c"]
    vo_embed = replace_once(
        vo_embed,
        """#include <libavcodec/mediacodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/hwcontext_mediacodec.h>

#include "common/common.h"
#include "vo.h"
#include "video/mp_image.h"
#include "video/hwdec.h\"""",
        VO_EMBED_HEADER,
        "video/out/vo_mediacodec_embed.c:header",
    )
    vo_embed = replace_once(vo_embed, PRIV_OLD, PRIV_NEW, "video/out/vo_mediacodec_embed.c:priv")
    vo_embed = replace_once(vo_embed, PREINIT_OLD, PREINIT_NEW, "video/out/vo_mediacodec_embed.c:preinit")
    vo_embed = replace_once(vo_embed, DRAW_OLD, DRAW_NEW, "video/out/vo_mediacodec_embed.c:draw_frame")
    vo_embed = replace_once(vo_embed, CONTROL_OLD, CONTROL_NEW, "video/out/vo_mediacodec_embed.c:control")
    vo_embed = replace_once(vo_embed, UNINIT_OLD, UNINIT_NEW, "video/out/vo_mediacodec_embed.c:uninit")

    vo_c = b"/* Modified 2026-12-29 by kvelzer for mpvTV: VO_CAP_NORETAIN paused subtitle redraw handling. */\n" + replace_once(originals["video/out/vo.c"], VO_C_OLD, VO_C_NEW, "video/out/vo.c:do_redraw")

    ao_at = b"/* Modified 2026-12-29 by kvelzer for mpvTV: lock-safe AudioTrack pause/stop and 8-ch HBR mask. */\n#include <string.h>\n" + originals["audio/out/ao_audiotrack.c"]
    ao_at = replace_once(ao_at, AUDIOTRACK_PRIV_OLD, AUDIOTRACK_PRIV_NEW, "audio/out/ao_audiotrack.c:priv")
    ao_at = replace_once(ao_at, AUDIOTRACK_THREAD_OLD, AUDIOTRACK_THREAD_NEW, "audio/out/ao_audiotrack.c:ao_thread")
    ao_at = replace_once(ao_at, AUDIOTRACK_HBR_OLD, AUDIOTRACK_HBR_NEW, "audio/out/ao_audiotrack.c:hbr_mask")
    ao_at = replace_once(ao_at, AUDIOTRACK_CTRL_OLD, AUDIOTRACK_CTRL_NEW, "audio/out/ao_audiotrack.c:ctrl")

    ao_sl = b"/* Modified 2026-12-29 by kvelzer for mpvTV: reject SPDIF passthrough in OpenSL ES. */\n" + replace_once(originals["audio/out/ao_opensles.c"], OPENSLES_OLD, OPENSLES_NEW, "audio/out/ao_opensles.c:init")

    patched = {
        "demux/demux.c": patch_subtitle_cache(originals["demux/demux.c"]),
        "video/out/vo_mediacodec_embed.c": vo_embed,
        "video/out/vo.c": vo_c,
        "audio/out/ao_audiotrack.c": ao_at,
        "audio/out/ao_opensles.c": ao_sl,
    }
    return {
        "kind": "mediacodec_embed_sub_overlay_and_audiotrack_tv",
        "generator_sha256": digest(Path(__file__).read_bytes()),
        "upstream_files": expected_upstream,
        "derived_files": {name: digest(data) for name, data in patched.items()},
    }, patched


def prepare(source, directory):
    if directory.exists():
        return verify(source, directory)
    record, patched = expected(source)
    temporary = directory.with_name(directory.name + ".preparing")
    if temporary.exists():
        shutil.rmtree(temporary)
    shutil.copytree(source, temporary, symlinks=True)
    for name, data in patched.items():
        (temporary / name).write_bytes(data)
    (temporary / RECORD).write_text(json.dumps(record, indent=2) + "\n")
    verify(source, temporary)
    temporary.rename(directory)
    return record


def verify(source, directory):
    record, patched = expected(source)
    if json.loads((directory / RECORD).read_bytes()) != record:
        raise RuntimeError("Embed sub overlay derivation record differs")
    inventory = {path.relative_to(source): path for path in source.rglob("*")
                 if path.is_file() or path.is_symlink()}
    entries = {path.relative_to(directory) for path in directory.rglob("*")
               if path.is_file() or path.is_symlink()}
    if entries != set(inventory) | {Path(RECORD)}:
        raise RuntimeError("Embed sub overlay derivation inventory differs")
    for name, original in inventory.items():
        derived = directory / name
        if original.is_symlink():
            matches = derived.is_symlink() and derived.readlink() == original.readlink()
        else:
            expected_bytes = patched.get(name.as_posix())
            if expected_bytes is None:
                expected_bytes = original.read_bytes()
            matches = not derived.is_symlink() and derived.read_bytes() == expected_bytes
        if not matches:
            raise RuntimeError("Derived embed sub overlay input differs: " + str(name))
    return record
