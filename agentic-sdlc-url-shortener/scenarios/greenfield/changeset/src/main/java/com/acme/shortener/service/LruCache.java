package com.acme.shortener.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Small synchronized LRU cache for the redirect hot path. */
public final class LruCache<K, V> {

    private final int capacity;
    private final LinkedHashMap<K, V> map;

    public LruCache(int capacity) {
        this.capacity = Math.max(0, capacity);
        this.map = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > LruCache.this.capacity;
            }
        };
    }

    public synchronized Optional<V> get(K key) {
        return Optional.ofNullable(map.get(key));
    }

    public synchronized void put(K key, V value) {
        if (capacity > 0) {
            map.put(key, value);
        }
    }

    public synchronized void invalidate(K key) {
        map.remove(key);
    }

    public synchronized int size() {
        return map.size();
    }
}
