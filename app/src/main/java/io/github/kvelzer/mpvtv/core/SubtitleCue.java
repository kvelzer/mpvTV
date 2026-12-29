// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Millisecond half-open cue interval. Text retains supported inline markup. */
public final class SubtitleCue {
    public final long startMs, endMs;
    public final String text, settings;

    public SubtitleCue(long startMs, long endMs, String text, String settings) {
        if (startMs < 0 || endMs < startMs) throw new IllegalArgumentException("Invalid subtitle interval");
        this.startMs = startMs;
        this.endMs = endMs;
        this.text = text == null ? "" : text;
        this.settings = settings == null ? "" : settings;
    }
    public boolean contains(long subtitleMs) { return startMs <= subtitleMs && subtitleMs < endMs; }
}
