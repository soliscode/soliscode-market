/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.soliscode.market.api.ConfigChangeListener;
import com.soliscode.market.api.ConfigProvider;

/// Thread-safe in-memory implementation of `ConfigProvider` backed by
/// `ConcurrentHashMap`.
///
/// The `set` method performs a volatile write (via `ConcurrentHashMap.put`)
/// and then notifies all registered listeners for the key. Listeners are
/// invoked synchronously on the calling thread.
///
/// Suitable for single-process topologies where the matching thread writes
/// config updates and the session thread reads them.
public final class InMemoryConfigProvider implements ConfigProvider {

    private final ConcurrentHashMap<String, Long> values = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<ConfigChangeListener>> listeners =
            new ConcurrentHashMap<>();

    /// Creates an empty config provider.
    public InMemoryConfigProvider() {}

    @Override
    public long getLong(final String key, final long defaultValue) {
        Long val = values.get(key);
        return val != null ? val : defaultValue;
    }

    @Override
    public void set(final String key, final long value) {
        Long previous = values.put(key, value);
        long oldValue = previous != null ? previous : -1L;
        if (oldValue != value) {
            List<ConfigChangeListener> keyListeners = listeners.get(key);
            if (keyListeners != null) {
                for (final ConfigChangeListener listener : keyListeners) {
                    listener.onChanged(key, oldValue, value);
                }
            }
        }
    }

    @Override
    public void addListener(final String key, final ConfigChangeListener listener) {
        listeners.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>()).add(listener);
    }
}
