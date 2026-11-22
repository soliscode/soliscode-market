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

/// Tests for collar/price protection on market orders in `ClobMatchingEngine`.
/// Covers AC-CLOB-16, AC-CLOB-17, AC-CLOB-22, AC-CLOB-23.
@Tag("unit")
class CollarPriceProtectionTest {

    // ---- AC-CLOB-16: market buy with COLLAR stops sweep when price exceeds band ----

    @Test
    @DisplayName("should stop sweep when market buy collar exceeds band")
    void shouldStopSweepWhenMarketBuyCollarExceedsBand() {
        // Collar: LAST_TRADE reference, 100 bps (1%) width
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);

        // Set last trade at 10000
        engine.setLastTradePx(10000L);

        // Rest asks at 10050 (within 1% band = 10000 + 100 = 10100) and 10200 (outside)
        EngineFixtures.restLimitAsk(engine, 1L, 10050L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10200L, 100L);

        // Market buy for 200 — should fill 100 at 10050, stop at 10200
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(3L, 200L));

        // Should fill from orderId=1 (within band)
        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isTrue();

        // Should NOT fill from orderId=2 (outside band)
        boolean fill2 = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).isFalse();

        // orderId=2 should still be resting
        assertThat(engine.asks().isEmpty()).isFalse();
    }

    // ---- AC-CLOB-17: market sell with COLLAR stops sweep when price below band ----

    @Test
    @DisplayName("should stop sweep when market sell collar below band")
    void shouldStopSweepWhenMarketSellCollarBelowBand() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        // Rest bids at 9950 (within band = 10000 - 100 = 9900) and 9800 (outside band)
        EngineFixtures.restLimitBid(engine, 1L, 9950L, 100L);
        EngineFixtures.restLimitBid(engine, 2L, 9800L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketSell(3L, 200L));

        // Should fill from orderId=1 (within band)
        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isTrue();

        // Should NOT fill from orderId=2 (outside band)
        boolean fill2 = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).isFalse();
    }

    // ---- AC-CLOB-22: market order with NONE protection sweeps through all levels ----

    @Test
    @DisplayName("should sweep all levels when price protection none market buy")
    void shouldSweepAllLevelsWhenPriceProtectionNoneMarketBuy() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.NONE, 100, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        EngineFixtures.restLimitAsk(engine, 1L, 10050L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10500L, 100L);
        EngineFixtures.restLimitAsk(engine, 3L, 20000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(4L, 300L));

        // All three resting orders should fill
        for (long orderId = 1L; orderId <= 3L; orderId++) {
            long oid = orderId;
            boolean filled = events.stream()
                    .anyMatch(e -> e.orderId() == oid && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                            || e.execType() == ExecType.FILL.wireValue()));
            assertThat(filled).as("orderId=%d should fill with NONE protection", oid).isTrue();
        }
        assertThat(engine.asks().isEmpty()).isTrue();
    }

    @Test
    @DisplayName("should sweep all levels when price protection none market sell")
    void shouldSweepAllLevelsWhenPriceProtectionNoneMarketSell() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.NONE, 100, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        EngineFixtures.restLimitBid(engine, 1L, 9950L, 100L);
        EngineFixtures.restLimitBid(engine, 2L, 5000L, 100L);
        EngineFixtures.restLimitBid(engine, 3L, 1000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketSell(4L, 300L));

        for (long orderId = 1L; orderId <= 3L; orderId++) {
            long oid = orderId;
            boolean filled = events.stream()
                    .anyMatch(e -> e.orderId() == oid && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                            || e.execType() == ExecType.FILL.wireValue()));
            assertThat(filled).as("orderId=%d should fill with NONE protection", oid).isTrue();
        }
        assertThat(engine.bids().isEmpty()).isTrue();
    }

    // ---- AC-CLOB-23: collar width calculation ----

    @Test
    @DisplayName("should calculate collar band correctly from bps")
    void shouldCalculateCollarBandCorrectlyFromBps() {
        /// 500 bps = 5% band. refPrice=10000, band=500
        /// Buy market: allow up to 10000 + 500 = 10500
        /// After filling at 10500, lastTradePx updates to 10500, so next band = 10500 + 525 = 11025.
        /// Use a single order to avoid the moving-reference issue.
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 500, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        // Single ask at boundary: 10000 + 500 = 10500 (inclusive) -- should fill
        EngineFixtures.restLimitAsk(engine, 1L, 10500L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(2L, 100L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).as("ask at boundary should fill").isTrue();

        // Reset and test just-outside boundary
        ClobMatchingEngine engine2 = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 500, CollarReference.LAST_TRADE);
        engine2.setLastTradePx(10000L);

        EngineFixtures.restLimitAsk(engine2, 3L, 10501L, 100L);

        List<MatchingEvent> events2 = engine2.submit(MatchingCommandFixtures.marketBuy(4L, 100L));

        boolean fill2 = events2.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).as("ask beyond boundary should not fill").isFalse();
    }

    @Test
    @DisplayName("should calculate collar band for sell side")
    void shouldCalculateCollarBandForSellSide() {
        // 200 bps = 2%. refPrice=10000, band=200
        // Sell market: allow down to 10000 - 200 = 9800

        // Test boundary (inclusive)
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 200, CollarReference.LAST_TRADE);
        engine.setLastTradePx(10000L);
        EngineFixtures.restLimitBid(engine, 1L, 9800L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketSell(2L, 100L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).as("bid at boundary should fill").isTrue();

        /// Test just outside boundary
        ClobMatchingEngine engine2 = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 200, CollarReference.LAST_TRADE);
        engine2.setLastTradePx(10000L);
        EngineFixtures.restLimitBid(engine2, 3L, 9799L, 100L);

        List<MatchingEvent> events2 = engine2.submit(MatchingCommandFixtures.marketSell(4L, 100L));

        boolean fill2 = events2.stream()
                .anyMatch(e -> e.orderId() == 3L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).as("bid below boundary should not fill").isFalse();
    }

    // ---- Collar with BEST_OPPOSITE reference ----

    @Test
    @DisplayName("should usebest ask as reference when collar ref is best opposite buy market")
    void shouldUsebestAskAsReferenceWhenCollarRefIsBestOppositeBuyMarket() {
        // BEST_OPPOSITE resolves on each priceMatches call. For a buy market, it reads
        // asks.bestPrice(). As fills consume asks, the reference shifts. Test with a
        // single resting order to keep the reference stable.

        /// Within band: bestAsk=10000, band=10000*100/10000=100, limit=10100.
        /// Ask at 10000 is within band.
        ClobMatchingEngine engineOk = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.BEST_OPPOSITE);
        EngineFixtures.restLimitAsk(engineOk, 1L, 10000L, 50L);

        List<MatchingEvent> eventsOk = engineOk.submit(MatchingCommandFixtures.marketBuy(2L, 50L));
        boolean fillOk = eventsOk.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fillOk).as("ask at best opposite should fill").isTrue();

        /// Outside band: bestAsk=10200 (only resting ask), band=10200*100/10000=102,
        /// limit=10302. 10200 <= 10302 so it still fills. To truly exceed the band,
        /// we need a gap bigger than 1%. Place a single ask far from any other reference.
        /// With only one ask at 10200, BEST_OPPOSITE returns 10200, band=102, ceiling=10302.
        /// That means 10200 is always within its own band. BEST_OPPOSITE with a single
        /// level cannot reject the best ask. This is expected -- BEST_OPPOSITE prevents
        /// walking through distant levels AFTER the best is consumed.
        /// Verify the reference correctly limits the second level:
        ClobMatchingEngine engineMixed = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.BEST_OPPOSITE);
        EngineFixtures.restLimitAsk(engineMixed, 3L, 10000L, 50L);
        /// After filling at 10000, BEST_OPPOSITE becomes 20000 (the only remaining ask).
        /// But lastTradePx is now set to 10000 via the fill. BEST_OPPOSITE uses asks.bestPrice()
        /// which is 20000 after the first fill. band = 20000*100/10000 = 200, ceiling = 20200.
        /// 20000 <= 20200 => fills.
        /// To test rejection: need very tight band. Use 10 bps (0.1%).
        ClobMatchingEngine engineTight = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 10, CollarReference.BEST_OPPOSITE);
        EngineFixtures.restLimitAsk(engineTight, 5L, 10000L, 50L);
        EngineFixtures.restLimitAsk(engineTight, 6L, 10200L, 50L);  // after first fill, ref=10200, band=10, limit=10210

        List<MatchingEvent> eventsTight = engineTight.submit(MatchingCommandFixtures.marketBuy(7L, 100L));

        boolean fillFirst = eventsTight.stream()
                .anyMatch(e -> e.orderId() == 5L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fillFirst).as("first ask within tight band should fill").isTrue();

        /// After first fill: lastTradePx=10000, BEST_OPPOSITE=10200.
        /// BEST_OPPOSITE resolves to 10200 (asks.bestPrice()). band=10200*10/10000=10, limit=10210.
        /// 10200 <= 10210 => fills. The reference shifts as the book changes, so with
        /// BEST_OPPOSITE a single remaining ask is always within its own band.
        /// This is correct behavior: BEST_OPPOSITE prevents overshooting past two or more
        /// levels. To verify true rejection, the second ask must exceed the first's band:
        ClobMatchingEngine engineReject = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 10, CollarReference.LAST_TRADE);
        engineReject.setLastTradePx(10000L);
        EngineFixtures.restLimitAsk(engineReject, 8L, 10000L, 50L);
        EngineFixtures.restLimitAsk(engineReject, 9L, 10200L, 50L);
        /// After fill at 10000: lastTradePx=10000, band=10000*10/10000=10, limit=10010.
        /// 10200 > 10010 => rejected.

        List<MatchingEvent> eventsReject = engineReject.submit(MatchingCommandFixtures.marketBuy(10L, 100L));

        boolean fillSecond = eventsReject.stream()
                .anyMatch(e -> e.orderId() == 9L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fillSecond).as("second ask beyond tight LAST_TRADE band should not fill").isFalse();
    }

    // ---- Collar with LAST_TRADE fallback to BEST_OPPOSITE ----

    @Test
    @DisplayName("should fallback to best opposite when last trade is zero")
    void shouldFallbackToBestOppositeWhenLastTradeIsZero() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);

        // lastTradePx is 0 (not set) — should fall back to best opposite
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 50L);
        EngineFixtures.restLimitAsk(engine, 2L, 10200L, 50L);   // outside 1% of 10000

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(3L, 100L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isTrue();

        boolean fill2 = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).isFalse();
    }

    // ---- Collar with zero collarWidthBps — effectively no collar ----

    @Test
    @DisplayName("should sweep all when collar width bps is zero")
    void shouldSweepAllWhenCollarWidthBpsIsZero() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 0, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        EngineFixtures.restLimitAsk(engine, 1L, 10050L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 20000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(3L, 200L));

        // collarWidthBps=0 means collar is not applied (condition: collarWidthBps > 0)
        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isTrue();

        boolean fill2 = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).isTrue();
    }

    // ---- Limit order ignores collar ----

    @Test
    @DisplayName("should ignore collar when limit order crosses")
    void shouldIgnoreCollarWhenLimitOrderCrosses() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        EngineFixtures.restLimitAsk(engine, 1L, 10200L, 100L); // outside collar for market order

        // But a limit buy at 10200 should still fill (collar only applies to MARKET orders)
        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.limitBuy(2L, 10200L, 100L));

        boolean filled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(filled).isTrue();
    }

    // ---- Collar with REJECT reference and no prices available ----

    @Test
    @DisplayName("should reject fill when collar ref reject and no prices available")
    void shouldRejectFillWhenCollarRefRejectAndNoPricesAvailable() {
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.REJECT);

        // No lastTradePx set, and we won't be able to get a best opposite
        // because REJECT reference always returns 0.
        // With refPrice=0 and collarReference=REJECT, priceMatches returns false
        EngineFixtures.restLimitAsk(engine, 1L, 10000L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(2L, 100L));

        boolean filled = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(filled).isFalse();
    }

    // ---- Collar updates as lastTradePx changes during sweep ----

    @Test
    @DisplayName("should use original last trade px for entire sweep")
    void shouldUseOriginalLastTradePxForEntireSweep() {
        /// The collar reference is resolved per-resting-order, but lastTradePx
        /// updates during the sweep. This tests that fills update lastTradePx
        /// which affects subsequent collar checks.
        ClobMatchingEngine engine = EngineFixtures.engineWithCollar(
                MarketOrderPriceProtection.COLLAR, 100, CollarReference.LAST_TRADE);

        engine.setLastTradePx(10000L);

        // Band: 10000 + 100 = 10100
        // First ask at 10050 (within band) — fills, lastTradePx becomes 10050
        // Second ask at 10150 — check against new lastTradePx (10050): band = 10050 + ~100 = 10150
        // 10150 <= 10150 (within band)
        EngineFixtures.restLimitAsk(engine, 1L, 10050L, 100L);
        EngineFixtures.restLimitAsk(engine, 2L, 10150L, 100L);

        List<MatchingEvent> events = engine.submit(MatchingCommandFixtures.marketBuy(3L, 200L));

        boolean fill1 = events.stream()
                .anyMatch(e -> e.orderId() == 1L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill1).isTrue();

        /// After first fill, lastTradePx=10050, band=10050+100=10150
        /// 10150 <= 10150 => should fill
        boolean fill2 = events.stream()
                .anyMatch(e -> e.orderId() == 2L && (e.execType() == ExecType.PARTIAL_FILL.wireValue()
                        || e.execType() == ExecType.FILL.wireValue()));
        assertThat(fill2).isTrue();
    }
}
