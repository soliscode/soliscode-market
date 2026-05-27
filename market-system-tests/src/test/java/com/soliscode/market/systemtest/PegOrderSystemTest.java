package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.PegTopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System tests for Feature 025 — Peg Orders.
///
/// Validates the end-to-end peg order path: FIX tag parsing (1094/211/1096),
/// pre-trade validation, matching-layer placement at the computed effective price,
/// repricing when the book changes, dormant activation, and fills.
///
/// All tests run against the topology-a-peg profile which has peg enabled with
/// ANY_OFFSET mode and ACCEPT_AND_HOLD unavailable-reference behavior.
///
/// Covered acceptance criteria: AC-PEG-01, AC-PEG-02, AC-PEG-03, AC-PEG-05,
/// AC-PEG-23, AC-PEG-38, AC-PEG-40, AC-PEG-41, AC-PEG-43, AC-PEG-51.
class PegOrderSystemTest extends PegTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @BeforeEach
    void resetCapture() {
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    @AfterEach
    void stopExtraClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    // -------------------------------------------------------------------------
    // AC-PEG-01, AC-PEG-40, AC-PEG-43: BID_PEG placed at reference price
    // -------------------------------------------------------------------------

    /// ST-PEG-01: A buy BID_PEG order is placed at the current best bid.
    ///
    /// Setup: limit sell at 102 (anchor ask), limit buy at 100 (establishes best bid),
    /// then BID_PEG buy (PegPriceType=5) submitted and awaited.
    /// Subscribe after all setup so the subscription snapshot reflects the final
    /// book state with the peg included. Market data shows bid@100=200 combined qty.
    @Test
    void bidPegAcceptedAndPlacedAtBestBid() throws Exception {
        // Anchor ask and establish best bid
        String anchorSellId = uniqueId();
        String anchorBuyId = uniqueId();
        orderEntryClient.send(limitOrder(anchorSellId, '2', "100", "102"));
        orderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        orderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);
        orderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);

        // Submit BID_PEG buy (price 99 is overridden to reference = 100)
        String pegId = uniqueId();
        orderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 5));

        Message report = orderEntryClient.awaitExecReport(pegId, TIMEOUT);
        assertThat(report).isNew().hasClOrdId(pegId);
        // AC-PEG-43: ExecutionReport echoes PegPriceType tag 1094
        Assertions.assertThat(report.getString(1094)).isEqualTo("5");

        // Subscribe after all setup so depth cache reflects the peg-inclusive state
        marketDataClient.subscribe("AAPL");

        // AC-PEG-01: peg rests at 100 — bid depth shows combined qty
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("200"))
                .hasAskAtPrice(new BigDecimal("102"), new BigDecimal("100"));
    }

    // -------------------------------------------------------------------------
    // AC-PEG-02, AC-PEG-41: ASK_PEG placed at reference price
    // -------------------------------------------------------------------------

    /// ST-PEG-02: A sell ASK_PEG order (PegPriceType=5, sell side) is placed
    /// at the current best ask.
    ///
    /// Setup: limit buy at 98 (anchor bid), limit sell at 100 (establishes best ask).
    /// Subscribe after all setup (including peg) so the first snapshot reflects
    /// the ask@100=200 combined state.
    @Test
    void askPegAcceptedAndPlacedAtBestAsk() throws Exception {
        // Anchor bid and establish best ask
        String anchorBuyId = uniqueId();
        String anchorSellId = uniqueId();
        orderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "98"));
        orderEntryClient.send(limitOrder(anchorSellId, '2', "100", "100"));
        orderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);
        orderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);

        // Submit ASK_PEG sell (price 101 is overridden to reference = 100)
        String pegId = uniqueId();
        orderEntryClient.send(pegLimitOrder(pegId, '2', "100", "101", 5));

        Message report = orderEntryClient.awaitExecReport(pegId, TIMEOUT);
        assertThat(report).isNew().hasClOrdId(pegId);
        // AC-PEG-41: ASK_PEG echoes as PegPriceType=4 (venue mapping)
        Assertions.assertThat(report.getString(1094)).isEqualTo("4");

        // Subscribe after all setup so depth cache reflects the peg-inclusive state
        marketDataClient.subscribe("AAPL");

        // AC-PEG-02: peg rests at 100 — ask depth shows combined qty
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("100"))
                .hasAskAtPrice(new BigDecimal("100"), new BigDecimal("200"));
    }

    // -------------------------------------------------------------------------
    // AC-PEG-03, AC-PEG-38: BID_PEG reprices when best bid changes
    // -------------------------------------------------------------------------

    /// ST-PEG-03: A resting BID_PEG order reprices when a new limit buy raises
    /// the best bid. The book reflects the repriced order at the new level.
    ///
    /// Setup: ask at 105, limit buy at 100 (best bid), BID_PEG buy (50 qty).
    /// After submitting a limit buy at 101, the peg should move from 100 to 101.
    @Test
    void bidPegRepricedWhenBestBidRises() {
        // Anchor ask and establish bid at 100
        String anchorSellId = uniqueId();
        String anchorBuyId = uniqueId();
        orderEntryClient.send(limitOrder(anchorSellId, '2', "100", "105"));
        orderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        orderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);
        orderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);

        // Submit BID_PEG buy 50 qty — rests at 100
        String pegId = uniqueId();
        orderEntryClient.send(pegLimitOrder(pegId, '1', "50", "99", 5));
        orderEntryClient.awaitExecReport(pegId, TIMEOUT);

        marketDataClient.subscribe("AAPL");
        // Verify initial state: bid@100=150, ask@105=100
        Message initial = marketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
        assertThatSnapshot(initial)
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("150"))
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("100"));

        // AC-PEG-03: raise best bid to 101 → peg reprices from 100 to 101
        String raiseBidId = uniqueId();
        orderEntryClient.send(limitOrder(raiseBidId, '1', "100", "101"));
        orderEntryClient.awaitExecReport(raiseBidId, TIMEOUT);

        // AC-PEG-38: book reflects removal from old level and addition at new level
        Message repriced = marketDataClient.awaitSnapshotWith("AAPL", 2, 1, TIMEOUT);
        assertThatSnapshot(repriced)
                .hasBidAtPrice(new BigDecimal("101"), new BigDecimal("150")) // limit 100 + peg 50
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("100")) // original limit buy
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("100"));
    }

    // -------------------------------------------------------------------------
    // AC-PEG-05: MID_PEG placed at computed midpoint
    // -------------------------------------------------------------------------

    /// ST-PEG-04: A buy MID_PEG order (PegPriceType=2) is placed at the
    /// midpoint of best bid and best ask.
    ///
    /// Setup: bid=100, ask=102. Midpoint (buy, floor) = (100+102)/2 = 101.
    /// The MID_PEG rests at 101 — between the bid and ask — creating a new
    /// best-bid level at 101.
    @Test
    void midPegPlacedAtMidpoint() throws Exception {
        // Establish bid=100, ask=102
        String anchorBuyId = uniqueId();
        String anchorSellId = uniqueId();
        orderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        orderEntryClient.send(limitOrder(anchorSellId, '2', "100", "102"));
        orderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);
        orderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);

        marketDataClient.subscribe("AAPL");

        // Submit MID_PEG buy — should rest at 101
        String pegId = uniqueId();
        orderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 2)); // PegPriceType=2
        Message report = orderEntryClient.awaitExecReport(pegId, TIMEOUT);
        assertThat(report).isNew().hasClOrdId(pegId);
        // AC-PEG-05: MID_PEG echoes PegPriceType=2
        Assertions.assertThat(report.getString(1094)).isEqualTo("2");

        // Book: bid@101=100 (peg at midpoint), bid@100=100, ask@102=100
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 2, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidAtPrice(new BigDecimal("101"), new BigDecimal("100"))
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("100"))
                .hasAskAtPrice(new BigDecimal("102"), new BigDecimal("100"));
    }

    // -------------------------------------------------------------------------
    // AC-PEG-23: ACCEPT_AND_HOLD dormant activation
    // -------------------------------------------------------------------------

    /// ST-PEG-05: A BID_PEG order submitted when the buy side is empty is
    /// accepted (ExecType=New) but enters the dormant state. It activates
    /// silently when the first regular limit buy appears.
    ///
    /// Subscribe AFTER the anchor sell so the depth cache already reflects the
    /// ask-inclusive state. The initial snapshot will show (0,1) immediately,
    /// avoiding the race where the anchor sell's BookChanged is consumed before
    /// the subscription is registered.
    @Test
    void bidPegDormantActivatesOnFirstBid() {
        // No bids — peg should go dormant on submission
        String pegId = uniqueId();
        orderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 5));
        Message pegReport = orderEntryClient.awaitExecReport(pegId, TIMEOUT);
        // AC-PEG-23: acknowledged as New even though dormant
        assertThat(pegReport).isNew().hasClOrdId(pegId);

        // Anchor ask side so market data has something to show
        String anchorSellId = uniqueId();
        orderEntryClient.send(limitOrder(anchorSellId, '2', "100", "102"));
        orderEntryClient.awaitExecReport(anchorSellId, TIMEOUT);

        // Subscribe after anchor sell — depth cache reflects ask-inclusive state.
        // Dormant peg must not appear in market data — bid levels = 0.
        marketDataClient.subscribe("AAPL");
        Message noBidSnapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(noBidSnapshot).hasBidLevels(0).hasAskLevels(1);

        // Trigger activation: first bid at 100 → peg activates at 100
        String triggerBuyId = uniqueId();
        orderEntryClient.send(limitOrder(triggerBuyId, '1', "100", "100"));
        orderEntryClient.awaitExecReport(triggerBuyId, TIMEOUT);

        // Both the limit buy and the activated peg appear at 100
        Message activatedSnapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
        assertThatSnapshot(activatedSnapshot)
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("200"))
                .hasAskAtPrice(new BigDecimal("102"), new BigDecimal("100"));
    }

    // -------------------------------------------------------------------------
    // AC-PEG-51: BID_PEG fills when an aggressor crosses its effective price
    // -------------------------------------------------------------------------

    /// ST-PEG-06: A resting BID_PEG order fills when an aggressive sell order
    /// crosses its effective price, just like a regular limit order.
    ///
    /// Setup: limit buy 100 at 100 (anchor bid, pegged buy rests behind it),
    /// BID_PEG buy 100 at 100. Aggressive sell 250 at 100 fills both.
    @Test
    void bidPegFillsWhenAggressorCrossesEffectivePrice() {
        // Establish bid at 100 with a regular limit order
        String anchorBuyId = uniqueId();
        orderEntryClient.send(limitOrder(anchorBuyId, '1', "100", "100"));
        orderEntryClient.awaitExecReport(anchorBuyId, TIMEOUT);

        // Submit BID_PEG buy (rests at 100 after reference lookup, at tail)
        String pegId = uniqueId();
        orderEntryClient.send(pegLimitOrder(pegId, '1', "100", "99", 5));
        orderEntryClient.awaitExecReport(pegId, TIMEOUT);

        // Aggressive sell 250 at 100 — crosses both orders
        String aggrSellId = uniqueId();
        orderEntryClient.send(limitOrder(aggrSellId, '2', "250", "100"));

        // AC-PEG-51: peg order fills completely (leavesQty=0, ExecType=Trade 'F')
        Message pegFill = orderEntryClient.awaitExecReportWithType(pegId, 'F', TIMEOUT);
        assertThat(pegFill).hasLeavesQty(BigDecimal.ZERO);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static Message limitOrder(final String clOrdId, final char side, final String qty, final String price) {
        return NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .build();
    }

    private static Message pegLimitOrder(final String clOrdId, final char side, final String qty, final String price,
                                          final int pegPriceType) {
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .build();
        nos.setInt(1094, pegPriceType);
        return nos;
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
