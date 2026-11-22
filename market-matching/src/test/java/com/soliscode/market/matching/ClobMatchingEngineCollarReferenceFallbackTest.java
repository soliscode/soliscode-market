/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies the `CollarReference` fallback chain in
/// `ClobMatchingEngine.priceMatches`: LAST_TRADE → BEST_OPPOSITE → REJECT.
///
/// Companion to `CollarPriceProtectionTest`, focused specifically on the fallback
/// decision branches inside `resolveCollarReference`/`resolveBestOpposite`:
///
///   - LAST_TRADE present → uses last trade price
///   - LAST_TRADE absent (px==0) → falls through to BEST_OPPOSITE
///   - LAST_TRADE absent and BEST_OPPOSITE absent → no fill (caller treats as no-liquidity)
///   - BEST_OPPOSITE explicit and present → uses opposite top of book
///   - REJECT explicit → never resolves a reference, all market-order fills blocked
///
///
/// Phase 5.2 of the system test coverage plan. Maps to AC-FF-FALLBACK.
@Tag("unit")
class ClobMatchingEngineCollarReferenceFallbackTest {

    // --- LAST_TRADE present: uses last trade price ---

    @Test
    @DisplayName("should use last trade price when last trade available and ref is last trade")
    void shouldUseLastTradePriceWhenLastTradeAvailableAndRefIsLastTrade() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);
        engine.setLastTradePx(10_000L);

        // Band: 10_000 ± 100 = [9900, 10_100]. Ask at 10_100 inclusive should fill;
        // ask at 10_101 should not. Use a single-leg book to keep the reference stable.
        EngineFixtures.restLimitAsk(engine, 1L, 10_100L, 50L);
        List<MatchingEvent> okEvents = engine.submit(MatchingCommandFixtures.marketBuy(2L, 50L));
        assertThat(filled(okEvents, 1L)).isTrue();

        ClobMatchingEngine engine2 = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);
        engine2.setLastTradePx(10_000L);
        EngineFixtures.restLimitAsk(engine2, 3L, 10_101L, 50L);
        List<MatchingEvent> rejectEvents = engine2.submit(MatchingCommandFixtures.marketBuy(4L, 50L));
        assertThat(filled(rejectEvents, 3L)).isFalse();
    }

    // --- LAST_TRADE missing: falls back to BEST_OPPOSITE ---

    @Test
    @DisplayName("should fall back to best opposite when last trade missing and ref is last trade")
    void shouldFallBackToBestOppositeWhenLastTradeMissingAndRefIsLastTrade() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);
        // lastTradePx deliberately not set (==0). The fallback path picks asks.bestPrice()
        // for buy markets. Best ask = 10_000, band = 100, limit = 10_100.
        EngineFixtures.restLimitAsk(engine, 1L, 10_000L, 50L);   // best — within own band
        EngineFixtures.restLimitAsk(engine, 2L, 10_200L, 50L);   // outside best-opposite band

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(3L, 100L));

        // First leg fills using BEST_OPPOSITE = 10_000.
        assertThat(filled(events, 1L)).isTrue();
        // After the first fill, BEST_OPPOSITE shifts to 10_200, but lastTradePx is now 10_000
        // (just set by the fill). The LAST_TRADE branch resolves to 10_000 → band ceiling 10_100
        // → 10_200 rejected.
        assertThat(filled(events, 2L)).isFalse();
    }

    // --- LAST_TRADE missing AND BEST_OPPOSITE empty: no fill ---

    @Test
    @DisplayName("should not fill when last trade missing and opposite book empty and ref is last trade")
    void shouldNotFillWhenLastTradeMissingAndOppositeBookEmptyAndRefIsLastTrade() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);
        /// No lastTradePx, no resting asks. Submit a market buy: there is no opposite liquidity
        /// at all so the engine routes through the no-liquidity handler instead of priceMatches.
        /// We assert there are no FILL/PARTIAL_FILL events of any kind.
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(1L, 50L));
        boolean anyFill = events.stream()
                .anyMatch(e -> e.execType() == ExecType.FILL.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue());
        assertThat(anyFill).isFalse();
    }

    // --- BEST_OPPOSITE explicit: uses opposite-side top of book ---

    @Test
    @DisplayName("should use best opposite when ref is best opposite and opposite book present")
    void shouldUseBestOppositeWhenRefIsBestOppositeAndOppositeBookPresent() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 50, CollarReference.BEST_OPPOSITE);
        // Best ask sits at 10_000. band = 10_000 * 50 / 10_000 = 50, ceiling = 10_050.
        EngineFixtures.restLimitAsk(engine, 1L, 10_000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(2L, 50L));
        assertThat(filled(events, 1L)).isTrue();
    }

    // --- REJECT explicit: never resolves a reference, market orders cannot fill ---

    @Test
    @DisplayName("should block all fills when ref is reject even with last trade and opposite book")
    void shouldBlockAllFillsWhenRefIsRejectEvenWithLastTradeAndOppositeBook() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.REJECT);
        // Both potential reference sources are populated, but REJECT short-circuits the chain
        // and resolveCollarReference() returns 0, so priceMatches returns
        // (collarReference != REJECT) == false.
        engine.setLastTradePx(10_000L);
        EngineFixtures.restLimitAsk(engine, 1L, 10_000L, 50L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(2L, 50L));
        assertThat(filled(events, 1L)).isFalse();
    }

    // --- helpers ---

    private static boolean filled(final List<MatchingEvent> events, final long orderId) {
        return events.stream().anyMatch(e -> e.orderId() == orderId
                && (e.execType() == ExecType.FILL.wireValue()
                        || e.execType() == ExecType.PARTIAL_FILL.wireValue()));
    }
}
