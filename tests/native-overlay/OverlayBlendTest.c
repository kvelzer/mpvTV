// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
// Bit-exact regression test for embed-sub-overlay.py RGBA subtitle blending.
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

struct sub_bitmap {
    void *bitmap;
    int stride;
    int w, h;
    int x, y;
    int dw, dh;
    struct {
        uint32_t color;
    } libass;
};

#include "blend_extract.h"

/* Original scalar reference implementation (before Batch 2 optimization). */
static inline uint32_t ref_blend_premul_rgba(uint32_t dst, unsigned sr, unsigned sg, unsigned sb, unsigned sa)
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

static void ref_draw_part_bgra(uint32_t *dst_bits, int dst_stride_px, int dst_w, int dst_h,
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
            const uint8_t *src_row = src_base + (size_t)(dy - part->y) * (size_t)part->stride;
            uint32_t *dst = dst_bits + (size_t)dy * (size_t)dst_stride_px;
            for (int dx = x0; dx < x1; dx++) {
                uint32_t px;
                memcpy(&px, src_row + (size_t)(dx - part->x) * 4u, 4);
                unsigned sa = (px >> 24) & 0xFFu;
                if (!sa) continue;
                unsigned sr = (px >> 16) & 0xFFu;
                unsigned sg = (px >> 8) & 0xFFu;
                unsigned sb = px & 0xFFu;
                dst[dx] = ref_blend_premul_rgba(dst[dx], sr, sg, sb, sa);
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
                unsigned w00 = ifx * ify, w01 = fx * ify, w10 = ifx * fy, w11 = fx * fy;
                unsigned sa = (((p00 >> 24) & 0xFFu) * w00 + ((p01 >> 24) & 0xFFu) * w01
                             + ((p10 >> 24) & 0xFFu) * w10 + ((p11 >> 24) & 0xFFu) * w11 + 32768u) >> 16;
                if (!sa) continue;
                unsigned sr = (((p00 >> 16) & 0xFFu) * w00 + ((p01 >> 16) & 0xFFu) * w01
                             + ((p10 >> 16) & 0xFFu) * w10 + ((p11 >> 16) & 0xFFu) * w11 + 32768u) >> 16;
                unsigned sg = (((p00 >> 8) & 0xFFu) * w00 + ((p01 >> 8) & 0xFFu) * w01
                             + ((p10 >> 8) & 0xFFu) * w10 + ((p11 >> 8) & 0xFFu) * w11 + 32768u) >> 16;
                unsigned sb = ((p00 & 0xFFu) * w00 + (p01 & 0xFFu) * w01
                             + (p10 & 0xFFu) * w10 + (p11 & 0xFFu) * w11 + 32768u) >> 16;
                dst[dx] = ref_blend_premul_rgba(dst[dx], sr, sg, sb, sa);
            }
        }
    }
}

static void ref_draw_part_libass(uint32_t *dst_bits, int dst_stride_px, int dst_w, int dst_h,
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
            dst[dx] = ref_blend_premul_rgba(dst[dx], sr, sg, sb, sa);
        }
    }
}

static uint32_t rng = 0x9E3779B9u;
static uint32_t next_u32(void)
{
    uint32_t x = rng;
    x ^= x << 13;
    x ^= x >> 17;
    x ^= x << 5;
    return rng = x;
}

