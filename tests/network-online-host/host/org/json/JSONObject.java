package org.json;

import java.util.LinkedHashMap;
import java.util.Map;

/** Host-test subset of Android's JSONObject. */
public class JSONObject {
    private final LinkedHashMap<String, Object> values;

    public JSONObject() { values = new LinkedHashMap<>(); }
    public JSONObject(String json) throws JSONException {
        Object value = new JSONTokener(json).nextValue();
        if (!(value instanceof JSONObject)) throw new JSONException("Not a JSON object");
        values = new LinkedHashMap<>(((JSONObject) value).values);
    }
    JSONObject(Map<String, Object> values) { this.values = new LinkedHashMap<>(values); }

    public JSONObject put(String key, Object value) throws JSONException {
        if (key == null) throw new JSONException("Null object key");
        values.put(key, value);
        return this;
    }
    public JSONArray optJSONArray(String key) {
        Object value = values.get(key);
        return value instanceof JSONArray ? (JSONArray) value : null;
    }
    public JSONObject optJSONObject(String key) {
        Object value = values.get(key);
        return value instanceof JSONObject ? (JSONObject) value : null;
    }
    public String optString(String key, String fallback) {
        Object value = values.get(key);
        return value == null ? fallback : String.valueOf(value);
    }
    public long optLong(String key) { return optLong(key, 0); }
    public boolean optBoolean(String key) { return optBoolean(key, false); }
    public long optLong(String key, long fallback) {
        Object value = values.get(key);
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) {
            try { return Long.parseLong((String) value); }
            catch (NumberFormatException ignored) { }
        }
        return fallback;
    }
    public boolean optBoolean(String key, boolean fallback) {
        Object value = values.get(key);
        if (value instanceof Boolean) return ((Boolean) value).booleanValue();
        if (value instanceof String) {
            if ("true".equalsIgnoreCase((String) value)) return true;
            if ("false".equalsIgnoreCase((String) value)) return false;
        }
        return fallback;
    }

    @Override public String toString() {
        StringBuilder out = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            if (!first) out.append(',');
            first = false;
            out.append(JSONTokener.quote(entry.getKey())).append(':')
                    .append(JSONTokener.serialized(entry.getValue()));
        }
        return out.append('}').toString();
    }
}
