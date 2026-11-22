/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Post-execution workflow messages. Disabled values reject with
/// `BusinessMessageReject` `BusinessRejectReason=3`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.9.
public enum PostTradeFeature implements CatalogValue {
    /// `AllocationInstruction (35=J)` and friends (P/AS/AT).
    ALLOCATION(new FeatureStatus.Unimplemented("T-0033")),
    /// `Confirmation (35=AK)` and friends (AU/BH).
    CONFIRMATION(new FeatureStatus.Unimplemented("T-0033")),
    /// `TradeCaptureReport (35=AE)` with multi-leg leg group. Requires MULTILEG.
    MULTI_LEG_TRADE_CAPTURE(new FeatureStatus.Unimplemented("T-0033"));

    private final FeatureStatus status;

    PostTradeFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.POST_TRADE;
    }
}
