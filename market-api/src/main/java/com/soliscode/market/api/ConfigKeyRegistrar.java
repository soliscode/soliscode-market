/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.List;

/// Per-module contributor of `ConfigKey<?>` constants to the global
/// `ConfigKeyCatalog`. Each module that declares typed keys provides one
/// implementation registered as a Spring bean; the catalog aggregates
/// every bean's list at context initialization.
///
/// Example:
/// ```java
/// @Component
/// public class RiskKeysRegistrar implements ConfigKeyRegistrar {
///     @Override
///     public List<ConfigKey<?>> keys() {
///         return List.of(
///             RiskKeys.MAX_ORDER_NOTIONAL,
///             RiskKeys.MAX_NET_LONG_POSITION,
///             RiskKeys.MAX_DAILY_QTY);
///     }
/// }
/// ```
///
/// Registrars are intentionally explicit (no classpath scan) so the
/// catalog's contents are discoverable at compile time.
@FunctionalInterface
public interface ConfigKeyRegistrar {

    /// Returns this module's contribution to the catalog. The returned
    /// list is read once at context initialization; implementations may
    /// return an immutable `List.of(...)`.
    ///
    /// @return this module's typed keys
    List<ConfigKey<?>> keys();
}
