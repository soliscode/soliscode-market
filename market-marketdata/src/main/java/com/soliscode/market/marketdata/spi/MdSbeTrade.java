package com.soliscode.market.marketdata.spi;

/// Public trade print delivered to {@link MdSbeFormatPlugin#onTrade}.
///
/// The MD subsystem populates this from matching-layer fills. Field
/// semantics:
///
/// - `instrumentId` — the matching-layer instrument that traded.
/// - `tradeId` — venue-unique trade identifier. Stable across feeds
///   so a subscriber correlating with `35=AE TradeCaptureReport` on
///   another channel sees the same id.
/// - `price` — execution price, fixed-point × 10000 (matches the SBE
///   wire type).
/// - `quantity` — executed quantity.
/// - `aggressorIsBuy` — `true` if the buy side was the aggressor;
///   `false` if the sell side was the aggressor. SBE encoder maps to
///   the wire `Side` enum.
/// - `executionTimeNanos` — venue-side execution timestamp (nanos
///   since epoch). Matches the matching layer's clock.
public record MdSbeTrade(
        int instrumentId,
        long tradeId,
        long price,
        long quantity,
        boolean aggressorIsBuy,
        long executionTimeNanos) {
}
