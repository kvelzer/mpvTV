package org.json;

import java.util.ArrayList;
import java.util.List;

/** Host-test subset of Android's JSONArray. */
public class JSONArray {
    private final ArrayList<Object> values;

    public JSONArray() { values = new ArrayList<>(); }
    JSONArray(List<Object> values) { this.values = new ArrayList<>(values); }

    public int length() { return values.size(); }
    public JSONObject optJSONObject(int index) {
        if (index < 0 || index >= values.size()) return null;
        Object value = values.get(index);
        return value instanceof JSONObject ? (JSONObject) value : null;
    }

    @Override public String toString() {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) out.append(',');
            out.append(JSONTokener.serialized(values.get(i)));
        }
        return out.append(']').toString();
    }
}
