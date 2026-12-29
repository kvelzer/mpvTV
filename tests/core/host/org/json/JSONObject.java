package org.json;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** Deterministic host JSON object covering the Android core-store API surface. */
public class JSONObject {
    private final LinkedHashMap<String, Object> values = new LinkedHashMap<>();

    public JSONObject() { }
    public JSONObject(Map map) {
        for (Object entryObject : map.entrySet()) {
            Map.Entry entry = (Map.Entry) entryObject;
            values.put(String.valueOf(entry.getKey()), entry.getValue());
        }
    }
    public JSONObject(String encoded) throws JSONException {
        Object parsed = parse(encoded);
        if (!(parsed instanceof JSONObject)) throw new JSONException("Expected JSON object");
        values.putAll(((JSONObject) parsed).values);
    }

    public JSONObject put(String key, Object value) throws JSONException {
        if (key == null) throw new JSONException("Null JSON key");
        if (value == null) values.remove(key);
        else {
            if (value instanceof Double && !Double.isFinite((Double) value)
                    || value instanceof Float && !Float.isFinite((Float) value))
                throw new JSONException("Non-finite JSON number");
            values.put(key, value);
        }
        return this;
    }
    public JSONObject put(String key, int value) throws JSONException { return put(key, Integer.valueOf(value)); }
    public JSONObject put(String key, long value) throws JSONException { return put(key, Long.valueOf(value)); }
    public JSONObject put(String key, double value) throws JSONException { return put(key, Double.valueOf(value)); }
    public JSONObject put(String key, boolean value) throws JSONException { return put(key, Boolean.valueOf(value)); }

    public boolean has(String key) { return values.containsKey(key); }
    public boolean isNull(String key) { return !values.containsKey(key) || values.get(key) == null; }
    public Object remove(String key) { return values.remove(key); }
    public int length() { return values.size(); }
    public Iterator<String> keys() { return values.keySet().iterator(); }
    public Object opt(String key) { return values.get(key); }
    public Object get(String key) throws JSONException {
        Object value = values.get(key);
        if (value == null) throw new JSONException("Missing JSON key: " + key);
        return value;
    }
    public String getString(String key) throws JSONException {
        Object value = get(key);
        if (!(value instanceof String)) throw new JSONException("Not a string: " + key);
        return (String) value;
    }
    public String optString(String key) { return optString(key, ""); }
    public String optString(String key, String fallback) {
        Object value = values.get(key);
        return value instanceof String ? (String) value : fallback;
    }
    public long optLong(String key) { return optLong(key, 0); }
    public long optLong(String key, long fallback) {
        Object value = values.get(key);
        if (value instanceof Number) return ((Number) value).longValue();
        if (value instanceof String) try { return Long.parseLong((String) value); } catch (NumberFormatException ignored) { }
        return fallback;
    }
    public int optInt(String key) { return optInt(key, 0); }
    public int optInt(String key, int fallback) {
        Object value = values.get(key);
        if (value instanceof Number) return ((Number) value).intValue();
        if (value instanceof String) try { return Integer.parseInt((String) value); } catch (NumberFormatException ignored) { }
        return fallback;
    }
    public double optDouble(String key) { return optDouble(key, Double.NaN); }
    public double optDouble(String key, double fallback) {
        Object value = values.get(key);
        if (value instanceof Number) return ((Number) value).doubleValue();
        if (value instanceof String) try { return Double.parseDouble((String) value); } catch (NumberFormatException ignored) { }
        return fallback;
    }
    public boolean optBoolean(String key) { return optBoolean(key, false); }
    public boolean optBoolean(String key, boolean fallback) {
        Object value = values.get(key);
        return value instanceof Boolean ? (Boolean) value : fallback;
    }
    public JSONArray optJSONArray(String key) {
        Object value = values.get(key);
        return value instanceof JSONArray ? (JSONArray) value : null;
    }
    public JSONObject optJSONObject(String key) {
        Object value = values.get(key);
        return value instanceof JSONObject ? (JSONObject) value : null;
    }
    public JSONArray getJSONArray(String key) throws JSONException {
        Object value = get(key);
        if (!(value instanceof JSONArray)) throw new JSONException("Not an array: " + key);
        return (JSONArray) value;
    }
    public JSONObject getJSONObject(String key) throws JSONException {
        Object value = get(key);
        if (!(value instanceof JSONObject)) throw new JSONException("Not an object: " + key);
        return (JSONObject) value;
    }

    @Override public String toString() { return stringify(this); }

    static Object parse(String encoded) throws JSONException {
        Parser parser = new Parser(encoded);
        Object result = parser.value();
        parser.space();
        if (parser.index != encoded.length()) throw parser.error("Trailing JSON input");
        return result;
    }

