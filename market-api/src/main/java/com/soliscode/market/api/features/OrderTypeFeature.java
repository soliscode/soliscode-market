/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Order-type capability values. Members of this enum gate the
/// `OrdType` (tag 40) values accepted on `NewOrderSingle (35=D)`.
/// Disabled values reject with `OrdRejReason=11
/// (UnsupportedOrderCharacteristic)`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.1.
public enum OrderTypeFeature implements CatalogValue {
    /// Plain market order — execute immediately at best available price.
    MARKET(FeatureStatus.implemented()),
    /// Limit order at a specified price.
    LIMIT(FeatureStatus.implemented()),
    /// Stop-on-quote: triggers a market order when the stop price is
    /// reached. Required by [#STOP_LIMIT].
    STOP(FeatureStatus.implemented()),
    /// Stop-on-quote with a limit price after trigger. Requires [#STOP].
    STOP_LIMIT(FeatureStatus.implemented()),
    /// Iceberg / hidden quantity. Strictly a flag on a limit order;
    /// gating an iceberg requires both `LIMIT` and `ICEBERG`.
    ICEBERG(FeatureStatus.implemented()),
    /// Pegged order — additionally requires at least one
    /// [PegTypeFeature] value.
    PEGGED(FeatureStatus.implemented()),
    /// Market On Open — auction order paired with TIF=OPG.
    MOO(FeatureStatus.implemented()),
    /// Limit On Open — composite (LIMIT + TIF=OPG).
    LOO(FeatureStatus.implemented()),
    /// Market On Close — composite (MARKET + TIF=CLO).
    MOC(FeatureStatus.implemented()),
    /// Limit On Close — composite (LIMIT + TIF=CLO).
    LOC(FeatureStatus.implemented()),
    /// Trailing stop — stop price tracks the last trade. Deferred to T-0066.
    TRAILING_STOP(new FeatureStatus.Unimplemented("T-0066")),
    /// Discretionary order — visible price plus a hidden discretionary range. Deferred to T-0067.
    DISCRETIONARY(new FeatureStatus.Unimplemented("T-0067")),
    /// One-Cancels-Other contingent pair (`NewOrderList 35=E`). Deferred to T-0068.
    OCO(new FeatureStatus.Unimplemented("T-0068")),
    /// Bracket — entry order plus an OCO stop/take-profit pair. Requires [#OCO];
    /// deferred to T-0069.
    BRACKET(new FeatureStatus.Unimplemented("T-0069"));

    private final FeatureStatus status;

    OrderTypeFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.ORDER_TYPES;
    }
}
