// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Two-finger pan and pinch-scale state with no Android runtime dependencies. */
public final class VideoTransformGesture {
    private float zoom = 1, panX, panY, lastFocusX, lastFocusY;
    private boolean active;

    public void begin(float zoom, float panX, float panY, float focusX, float focusY,
            boolean enabled) {
        this.zoom = zoom;
        this.panX = panX;
        this.panY = panY;
        lastFocusX = focusX;
        lastFocusY = focusY;
        active = enabled;
    }

    public boolean update(float focusX, float focusY, float scaleFactor) {
        if (!active)
            return false;
        panX += focusX - lastFocusX;
        panY += focusY - lastFocusY;
        lastFocusX = focusX;
        lastFocusY = focusY;
        zoom = Math.max(.25f, Math.min(5, zoom * scaleFactor));
        return true;
    }

    public void finish() { active = false; }
    public float zoom() { return zoom; }
    public float panX() { return panX; }
    public float panY() { return panY; }
}
