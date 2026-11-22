/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// `TimeInForce` (tag 59) values. Disabled values reject with
/// `OrdRejReason=8 (UnknownOrInvalidTimeInForce)`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.2.
public enum TifFeature implements CatalogValue {
    /// Day order — cancelled at market close.
    DAY(FeatureStatus.implemented()),
    /// Good Till Cancel — survives across business days. Requires LIMIT.
    GTC(FeatureStatus.implemented()),
    /// Immediate Or Cancel — match what's available, cancel residual.
    IOC(FeatureStatus.implemented()),
    /// Fill Or Kill — match in full or cancel everything.
    FOK(FeatureStatus.implemented()),
    /// Good Till Date — cancelled at the specified date. Requires LIMIT.
    GTD(FeatureStatus.implemented()),
    /// At The Opening — auction TIF; participates in the opening cross.
    OPG(FeatureStatus.implemented()),
    /// At The Close — auction TIF; participates in the closing cross.
    CLO(FeatureStatus.implemented()),
    /// Good Till Crossing — reserved for future use.
    GTX(new FeatureStatus.Unimplemented("T-0025"));

    private final FeatureStatus status;

    TifFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.TIME_IN_FORCE;
    }
}
