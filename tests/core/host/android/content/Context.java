package android.content;

import android.content.pm.ApplicationInfo;
import java.io.File;

/** Host fixture shadow compiled after production classes; only construction-time Context APIs are provided. */
public abstract class Context {
    public static final int MODE_PRIVATE = 0;

    public abstract SharedPreferences getSharedPreferences(String name, int mode);
    public abstract File getFilesDir();
    public abstract ApplicationInfo getApplicationInfo();
}
