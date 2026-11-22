/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Auxiliary FIX/REST endpoints orthogonal to order entry. Today's
/// `market.drop-copy.enabled` and `market.admin.{fix,rest}.enabled` are
/// the deprecation aliases for the three values in this enum.
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.13.
public enum AuxChannelFeature implements CatalogValue {
    /// Read-only `TradeCaptureReport (35=AE)` delivery on a separate
    /// FIX acceptor (Feature 017).
    DROP_COPY(FeatureStatus.implemented()),
    /// Admin FIX 4.4 acceptor (Feature 021).
    ADMIN_FIX(FeatureStatus.implemented()),
    /// Admin REST endpoints under `/admin/**` (Feature 021).
    ADMIN_REST(FeatureStatus.implemented());

    private final FeatureStatus status;

    AuxChannelFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.AUXILIARY_CHANNELS;
    }
}
