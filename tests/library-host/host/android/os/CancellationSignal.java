// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.os;

public final class CancellationSignal {
    public interface OnCancelListener { void onCancel(); }
    private boolean cancelled;
    private OnCancelListener listener;

    public synchronized boolean isCanceled() { return cancelled; }

    public void setOnCancelListener(OnCancelListener listener) {
        boolean alreadyCancelled;
        synchronized (this) {
            this.listener = listener;
            alreadyCancelled = cancelled;
        }
        if (alreadyCancelled && listener != null) listener.onCancel();
    }

    public void cancel() {
        OnCancelListener toNotify;
        synchronized (this) {
            if (cancelled) return;
            cancelled = true;
            toNotify = listener;
        }
        if (toNotify != null) toNotify.onCancel();
    }
}
