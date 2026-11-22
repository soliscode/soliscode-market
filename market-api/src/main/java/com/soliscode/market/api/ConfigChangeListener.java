/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Callback fired when a `ConfigKey`'s value changes at runtime.
///
/// **Threading contract:** fires synchronously on the command-draining
/// thread that applied the mutation (matching thread in B/C; REST thread
/// in A). Implementations MUST be fast and non-blocking — typical
/// implementations update a `volatile` field, increment an atomic
/// counter, or post a task to another thread's inbox. Exceptions thrown
/// by a listener are caught + logged; the underlying `set()` still
/// completes, and other listeners for the same key still fire.
///
/// **Ordering contract:** listeners for the same key fire in registration
/// order. Listeners across different keys are ordered only by the order
/// in which the sequencer delivered the corresponding commands.
///
/// **Replay contract:** listeners are invoked on command-log replay as
/// well as on live dispatch. Implementations must be idempotent — the
/// `source == REPLAY` flag is available for listeners that want to
/// suppress side effects (e.g. audit writes) during replay.
///
/// @param <T> the value type of the key this listener observes
@FunctionalInterface
public interface ConfigChangeListener<T> {

    /// Invoked after a configuration change has been applied to the
    /// service's overlay.
    ///
    /// @param key the key that changed
    /// @param oldValue the previous value (or the key's default if this
    ///                 is the first `set()` for the key)
    /// @param newValue the new value
    /// @param source origin of the change (REST, replay, baseline, ...)
    void onChange(ConfigKey<T> key, T oldValue, T newValue, ChangeSource source);
}
