package android.content;

import android.os.Bundle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/** Minimal extra-only Intent fixture for host PlaybackContext tests. */
public final class Intent {
    private final Map<String, Object> extras = new LinkedHashMap<>();

    public Intent putStringArrayListExtra(String name, ArrayList<String> value) {
        extras.put(name, value);
        return this;
    }
    @SuppressWarnings("unchecked")
    public ArrayList<String> getStringArrayListExtra(String name) {
        return (ArrayList<String>) extras.get(name);
    }
    public Intent putExtra(String name, Bundle value) {
        extras.put(name, value);
        return this;
    }
    public Bundle getBundleExtra(String name) {
        Object value = extras.get(name);
        return value instanceof Bundle ? (Bundle) value : null;
    }
    public void removeExtra(String name) { extras.remove(name); }
}
