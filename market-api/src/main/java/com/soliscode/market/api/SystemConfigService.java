/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/// Runtime-mutable configuration facade for venue-wide scalars.
///
/// See [ADR 015](../../../../../../../../docs/system-design/system/decisions/015-config-service.md)
/// for the design. This service covers system-scope properties only —
/// firm / session / account entities are served by `ParticipantService`,
/// instruments by `InstrumentService`.
///
/// **Lifecycle:** one singleton per process. In Topology A, mutations are
/// purely in-memory and lost on restart. In Topology B/C with YAML
/// source, mutations are durably appended to the admin broadcast log
/// and replayed on startup. In Topology B/C with JDBC source,
/// mutations dual-write to the log (propagation) and the JDBC tables
/// (authoritative durable store).
///
/// **Read path:** every `get()` resolves overlay → baseline
/// (`MarketProperties`) → `ConfigKey.defaultValue`. Hot-path callers
/// can call `get()` directly; cache-holding callers should register a
/// `ConfigChangeListener` to invalidate on change.
///
/// **Write path:** `set()` validates at ingress, appends to the broadcast
/// log (B/C) or applies in-memory (A), and returns a future that
/// completes on durable log append (B/C) or immediately (A). Listeners
/// fire synchronously on the broadcast-draining thread. See
/// `ConfigChangeListener` for the threading contract.
public interface SystemConfigService {

    /// Returns the current value for the key, resolving overlay → baseline
    /// → `ConfigKey.defaultValue`. Always non-null.
    ///
    /// @param key the typed config key
    /// @param <T> the value type
    /// @return the current value
    <T> T get(ConfigKey<T> key);

    /// T-0195: the current value once any in-flight mutation of the config has been fully applied.
    ///
    /// For the admin API, whose readers act on a broadcast they have just seen: an implementation
    /// that publishes a mutation before applying it locally (the broadcast log is the source of
    /// truth) must not let such a reader see the broadcast ahead of the value. [#get] stays lock-free
    /// for the trading paths; this read may wait for a writer.
    ///
    /// @param key the typed config key
    /// @param <T> the value type
    /// @return the current value, no earlier than the last published mutation
    default <T> T readCommitted(final ConfigKey<T> key) {
        return get(key);
    }

    /// Sets a new value for the key. Runs ingress validation; on failure
    /// returns a future that completes exceptionally with a
    /// `ConfigValidationException` carrying the `ValidationResult`.
    /// On success, appends a mutation command to the durable log (B/C)
    /// or applies in-memory (A). The returned future completes when the
    /// mutation is durable (log append for B/C, immediately for A).
    ///
    /// @param key the typed config key
    /// @param value the proposed new value
    /// @param principal the authenticated actor (audit + authorization)
    /// @param reason human-readable why-string (mandatory; empty rejects)
    /// @param <T> the value type
    /// @return future completing on durable append
    <T> CompletableFuture<Void> set(ConfigKey<T> key, T value,
                                    Principal principal, String reason);

    /// Clears any runtime override for the key, reverting to baseline.
    /// Same durability + propagation semantics as `set()`.
    ///
    /// @param key the typed config key
    /// @param principal the authenticated actor
    /// @param reason human-readable why-string (mandatory)
    /// @param <T> the value type
    /// @return future completing on durable append
    <T> CompletableFuture<Void> reset(ConfigKey<T> key,
                                      Principal principal, String reason);

    /// Applies a batch of updates atomically. All validators run against
    /// the proposed post-state; if any validator rejects, the whole batch
    /// fails and no overlay entry is changed. One broadcast log record
    /// carries the batch; replay applies atomically.
    ///
    /// @param updates the batch of updates; empty batches complete immediately
    /// @param principal the authenticated actor
    /// @param reason human-readable why-string (mandatory)
    /// @return future completing on durable append
    CompletableFuture<Void> applyAll(List<ConfigUpdate<?>> updates,
                                     Principal principal, String reason);

    /// Registers a change listener for the given key. The listener is
    /// invoked synchronously on the command-draining thread whenever the
    /// value changes. See `ConfigChangeListener` for the threading
    /// contract.
    ///
    /// Listeners registered before the service initializes are fired
    /// once with `ChangeSource.STARTUP_BASELINE` to prime caches.
    ///
    /// @param key the typed config key
    /// @param listener the callback
    /// @param <T> the value type
    <T> void onChange(ConfigKey<T> key, ConfigChangeListener<T> listener);

    /// Returns a consistent snapshot of the current configuration for
    /// use by validators implementing cross-key invariants.
    ///
    /// @return a read-only snapshot
    ConfigSnapshot snapshot();

    /// Returns the typed-key catalog — the aggregated registry of every
    /// `ConfigKey<?>` declared across all modules. Used by the admin
    /// REST controller to resolve operator-supplied key names, and by
    /// startup validation to run every validator against the baseline.
    ///
    /// @return the catalog, never null
    ConfigKeyCatalog catalog();
}
