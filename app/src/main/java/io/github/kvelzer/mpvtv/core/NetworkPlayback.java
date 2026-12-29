// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Monotonic network recovery policy; native cache measurements supply the UI progress. */
public final class NetworkPlayback {
    public enum Phase { OPENING, PLAYABLE, BUFFERING, FAILED }
    private final long openBudgetMs, stallBudgetMs;
    private long openedAt, stalledAt = -1;
    private Phase phase = Phase.OPENING;
    private String failure = "";
    public NetworkPlayback(long openBudgetMs, long stallBudgetMs) {
        if (openBudgetMs <= 0 || stallBudgetMs <= 0) throw new IllegalArgumentException("Invalid playback deadline");
        this.openBudgetMs = openBudgetMs; this.stallBudgetMs = stallBudgetMs;
    }
    public void begin(long now) { openedAt = now; stalledAt = -1; phase = Phase.OPENING; failure = ""; }
    public Phase update(long now, boolean ready, boolean buffering, boolean playing, String error) {
        if (phase == Phase.FAILED) return phase;
        if (error != null && !error.isEmpty() && !"Opening".equals(error)) return fail(error);
        if (!ready) {
            phase = Phase.OPENING;
            if (now - openedAt >= openBudgetMs) return fail("Opening the network stream timed out.");
        } else if (buffering && playing) {
            phase = Phase.BUFFERING;
            if (stalledAt < 0) stalledAt = now;
            if (now - stalledAt >= stallBudgetMs) return fail("The network stream stopped responding.");
        } else {
            phase = Phase.PLAYABLE; stalledAt = -1;
        }
        return phase;
    }
    public Phase fail(String message) { phase = Phase.FAILED; failure = message; return phase; }
    public String failure() { return failure; }
}
