// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.InterruptedIOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.List;

/** A caller-owned token for blocking work performed on a worker thread. */
public final class Cancellation {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final List<Runnable> cleanup = new ArrayList<>();
    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) return;
        List<Runnable> callbacks;
        synchronized (cleanup) { callbacks = new ArrayList<>(cleanup); cleanup.clear(); }
        for (Runnable action : callbacks) try { action.run(); } catch (RuntimeException ignored) { }
    }
    public final class Registration implements AutoCloseable {
        private final Runnable action;
        private Registration(Runnable action) { this.action = action; }
        @Override public void close() { synchronized (cleanup) { cleanup.remove(action); } }
    }
    /** Register socket/OS cancellation; unregister when the operation releases its resource. */
    public Registration onCancel(Runnable action) {
        boolean run;
        synchronized (cleanup) { run = cancelled.get(); if (!run) cleanup.add(action); }
        if (run) action.run();
        return new Registration(action);
    }
    public boolean isCancelled() { return cancelled.get() || Thread.currentThread().isInterrupted(); }
    public void check() throws InterruptedIOException {
        if (isCancelled()) throw new InterruptedIOException("Operation cancelled");
    }
}
