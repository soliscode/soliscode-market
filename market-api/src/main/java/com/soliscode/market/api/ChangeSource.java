/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Origin of a runtime configuration change. Carried on every mutation
/// command and surfaced to change listeners so consumers can distinguish
/// admin-driven changes from startup baseline loading.
public enum ChangeSource {

    /// Admin REST endpoint (`PUT /admin/config/{key}`).
    REST,

    /// Admin FIX session (admin-CompId authenticated).
    FIX_ADMIN,

    /// JMX mutation.
    JMX,

    /// Initial startup baseline applied from the YAML / JDBC source.
    /// Fired once per process startup to prime caches and listeners.
    STARTUP_BASELINE,

    /// Replay of a durable command log entry during crash recovery.
    /// Listeners typically treat this identically to the original source
    /// (REST etc.) but may choose to suppress audit writes on replay to
    /// avoid double-recording.
    REPLAY,

    /// YAML file reload (reserved — not yet wired).
    YAML_RELOAD
}
