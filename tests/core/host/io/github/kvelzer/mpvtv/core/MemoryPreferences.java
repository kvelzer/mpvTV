// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.SharedPreferences;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Synchronous test preferences with Android's typed reads and editor staging semantics. */
final class MemoryPreferences implements SharedPreferences {
    private final Map<String, Object> values = new LinkedHashMap<>();

    void putRaw(String key, Object value) { values.put(key, value); }

    @Override public synchronized Map<String, ?> getAll() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }
    @Override public synchronized String getString(String key, String fallback) {
        Object value = values.get(key);
        return value == null ? fallback : (String) value;
    }
    @Override @SuppressWarnings("unchecked")
    public synchronized Set<String> getStringSet(String key, Set<String> fallback) {
        Object value = values.get(key);
        return value == null ? fallback : new LinkedHashSet<>((Set<String>) value);
    }
    @Override public synchronized int getInt(String key, int fallback) {
        Object value = values.get(key);
        return value == null ? fallback : (Integer) value;
    }
    @Override public synchronized long getLong(String key, long fallback) {
        Object value = values.get(key);
        return value == null ? fallback : (Long) value;
    }
    @Override public synchronized float getFloat(String key, float fallback) {
        Object value = values.get(key);
        return value == null ? fallback : (Float) value;
    }
    @Override public synchronized boolean getBoolean(String key, boolean fallback) {
        Object value = values.get(key);
        return value == null ? fallback : (Boolean) value;
    }
    @Override public synchronized boolean contains(String key) { return values.containsKey(key); }
    @Override public SharedPreferences.Editor edit() { return new MemoryEditor(); }
    @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }
    @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }

    private final class MemoryEditor implements SharedPreferences.Editor {
        private final Map<String, Object> updates = new LinkedHashMap<>();
        private boolean clear;

        @Override public SharedPreferences.Editor putString(String key, String value) { updates.put(key, value); return this; }
        @Override public SharedPreferences.Editor putStringSet(String key, Set<String> value) {
            updates.put(key, value == null ? null : new LinkedHashSet<>(value)); return this;
        }
        @Override public SharedPreferences.Editor putInt(String key, int value) { updates.put(key, value); return this; }
        @Override public SharedPreferences.Editor putLong(String key, long value) { updates.put(key, value); return this; }
        @Override public SharedPreferences.Editor putFloat(String key, float value) { updates.put(key, value); return this; }
        @Override public SharedPreferences.Editor putBoolean(String key, boolean value) { updates.put(key, value); return this; }
        @Override public SharedPreferences.Editor remove(String key) { updates.put(key, this); return this; }
        @Override public SharedPreferences.Editor clear() { clear = true; return this; }
        @Override public boolean commit() { write(); return true; }
        @Override public void apply() { write(); }
        private void write() {
            synchronized (MemoryPreferences.this) {
                if (clear) values.clear();
                for (Map.Entry<String, Object> update : updates.entrySet()) {
                    if (update.getValue() == this) values.remove(update.getKey());
                    else values.put(update.getKey(), update.getValue());
                }
            }
        }
    }
}
