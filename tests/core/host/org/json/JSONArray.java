package org.json;

import java.util.ArrayList;
import java.util.Collection;

/** Deterministic host JSON array covering the Android core-store API surface. */
public class JSONArray {
    private final ArrayList<Object> values = new ArrayList<>();

    public JSONArray() { }
    public JSONArray(Collection values) { this.values.addAll(values); }
    public JSONArray(String encoded) throws JSONException {
        Object parsed = JSONObject.parse(encoded);
        if (!(parsed instanceof JSONArray)) throw new JSONException("Expected JSON array");
        values.addAll(((JSONArray) parsed).values);
    }

    public JSONArray put(Object value) { values.add(value); return this; }
    public JSONArray put(int index, Object value) throws JSONException {
        if (index < 0 || index > values.size()) throw new JSONException("Invalid array index: " + index);
        if (index == values.size()) values.add(value); else values.set(index, value);
        return this;
    }
    public int length() { return values.size(); }
    public Object opt(int index) { return index >= 0 && index < values.size() ? values.get(index) : null; }
    public Object get(int index) throws JSONException {
        if (index < 0 || index >= values.size()) throw new JSONException("Invalid array index: " + index);
        return values.get(index);
    }
    public String optString(int index) { return optString(index, ""); }
    public String optString(int index, String fallback) {
        Object value = opt(index);
        return value instanceof String ? (String) value : fallback;
    }
    public String getString(int index) throws JSONException {
        Object value = get(index);
        if (!(value instanceof String)) throw new JSONException("Array value is not a string");
        return (String) value;
    }
    public JSONObject getJSONObject(int index) throws JSONException {
        Object value = get(index);
        if (!(value instanceof JSONObject)) throw new JSONException("Array value is not an object");
        return (JSONObject) value;
    }
    public JSONObject optJSONObject(int index) {
        Object value = opt(index);
        return value instanceof JSONObject ? (JSONObject) value : null;
    }

    String encode() {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) out.append(',');
            out.append(JSONObject.stringify(values.get(i)));
        }
        return out.append(']').toString();
    }
    @Override public String toString() { return encode(); }
}
