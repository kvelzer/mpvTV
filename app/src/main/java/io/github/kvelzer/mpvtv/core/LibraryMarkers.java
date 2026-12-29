// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Independent library marker policy; playback position and settings are separate. */
public final class LibraryMarkers {
    public enum Marker { LAST_PLAYED, NEW, FINISHED, NONE }
    public static final class Snapshot {
        public final long lastWatchMs, finishedMs, fileTimeOverrideMs;
        public final boolean watched;
        private Snapshot(long lastWatchMs, long finishedMs, long fileTimeOverrideMs, boolean watched) {
            this.lastWatchMs = lastWatchMs; this.finishedMs = finishedMs;
            this.fileTimeOverrideMs = fileTimeOverrideMs; this.watched = watched;
        }
    }
    private LibraryMarkers() { }
    public static final int LAST_PLAYED = 1, NEW = 2, FINISHED = 4;
    /** A completed candidate remains launchable, but loses the last-played badge. */
    public static long badgeThreshold(long lastWatchMs, long finishedMs) {
        return lastWatchMs > 0 && lastWatchMs > finishedMs ? lastWatchMs : Long.MIN_VALUE;
    }
    public static int flags(boolean watched, long lastWatchMs, long finishedMs,
                            long overrideMs, long modifiedMs, int days, long now, long threshold) {
        int flags = lastWatchMs > 0 && lastWatchMs == threshold ? LAST_PLAYED : 0;
        if (isNew(watched,lastWatchMs,finishedMs,overrideMs,modifiedMs,days,now)) flags |= NEW;
        if (finishedMs > 0) flags |= FINISHED;
        return flags;
    }
    /** Last played, new, ordinary, finished; independent flags can coexist. */
    public static int compareStatus(int left, int right) {
        int result = Integer.compare(right & LAST_PLAYED, left & LAST_PLAYED);
        if (result == 0) result = Integer.compare(right & NEW, left & NEW);
        if (result == 0) result = Integer.compare(left & FINISHED, right & FINISHED);
        return result;
    }
    public static Snapshot apply(Marker marker, long lastWatchMs, long finishedMs, long overrideMs, long now) {
        switch (marker) {
            case LAST_PLAYED: return new Snapshot(now, finishedMs, overrideMs, true);
            case FINISHED: return new Snapshot(lastWatchMs, now, overrideMs, true);
            case NEW: return new Snapshot(0, 0, now, false);
            case NONE: return new Snapshot(0, 0, 1, false);
            default: throw new IllegalArgumentException("Unknown marker");
        }
    }
    public static boolean isNew(boolean watched, long lastWatchMs, long finishedMs,
                                long overrideMs, long modifiedMs, int days, long now) {
        if (days <= 0 || watched || lastWatchMs > 0 || finishedMs > 0 || overrideMs == 1) return false;
        long effective = overrideMs > 0 ? overrideMs : modifiedMs;
        if (effective <= 0) return false;
        return effective >= now || now - effective < days * 86400000L;
    }
}
