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
3. ao_audiotrack.c: lock-safe stop()/set_pause(), monotonic PCM timestamps, 0-byte underrun wait, and
   8-channel HBR IEC61937 channel mask for TrueHD / DTS-HD MA.
4. ao_opensles.c: reject SPDIF passthrough formats early.
5. demux.c, demux.h, packet.h and demux_mkv.c: reuse bounded network track queues.
"""

import hashlib
import json
from pathlib import Path
import shutil

DIRECTORY = "mpv-embed-sub-overlay"
RECORD = "mpvtv-embed-sub-overlay.json"
UPSTREAM = {
    "demux/packet.h": "1ce045fdf13cc42203a181d94e19ccc13a64bf1d75ebac1888976758273139d7",
    "demux/demux.h": "6613229f9c30e7f49f66f971492b6891461c2196592472c9e36e1268491ef59d",
    "demux/demux_mkv.c": "a046d1c3e60f937f95aad5240e46ea0d5078d57d84f3036a4224635a333e9d7a",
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
#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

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

/* MPVTV_OVERLAY_BLEND_BEGIN */
static inline unsigned div255_round(unsigned p)
{
    /* Exact identity for all p = a * b with a, b in [0, 255]: matches (p + 127u) / 255u. */
    unsigned t = p + 128u;
    return (t + (t >> 8)) >> 8;
}

static inline uint32_t blend_premul_packed(uint32_t dst, uint32_t src_px)
{
    unsigned sa = src_px >> 24;
    if (sa == 0)
        return dst;
    if (sa == 255u || dst == 0)
        return src_px;
    unsigned inv = 255u - sa;
    /* inv <= 254 => max lane is 255 * 254 + 128 = 64898 (0xFD82); adding (>>8) yields <= 0xFE7F (no carry). */
    uint32_t rb = (dst & 0x00FF00FFu) * inv + 0x00800080u;
    rb = ((rb + ((rb >> 8) & 0x00FF00FFu)) >> 8) & 0x00FF00FFu;
    uint32_t ga = ((dst >> 8) & 0x00FF00FFu) * inv + 0x00800080u;
    ga = ((ga + ((ga >> 8) & 0x00FF00FFu)) >> 8) & 0x00FF00FFu;
    unsigned or_ = (src_px & 0xFFu) + (rb & 0xFFu);
    unsigned og  = ((src_px >> 8) & 0xFFu) + (ga & 0xFFu);
    unsigned ob  = ((src_px >> 16) & 0xFFu) + (rb >> 16);
    unsigned oa  = sa + (ga >> 16);
    if (or_ > 255u) or_ = 255u;
    if (og  > 255u) og  = 255u;
    if (ob  > 255u) ob  = 255u;
    if (oa  > 255u) oa  = 255u;
    return or_ | (og << 8) | (ob << 16) | (oa << 24);
}

static inline uint32_t blend_premul_rgba(uint32_t dst, unsigned sr, unsigned sg, unsigned sb, unsigned sa)
{
    if (sa == 0)
        return dst;
    uint32_t src_px = (sr & 0xFFu) | ((sg & 0xFFu) << 8) | ((sb & 0xFFu) << 16) | ((sa & 0xFFu) << 24);
    return blend_premul_packed(dst, src_px);
}

#if defined(__ARM_NEON) || defined(__aarch64__)
static inline uint8x8_t div255_round_u16_to_u8(uint16x8_t p)
{
    uint16x8_t t = vaddq_u16(p, vdupq_n_u16(128));
    uint16x8_t r = vshrq_n_u16(vaddq_u16(t, vshrq_n_u16(t, 8)), 8);
    return vmovn_u16(r);
}
#endif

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
        int span = x1 - x0;
        int sx_off = x0 - part->x;
        for (int dy = y0; dy < y1; dy++) {
            const uint8_t *src_row = src_base + (size_t)(dy - part->y) * (size_t)part->stride + (size_t)sx_off * 4u;
            uint32_t *dst = dst_bits + (size_t)dy * (size_t)dst_stride_px + x0;
            int i = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
            uint8x8_t v_255 = vdup_n_u8(255);
            while (i + 8 <= span) {
                uint8x8x4_t s = vld4_u8(src_row + (size_t)i * 4u);
                uint8x8_t sa = s.val[3];
                if (vget_lane_u64(vreinterpret_u64_u8(sa), 0) == 0) {
                    i += 8;
                    continue;
                }
                uint8x8x4_t d = vld4_u8((const uint8_t *)(dst + i));
                uint8x8_t inv = vsub_u8(v_255, sa);
                uint8x8_t nonzero = vtst_u8(sa, sa);
                uint8x8_t sr = vand_u8(s.val[2], nonzero);
                uint8x8_t sg = vand_u8(s.val[1], nonzero);
                uint8x8_t sb = vand_u8(s.val[0], nonzero);
                uint8x8x4_t out;
                out.val[0] = vqadd_u8(sr, div255_round_u16_to_u8(vmull_u8(d.val[0], inv)));
                out.val[1] = vqadd_u8(sg, div255_round_u16_to_u8(vmull_u8(d.val[1], inv)));
                out.val[2] = vqadd_u8(sb, div255_round_u16_to_u8(vmull_u8(d.val[2], inv)));
                out.val[3] = vqadd_u8(sa, div255_round_u16_to_u8(vmull_u8(d.val[3], inv)));
                vst4_u8((uint8_t *)(dst + i), out);
                i += 8;
            }
#endif
            for (; i < span; i++) {
                uint32_t px;
                memcpy(&px, src_row + (size_t)i * 4u, 4);
                unsigned sa = px >> 24;
                if (!sa) continue;
                uint32_t spx = ((px >> 16) & 0xFFu) | (px & 0xFF00FF00u) | ((px & 0xFFu) << 16);
                dst[i] = blend_premul_packed(dst[i], spx);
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
    int span = x1 - x0;
    int sx_off = x0 - part->x;
    const uint8_t *src_base = (const uint8_t *)part->bitmap;
#if defined(__ARM_NEON) || defined(__aarch64__)
    uint8x8_t v_cr = vdup_n_u8((uint8_t)cr);
    uint8x8_t v_cg = vdup_n_u8((uint8_t)cg);
    uint8x8_t v_cb = vdup_n_u8((uint8_t)cb);
    uint8x8_t v_ca = vdup_n_u8((uint8_t)ca);
    uint8x8_t v_255 = vdup_n_u8(255);
#endif
    for (int dy = y0; dy < y1; dy++) {
        const uint8_t *src = src_base + (size_t)(dy - part->y) * (size_t)part->stride + sx_off;
        uint32_t *dst = dst_bits + (size_t)dy * (size_t)dst_stride_px + x0;
        int i = 0;
#if defined(__ARM_NEON) || defined(__aarch64__)
        while (i + 8 <= span) {
            uint64_t m8;
            memcpy(&m8, src + i, 8);
            if (m8 == 0) {
                i += 8;
                continue;
            }
            uint8x8_t mask = vld1_u8(src + i);
            uint8x8_t sa = (ca == 255u) ? mask : div255_round_u16_to_u8(vmull_u8(mask, v_ca));
            uint8x8_t sr = div255_round_u16_to_u8(vmull_u8(sa, v_cr));
            uint8x8_t sg = div255_round_u16_to_u8(vmull_u8(sa, v_cg));
            uint8x8_t sb = div255_round_u16_to_u8(vmull_u8(sa, v_cb));
            uint8x8x4_t d = vld4_u8((const uint8_t *)(dst + i));
            uint8x8_t inv = vsub_u8(v_255, sa);
            uint8x8x4_t out;
            out.val[0] = vqadd_u8(sr, div255_round_u16_to_u8(vmull_u8(d.val[0], inv)));
            out.val[1] = vqadd_u8(sg, div255_round_u16_to_u8(vmull_u8(d.val[1], inv)));
            out.val[2] = vqadd_u8(sb, div255_round_u16_to_u8(vmull_u8(d.val[2], inv)));
            out.val[3] = vqadd_u8(sa, div255_round_u16_to_u8(vmull_u8(d.val[3], inv)));
            vst4_u8((uint8_t *)(dst + i), out);
            i += 8;
        }
#else
        while (i + 8 <= span) {
            uint64_t m8;
            memcpy(&m8, src + i, 8);
            if (m8 == 0) {
                i += 8;
                continue;
            }
            for (int k = 0; k < 8; k++) {
                unsigned mask = src[i + k];
                if (!mask) continue;
                unsigned sa = (ca == 255u) ? mask : div255_round(ca * mask);
                if (!sa) continue;
                unsigned sr = div255_round(cr * sa);
                unsigned sg = div255_round(cg * sa);
                unsigned sb = div255_round(cb * sa);
                uint32_t spx = sr | (sg << 8) | (sb << 16) | (sa << 24);
                dst[i + k] = blend_premul_packed(dst[i + k], spx);
            }
            i += 8;
        }
#endif
        for (; i < span; i++) {
            unsigned mask = src[i];
            if (!mask) continue;
            unsigned sa = (ca == 255u) ? mask : div255_round(ca * mask);
            if (!sa) continue;
            unsigned sr = div255_round(cr * sa);
            unsigned sg = div255_round(cg * sa);
            unsigned sb = div255_round(cb * sa);
            uint32_t spx = sr | (sg << 8) | (sb << 16) | (sa << 24);
            dst[i] = blend_premul_packed(dst[i], spx);
        }
    }
}
/* MPVTV_OVERLAY_BLEND_END */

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

AUDIOTRACK_CLOCK = """/* Modified 2027-01-01 by kvelzer for mpvTV: match the AudioTimestamp clock. */
#include <time.h>

