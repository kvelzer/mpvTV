// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.os;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Handler {
    private static final ExecutorService MAIN_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "host-main-looper");
        t.setDaemon(true);
        return t;
    });
    public Handler(Looper looper) { }
    public boolean post(Runnable r) {
        MAIN_EXEC.execute(r);
        return true;
    }
}
