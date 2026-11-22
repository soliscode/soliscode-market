/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Policy applied when an inbound `OrderCancelReplaceRequest (35=G)`
/// carries an `ExecInst (tag 18)` value that differs from the resting
/// order's parsed flag set. T-0028 shipped the `REJECT_ON_CHANGE`
/// default; T-0043 makes the choice configurable so operators can pick
/// the venue's policy.
///
/// Configured under `market.session.exec-inst.cancel-replace-policy`.
public enum ExecInstCancelReplacePolicy {
    /// Inbound `ExecInst` differing from the resting order's flag set
    /// rejects the cancel/replace with `CxlRejReason=2`. The resting
    /// order is left untouched; the participant must cancel and resubmit
    /// to change ExecInst.
    REJECT_ON_CHANGE,
    /// The new `ExecInst` replaces the resting order's flag set
    /// wholesale. Re-validates against the catalog so a disabled flag
    /// still rejects with `OrdRejReason=11`.
    ALLOW_CHANGE,
    /// The inbound `ExecInst` is silently dropped and the resting
    /// order's original flag set is preserved. The 35=8 Replace ER
    /// echoes the preserved flags so the client can compare to its sent
    /// message and detect the policy.
    PRESERVE_ORIGINAL
}
