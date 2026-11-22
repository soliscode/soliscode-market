/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// One of the 13 categories that partition the venue feature catalog.
///
/// The constant names are the canonical SCREAMING_SNAKE_CASE category
/// names used in the participant-facing reject vocabulary
/// (`"Feature {CATEGORY}.{VALUE} is not enabled at this venue"`).
public enum FeatureCategory {
    /// Order types accepted on `NewOrderSingle (35=D)`. See [OrderTypeFeature].
    ORDER_TYPES,
    /// `TimeInForce` (tag 59) values. See [TifFeature].
    TIME_IN_FORCE,
    /// `Side` (tag 54) values. See [SideFeature].
    SIDES,
    /// `PegPriceType` (tag 1094) values for `OrdType=PEGGED`.
    /// See [PegTypeFeature].
    PEG_TYPES,
    /// `ExecInst` (tag 18) flag values. See [ExecInstFeature].
    EXEC_INST,
    /// Bulk operation messages. See [MassOpFeature].
    MASS_OPERATIONS,
    /// Quote-driven workflow messages. See [QuoteFeature].
    QUOTE_MANAGEMENT,
    /// Cross orders and multi-leg instruments. See [CrossMultilegFeature].
    CROSS_AND_MULTILEG,
    /// Post-execution workflow. See [PostTradeFeature].
    POST_TRADE,
    /// Market data variants. See [MarketDataFeature].
    MARKET_DATA,
    /// Pre-trade behaviours. See [PreTradeFeature].
    PRE_TRADE,
    /// Session-layer features. See [SessionLayerFeature].
    SESSION_LAYER,
    /// Auxiliary FIX/REST endpoints. See [AuxChannelFeature].
    AUXILIARY_CHANNELS
}
