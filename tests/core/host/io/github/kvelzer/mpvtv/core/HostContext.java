// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;

/** Isolated in-memory preference owner for host-only PlaybackStateStore settings tests. */
final class HostContext extends Context {
    private final Map<String, MemoryPreferences> stores = new LinkedHashMap<>();
    private final File root = new File(System.getProperty("java.io.tmpdir"), "mpvtv-core-host-" + System.nanoTime());
    private final ApplicationInfo applicationInfo = new ApplicationInfo();

    HostContext() {
        applicationInfo.dataDir = root.getAbsolutePath();
        File files = getFilesDir();
        if (!files.mkdirs() && !files.isDirectory()) throw new IllegalStateException("Cannot create host filesDir");
    }

    MemoryPreferences preferences(String name) {
        MemoryPreferences value = stores.get(name);
        if (value == null) { value = new MemoryPreferences(); stores.put(name, value); }
        return value;
    }
    @Override public SharedPreferences getSharedPreferences(String name, int mode) { return preferences(name); }
    @Override public File getFilesDir() { return new File(root, "files"); }
    @Override public ApplicationInfo getApplicationInfo() { return applicationInfo; }
}