// AudioTimestamp.nanoTime uses CLOCK_MONOTONIC, whereas mp_raw_time_ns()
// can use CLOCK_MONOTONIC_RAW. Only the polling interval uses mpv time.
static bool estimate_pcm_position(uint32_t *pos, int64_t stamp, int rate)
{
    struct timespec ts;
    if (stamp <= 0 || rate <= 0 || clock_gettime(CLOCK_MONOTONIC, &ts) != 0)
        return false;

    const int64_t second = 1000000000;
    int64_t now = (int64_t)ts.tv_sec * second + ts.tv_nsec;
    // Allow one second of jitter beyond the stable three-second poll.
    if (stamp > now || now - stamp > 4 * second)
        return false;

    // AudioTrack positions wrap modulo 2^32, including during extrapolation.
    *pos += (uint32_t)((now - stamp) * rate / second);
    return true;
}

"""

AUDIOTRACK_POSITION_OLD = """        uint32_t fpos = pos;
        int64_t time = MP_JNI_GET_LONG(p->timestamp, AudioTimestamp.nanoTime);
        if (time == 0)
            fpos = pos = 0;
        if (fpos != 0 && time != 0 && state == AudioTrack.PLAYSTATE_PLAYING) {
            double diff = (double)(now - time) / 1e9;
            pos += diff * ao->samplerate;
        }
        //MP_VERBOSE(ao, "position = %u via getTimestamp (state = %d / fpos= %u / time= %"PRId64")\\n", pos, state, fpos, time);
    } else {"""

AUDIOTRACK_POSITION_NEW = """        int64_t stamp = MP_JNI_GET_LONG(p->timestamp, AudioTimestamp.nanoTime);
        if (state == AudioTrack.PLAYSTATE_PLAYING &&
            (!pos || !estimate_pcm_position(&pos, stamp, ao->samplerate))) {
            // Use the ordinary playback head and retry on the next write.
            p->timestamp_set = false;
            p->timestamp_fetched = 0;
        }
    }
    if (!p->timestamp_set) {"""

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
        // A pre-pause timestamp cannot account for time spent paused.
        p->timestamp_set = false;
        p->timestamp_fetched = 0;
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


def patch_mkv_gap(original):
    anchor = "static int demux_mkv_read_cues(demuxer_t *demuxer)"
    helper = """// Called under the demux lock outside low-level seeks. The file cue
// table is finalized during open or seek. Never inspect a growing index.
bool mpvtv_mkv_sub_gap(struct demuxer *demuxer, int track, double now)
{
    struct mkv_demuxer *mkv = demuxer->priv;
    if (!mkv->index_complete || !mkv->index_has_durations)
        return false;

    // Bound the work done while holding the demux lock on a track switch.
    if (mkv->num_indexes > 262144)
        return false;
    bool indexed = false;
    for (size_t i = 0; i < mkv->num_indexes; i++) {
        const struct mkv_index *cue = &mkv->indexes[i];
        if (cue->tnum != track)
            continue;
        if (cue->timecode < 0 || cue->duration <= 0)
            return false;
        indexed = true;
        double start = (double)cue->timecode * mkv->tc_scale / 1e9;
        double end = start + (double)cue->duration * mkv->tc_scale / 1e9;
        if (start <= now && end >= now)
            return false;
    }
    return indexed;
}

"""
    return (b"/* Modified 2026-12-30 by kvelzer for mpvTV: check indexed subtitle gaps. */\n"
            + replace_once(original, anchor, helper + anchor, "demux/demux_mkv.c: cue lookup"))


def patch_track_cache(original):
    """Reuse compressed audio and subtitle packets in the network demux cache."""
    data = b"/* Modified 2026-12-31, 2027-01-02 by kvelzer for mpvTV: share bounded audio and subtitle history. */\n" + original

    def change(old, new):
        nonlocal data
        data = replace_once(data, old, new, "demux/demux.c: " + old.splitlines()[0])

    change("    bool using_network_cache_opts;", """    bool using_network_cache_opts;
    struct demux_stream *passive[64];
    int retained_tracks;
    int text_tracks;
    int audio_tracks;
    int bitmap_tracks;
    bool trim_passive_pending;""")
    change("    bool selected;          // user wants packets from this stream", """    // Passive collection never starts a decoder.
    enum { KEEP_NONE, KEEP_TEXT, KEEP_PGS, KEEP_DVB, KEEP_DVD,
           KEEP_STATEFUL, KEEP_AUDIO } retention;
    bool selected;          // user wants packets from this stream""")
    change("    uint64_t tail_cum_pos;  // cumulative size including tail packet", """    uint64_t tail_cum_pos;  // cumulative size including tail packet
    bool sub_pruned;
    bool track_gap;           // incomplete coverage until a fresh range
    bool track_capped;        // retained prefix intact up to capped_ts
    bool track_resuming;      // skip only previously cached file positions
    double sub_lost_end;    // latest end of any evicted subtitle
    double capped_ts;       // latest demuxed timestamp covered before capping
    double max_sub_reorder; // max observed backward PTS step on subtitle stream""")
    change("static void prune_old_packets(struct demux_internal *in);", """static void prune_old_packets(struct demux_internal *in);
static void initiate_refresh_seek(struct demux_internal *in,
                                  struct demux_stream *stream,
                                  double start_ts);
static void mark_stream_eof(struct demux_stream *ds);""")
    change("    queue->head = dp->next;", """    if (queue->ds->retention == KEEP_TEXT) {
        double end = dp->pts != MP_NOPTS_VALUE && dp->duration > 0
                   ? dp->pts + dp->duration : INFINITY;
        queue->sub_lost_end = MPMAX(queue->sub_lost_end, end);
    } else if (queue->ds->retention && queue->ds->type == STREAM_SUB) {
        // Lost bitmap state is recoverable only at a new restart.
        queue->sub_pruned = true;
    }
    queue->head = dp->next;""")
    change("    queue->head = queue->tail = NULL;", """    queue->head = queue->tail = NULL;
    queue->sub_pruned = false;
    queue->track_gap = false;
    queue->track_capped = false;
    queue->track_resuming = false;
    queue->sub_lost_end = MP_NOPTS_VALUE;
    queue->capped_ts = MP_NOPTS_VALUE;
    queue->max_sub_reorder = 0;""")

    anchor = "static void update_stream_selection_state(struct demux_internal *in,"
    change(anchor, """/* MPVTV_TRACK_CACHE_HELPERS_BEGIN */
// Passive packets have no reader_head. They count against the existing
// back buffer and can be evicted by prune_old_packets like any other data.
static void discard_passive_track(struct demux_queue *q)
{
    assert(!q->ds->selected);
    clear_queue(q);
    q->track_gap = true;
}

static uint64_t track_bytes(struct demux_queue *q)
{
    uint64_t bytes = q->head ? q->tail_cum_pos - q->head->cum_pos : 0;
    return bytes + q->index_size * sizeof(*q->index);
}

static uint64_t track_total_bytes(struct demux_stream *ds)
{
    uint64_t bytes = 0;
    struct demux_internal *in = ds->in;
    for (int i = 0; i < in->num_ranges; i++)
        bytes += track_bytes(in->ranges[i]->streams[ds->index]);
    return bytes;
}

static void discard_passive_stream_all_ranges(struct demux_stream *ds)
{
    assert(!ds->selected);
    struct demux_internal *in = ds->in;
    for (int i = 0; i < in->num_ranges; i++)
        discard_passive_track(in->ranges[i]->streams[ds->index]);
}

static double active_play_ts(struct demux_internal *in)
{
    double ts = MP_NOPTS_VALUE;
    for (int n = 0; n < in->num_streams; n++) {
        struct demux_stream *ds = in->streams[n]->ds;
        if (ds->selected && ds->eager && ds->base_ts != MP_NOPTS_VALUE)
            ts = MP_PTS_MIN(ts, ds->base_ts);
    }
    return ts;
}

static bool range_started_at_bof(struct demux_cached_range *range)
{
    bool any = false;
    for (int n = 0; n < range->num_streams; n++) {
        struct demux_queue *q = range->streams[n];
        if (q->ds->selected && q->ds->eager) {
            any = true;
            if (!q->is_bof)
                return false;
        }
    }
    return any;
}

static void refresh_pruned_queue_start(struct demux_queue *q)
{
    q->keyframe_first = q->head;
    while (q->keyframe_first && !q->keyframe_first->keyframe)
        q->keyframe_first = q->keyframe_first->next;
    if (q->seek_start != MP_NOPTS_VALUE)
        q->last_pruned = q->seek_start;
    double kf_min;
    compute_keyframe_times(q->keyframe_first, &kf_min, NULL);
    q->seek_start = kf_min != MP_NOPTS_VALUE
                  ? kf_min + q->ds->sh->seek_preroll : MP_NOPTS_VALUE;
}

// Trim already-played packets strictly behind current playback from an
// inactive queue so live track switches at play_ts stay covered.
static uint64_t prune_passive_head(struct demux_queue *q, double play_ts,
                                   uint64_t need)
{
    struct demux_stream *ds = q->ds;
    if (ds->selected || ds->reader_head || !q->head ||
        play_ts == MP_NOPTS_VALUE || !need)
        return 0;

    uint64_t before = track_bytes(q);
    bool pruned = false;
    if (ds->retention == KEEP_AUDIO) {
        double cutoff = play_ts - 2.0 - ds->sh->seek_preroll;
        while (q->head && q->head->next && before - track_bytes(q) < need) {
            double pts = q->head->pts;
            if (pts == MP_NOPTS_VALUE || pts >= cutoff)
                break;
            remove_head_packet(q);
            pruned = true;
        }
    } else if (ds->retention == KEEP_TEXT) {
        double cutoff = play_ts - 10.0;
        while (q->head && before - track_bytes(q) < need) {
            struct demux_packet *dp = q->head;
            if (dp->pts == MP_NOPTS_VALUE || dp->duration <= 0 ||
                dp->pts + dp->duration >= cutoff)
                break;
            remove_head_packet(q);
            pruned = true;
        }
    } else if (ds->type == STREAM_SUB) {
        struct demux_packet *keep_restart = NULL;
        for (struct demux_packet *p = q->head; p; p = p->next) {
            if (p->pts != MP_NOPTS_VALUE && p->pts <= play_ts && p->track_restart)
                keep_restart = p;
        }
        while (keep_restart && q->head && q->head != keep_restart &&
               before - track_bytes(q) < need) {
            remove_head_packet(q);
            pruned = true;
        }
    }
    if (pruned)
        refresh_pruned_queue_start(q);
    uint64_t after = track_bytes(q);
    return before > after ? before - after : 0;
}

// Trim far-future packets from an inactive audio queue so a newly deselected
// stream fits inside its remaining pool budget as a capped prefix.
static bool trim_passive_tail(struct demux_queue *q, uint64_t max_bytes,
                              double play_ts)
{
    struct demux_stream *ds = q->ds;
    if (ds->selected || ds->reader_head || ds->retention != KEEP_AUDIO ||
        !q->head || !q->correct_pos)
        return false;
    uint64_t index_bytes = q->index_size * sizeof(*q->index);
    if (max_bytes <= index_bytes)
        return false;

    struct demux_packet *new_tail = NULL;
    struct demux_packet *last_kf = NULL;
    for (struct demux_packet *dp = q->head; dp; dp = dp->next) {
        uint64_t next_cum = dp->next ? dp->next->cum_pos : q->tail_cum_pos;
        uint64_t kept = (next_cum - q->head->cum_pos) + index_bytes;
        if (kept > max_bytes)
            break;
        new_tail = dp;
        if (dp->keyframe)
            last_kf = dp;
    }
    if (!new_tail || !new_tail->next || !last_kf ||
        new_tail->pts == MP_NOPTS_VALUE ||
        (play_ts != MP_NOPTS_VALUE && new_tail->pts <= play_ts + 2.0))
        return false;

    uint64_t new_tail_cum = new_tail->next->cum_pos;
    while (q->num_index > 0 &&
           QUEUE_INDEX_ENTRY(q, q->num_index - 1).pkt->cum_pos > new_tail->cum_pos)
        q->num_index--;

    struct demux_packet *cut = new_tail->next;
    new_tail->next = NULL;
    while (cut) {
        struct demux_packet *dn = cut->next;
        talloc_free(cut);
        cut = dn;
    }
    ds->in->total_bytes -= q->tail_cum_pos - new_tail_cum;
    q->tail = new_tail;
    q->tail_cum_pos = new_tail_cum;
    q->last_pos = new_tail->pos;
    q->last_dts = new_tail->dts;
    q->last_ts = new_tail->pts;
    q->is_eof = false;
    q->keyframe_latest = last_kf;
    q->seek_end = new_tail->pts;
    q->track_capped = true;
    q->capped_ts = new_tail->pts;
    return true;
}

static uint64_t passive_budget_info(struct demux_queue *q, size_t extra,
                                    uint64_t *out_total)
{
    struct demux_stream *ds = q->ds;
    struct demux_internal *in = ds->in;
    uint64_t share = in->max_bytes_bw / 8;
    bool text = ds->retention == KEEP_TEXT;
    uint64_t total = extra, borrowed = 0;
    for (int n = 0; n < in->retained_tracks; n++) {
        struct demux_stream *other = in->passive[n];
        if (other != ds && other->selected)
            continue;
        bool other_text = other->retention == KEEP_TEXT;
        if (text != other_text)
            continue;
        for (int i = 0; i < in->num_ranges; i++) {
            uint64_t bytes = track_bytes(in->ranges[i]->streams[other->index]);
            if (other->type == ds->type)
                total += bytes;
            else
                borrowed += bytes;
        }
    }
    uint64_t limit;
    if (text) {
        limit = MPMIN(share, 1024 * 1024);
    } else {
        uint64_t audio_cap = MPMIN(3 * share, 24 * 1024 * 1024);
        uint64_t bitmap_cap = MPMIN(2 * share, 8 * 1024 * 1024);
        uint64_t pool = audio_cap + bitmap_cap;
        uint64_t reserve = 0;
        if (ds->retention == KEEP_AUDIO && in->bitmap_tracks > 0)
            reserve = MPMIN(bitmap_cap / 4, 1024 * 1024);
        else if (ds->retention != KEEP_AUDIO && in->audio_tracks > 0)
            reserve = MPMIN(audio_cap / 4, 2 * 1024 * 1024);
        uint64_t effective_borrowed = MPMAX(borrowed, reserve);
        uint64_t hard_cap = ds->retention == KEEP_AUDIO
                          ? 24 * 1024 * 1024 : 8 * 1024 * 1024;
        limit = MPMIN(hard_cap, pool - MPMIN(pool, effective_borrowed));
    }
    if (out_total)
        *out_total = total;
    return limit;
}

// Reserve text history independently. Audio and bitmap queues may borrow
// each other's unused space within the original combined back-cache cap,
// while trimming dead behind-playback packets before hitting the cap.
static bool track_fits(struct demux_queue *q, size_t extra)
{
    struct demux_stream *ds = q->ds;
    struct demux_internal *in = ds->in;
    if (!ds->retention || !in->seekable_cache || in->back_demuxing ||
        !in->max_bytes_bw)
        return false;
    uint64_t total = 0;
    uint64_t limit = passive_budget_info(q, extra, &total);
    for (int i = 0; !ds->selected && total > limit && i < in->num_ranges; i++) {
        struct demux_queue *old = in->ranges[i]->streams[ds->index];
        if (old == q)
            break;
        total -= track_bytes(old);
        discard_passive_track(old);
    }
    if (!ds->selected && total > limit) {
        double play_ts = active_play_ts(in);
        bool text = ds->retention == KEEP_TEXT;
        for (int n = 0; total > limit && n < in->retained_tracks; n++) {
            struct demux_stream *other = in->passive[n];
            if (other->selected || other->type != ds->type ||
                (other->retention == KEEP_TEXT) != text)
                continue;
            uint64_t freed = prune_passive_head(other->queue, play_ts, total - limit);
            total -= MPMIN(total, freed);
        }
    }
    return !q->track_gap && total <= limit;
}

static void trim_passive_track(struct demux_stream *ds)
{
    if (!ds->retention || ds->selected)
        return;
    struct demux_internal *in = ds->in;
    if (!in->seekable_cache || in->back_demuxing || !in->max_bytes_bw) {
        discard_passive_stream_all_ranges(ds);
        return;
    }
    if (!track_fits(ds->queue, 0)) {
        uint64_t total = 0;
        uint64_t limit = passive_budget_info(ds->queue, 0, &total);
        if (total <= limit)
            return;
        uint64_t own = track_bytes(ds->queue);
        uint64_t others = total > own ? total - own : 0;
        uint64_t avail = limit > others ? limit - others : 0;
        if (!trim_passive_tail(ds->queue, avail, active_play_ts(in)))
            discard_passive_track(ds->queue);
    }
}

static void trim_passive_all(struct demux_internal *in)
{
    if (!in->retained_tracks)
        return;
    if (!in->seekable_cache || in->back_demuxing || !in->max_bytes_bw) {
        for (int n = 0; n < in->retained_tracks; n++) {
            struct demux_stream *ds = in->passive[n];
            if (!ds->selected)
                discard_passive_stream_all_ranges(ds);
        }
        return;
    }
    // Phase 1: Drop older non-current ranges from over-budget passive tracks
    // (oldest range first) before touching current-range packets.
    for (int i = 0; i + 1 < in->num_ranges; i++) {
        for (int n = 0; n < in->retained_tracks; n++) {
            struct demux_stream *ds = in->passive[n];
            if (ds->selected)
                continue;
            struct demux_queue *old = in->ranges[i]->streams[ds->index];
            if (!track_bytes(old))
                continue;
            uint64_t total = 0;
            uint64_t limit = passive_budget_info(ds->queue, 0, &total);
            if (total > limit)
                discard_passive_track(old);
        }
    }
    // Phase 2: Iteratively trim the largest over-budget passive track across
    // all ranges, guaranteeing strict byte reduction on every iteration.
    for (int pass = 0; pass < in->retained_tracks; pass++) {
        struct demux_stream *largest = NULL;
        uint64_t largest_bytes = 0;
        for (int n = 0; n < in->retained_tracks; n++) {
            struct demux_stream *ds = in->passive[n];
            if (ds->selected)
                continue;
            uint64_t own_all = track_total_bytes(ds);
            if (!own_all)
                continue;
            uint64_t total = 0;
            uint64_t limit = passive_budget_info(ds->queue, 0, &total);
            if (total > limit && (!largest || own_all > largest_bytes)) {
                largest = ds;
                largest_bytes = own_all;
            }
        }
        if (!largest)
            break;
        uint64_t before = track_total_bytes(largest);
        trim_passive_track(largest);
        if (track_total_bytes(largest) >= before)
            discard_passive_stream_all_ranges(largest);
    }
}

static bool capped_covers_time(struct demux_queue *q, double now, double margin)
{
    if (!q->track_capped)
        return true;
    if (q->capped_ts == MP_NOPTS_VALUE || now == MP_NOPTS_VALUE)
        return false;
    return now < q->capped_ts - margin - q->max_sub_reorder;
}

static void continue_capped_track(struct demux_internal *in,
                                  struct demux_stream *ds, double target)
{
    struct demux_queue *q = ds->queue;
    if (target == MP_NOPTS_VALUE)
        target = q->capped_ts;
    MP_VERBOSE(in, "continuing capped %s track %d at %f (cap=%f)\\n",
               ds->type == STREAM_AUDIO ? "audio" : "subtitle",
               ds->index, target, q->capped_ts);
    if (target != MP_NOPTS_VALUE)
        initiate_refresh_seek(in, ds, target);

    // Handle single-stream normal_seek (which skips clear_queue in
    // initiate_refresh_seek) and refusal (!refresh_possible or !seekable).
    if (!in->seeking || q->track_capped) {
        struct demuxer *demux = in->d_thread;
        bool seekable = demux->desc->seek && demux->seekable &&
                        !demux->partially_seekable;
        if (in->seeking && q->track_capped) {
            ds_clear_reader_queue_state(ds);
            clear_queue(q);
            update_seek_ranges(in->current_range);
        } else if (seekable && target != MP_NOPTS_VALUE) {
            MP_VERBOSE(in, "falling back to fresh seek for capped track %d at %f\\n",
                       ds->index, target);
            for (int n = 0; n < in->num_streams; n++) {
                struct demux_stream *s = in->streams[n]->ds;
                ds_clear_reader_queue_state(s);
                clear_queue(s->queue);
            }
            update_seek_ranges(in->current_range);
            in->seeking = true;
            in->seek_flags = SEEK_HR;
            in->seek_pts = MPMAX(0.0, target - 1.0);
        } else {
            q->track_capped = false;
            q->capped_ts = MP_NOPTS_VALUE;
            q->max_sub_reorder = 0;
            if (in->eof)
                mark_stream_eof(ds);
        }
    }
}

static bool continue_capped_tracks(struct demux_internal *in)
{
    if (in->seeking || in->back_demuxing || !in->retained_tracks)
        return false;
    double play_ts = active_play_ts(in);
    for (int n = 0; n < in->retained_tracks; n++) {
        struct demux_stream *ds = in->passive[n];
        struct demux_queue *q = ds->queue;
        if (!ds->selected || !q->track_capped || ds->refreshing)
            continue;
        double cur = ds->type == STREAM_AUDIO && ds->base_ts != MP_NOPTS_VALUE
                   ? ds->base_ts : play_ts;
        bool need = (ds->type == STREAM_AUDIO && !ds->reader_head) ||
                    (cur != MP_NOPTS_VALUE && !capped_covers_time(q, cur, 5.0));
        if (need) {
            double target = cur != MP_NOPTS_VALUE ? cur : q->capped_ts;
            continue_capped_track(in, ds, target);
            return true;
        }
    }
    return false;
}

// Both queues collected every block in their respective A/V intervals.
// Sparse streams need not have a packet at the seam. Require reliable
// file positions and reject any lost cues extending into the reused tail.
static bool track_joinable(struct demux_queue *left, struct demux_queue *right)
{
    if (left->ds->refreshing || left->track_gap || right->track_gap ||
        left->track_capped || right->track_capped || !left->correct_pos ||
        !right->correct_pos || right->sub_lost_end > left->range->seek_end)
        return false;
    // Audio must have an exact overlap. Never bridge missing samples.
    if (left->ds->retention == KEEP_AUDIO) {
        if (!left->tail || !right->head)
            return false;
        for (struct demux_packet *p = right->head; p; p = p->next) {
            if (p->pos >= left->last_pos)
                return p->pos == left->last_pos && p->pts == left->tail->pts;
        }
        return false;
    }
    for (struct demux_packet *p = right->head; p; p = p->next) {
        if (p->pos > left->last_pos)
            return true;
        if (p->pos == left->last_pos && left->tail &&
            (p->pts != left->tail->pts || p->duration != left->tail->duration))
            return false;
    }
    return true;
}

// Read only the segment headers needed to find a decoder restart.
// The payload is still in memory here, including for disk-backed playback.
static bool bitmap_restart(struct demux_stream *ds, struct demux_packet *dp)
{
    const uint8_t *p = dp->buffer;
    size_t len = dp->len;
    if (ds->retention == KEEP_PGS) {
        // Presentation composition segment followed by its state byte.
        if (len < 14 || p[0] != 0x16)
            return false;
        size_t size = p[1] * 256u + p[2];
        return size >= 11 && size <= len - 3 && (p[10] >> 6) != 0;
    }
    if (ds->retention == KEEP_DVB) {
        while (len >= 6 && p[0] == 0x0f) {
            size_t size = p[4] * 256u + p[5];
            if (size > len - 6)
                return false;
            if (p[1] == 0x10 && size >= 2) {
                unsigned state = (p[7] >> 2) & 3;
                return state == 1 || state == 2;
            }
            p += size + 6;
            len -= size + 6;
        }
    }
    return ds->retention == KEEP_DVD && dp->keyframe;
}

// A bitmap can use a previous palette, object or page. Replay all packets
// from the last independent composition, including intervening clears.
static bool stateful_coverage(struct demux_queue *q, double now,
                              struct demux_packet **reader)
{
    struct demux_internal *in = q->ds->in;
    bool bof = q->range->is_bof || range_started_at_bof(q->range) ||
               in->after_seek_to_start;
    if (!capped_covers_time(q, now, 1.0))
        return false;
    struct demux_packet *start = bof && !q->sub_pruned ? q->head : NULL;
    double min_pts = MP_NOPTS_VALUE;
    for (struct demux_packet *p = q->head; p; p = p->next) {
        if (p->pts != MP_NOPTS_VALUE)
            min_pts = MP_PTS_MIN(min_pts, p->pts);
        if (p->pts != MP_NOPTS_VALUE && p->pts <= now && p->track_restart)
            start = p;
    }
    if (reader)
        *reader = start;
    if (start)
        return true;
    // A silent preroll followed by an independent picture can also
    // start a fresh decoder. Never skip a dependent composition.
    if (!q->sub_pruned && q->head && min_pts != MP_NOPTS_VALUE && min_pts > now &&
        q->head->track_restart && q->range->seek_start != MP_NOPTS_VALUE &&
        q->range->seek_start <= now - 10.0) {
        if (reader)
            *reader = q->head;
        return true;
    }
    return !q->head && bof && !q->sub_pruned;
}

// mpv synchronizes the reinitialized decoder to the video clock. Give
// it up to 250 ms of compressed preroll and require data past the target.
static bool audio_coverage(struct demux_queue *q, double now,
                           struct demux_packet **reader)
{
    if (q->track_gap || !q->head || q->last_ts < now ||
        q->last_ts == MP_NOPTS_VALUE || !q->correct_pos)
        return false;
    if (!capped_covers_time(q, now, 1.0))
        return false;
    struct demux_packet *p = find_seek_target(q, now - 0.25, 0);
    if (!p || p->pts == MP_NOPTS_VALUE || p->pts > now + 0.05 ||
        p->pts < now - 1.0 - q->ds->sh->seek_preroll)
        return false;
    if (reader)
        *reader = p;
    return true;
}

// A cached range entered directly needs the same preroll as a track
// switch. An empty packet list alone cannot certify a silent interval.
static bool track_coverage(struct demux_queue *q, double now,
                         struct demux_packet **reader)
{
    struct demux_stream *ds = q->ds;
    struct demux_internal *in = ds->in;
    double ref_pts = now - 10.0;
    bool bof = q->range->is_bof || range_started_at_bof(q->range) ||
               in->after_seek_to_start;
    if (q->track_gap || q->sub_lost_end > now ||
        (q->range->seek_start != MP_NOPTS_VALUE && now < q->range->seek_start))
        return false;
    if (ds->retention == KEEP_AUDIO)
        return audio_coverage(q, now, reader);
    if (ds->retention != KEEP_TEXT)
        return stateful_coverage(q, now, reader);
    if (!capped_covers_time(q, now, 1.0))
        return false;
    bool covered = bof || (q->range->seek_start != MP_NOPTS_VALUE &&
                           q->range->seek_start <= ref_pts);
    struct demux_packet *first = NULL;
    for (struct demux_packet *p = q->head; p; p = p->next) {
        if (!first && (p->pts >= ref_pts || p->duration <= 0 ||
                       p->pts + p->duration > now))
            first = p;
        if (p->pts <= now && p->pts + p->duration > now)
            covered = true;
    }
    // A backward seek can leave less than 10 s of preroll. In a silent
    // interval, check the file cues before flushing the A/V queues to
    // rediscover the gap. A missing or overlapping cue still needs refresh.
    if (!covered && in->d_thread->desc == &demuxer_desc_matroska &&
        in->seeking_in_progress == MP_NOPTS_VALUE &&
        q->range->seek_end != MP_NOPTS_VALUE &&
        now <= q->range->seek_end)
        covered = mpvtv_mkv_sub_gap(in->d_thread, ds->sh->demuxer_id,
                                    now + ds->sh->seek_preroll);
    if (reader)
        *reader = first;
    return covered;
}

static void resume_range_stream(struct demux_stream *ds)
{
    if (ds->retention && ds->queue->correct_pos && !ds->queue->track_capped) {
        ds->queue->track_resuming = true;
        ds->refreshing = false;
    } else {
        ds->refreshing = ds->selected;
    }
}

// Conservative cap update when an inactive or selected subtitle packet is
// omitted: never claim coverage beyond the first omitted cue or any earlier
// out-of-order omitted packet.
static void handle_omitted_capped_packet(struct demux_stream *ds,
                                         struct demux_packet *dp)
{
    struct demux_internal *in = ds->in;
    struct demux_queue *q = ds->queue;
    if (ds->type != STREAM_SUB)
        return;
    if (dp->pts == MP_NOPTS_VALUE) {
        if (!ds->selected) {
            discard_passive_track(q);
        } else {
            double play_ts = active_play_ts(in);
            q->capped_ts = play_ts != MP_NOPTS_VALUE ? play_ts : 0;
            mp_cond_signal(&in->wakeup);
        }
        return;
    }
    if (q->last_ts != MP_NOPTS_VALUE && dp->pts < q->last_ts)
        q->max_sub_reorder = MPMAX(q->max_sub_reorder, q->last_ts - dp->pts);
    if (q->capped_ts == MP_NOPTS_VALUE || dp->pts < q->capped_ts) {
        q->capped_ts = dp->pts;
        if (ds->selected)
            mp_cond_signal(&in->wakeup);
    }
    double play_ts = active_play_ts(in);
    if (!ds->selected && play_ts != MP_NOPTS_VALUE &&
        q->capped_ts <= play_ts + 2.0 + q->max_sub_reorder)
        discard_passive_track(q);
}

static void cap_or_discard_passive_packet(struct demux_stream *ds,
                                          struct demux_packet *dp)
{
    struct demux_internal *in = ds->in;
    struct demux_queue *q = ds->queue;
    double play_ts = active_play_ts(in);
    double cov_ts;
    if (ds->type == STREAM_AUDIO) {
        cov_ts = q->last_ts;
        if (dp->pts != MP_NOPTS_VALUE && cov_ts != MP_NOPTS_VALUE)
            cov_ts = MP_PTS_MIN(cov_ts, dp->pts);
    } else {
        // Untimed omitted subtitle has unknown timestamp: fail closed.
        if (dp->pts == MP_NOPTS_VALUE) {
            discard_passive_track(q);
            return;
        }
        if (q->last_ts != MP_NOPTS_VALUE && dp->pts < q->last_ts)
            q->max_sub_reorder = MPMAX(q->max_sub_reorder, q->last_ts - dp->pts);
        cov_ts = in->demux_ts != MP_NOPTS_VALUE
               ? MP_PTS_MIN(in->demux_ts, dp->pts) : dp->pts;
    }
    if (q->head && cov_ts != MP_NOPTS_VALUE &&
        (play_ts == MP_NOPTS_VALUE ||
         cov_ts > play_ts + 2.0 + q->max_sub_reorder)) {
        q->track_capped = true;
        q->capped_ts = cov_ts;
    } else {
        discard_passive_track(q);
    }
}
/* MPVTV_TRACK_CACHE_HELPERS_END */

""" + anchor)
    change("""    ds->eof = false;
    ds->refreshing = false;

    // We still have""", """    if (ds->retention && ds->refreshing)
        ds->queue->track_gap = true;
    ds->eof = false;
    ds->refreshing = false;

    // We still have""")
    change("""        if (!ds->selected)
            clear_queue(range->streams[ds->index]);""", """        if (!ds->selected && !ds->retention)
            clear_queue(range->streams[ds->index]);""")
    change("    ds_clear_reader_state(ds, true);", """    ds_clear_reader_state(ds, true);
    if (ds->retention && !ds->selected)
        in->trim_passive_pending = true;""")

    # Check selected tracks before the first destructive overlap search.
    change("    // Try to find a join point, where packets obviously overlap.", """    for (int n = 0; n < in->num_streams; n++) {
        struct demux_stream *ds = in->streams[n]->ds;
        if (ds->retention && ds->selected &&
            !track_joinable(current->streams[n], next->streams[n]))
            goto failed; // keep reading sequentially, without flushing current
    }

    // Try to find a join point, where packets obviously overlap.""")
    change("        if (!ds->global_correct_pos && !ds->global_correct_dts) {", """        if (ds->retention)
            continue; // trim retained overlap only after A/V validation
        if (!ds->global_correct_pos && !ds->global_correct_dts) {""")
    change("        // First new packet that is appended to the current range.", """        if (ds->retention) {
            if (!ds->selected && !track_joinable(q1, q2)) {
                discard_passive_track(q1);
                continue;
            }
            // Keep the left copy of every overlapping block. mpv's splice
            // below transfers ownership, reader heads, offsets and indexes.
            while (q2->head && q2->head->pos <= q1->last_pos)
                remove_head_packet(q2);
            if (!q2->head) {
                resume_range_stream(ds);
                continue; // preserve the left tail across a silent interval
            }
            if (!q1->head)
                q1->seek_start = q2->seek_start;
        }
        // First new packet that is appended to the current range.""")
    change("""        // For moving demuxer position.
        ds->refreshing = ds->selected;""", """        // For moving demuxer position.
        resume_range_stream(ds);
        trim_passive_track(ds);""")
    change("""            ds->refreshing = ds->selected;
        }

        MP_VERBOSE(in, "resuming demuxer""", """            resume_range_stream(ds);
        }

        MP_VERBOSE(in, "resuming demuxer""")
    hit = '                MP_VERBOSE(in, "...using this range for in-cache seek.\\n");'
    change(hit, """                bool usable = true;
                for (int i = 0; i < r->num_streams; i++) {
                    struct demux_queue *q = r->streams[i];
                    if (!q->ds->retention || !q->ds->selected)
                        continue;
                    bool check = r != in->current_range ||
                        (q->ds->type == STREAM_SUB && q->ds->retention != KEEP_TEXT);
                    if (q->track_gap || q->sub_lost_end > pts ||
                        !capped_covers_time(q, pts, 1.0) ||
                        (check && !track_coverage(q, pts, NULL))) {
                        usable = false;
                        break;
                    }
                }
                if (!usable)
                    continue;
""" + hit)
    change("        struct demux_packet *target = find_seek_target(queue, pts, flags);", """        if (ds->retention && !ds->selected)
            continue;
        struct demux_packet *target = find_seek_target(queue, pts, flags);
        if (ds->retention && ds->type == STREAM_SUB &&
            (ds->retention != KEEP_TEXT || range != in->current_range)) {
            struct demux_packet *first;
            if (track_coverage(queue, pts, &first))
                target = first;
        }""")

    change("    // In case the cache was reduced in size.", """    // Apply live buffer reductions to idle tracks as well.
    trim_passive_all(in);

    // In case the cache was reduced in size.""")
    change("""    if (in->seeking) {
        execute_seek(in);
        return true;
    }""", """    if (in->trim_passive_pending) {
        in->trim_passive_pending = false;
        trim_passive_all(in);
    }
    continue_capped_tracks(in);
    if (in->seeking) {
        execute_seek(in);
        return true;
    }""")
    change("""        if (eof) {
            for (int n = 0; n < in->num_streams; n++)
                mark_stream_eof(in->streams[n]->ds);""", """        if (eof) {
            for (int n = 0; n < in->num_streams; n++) {
                struct demux_stream *ds = in->streams[n]->ds;
                if (ds->selected && ds->queue->track_capped)
                    continue;
                mark_stream_eof(ds);
            }""")
    change("""    if (!in->reading && !in->eof) {
        in->reading = true; // enable demuxer thread prefetching
        mp_cond_signal(&in->wakeup);
    }""", """    if (!in->reading && !in->eof) {
        in->reading = true; // enable demuxer thread prefetching
        mp_cond_signal(&in->wakeup);
    }
    if (ds->retention && ds->queue->track_capped && !ds->refreshing &&
        !in->seeking && !in->back_demuxing) {
        double cur = ds->type == STREAM_AUDIO && ds->base_ts != MP_NOPTS_VALUE
                   ? ds->base_ts : active_play_ts(in);
        if ((ds->type == STREAM_AUDIO && !ds->reader_head) ||
            (cur != MP_NOPTS_VALUE && !capped_covers_time(ds->queue, cur, 5.0))) {
            mp_cond_signal(&in->wakeup);
        }
    }""")
    # The MKV reader consults this under the lock for each block and also
    # when computing seek preroll. Do not change the latter or user seeks.
    change("    r = stream->ds->selected;", """    struct demux_stream *ds = stream->ds;
    // lavf also snapshots this in AVStream.discard until the next
    // selection change. A temporary gap must not disable later ranges.
    // Keep capped subtitle tracks visible so any earlier out-of-order
    // omitted cue tightens capped_ts or triggers conservative discard.
    bool lavf = ds->in->d_thread->desc == &demuxer_desc_lavf;
    r = ds->selected || (ds->retention && (lavf ||
        (!ds->queue->track_gap &&
         (!ds->queue->track_capped || ds->type == STREAM_SUB) &&
         ds->in->seeking_in_progress == MP_NOPTS_VALUE)));""")
    change("""        update_opts(demuxer);

        demux_update(demuxer, MP_NOPTS_VALUE);""", """        update_opts(demuxer);

        // A single seekable media file. Adaptive streams, external tracks,
        // ordered timelines, live inputs and metadata probes stay unchanged.
        const char *fmt = demuxer->filetype;
        bool file_demux = desc == &demuxer_desc_matroska ||
            (desc == &demuxer_desc_lavf && fmt && strcmp(fmt, "hls") &&
             strcmp(fmt, "dash") && strcmp(fmt, "sdp"));
        if (file_demux && demuxer->is_network && demuxer->seekable &&
            !demuxer->partially_seekable && in->can_cache &&
            in->seekable_cache && in->max_bytes_bw) {
            int audio = 0;
            bool video = false;
            for (int n = 0; n < in->num_streams; n++) {
                struct sh_stream *sh = in->streams[n];
                audio += sh->type == STREAM_AUDIO;
                video |= sh->type == STREAM_VIDEO && !sh->attached_picture && !sh->image;
            }
            for (int n = 0; video && n < in->num_streams &&
                 in->retained_tracks < MP_ARRAY_SIZE(in->passive); n++) {
                struct sh_stream *sh = in->streams[n];
                struct demux_stream *ds = sh->ds;
                const char *c = sh->codec->codec;
                if (!c)
                    continue;
                if (sh->type == STREAM_AUDIO && audio > 1) {
                    ds->retention = KEEP_AUDIO;
                    in->audio_tracks++;
                } else if (sh->type == STREAM_SUB) {
                    if (!strcmp(c, "hdmv_pgs_subtitle")) {
                        ds->retention = KEEP_PGS;
                        in->bitmap_tracks++;
                    } else if (!strcmp(c, "dvb_subtitle")) {
                        ds->retention = KEEP_DVB;
                        in->bitmap_tracks++;
                    } else if (!strcmp(c, "dvd_subtitle") || !strcmp(c, "xsub")) {
                        ds->retention = KEEP_DVD;
                        in->bitmap_tracks++;
                    } else if (!strcmp(c, "subrip") || !strcmp(c, "ass") ||
                             !strcmp(c, "ssa") || !strcmp(c, "webvtt") ||
                             !strcmp(c, "webvtt-webm") || !strcmp(c, "mov_text") ||
                             !strcmp(c, "text")) {
                        ds->retention = KEEP_TEXT;
                        in->text_tracks++;
                    } else {
                        ds->retention = KEEP_STATEFUL;
                        in->bitmap_tracks++;
                    }
                }
                if (ds->retention)
                    in->passive[in->retained_tracks++] = ds;
            }
        }

        demux_update(demuxer, MP_NOPTS_VALUE);""")

    # Add only to the cache. Don't advance demux_ts, signal a reader, write
    # a disk cache file or touch the recorder on behalf of an inactive track.
    change("""    in->after_seek = false;
    in->after_seek_to_start = false;

    double ts = dp->dts""", """    if (ds->retention && ds->type == STREAM_SUB)
        dp->track_restart = bitmap_restart(ds, dp);

    // Resuming at seek_end - 1 may repeat many cues or none. Unlike
    // normal refresh, keep the first packet beyond the cached position.
    if (ds->retention && ds->queue->track_resuming && !in->seeking) {
        if (dp->pos >= 0 && dp->pos <= ds->queue->last_pos) {
            talloc_free(dp);
            return;
        }
        ds->queue->track_resuming = false;
    }
    if (ds->retention && ds->selected && ds->queue->track_capped &&
        !ds->refreshing) {
        handle_omitted_capped_packet(ds, dp);
        talloc_free(dp);
        return;
    }
    if (ds->retention && !ds->selected) {
        struct demux_queue *q = ds->queue;
        size_t bytes = demux_packet_estimate_total_size(dp);
        if (in->seeking || q->track_gap) {
            talloc_free(dp);
            return;
        }
        if (q->track_capped) {
            handle_omitted_capped_packet(ds, dp);
            talloc_free(dp);
            return;
        }
        // Matroska laces can omit timestamps after the first audio frame.
        bool untimed = dp->pts == MP_NOPTS_VALUE;
        if ((untimed && (!q->tail || ds->type != STREAM_AUDIO)) ||
            dp->pos < 0 || (q->tail && dp->pos <= q->last_pos) ||
            (ds->type == STREAM_AUDIO && !untimed && dp->pts < q->last_ts)) {
            discard_passive_track(q);
            talloc_free(dp);
            return;
        }
        if (!track_fits(q, bytes)) {
            cap_or_discard_passive_packet(ds, dp);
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
        if (!untimed) {
            if (ds->type == STREAM_SUB && q->last_ts != MP_NOPTS_VALUE &&
                dp->pts < q->last_ts)
                q->max_sub_reorder = MPMAX(q->max_sub_reorder, q->last_ts - dp->pts);
            q->last_ts = q->last_ts == MP_NOPTS_VALUE
                       ? dp->pts : MPMAX(q->last_ts, dp->pts);
        }
        q->last_pos = dp->pos;
        q->last_dts = dp->dts;
        q->correct_dts = false; // use validated byte positions on resume
        ds->global_correct_dts = false;
        adjust_seek_range_on_packet(ds, dp);
        if (!track_fits(q, 0)) { // index growth is charged to the same budget
            uint64_t total = 0;
            uint64_t limit = passive_budget_info(q, 0, &total);
            uint64_t own = track_bytes(q);
            uint64_t others = total > own ? total - own : 0;
            uint64_t avail = limit > others ? limit - others : 0;
            if (!trim_passive_tail(q, avail, active_play_ts(in)))
                discard_passive_track(q);
        } else {
            prune_old_packets(in);
        }
        return;
    }

    in->after_seek = false;
    in->after_seek_to_start = false;

    double ts = dp->dts""")

    anchor = "// Called locked.\nstatic void refresh_track("
    change(anchor, """// Undo the subtitle preroll offset in player/loadfile.c. A range
// resume seeks the input to the tail, leaving its cached prefix valid.
static bool resume_cached_track(struct demux_stream *ds, double ref_pts)
{
    struct demux_internal *in = ds->in;
    struct demux_queue *q = ds->queue;
    bool bof = q->range->is_bof || range_started_at_bof(q->range) ||
               in->after_seek_to_start;
    if (!ds->retention || !in->seekable_cache || in->back_demuxing ||
        !in->max_bytes_bw || q->track_gap ||
        ((in->seeking || in->after_seek) && !q->track_resuming) ||
        (ds->eager && ds->type != STREAM_AUDIO) || ref_pts == MP_NOPTS_VALUE ||
        (q->range->seek_start == MP_NOPTS_VALUE && (ds->type == STREAM_AUDIO || !bof)))
        return false;

    struct demux_packet *first;
    bool audio = ds->type == STREAM_AUDIO;
    if (audio ? !audio_coverage(q, ref_pts, &first)
              : !track_coverage(q, ref_pts + 10.0, &first))
        return false;
    ds->reader_head = first;
    ds->base_ts = first ? first->pts : MP_NOPTS_VALUE;
    MP_VERBOSE(in, "using cached %s track %d%s\\n",
               audio ? "audio" : "subtitle", ds->index,
               q->track_capped ? " (capped)" : "");
    return true;
}

""" + anchor)
    change("    if (in->back_demuxing)\n        ds->back_seek_pos = ref_pts;", """    if (resume_cached_track(ds, ref_pts))
        return;
    if (ds->retention)
        MP_VERBOSE(in, "track %d cache miss (gap=%d, capped=%d, pruned=%d, seek=%d)\\n",
                   ds->index, ds->queue->track_gap, ds->queue->track_capped,
                   ds->queue->sub_pruned, in->seeking);

    if (in->back_demuxing)
        ds->back_seek_pos = ref_pts;""")
    change("""        if (ds->selected)
            refresh_track(in, stream, ref_pts);""", """        if (ds->selected) {
            refresh_track(in, stream, ref_pts);
            if (in->trim_passive_pending) {
                in->trim_passive_pending = false;
                trim_passive_all(in);
            }
        }""")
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
    position = "static uint32_t AudioTrack_getPlaybackHeadPosition(struct ao *ao)"
    ao_at = replace_once(ao_at, position, AUDIOTRACK_CLOCK + position, "audio/out/ao_audiotrack.c:clock")
    ao_at = replace_once(ao_at, AUDIOTRACK_POSITION_OLD, AUDIOTRACK_POSITION_NEW, "audio/out/ao_audiotrack.c:position")
    ao_at = replace_once(ao_at, AUDIOTRACK_PRIV_OLD, AUDIOTRACK_PRIV_NEW, "audio/out/ao_audiotrack.c:priv")
    ao_at = replace_once(ao_at, AUDIOTRACK_THREAD_OLD, AUDIOTRACK_THREAD_NEW, "audio/out/ao_audiotrack.c:ao_thread")
    ao_at = replace_once(ao_at, AUDIOTRACK_HBR_OLD, AUDIOTRACK_HBR_NEW, "audio/out/ao_audiotrack.c:hbr_mask")
    ao_at = replace_once(ao_at, AUDIOTRACK_CTRL_OLD, AUDIOTRACK_CTRL_NEW, "audio/out/ao_audiotrack.c:ctrl")

    ao_sl = b"/* Modified 2026-12-29 by kvelzer for mpvTV: reject SPDIF passthrough in OpenSL ES. */\n" + replace_once(originals["audio/out/ao_opensles.c"], OPENSLES_OLD, OPENSLES_NEW, "audio/out/ao_opensles.c:init")

    patched = {
        "demux/packet.h": (
            b"/* Modified 2026-12-30 by kvelzer for mpvTV: remember bitmap restart points. */\n"
            + replace_once(originals["demux/packet.h"], "    bool back_restart : 1;",
                           """    bool track_restart : 1; // valid even after payload moves to disk
    bool back_restart : 1;""", "demux/packet.h: restart marker")),
        "demux/demux.h": (
            b"/* Modified 2026-12-30 by kvelzer for mpvTV: declare subtitle gap lookup. */\n"
            + replace_once(originals["demux/demux.h"],
                           "bool demux_stream_is_selected(struct sh_stream *stream);",
                           """bool demux_stream_is_selected(struct sh_stream *stream);
bool mpvtv_mkv_sub_gap(struct demuxer *demuxer, int track, double now);""",
                           "demux/demux.h: cue lookup")),
        "demux/demux_mkv.c": patch_mkv_gap(originals["demux/demux_mkv.c"]),
        "demux/demux.c": patch_track_cache(originals["demux/demux.c"]),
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
