/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// The answer to a mass cancel that names no instrument the venue knows (Feature 040 Rule MC-5).
/// Nothing is cancelled with either. A request that names a known instrument and conflicts with it,
/// or names one incompletely, is always rejected.
///
/// Configured under `market.session.mass-cancel.unknown-instrument`.
public enum MassCancelUnknownInstrument {
    /// Rejected: `MassCancelResponse (531)` 0 and `MassCancelRejectReason (532)` 1, with the reason in
    /// `Text (58)`.
    REJECT,

    /// Accepted, with `TotalAffectedOrders (533)` 0.
    ACCEPT
}
