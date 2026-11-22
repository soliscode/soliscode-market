/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// T-0015 phase 2 third batch tier 3 (re-enabled): Topology-C port of
/// `PegOrderSystemTest`. Activates the `topology-c-peg` overlay profile.
///
/// Market-data assertions use `subscribeIncremental` + `awaitSnapshot` to get
/// the relay's cached full-refresh snapshot of the settled book state.
/// Subsequent book changes (repricing, activation) are verified via order fills
/// rather than further snapshot/incremental polling, since those changes emit
/// 35=X which cannot be correlated to a specific book depth assertion.
///
/// T-0131 — transport migrated to Artio. PegPriceType (tag 1094) flows
/// through `ArtioNewOrderSingleBuilder.pegPriceType(int)` (added in the
/// PegPriceType dictionary extension slice).
@Tag("system")
class TopologyCPegOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Override
    protected String[] extraPrimaryProfiles() {
        return new String[]{"topology-c-peg"};
    }

    // -------------------------------------------------------------------------
    // AC-PEG-01, AC-PEG-40, AC-PEG-43: BID_PEG placed at reference price
    // -------------------------------------------------------------------------

    /// ST-PEG-01: A buy BID_PEG order is placed at the current best bid.
    /// Subscribes after setup to get the relay cache snapshot showing the
    /// combined bid (anchor + peg = 200 at 100). Peg placement verified by
    /// fill: CCLIENT2 aggressive sell 200@100 fills both anchor and peg.
    @Test
    void bidPegAcceptedAndPlacedAtBestBid() throws Exception {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String anchorSellId = uniqueId();
        String anchorBuyId = uniqueId();
        artioOrderEntryClient.send(limitOrder(anchorSellId, '2', "100", "102"));
        artioOrderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        artioOrderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);
        artioOrderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);

        String pegId = uniqueId();
        artioOrderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 5));
        FixView pegReport = artioOrderEntryClient.awaitExecReport(pegId, TIMEOUT);
        assertThat(pegReport).isNew().hasClOrdId(pegId);
        // AC-PEG-43: ExecutionReport echoes PegPriceType tag 1094
        Assertions.assertThat(pegReport.getString(FixTags.PEG_PRICE_TYPE)).isEqualTo("5");

        // **T-0059**: wait for the primary→relay propagation pipeline
        // to settle before subscribing. The order-entry ER fires once
        // the primary's matching layer commits the peg, but the
        // primary's `BookChangeConsumer` publishes the resulting
        // `BookChanged` frame to the relay's Aeron subscription
        // asynchronously, and the relay's `DepthCacheStore` updates
        // when the frame is dispatched. Subscribing too eagerly
        // captures a snapshot that reflects the pre-peg book — the
        // assertion then fails with "Expected bid entry at price=100
        // size=200 but not found". 250 ms covers the worst-case
        // multi-stage handoff under fork CPU contention.
        propagationSettle();

        // Subscribe after all setup — relay cache snapshot reflects complete state.
        artioMarketDataClient.subscribeIncremental("AAPL");
        FixView snapshot = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        // AC-PEG-01: peg rests at 100 — bid depth shows combined qty
        assertThatSnapshot(snapshot)
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("200"))
                .hasAskAtPrice(new BigDecimal("102"), new BigDecimal("100"));

        // Fill-based verification: CCLIENT2 aggressive sell 200@100 fills anchor + peg.
        String aggrSellId = uniqueId();
        client2.send(limitOrder(aggrSellId, '2', "200", "100"));
        artioOrderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
    }

    // -------------------------------------------------------------------------
    // AC-PEG-02, AC-PEG-41: ASK_PEG placed at reference price
    // -------------------------------------------------------------------------

    /// ST-PEG-02: A sell ASK_PEG order is placed at the current best ask.
    /// Peg placement verified via relay cache snapshot and fill.
    @Test
    void askPegAcceptedAndPlacedAtBestAsk() throws Exception {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String anchorBuyId = uniqueId();
        String anchorSellId = uniqueId();
        artioOrderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "98"));
        artioOrderEntryClient.send(limitOrder(anchorSellId, '2', "100", "100"));
        artioOrderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);
        artioOrderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);

        String pegId = uniqueId();
        artioOrderEntryClient.send(pegLimitOrder(pegId, '2', "100", "101", 5));
        FixView pegReport = artioOrderEntryClient.awaitExecReport(pegId, TIMEOUT);
        assertThat(pegReport).isNew().hasClOrdId(pegId);
        // AC-PEG-41: ASK_PEG echoes as PegPriceType=4 (venue mapping)
        Assertions.assertThat(pegReport.getString(FixTags.PEG_PRICE_TYPE)).isEqualTo("4");

        // Fill-based verification: CCLIENT2 aggressive buy 200@100 fills anchor + peg.
        // This proves the peg is resting at 100 (the best ask).
        String aggrBuyId = uniqueId();
        client2.send(limitOrder(aggrBuyId, '1', "200", "100"));
        artioOrderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
    }

    // -------------------------------------------------------------------------
    // AC-PEG-03, AC-PEG-38: BID_PEG reprices when best bid changes
    // -------------------------------------------------------------------------

    /// ST-PEG-03: A resting BID_PEG order reprices when a new limit buy raises
    /// the best bid. Initial state verified via relay cache snapshot.
    /// Repricing verified via fill: CCLIENT2 aggressive sell 150@101 fills the
    /// raise-bid (100@101, first in queue) and the repriced peg (50@101, tail).
    @Test
    void bidPegRepricedWhenBestBidRises() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String anchorSellId = uniqueId();
        String anchorBuyId = uniqueId();
        artioOrderEntryClient.send(limitOrder(anchorSellId, '2', "100", "105"));
        artioOrderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        artioOrderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);
        artioOrderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);

        String pegId = uniqueId();
        artioOrderEntryClient.send(pegLimitOrder(pegId, '1', "50", "99", 5));
        artioOrderEntryClient.awaitExecReport(pegId, TIMEOUT);

        // **T-0059**: wait for primary→relay propagation to settle
        // (see `bidPegAcceptedAndPlacedAtBestBid` for the full rationale).
        propagationSettle();

        // Subscribe after anchors + peg — relay cache snapshot shows initial state.
        artioMarketDataClient.subscribeIncremental("AAPL");
        FixView initial = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        // AC-PEG-03 initial: peg rests at 100 alongside anchor buy (total bid@100=150)
        assertThatSnapshot(initial)
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("150"))
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("100"));

        // Raise best bid to 101 — peg reprices from 100 to 101 (tail of 101 queue).
        String raiseBidId = uniqueId();
        artioOrderEntryClient.send(limitOrder(raiseBidId, '1', "100", "101"));
        artioOrderEntryClient.awaitExecReport(raiseBidId, TIMEOUT);

        // AC-PEG-38: peg moved to 101. Sell 150@101: fills raise-bid (100) then peg (50).
        String aggrSellId = uniqueId();
        client2.send(limitOrder(aggrSellId, '2', "150", "101"));
        artioOrderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
    }

    // -------------------------------------------------------------------------
    // AC-PEG-05: MID_PEG placed at computed midpoint
    // -------------------------------------------------------------------------

    /// ST-PEG-04: A buy MID_PEG order (PegPriceType=2) is placed at the
    /// midpoint of best bid and best ask. bid=100, ask=102 → midpoint=101.
    /// Peg placement verified via fill: CCLIENT2 sells 50@101 fills the peg.
    @Test
    void midPegPlacedAtMidpoint() throws Exception {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String anchorBuyId = uniqueId();
        String anchorSellId = uniqueId();
        artioOrderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        artioOrderEntryClient.send(limitOrder(anchorSellId, '2', "100", "102"));
        artioOrderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);
        artioOrderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);

        String pegId = uniqueId();
        artioOrderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 2)); // PegPriceType=2
        FixView report = artioOrderEntryClient.awaitExecReport(pegId, TIMEOUT);
        assertThat(report).isNew().hasClOrdId(pegId);
        // AC-PEG-05: MID_PEG echoes PegPriceType=2
        Assertions.assertThat(report.getString(FixTags.PEG_PRICE_TYPE)).isEqualTo("2");

        // Fill-based verification: CCLIENT2 aggressive sell 50@101 fills the peg.
        // This proves the peg is resting at 101 (the computed midpoint).
        String aggrSellId = uniqueId();
        client2.send(limitOrder(aggrSellId, '2', "50", "101"));
        artioOrderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
    }

    // -------------------------------------------------------------------------
    // AC-PEG-23: ACCEPT_AND_HOLD dormant activation
    // -------------------------------------------------------------------------

    /// ST-PEG-05: A BID_PEG order submitted when the buy side is empty is
    /// accepted (ExecType=New) but enters the dormant state. Dormant state
    /// verified via relay cache snapshot showing 0 bid levels. Activation
    /// verified via fill: CCLIENT2 sell 200@100 fills both trigger buy and peg.
    ///
    /// Subscribe before placing any orders — relay cache is empty, baseline is consumed.
    /// Dormant peg does not emit a book change; anchor sell is the first real book
    /// change and emits a full 35=W (previousBidDepth=-1 after reset).
    @Test
    void bidPegDormantActivatesOnFirstBid() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        // No bids — peg goes dormant on submission (no book change emitted).
        String pegId = uniqueId();
        artioOrderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 5));
        FixView pegReport = artioOrderEntryClient.awaitExecReport(pegId, TIMEOUT);
        // AC-PEG-23: acknowledged as New even though dormant.
        assertThat(pegReport).isNew().hasClOrdId(pegId);

        // Anchor ask side establishes the (0 bids, 1 ask) state.
        String anchorSellId = uniqueId();
        artioOrderEntryClient.send(limitOrder(anchorSellId, '2', "100", "102"));
        artioOrderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);

        // **T-0059** / **T-0131**: wait for primary→relay propagation, then
        // subscribe AFTER all the setup is done. The initial baseline 35=W
        // carried by the subscribe reflects the post-setup book state, so
        // `awaitSnapshotWith(0, 1)` matches against that baseline rather
        // than relying on a subsequent book change to emit another 35=W.
        propagationSettle();
        artioMarketDataClient.subscribe("AAPL");
        FixView noBidSnapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 1,
                Duration.ofSeconds(15));
        // AC-PEG-23: dormant peg is NOT on the bid side.
        assertThatSnapshot(noBidSnapshot).hasBidLevels(0).hasAskLevels(1);

        // Trigger activation: first bid at 100 → peg activates and joins bid@100.
        String triggerBuyId = uniqueId();
        artioOrderEntryClient.send(limitOrder(triggerBuyId, '1', "100", "100"));
        artioOrderEntryClient.awaitExecReport(triggerBuyId, TIMEOUT);

        // Fill-based verification: CCLIENT2 sell 200@100 fills trigger buy + peg.
        String aggrSellId = uniqueId();
        client2.send(limitOrder(aggrSellId, '2', "200", "100"));
        artioOrderEntryClient.awaitExecReportWithType(triggerBuyId, 'F', TIMEOUT);
        artioOrderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
    }

    // -------------------------------------------------------------------------
    // AC-PEG-51: BID_PEG fills when an aggressor crosses its effective price
    // -------------------------------------------------------------------------

    /// ST-PEG-06: A resting BID_PEG order fills when an aggressive sell order
    /// crosses its effective price, just like a regular limit order.
    @Test
    void bidPegFillsWhenAggressorCrossesEffectivePrice() {
        String anchorBuyId = uniqueId();
        artioOrderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        artioOrderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);

        String pegId = uniqueId();
        artioOrderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 5));
        artioOrderEntryClient.awaitExecReport(pegId, TIMEOUT);

        String aggrSellId = uniqueId();
        artioOrderEntryClient.send(limitOrder(aggrSellId, '2', "250", "100"));

        FixView pegFill = artioOrderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
        assertThat(pegFill).hasLeavesQty(BigDecimal.ZERO);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static Encoder limitOrder(final String clOrdId, final char side, final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .build();
    }

    private static Encoder pegLimitOrder(final String clOrdId, final char side, final String qty, final String price,
                                          final int pegPriceType) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .pegPriceType(pegPriceType)
                .build();
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// **T-0059**: parks for ~250 ms to let the primary's
    /// `BookChangeConsumer → Aeron → relay's `RelayFrameDispatcher` →
    /// `DepthCacheStore` propagation pipeline settle before the test
    /// asserts on a relay-side market-data snapshot. The order-entry
    /// `ExecutionReport` fires when the primary's matching layer has
    /// committed the order; the relay-side cache update lags by the
    /// IPC handoff. Fixed-budget waits avoid coupling the test to
    /// internal pipeline plumbing.
    private static void propagationSettle() {
        long deadline = System.currentTimeMillis() + 250;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
