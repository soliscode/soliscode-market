/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Collection;
import java.util.Optional;

/// Runtime-mutable configuration schema registry. Aggregates every
/// `ConfigKey<?>` declared across all modules into a single lookup
/// surface used by:
///
/// - the admin REST controller to resolve a dotted-path key name posted
///   by an operator into its typed `ConfigKey<?>` constant;
/// - `MarketConfigValidator` at startup to run every validator against
///   the corresponding `MarketProperties` baseline value;
/// - the admin UI (future) to populate autocomplete.
///
/// Phase 2 implementation aggregates `ConfigKeyRegistrar` beans in the
/// Spring context. Each module exposing keys contributes one registrar;
/// the implementation concatenates the lists into one flat map keyed on
/// `ConfigKey.name()`.
///
/// Thread safety: implementations must be safe for concurrent reads.
/// The catalog is immutable after Spring context initialization.
public interface ConfigKeyCatalog {

    /// Returns the `ConfigKey<?>` with the given dotted-path name, or
    /// empty if none is registered.
    ///
    /// @param name dotted-path identifier (e.g. `"risk.max-order-notional"`)
    /// @return the matching key, or empty
    Optional<ConfigKey<?>> find(String name);

    /// Returns every registered key. Iteration order is unspecified.
    ///
    /// @return all registered keys
    Collection<ConfigKey<?>> all();

    /// Returns the number of registered keys.
    ///
    /// @return the catalog size
    default int size() {
        return all().size();
    }
}
