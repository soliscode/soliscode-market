/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Mutability classification for a `ConfigKey` — controls whether runtime
/// `set()` is accepted and when change listeners fire.
///
/// See ADR 015 for the full design.
public enum Mutability {

    /// `set()` is rejected — the property can only be changed by editing
    /// the baseline (YAML or JDBC) and restarting the process. Anything
    /// without an explicit `ConfigKey` constant is treated as IMMUTABLE.
    IMMUTABLE,

    /// `set()` is accepted, the overlay is updated, and listeners fire
    /// synchronously on the command-draining thread. This is the typical
    /// runtime-mutable property.
    LIVE,

    /// `set()` is accepted and stored as a pending value. The overlay is
    /// NOT updated and listeners do NOT fire until a scheduled boundary
    /// event fires (e.g. the EOD scheduler tick at the new
    /// `eod.admin-cut-time`). Rare; reserved for properties whose
    /// semantics would be corrupted by mid-boundary application.
    DEFERRED_TO_SCHEDULED_EVENT
}
