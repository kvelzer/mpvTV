// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.content;

import android.content.pm.ApplicationInfo;
import java.io.File;

/** Host fixture shadow adding application-context, component-callback & ContentResolver hooks for library tests. */
public abstract class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String ACTIVITY_SERVICE = "activity";
    private ContentResolver contentResolver;

    public Context getApplicationContext() { return this; }
    public void registerComponentCallbacks(ComponentCallbacks callback) { }
    public Object getSystemService(String name) { return null; }
    public void setHostContentResolver(ContentResolver resolver) { this.contentResolver = resolver; }
    public ContentResolver getContentResolver() { return contentResolver; }
    public abstract SharedPreferences getSharedPreferences(String name, int mode);
    public abstract File getFilesDir();
    public abstract ApplicationInfo getApplicationInfo();
}
