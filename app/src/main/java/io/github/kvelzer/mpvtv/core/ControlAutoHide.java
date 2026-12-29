// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Monotonic playing-only control deadline; UI supplies its current suppression state. */
public final class ControlAutoHide {
  private long deadline;
  public void reset() { deadline = 0; }
  public void interaction(long now, long delay) { deadline = now + delay; }
  public boolean due(long now, long delay, long keepVisibleUntil,
      boolean enabled, boolean playing, boolean video, boolean visible, boolean blocked) {
    if (!enabled || !playing || !video || !visible || blocked) { reset(); return false; }
    if (deadline == 0) deadline = now + delay;
    return now >= Math.max(deadline, keepVisibleUntil);
  }
}
