/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// `ExecInst` (tag 18) flag capability values. Disabled values reject
/// with `OrdRejReason=11 (UnsupportedOrderCharacteristic)`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.5.
public enum ExecInstFeature implements CatalogValue {
    /// All Or None — no partial fills. Resting AONs are held off-ladder in
    /// the matching layer's AON facility and re-evaluated on every contra-side
    /// book change; AON-IOC / AON-FOK / AON-MARKET reject the partial.
    AON(FeatureStatus.implemented()),
    /// Participate Don't Initiate — order may not aggress into resting
    /// liquidity. Enforced session-side via `BestPriceCache` in
    /// `PreTradeValidator` (T-0028).
    PDI(FeatureStatus.implemented()),
    /// Do Not Increase — qty must not increase on cancel/replace.
    /// Enforced session-side in `FIXTranslator.translateCancelReplace`.
    DNI(FeatureStatus.implemented()),
    /// Do Not Reduce — qty must not reduce on cancel/replace.
    /// Enforced session-side in `FIXTranslator.translateCancelReplace`.
    DNR(FeatureStatus.implemented()),
    /// Suspend — order is parked at the session layer (never forwarded
    /// to matching) and is reported with `ExecType=9 (Suspended)`.
    /// Cancel of a suspended order emits `ExecType=4 (Cancelled)` and
    /// removes the context; cancel/replace is rejected (T-0045).
    SUSPEND(FeatureStatus.implemented()),
    /// Cancel If Not Best — runtime BestPriceCache subscription
    /// (`CinbBestPriceMonitor`) cancels the resting order with text
    /// "CINB: no longer at best" whenever a best-bid/-ask change leaves
    /// it off the top of its side (T-0046).
    CINB(FeatureStatus.implemented());

    private final FeatureStatus status;

    ExecInstFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.EXEC_INST;
    }
}