int main(void)
{
    int checks = 0;

    /* 1. Exhaustive div255_round check across all 65,536 products a*b. */
    for (unsigned a = 0; a < 256u; a++) {
        for (unsigned b = 0; b < 256u; b++) {
            unsigned p = a * b;
            assert(div255_round(p) == (p + 127u) / 255u);
        }
    }
    checks++;

    /* 2. Exhaustive blend_premul_rgba edge-value & saturation check. */
    const unsigned edges[] = {0, 1, 2, 126, 127, 128, 129, 253, 254, 255};
    for (size_t ia = 0; ia < sizeof(edges)/sizeof(edges[0]); ia++) {
        for (size_t id = 0; id < sizeof(edges)/sizeof(edges[0]); id++) {
            for (size_t is = 0; is < sizeof(edges)/sizeof(edges[0]); is++) {
                unsigned sa = edges[ia], d = edges[id], s = edges[is];
                uint32_t dst = d | ((255u - d) << 8) | (edges[(id + 4) % 10] << 16) | (edges[(id + 7) % 10] << 24);
                uint32_t r_ref = ref_blend_premul_rgba(dst, s, 255u - s, edges[(is + 5) % 10], sa);
                uint32_t r_opt = blend_premul_rgba(dst, s, 255u - s, edges[(is + 5) % 10], sa);
                assert(r_ref == r_opt);
            }
        }
    }
    checks++;

    /* 3. Multi-layer overlapping libass & BGRA (1:1 and scaled) with clipping, odd strides, tails, and sentinel guard bands. */
    const int dst_w = 79, dst_h = 43, dst_stride = 91;
    const size_t guard = 64;
    const size_t buf_px = (size_t)dst_stride * (size_t)dst_h;
    uint32_t *raw_ref = malloc((buf_px + 2 * guard) * 4u);
    uint32_t *raw_opt = malloc((buf_px + 2 * guard) * 4u);
    assert(raw_ref && raw_opt);
    memset(raw_ref, 0xA5, (buf_px + 2 * guard) * 4u);
    memset(raw_opt, 0xA5, (buf_px + 2 * guard) * 4u);
    uint32_t *b_ref = raw_ref + guard;
    uint32_t *b_opt = raw_opt + guard;
    memset(b_ref, 0, buf_px * 4u);
    memset(b_opt, 0, buf_px * 4u);

    uint8_t *mask = malloc(256 * 64);
    uint32_t *bgra = malloc(256 * 64 * 4u);
    assert(mask && bgra);

    const int xs[] = {-17, -8, -1, 0, 1, 7, 63, 71, 78, 79, 85};
    const int ys[] = {-5, -1, 0, 1, 13, 37, 42, 43};
    const int ws[] = {0, 1, 2, 3, 7, 8, 9, 15, 16, 17, 23, 24, 25, 31, 33, 64};
    const uint32_t colors[] = {
        0xFFFFFF00u, /* opaque white */
        0x00000000u, /* opaque black */
        0x102030FFu, /* fully transparent (ca=0) */
        0x102030FEu, /* ca=1: rounds many low masks to sa=0 */
        0xFF80407Fu, /* ca=128: half alpha */
        0xFE018001u, /* ca=254 */
        0xABCDEF80u, /* ca=127 */
    };

    for (size_t ci = 0; ci < sizeof(colors)/sizeof(colors[0]); ci++) {
        for (size_t wi = 0; wi < sizeof(ws)/sizeof(ws[0]); wi++) {
            int w = ws[wi];
            int h = (wi % 4 == 0) ? 1 : 9;
            int stride = w + (int)(wi % 7); /* includes odd and non-8-byte strides */
            for (int i = 0; i < stride * h; i++) {
                uint32_t r = next_u32();
                mask[i] = (r % 4 == 0) ? 0 : (r % 7 == 0) ? 255 : (uint8_t)(r & 0xFFu);
            }
            /* Inject an all-zero 16-byte span inside wider rows to exercise zero-skip path */
            if (w >= 24) {
                memset(mask + 4, 0, 16);
            }
            struct sub_bitmap part = {
                .bitmap = mask, .stride = stride, .w = w, .h = h,
                .x = xs[(ci + wi) % (sizeof(xs)/sizeof(xs[0]))],
                .y = ys[(ci * 3 + wi) % (sizeof(ys)/sizeof(ys[0]))],
                .dw = 0, .dh = 0,
                .libass = { .color = colors[ci] },
            };
            ref_draw_part_libass(b_ref, dst_stride, dst_w, dst_h, &part);
            draw_part_libass(b_opt, dst_stride, dst_w, dst_h, &part);
            assert(memcmp(raw_ref, raw_opt, (buf_px + 2 * guard) * 4u) == 0);
            checks++;
        }
    }

    /* 4. BGRA 1:1 (including alpha==0 with non-zero RGB garbage & all-zero 8px spans) and scaled bilinear */
    for (int scaled = 0; scaled < 2; scaled++) {
        for (size_t wi = 0; wi < sizeof(ws)/sizeof(ws[0]); wi++) {
            int sw = ws[wi], sh = 7;
            int stride = (sw + 3) * 4;
            for (int i = 0; i < (sw + 3) * sh; i++) {
                uint32_t v = next_u32();
                if ((v & 3u) == 0) v &= 0x00FFFFFFu; /* alpha=0 with non-zero RGB */
                else if ((v & 7u) == 1) v |= 0xFF000000u; /* opaque alpha=255 */
                bgra[i] = v;
            }
            if (sw >= 16) {
                for (int k = 0; k < 8; k++) bgra[4 + k] &= 0x00FFFFFFu; /* 8-pixel zero-alpha span */
            }
            struct sub_bitmap part = {
                .bitmap = bgra, .stride = stride, .w = sw, .h = sh,
                .x = xs[(wi + (size_t)scaled * 3) % (sizeof(xs)/sizeof(xs[0]))],
                .y = ys[(wi + (size_t)scaled * 2) % (sizeof(ys)/sizeof(ys[0]))],
                .dw = scaled ? (sw ? sw * 3 / 2 + 1 : 0) : sw,
                .dh = scaled ? (sh * 3 / 2 + 1) : sh,
                .libass = { .color = 0 },
            };
            ref_draw_part_bgra(b_ref, dst_stride, dst_w, dst_h, &part);
            draw_part_bgra(b_opt, dst_stride, dst_w, dst_h, &part);
            assert(memcmp(raw_ref, raw_opt, (buf_px + 2 * guard) * 4u) == 0);
            checks++;
        }
    }

    free(raw_ref);
    free(raw_opt);
    free(mask);
    free(bgra);
    printf("Overlay blend bit-exact checks passed: %d\n", checks);
    return 0;
}
