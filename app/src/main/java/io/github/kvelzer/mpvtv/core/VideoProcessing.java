// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Video processing and deinterlacing filter selections. */
public final class VideoProcessing {
    public static final int NONE = 0, YADIF = 1, W3FDIF = 2;
    private VideoProcessing() {}
    public static int algorithm(int processing) {
        int bits = processing & 3;
        return bits == YADIF || bits == W3FDIF ? bits : NONE;
    }
    public static int toggle(int processing, int choice) {
        if (choice != YADIF && choice != W3FDIF) throw new IllegalArgumentException("Unknown deinterlacer");
        return (processing & ~3) | ((processing & choice) != 0 ? NONE : choice);
    }
    public static int defaultProcessing(int value) { return algorithm(value); }
    public static String filter(int processing) {
        switch (algorithm(processing)) {
            case YADIF: return "@mpvtv_deinterlace:lavfi=[yadif=mode=send_field:parity=auto:deint=all]";
            case W3FDIF: return "@mpvtv_deinterlace:lavfi=[w3fdif=filter=complex:mode=field:parity=auto:deint=all]";
            default: return "";
        }
    }
}
