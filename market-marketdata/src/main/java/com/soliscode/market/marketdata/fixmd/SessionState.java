/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

/// Subscription lifecycle states for a per-subscriber FIX market-data session.
///
/// State transitions are driven by the writer thread when the initial snapshot has
/// been framed and pushed to the socket; the matching dispatch thread reads the
/// state on each event to decide whether to skip the subscriber (`PENDING_SNAPSHOT`)
/// or fan-out the incremental refresh (`ACTIVE`).
public enum SessionState {

    /// Subscribe has been registered but the initial `35=W` has not yet been written.
    /// Incremental refreshes are suppressed for this subscriber.
    PENDING_SNAPSHOT,

    /// Initial snapshot delivered; the subscriber receives all subsequent events.
    ACTIVE
}
