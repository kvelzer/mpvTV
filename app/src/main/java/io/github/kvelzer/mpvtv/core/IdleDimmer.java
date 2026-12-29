// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/**
 * Pure timer state for the in-app paused idle screen dimmer (OLED/TV-safe screensaver).
 * Keeps playback and buffers alive while dimming the screen after prolonged paused inactivity.
 */
public final class IdleDimmer {
    public static final long DEFAULT_TIMEOUT_MS = 5L * 60L * 1000L;
    private long lastActivityMs = -1L;
    private long pausedSinceMs = -1L;
    private boolean dimmed;

    public void activity(long now) {
        lastActivityMs = now;
        dimmed = false;
        if (pausedSinceMs >= 0L) pausedSinceMs = now;
    }

    public void reset() {
        lastActivityMs = -1L;
        pausedSinceMs = -1L;
        dimmed = false;
    }

    public boolean isDimmed() {
        return dimmed;
    }

    public boolean update(long now, long timeoutMs, boolean paused, boolean eligible) {
        if (!paused || !eligible || timeoutMs <= 0L) {
            pausedSinceMs = -1L;
            dimmed = false;
            return false;
        }
        if (pausedSinceMs < 0L) {
            pausedSinceMs = now;
        }
        long idleStart = Math.max(pausedSinceMs, lastActivityMs);
        dimmed = (now - idleStart) >= timeoutMs;
        return dimmed;
    }
}
