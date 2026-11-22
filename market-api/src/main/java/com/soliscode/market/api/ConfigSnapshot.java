/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Read-only view of the current configuration values passed to
/// `Validator.validate(...)`. The validator can query other keys via
/// `get(key)` to implement cross-key invariants (e.g.
/// "heartbeat-interval must be <= ttl/2").
///
/// The snapshot is consistent for the duration of the validator call —
/// no other mutation races through it.
public interface ConfigSnapshot {

    /// Returns the current value for the given key, or the key's default
    /// value if no runtime override is in effect.
    ///
    /// @param key the configuration key
    /// @param <T> the value type
    /// @return the current value
    <T> T get(ConfigKey<T> key);
}
