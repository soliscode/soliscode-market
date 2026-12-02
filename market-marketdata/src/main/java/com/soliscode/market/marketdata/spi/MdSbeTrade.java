/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

import java.util.Objects;

/// Public trade print delivered to {@link MdSbeFormatPlugin#onTrade}.
///
/// The MD subsystem populates this from matching-layer fills. Field
/// semantics:
///
/// - `instrumentId` — the matching-layer instrument that traded.
/// - `tradeId` — venue-unique trade identifier. Stable across feeds
///   so a subscriber correlating with `35=AE TradeCaptureReport` on
///   another channel sees the same id.
/// - `price` — execution price, fixed-point × 10⁹ (`PriceScale.UNIT`;
///   the SBE wire `Price` mantissa, exponent −9).
/// - `quantity` — executed quantity.
/// - `aggressorIsBuy` — `true` if the buy side was the aggressor;
///   `false` if the sell side was the aggressor. SBE encoder maps to
///   the wire `Side` enum.
/// - `executionTimeNanos` — venue-side execution timestamp (nanos
///   since epoch). Matches the matching layer's clock.
/// - `mechanism` — how the trade was made (T-0307, ADR 049 §8): an
///   order-book fill or an RFQ trade. The wire `TradeReport.mechanism`
///   (schema version 3).
///
/// @param instrumentId the matching-layer instrument that traded
/// @param tradeId venue-unique trade identifier, stable across feeds
/// @param price execution price, fixed-point × 10⁹
/// @param quantity executed quantity
/// @param aggressorIsBuy `true` if the buy side was the aggressor, `false` if the sell side was
/// @param executionTimeNanos venue-side execution timestamp (nanos since epoch)
/// @param mechanism how the trade was made
/// @param tradeIncarnation the log incarnation of the trade (T-0511; the wire
///        `TradeReport.tradeIncarnation`, schema version 4): a trade's id is it and `tradeId`
///        together. 0 where the venue has none, and for an RFQ trade
public record MdSbeTrade(
        int instrumentId,
        long tradeId,
        long price,
        long quantity,
        boolean aggressorIsBuy,
        long executionTimeNanos,
        Mechanism mechanism,
        long tradeIncarnation) {

    /// How a trade was made: the SBE `TradeMechanism` enum.
    public enum Mechanism {
        /// A fill on the central limit order book.
        ORDER_BOOK,
        /// An RFQ trade (T-0307).
        RFQ
    }

    /// Validates the components.
    public MdSbeTrade {
        Objects.requireNonNull(mechanism, "mechanism");
    }

    /// An order-book trade.
    ///
    /// @param instrumentIdArg the matching-layer instrument that traded
    /// @param tradeIdArg venue-unique trade identifier, stable across feeds
    /// @param priceArg execution price, fixed-point × 10⁹
    /// @param quantityArg executed quantity
    /// @param aggressorIsBuyArg `true` if the buy side was the aggressor, `false` if the sell side was
    /// @param executionTimeNanosArg venue-side execution timestamp (nanos since epoch)
    public MdSbeTrade(final int instrumentIdArg, final long tradeIdArg, final long priceArg, final long quantityArg,
            final boolean aggressorIsBuyArg, final long executionTimeNanosArg) {
        this(instrumentIdArg, tradeIdArg, priceArg, quantityArg, aggressorIsBuyArg, executionTimeNanosArg,
                Mechanism.ORDER_BOOK, 0L);
    }

    /// A trade with no log incarnation.
    ///
    /// @param instrumentIdArg the matching-layer instrument that traded
    /// @param tradeIdArg venue-unique trade identifier, stable across feeds
    /// @param priceArg execution price, fixed-point × 10⁹
    /// @param quantityArg executed quantity
    /// @param aggressorIsBuyArg `true` if the buy side was the aggressor, `false` if the sell side was
    /// @param executionTimeNanosArg venue-side execution timestamp (nanos since epoch)
    /// @param mechanismArg how the trade was made
    public MdSbeTrade(final int instrumentIdArg, final long tradeIdArg, final long priceArg, final long quantityArg,
            final boolean aggressorIsBuyArg, final long executionTimeNanosArg, final Mechanism mechanismArg) {
        this(instrumentIdArg, tradeIdArg, priceArg, quantityArg, aggressorIsBuyArg, executionTimeNanosArg,
                mechanismArg, 0L);
    }
}
