/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Semantics applied to `TotalAffectedOrders (tag 533)` on the
/// `OrderMassCancelReport (35=r)` summary emitted in response to an
/// `OrderMassCancelRequest (35=q)`. FIX 4.4 §6.5 is silent on which
/// interpretation is required; real venues differ. T-0029 shipped the
/// `DISPATCHED` default; T-0041 makes the choice configurable.
///
/// Configured under `market.session.mass-cancel.total-affected-semantics`.
public enum MassCancelTotalAffectedSemantics {
    /// Per-security: count of Cancels the dispatcher accepted
    /// (`dispatchedCount`). Per-all: pre-dispatch open-order count
    /// (`countNonTerminal`). The 35=r summary is emitted immediately
    /// after dispatch, before per-order `ExecType=4` reports flow.
    /// Operationally simple; matches T-0029's shipped behaviour.
    DISPATCHED,
    /// Per-security: count of orders matching the request criteria
    /// (`matchedOrderIds.size()`), regardless of dispatcher result.
    /// Per-all: identical to `DISPATCHED` (the per-all path dispatches
    /// a single `CancelAll` command, not N — there is no separate
    /// dispatched-count distinct from the pre-dispatch snapshot). The
    /// 35=r summary is emitted immediately after dispatch.
    REQUESTED,
    /// Per-mass-cancel pending registry tracks each expected per-order
    /// `ExecType=4`; the 35=r summary is deferred until either every
    /// expected confirmation arrives or the configured timeout fires.
    /// On timeout, emit the partial count with `Text(58)` noting the
    /// count may be incomplete.
    CONFIRMED
}
