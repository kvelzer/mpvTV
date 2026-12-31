// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/**
 * Session-local target for discrete seeks. The decoder clock can lag a command by
 * several polls. Only a settled clock, an explicit cancellation or a timeout
 * returns control to the observed position. All calls are on the playback UI thread.
 */
public final class SeekTarget {
    private static final long TIMEOUT_MS = 5000;
    private static final long KEYFRAME_TIMEOUT_MS = 1500;
    private static final long FRAME_TOLERANCE_MS = 100;
    private long target = -1;
    private long dispatchedAt = -1;
    private boolean allowKeyframe;
    private boolean keyframeSeek;
    private long beforeClock = -1;

    public void clear() {
        target = dispatchedAt = beforeClock = -1;
        allowKeyframe = false;
        keyframeSeek = false;
    }

    public long queue(long requested, long duration) {
        target = Math.max(0, duration > 0 ? Math.min(duration, requested) : requested);
        dispatchedAt = -1;
        allowKeyframe = false;
        keyframeSeek = false;
        beforeClock = -1;
        return target;
    }

    public long queueStep(long position, long delta, long duration, boolean repeating) {
        queue(position + delta, duration);
        // A forward tap within a long GOP can snap back to the current keyframe.
        allowKeyframe = repeating || delta < 0;
        return target;
    }

    public boolean allowsKeyframe() {
        return allowKeyframe;
    }

    public boolean queued() {
        return target >= 0 && dispatchedAt < 0;
    }

    public long dispatch(long now) {
        return dispatch(now, false, -1);
    }

    public long dispatch(long now, boolean keyframe, long clockBeforeSeek) {
        if (!queued()) return -1;
        dispatchedAt = now;
        keyframeSeek = keyframe;
        beforeClock = clockBeforeSeek;
        return target;
    }

    public boolean active() {
        return target >= 0;
    }

    public long position(long observed, boolean playing, long now) {
        if (!active()) return observed;
        if (queued()) return target;
        long elapsed = Math.max(0, now - dispatchedAt);
        // A playing decoder may already have advanced past the target by the
        // next foreground or background poll. Never accept a distant old clock.
        long allowance = playing ? Math.min(2000, elapsed * 4) : 0;
        long difference = observed - target;
        if (keyframeSeek) {
            boolean jumpedForward = beforeClock >= 0 && target > beforeClock
                    && (observed - beforeClock) > Math.max(800L, elapsed * 3L);
            boolean jumpedBackward = beforeClock >= 0 && target < beforeClock
                    && observed < beforeClock - 400L;
            if (elapsed >= KEYFRAME_TIMEOUT_MS || jumpedForward || jumpedBackward
                    || (difference >= -FRAME_TOLERANCE_MS && difference <= FRAME_TOLERANCE_MS + allowance)) {
                clear();
                return observed;
            }
            return target;
        }
        if (elapsed >= TIMEOUT_MS || (difference >= -FRAME_TOLERANCE_MS
                && difference <= FRAME_TOLERANCE_MS + allowance)) {
            clear();
            return observed;
        }
        return target;
    }

    /**
     * Progressive seek step for held remote keys: stays at 1x for the first 600 ms
     * so single and rapid taps keep exact precision, then ramps up smoothly and caps
     * proportionally on shorter videos.
     */
    public static long acceleratedStep(long baseStepMs, long holdMs, long durationMs) {
        long base = Math.max(1000L, baseStepMs);
        int multiplier;
        if (holdMs < 600L) multiplier = 1;
        else if (holdMs < 1500L) multiplier = 2;
        else if (holdMs < 2600L) multiplier = 3;
        else if (holdMs < 4100L) multiplier = 6;
        else if (holdMs < 5600L) multiplier = 12;
        else if (holdMs < 7100L) multiplier = 18;
        else multiplier = 30;
        long step = base * multiplier;
        long maxStep = Math.max(base, 300_000L);
        if (durationMs > 0) {
            long proportionalCap = Math.max(base, ((durationMs / 15L) / base) * base);
            maxStep = Math.min(maxStep, proportionalCap);
        }
        return Math.min(step, maxStep);
    }

    public static String formatStepDelta(long deltaMs) {
        boolean negative = deltaMs < 0;
        long totalSec = Math.abs(deltaMs) / 1000L;
        String sign = negative ? "-" : "+";
        if (totalSec < 60L) return sign + totalSec + "s";
        long mins = totalSec / 60L;
        long secs = totalSec % 60L;
        return secs == 0L ? (sign + mins + "m") : (sign + mins + "m" + secs + "s");
    }
}
