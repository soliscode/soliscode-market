/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Generic provider for runtime-configurable long values, keyed by string.
///
/// Consumers read values via `getLong`; the admin layer writes via `set`.
/// Listeners are notified on every `set` call, enabling logging and
/// downstream cache invalidation without coupling the update source to
/// the consumer.
///
/// Thread safety: implementations must be safe for concurrent read/write
/// from different threads (e.g. matching thread writes, session thread reads).
public interface ConfigProvider {

    /// Returns the current value for the given key, or `defaultValue` if not set.
    ///
    /// @param key the configuration key
    /// @param defaultValue the fallback value when the key is absent
    /// @return the current value, or `defaultValue`
    long getLong(String key, long defaultValue);

    /// Sets the value for the given key and notifies all registered listeners.
    ///
    /// @param key the configuration key
    /// @param value the new value
    void set(String key, long value);

    /// Registers a listener that is notified whenever the value for the given
    /// key changes via `set`.
    ///
    /// @param key the configuration key to watch
    /// @param listener the callback to invoke on change
    void addListener(String key, ConfigChangeListener listener);

    /// Callback interface for configuration value changes.
    @FunctionalInterface
    interface ConfigChangeListener {

        /// Invoked when a configuration value changes.
        ///
        /// @param key the configuration key that changed
        /// @param oldValue the previous value (-1 if the key was not previously set)
        /// @param newValue the new value
        void onChanged(String key, long oldValue, long newValue);
    }
}
