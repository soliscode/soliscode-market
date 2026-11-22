/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// `PegPriceType` (tag 1094) capability values, applicable when
/// `OrdType=PEGGED`. Distinct from the matching-path
/// [com.soliscode.market.api.PegType] for the same reason `SideFeature`
/// is distinct from `Side` — the two enums describe different concerns
/// (venue capability vs. matching-path reference side).
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.4.
public enum PegTypeFeature implements CatalogValue {
    /// Primary Peg — pegs to same-side best (FIX wire 5).
    PRIMARY(FeatureStatus.implemented()),
    /// Mid-Price Peg (FIX wire 2).
    MIDPOINT(FeatureStatus.implemented()),
    /// Opposite-side (Market) Peg (FIX wire 4).
    MARKET(FeatureStatus.implemented()),
    /// Last-Trade Peg (FIX wire 3) — reference price is the most recent
    /// trade on the instrument; reprice fires on every print (T-0065).
    LAST(FeatureStatus.implemented()),
    /// Pegged-to-Primary (FIX wire 1) — same-side BBO of the primary
    /// listing venue. Requires an external SIP feed; deferred under
    /// T-0070 until that infrastructure exists.
    BID_ASK(new FeatureStatus.Unimplemented("T-0070"));

    private final FeatureStatus status;

    PegTypeFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.PEG_TYPES;
    }
}
