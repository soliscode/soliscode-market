/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Cross orders and multi-leg instruments, and instrument definitions and lists. Disabled values
/// reject with `BusinessMessageReject` `BusinessRejectReason=3`.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.8.
public enum CrossMultilegFeature implements CatalogValue {
    /// `NewOrderCross (35=s)`.
    CROSS(new FeatureStatus.Unimplemented("T-0031")),
    /// `NewOrderMultileg (35=AB)` plus `MultilegOrderCancelReplace (35=AC)`.
    /// Requires SECURITY_DEFINITION_REQUEST.
    MULTILEG(new FeatureStatus.Unimplemented("T-0031")),
    /// `SecurityDefinitionRequest (35=c)` plus `SecurityDefinition (35=d)`, for a single
    /// instrument (Feature 041, T-0294). Multileg definitions remain T-0031's.
    SECURITY_DEFINITION_REQUEST(FeatureStatus.implemented()),
    /// `SecurityListRequest (35=x)` plus `SecurityList (35=y)`: every instrument, or one, with
    /// its tick (Feature 041, T-0294).
    SECURITY_LIST_REQUEST(FeatureStatus.implemented());

    private final FeatureStatus status;

    CrossMultilegFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.CROSS_AND_MULTILEG;
    }
}
