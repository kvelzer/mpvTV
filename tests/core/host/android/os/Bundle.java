package android.os;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Minimal in-memory Bundle fixture; no Android parcel or process runtime is involved. */
public final class Bundle {
    private final Map<String, Object> values = new LinkedHashMap<>();

    public Bundle() { }
    public Bundle(Bundle other) { values.putAll(other.values); }

    public void putString(String key, String value) { values.put(key, value); }
    public String getString(String key) {
        Object value = values.get(key);
        return value instanceof String ? (String) value : null;
    }
    public String getString(String key, String fallback) {
        String value = getString(key);
        return value == null ? fallback : value;
    }
    public Object get(String key) { return values.get(key); }
    public Set<String> keySet() { return values.keySet(); }
}
