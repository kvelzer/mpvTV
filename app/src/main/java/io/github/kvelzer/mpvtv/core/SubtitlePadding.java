// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Vertical padding, alignment margins and touch onset geometry for composed captions. */
public final class SubtitlePadding {
    public static final int DEFAULT_DP = 8;
    public static final int HORIZONTAL_MARGIN_DP = 36;
    public static final int ALIGN_CENTER = 1;
    public static final int ALIGN_LEFT = 3;
    public static final int ALIGN_RIGHT = 5;

    private SubtitlePadding() {}

    public static int maximumDp(int widthPx, int heightPx, float density) {
        int shortEdge = Math.min(widthPx, heightPx);
        return (int) (shortEdge * .4f / density / 10) * 10;
    }

    public static float pixelsPerDp(int widthPx, int heightPx, float density, boolean portrait) {
        int shortEdge = Math.min(widthPx, heightPx);
        return portrait && shortEdge > 0 ? density * Math.max(widthPx, heightPx) / shortEdge : density;
    }

    public static int horizontalMarginPx(float density) {
        return (int) (HORIZONTAL_MARGIN_DP * density);
    }

    public static int leftPaddingPx(int alignment, float density) {
        return alignment == ALIGN_LEFT ? 0 : horizontalMarginPx(density);
    }

    public static int rightPaddingPx(int alignment, float density) {
        return alignment == ALIGN_RIGHT ? 0 : horizontalMarginPx(density);
    }

    /** 3 mm drag threshold shared between caption and video gesture disambiguation. */
    public static float gestureOnsetPx(int densityDpi) {
        return .1181103f * densityDpi;
    }

    /** Splits bottom clearance into view padding below captions and margin above controls. */
    public static int bottomPaddingPx(int totalBottomPx, int panelMarginPx) {
        return Math.max(0, totalBottomPx - Math.max(0, panelMarginPx));
    }
}
