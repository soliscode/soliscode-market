/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Market data variants. The MsgType-level rejection (`MarketDataRequest
/// 35=V` itself) is handled separately; values in this enum gate
/// sub-modes (e.g. `MDUpdateType=1 (Incremental)`) and outbound message
/// emission (`SecurityStatus 35=f`, etc.).
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.10.
public enum MarketDataFeature implements CatalogValue {
    /// `MarketDataSnapshotFullRefresh (35=W)` snapshot path.
    SNAPSHOT(FeatureStatus.implemented()),
    /// `MarketDataIncrementalRefresh (35=X)` incremental delta path.
    /// Requires SNAPSHOT. The legacy `market.market-data.incremental.enabled`
    /// is the deprecation alias.
    INCREMENTAL(FeatureStatus.implemented()),
    /// `SecurityStatus (35=f)` halt/resume/auction signalling. T-0035.
    SECURITY_STATUS(FeatureStatus.implemented()),
    /// `TradingSessionStatus (35=h)` session-level status. T-0035.
    TRADING_SESSION_STATUS(FeatureStatus.implemented()),
    /// Limit-Up / Limit-Down signals carried via `SecurityStatus`.
    /// Requires SECURITY_STATUS. T-0035 lands the plumbing; the LULD
    /// trigger logic itself depends on T-0026 (NBB reference data) so
    /// emission stays gated by the broadcaster's silent-when-disabled
    /// posture until T-0026 closes.
    LULD_STATUS(FeatureStatus.implemented());

    private final FeatureStatus status;

    MarketDataFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.MARKET_DATA;
    }
}
