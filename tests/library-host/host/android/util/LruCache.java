// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package android.util;

import java.util.LinkedHashMap;
import java.util.Map;

public class LruCache<K, V> {
    private final LinkedHashMap<K, V> map = new LinkedHashMap<>(0, 0.75f, true);
    private final int maxSize;
    private int size;

    public LruCache(int maxSize) {
        if (maxSize <= 0) throw new IllegalArgumentException("maxSize <= 0");
        this.maxSize = maxSize;
    }

    protected int sizeOf(K key, V value) { return 1; }

    public final synchronized V get(K key) { return map.get(key); }

    public final synchronized V put(K key, V value) {
        V prev = map.put(key, value);
        size += sizeOf(key, value);
        if (prev != null) size -= sizeOf(key, prev);
        trimToSize(maxSize);
        return prev;
    }

    public final synchronized V remove(K key) {
        V prev = map.remove(key);
        if (prev != null) size -= sizeOf(key, prev);
        return prev;
    }

    public final synchronized void evictAll() {
        map.clear();
        size = 0;
    }

    public final synchronized int maxSize() { return maxSize; }

    public final synchronized int size() { return size; }

    public final synchronized Map<K, V> snapshot() {
        return new LinkedHashMap<>(map);
    }

    public synchronized void trimToSize(int limit) {
        while (size > limit && !map.isEmpty()) {
            Map.Entry<K, V> eldest = map.entrySet().iterator().next();
            map.remove(eldest.getKey());
            size -= sizeOf(eldest.getKey(), eldest.getValue());
        }
    }
}
