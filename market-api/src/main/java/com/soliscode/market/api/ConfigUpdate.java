/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// One entry in a batch-atomic `SystemConfigService.applyAll(...)` call.
///
/// The record binds a typed `ConfigKey<T>` to a proposed new value of the
/// same type. Batching guarantees that all validators run against the
/// proposed post-state and either all updates apply or none do.
///
/// Example:
/// ```java
/// service.applyAll(List.of(
///     new ConfigUpdate<>(RiskKeys.MAX_ORDER_NOTIONAL, 20_000_000L),
///     new ConfigUpdate<>(RiskKeys.MAX_DAILY_QTY, 500_000L)),
///   principal, "raise for month-end");
/// ```
///
/// @param key the typed config key
/// @param value the proposed new value
/// @param <T> the value type
public record ConfigUpdate<T>(ConfigKey<T> key, T value) {

    /// Compact constructor — enforces non-null key. Value may be null only
    /// when the key's type explicitly admits it (rare).
    public ConfigUpdate {
        if (key == null) {
            throw new IllegalArgumentException("ConfigUpdate.key must be non-null");
        }
    }
}
