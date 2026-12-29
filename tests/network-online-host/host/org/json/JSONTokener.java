package org.json;

import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * Small, strict JSON reader for host fixtures only. It implements just the
 * Android org.json surface exercised by SubtitleSearchProvider.
 */
public class JSONTokener {
    private final String input;
    private int offset;

    public JSONTokener(String input) { this.input = input == null ? "" : input; }

    public Object nextValue() throws JSONException {
        skipSpace();
        if (offset >= input.length()) throw error("Expected a JSON value");
        char next = input.charAt(offset);
        if (next == '{') return object();
        if (next == '[') return array();
        if (next == '"') return string();
        if (next == '-' || next >= '0' && next <= '9') return number();
        if (literal("true")) return Boolean.TRUE;
        if (literal("false")) return Boolean.FALSE;
        if (literal("null")) return null;
        throw error("Invalid JSON value");
    }

    private JSONObject object() throws JSONException {
        offset++;
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        skipSpace();
        if (take('}')) return new JSONObject(values);
        while (true) {
            skipSpace();
            if (offset >= input.length() || input.charAt(offset) != '"') throw error("Expected an object key");
            String key = string();
            skipSpace();
            if (!take(':')) throw error("Expected ':' after object key");
            values.put(key, nextValue());
            skipSpace();
            if (take('}')) return new JSONObject(values);
            if (!take(',')) throw error("Expected ',' or '}' in object");
        }
    }

    private JSONArray array() throws JSONException {
        offset++;
        ArrayList<Object> values = new ArrayList<>();
        skipSpace();
        if (take(']')) return new JSONArray(values);
        while (true) {
            values.add(nextValue());
            skipSpace();
            if (take(']')) return new JSONArray(values);
            if (!take(',')) throw error("Expected ',' or ']' in array");
        }
    }

    private String string() throws JSONException {
        if (!take('"')) throw error("Expected a string");
        StringBuilder value = new StringBuilder();
        while (offset < input.length()) {
            char next = input.charAt(offset++);
            if (next == '"') return value.toString();
            if (next == '\\') {
                if (offset >= input.length()) throw error("Unfinished string escape");
                char escaped = input.charAt(offset++);
                switch (escaped) {
                    case '"': case '\\': case '/': value.append(escaped); break;
                    case 'b': value.append('\b'); break;
                    case 'f': value.append('\f'); break;
                    case 'n': value.append('\n'); break;
                    case 'r': value.append('\r'); break;
                    case 't': value.append('\t'); break;
                    case 'u':
                        if (offset + 4 > input.length()) throw error("Short Unicode escape");
                        try { value.append((char) Integer.parseInt(input.substring(offset, offset + 4), 16)); }
                        catch (NumberFormatException error) { throw error("Invalid Unicode escape", error); }
                        offset += 4;
                        break;
                    default: throw error("Unknown string escape");
                }
            } else {
                if (next < 0x20) throw error("Control character in string");
                value.append(next);
            }
        }
        throw error("Unclosed string");
    }

    private Number number() throws JSONException {
        int start = offset;
        if (input.charAt(offset) == '-') offset++;
        while (offset < input.length() && Character.isDigit(input.charAt(offset))) offset++;
        boolean decimal = false;
        if (offset < input.length() && input.charAt(offset) == '.') {
            decimal = true; offset++;
            while (offset < input.length() && Character.isDigit(input.charAt(offset))) offset++;
        }
        if (offset < input.length() && (input.charAt(offset) == 'e' || input.charAt(offset) == 'E')) {
            decimal = true; offset++;
            if (offset < input.length() && (input.charAt(offset) == '+' || input.charAt(offset) == '-')) offset++;
            while (offset < input.length() && Character.isDigit(input.charAt(offset))) offset++;
        }
        String token = input.substring(start, offset);
        try {
            if (decimal) return Double.valueOf(token);
            return Long.valueOf(token);
        } catch (NumberFormatException error) { throw error("Invalid number", error); }
    }

    private boolean literal(String value) {
        if (!input.regionMatches(offset, value, 0, value.length())) return false;
        offset += value.length();
        return true;
    }

    private void skipSpace() {
        while (offset < input.length() && Character.isWhitespace(input.charAt(offset))) offset++;
    }

    private boolean take(char expected) {
        if (offset >= input.length() || input.charAt(offset) != expected) return false;
        offset++;
        return true;
    }

    private JSONException error(String message) { return new JSONException(message + " at offset " + offset); }
    private JSONException error(String message, Throwable cause) { return new JSONException(message + " at offset " + offset, cause); }

    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char next = value.charAt(i);
            switch (next) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (next < 0x20) out.append(String.format("\\u%04x", (int) next));
                    else out.append(next);
            }
        }
        return out.append('"').toString();
    }

    static String serialized(Object value) {
        if (value == null) return "null";
        if (value instanceof JSONObject || value instanceof JSONArray) return value.toString();
        if (value instanceof String) return quote((String) value);
        if (value instanceof Boolean || value instanceof Number) return value.toString();
        return quote(value.toString());
    }
}
