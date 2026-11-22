/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// `Side` (tag 54) capability values. Disabled values reject with
/// `OrdRejReason=99 (Other)`.
///
/// Distinct from the matching-path [com.soliscode.market.api.Side] enum:
/// `Side` describes runtime semantics for the engine; `SideFeature`
/// describes venue capability for the catalog. The two intentionally
/// remain separate so adding catalog-only values (e.g. `SELL_SHORT_EXEMPT`)
/// does not perturb the matching engine.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.3.
public enum SideFeature implements CatalogValue {
    /// Buy.
    BUY(FeatureStatus.implemented()),
    /// Sell.
    SELL(FeatureStatus.implemented()),
    /// Sell short — engages locate / SSR (Reg-SHO).
    SELL_SHORT(new FeatureStatus.Unimplemented("T-0026")),
    /// Sell short exempt — bona-fide market-maker exemption. Requires SELL_SHORT.
    SELL_SHORT_EXEMPT(new FeatureStatus.Unimplemented("T-0026"));

    private final FeatureStatus status;

    SideFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.SIDES;
    }
}