    static String stringify(Object value) {
        if (value == null) return "null";
        if (value instanceof String) return quote((String) value);
        if (value instanceof Boolean || value instanceof Integer || value instanceof Long) return value.toString();
        if (value instanceof Double || value instanceof Float) {
            double number = ((Number) value).doubleValue();
            if (!Double.isFinite(number)) throw new IllegalArgumentException("Non-finite JSON number");
            return value.toString();
        }
        if (value instanceof JSONObject) {
            StringBuilder out = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> entry : ((JSONObject) value).values.entrySet()) {
                if (!first) out.append(',');
                first = false;
                out.append(quote(entry.getKey())).append(':').append(stringify(entry.getValue()));
            }
            return out.append('}').toString();
        }
        if (value instanceof JSONArray) return ((JSONArray) value).encode();
        throw new IllegalArgumentException("Unsupported JSON value: " + value.getClass());
    }

    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        return out.append('"').toString();
    }

    private static final class Parser {
        final String input;
        int index;
        Parser(String input) { this.input = input; }
        JSONException error(String message) { return new JSONException(message + " at " + index); }
        void space() { while (index < input.length() && Character.isWhitespace(input.charAt(index))) index++; }
        boolean take(char expected) {
            space();
            if (index < input.length() && input.charAt(index) == expected) { index++; return true; }
            return false;
        }
        void require(char expected) throws JSONException {
            if (!take(expected)) throw error("Expected '" + expected + "'");
        }
        Object value() throws JSONException {
            space();
            if (index >= input.length()) throw error("Missing JSON value");
            char c = input.charAt(index);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (input.startsWith("true", index)) { index += 4; return Boolean.TRUE; }
            if (input.startsWith("false", index)) { index += 5; return Boolean.FALSE; }
            if (input.startsWith("null", index)) { index += 4; return null; }
            return number();
        }
        JSONObject object() throws JSONException {
            JSONObject result = new JSONObject();
            require('{');
            if (take('}')) return result;
            do {
                space();
                if (index >= input.length() || input.charAt(index) != '"') throw error("Expected object key");
                String key = string();
                require(':');
                result.put(key, value());
            } while (take(','));
            require('}');
            return result;
        }
        JSONArray array() throws JSONException {
            JSONArray result = new JSONArray();
            require('[');
            if (take(']')) return result;
            do { result.put(value()); } while (take(','));
            require(']');
            return result;
        }
        String string() throws JSONException {
            require('"');
            StringBuilder out = new StringBuilder();
            while (index < input.length()) {
                char c = input.charAt(index++);
                if (c == '"') return out.toString();
                if (c == '\\') {
                    if (index >= input.length()) throw error("Incomplete escape");
                    char escaped = input.charAt(index++);
                    switch (escaped) {
                        case '"': case '\\': case '/': out.append(escaped); break;
                        case 'b': out.append('\b'); break;
                        case 'f': out.append('\f'); break;
                        case 'n': out.append('\n'); break;
                        case 'r': out.append('\r'); break;
                        case 't': out.append('\t'); break;
                        case 'u':
                            if (index + 4 > input.length()) throw error("Incomplete Unicode escape");
                            try { out.append((char) Integer.parseInt(input.substring(index, index + 4), 16)); }
                            catch (NumberFormatException invalid) { throw error("Invalid Unicode escape"); }
                            index += 4;
                            break;
                        default: throw error("Invalid escape");
                    }
                } else {
                    if (c < 0x20) throw error("Control character in string");
                    out.append(c);
                }
            }
            throw error("Unterminated string");
        }
        Number number() throws JSONException {
            space();
            int start = index;
            if (index < input.length() && input.charAt(index) == '-') index++;
            while (index < input.length() && Character.isDigit(input.charAt(index))) index++;
            boolean decimal = false;
            if (index < input.length() && input.charAt(index) == '.') {
                decimal = true; index++;
                while (index < input.length() && Character.isDigit(input.charAt(index))) index++;
            }
            if (index < input.length() && (input.charAt(index) == 'e' || input.charAt(index) == 'E')) {
                decimal = true; index++;
                if (index < input.length() && (input.charAt(index) == '+' || input.charAt(index) == '-')) index++;
                while (index < input.length() && Character.isDigit(input.charAt(index))) index++;
            }
            if (start == index) throw error("Expected JSON value");
            String token = input.substring(start, index);
            try {
                if (decimal) {
                    double result = Double.parseDouble(token);
                    if (!Double.isFinite(result)) throw error("Non-finite JSON number");
                    return Double.valueOf(result);
                }
                return Long.valueOf(token);
            } catch (NumberFormatException invalid) {
                throw error("Invalid JSON number");
            }
        }
    }
}
