/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015: Stop order scenarios on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBStopOrderSystemTest`. Verifies StopPx encoding and
/// stop-list trigger logic survive SBE serialization through the
/// Aeron-backed primary↔relay path.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCStopOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// Stop-limit buy is accepted and held in stop list — not visible in the
    /// order book. After T-0023's `TestResetService` runs in `@BeforeEach`,
    /// the matching engine's previous-state baseline is reset
    /// (`previousBidDepth = -1`), so the first BookChanged emission for any
    /// instrument falls back to a snapshot (`35=W`) rather than a delta
    /// (`35=X`). The test asserts the visible sell @ 105 produces a
    /// post-reset snapshot showing the ASK level — the stop @ 101 must NOT
    /// appear as a bid level.
    @Test
    void stopOrderAcceptedNotInBook() throws Exception {
        // Set up the book first: stop @101 (held in stop list, not in book)
        // and a visible sell @105.
        String stopId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopId).symbol("GOOG").side('1')
                .orderType('4').quantity("100").price("101")
                .stopPx(new BigDecimal("101")).build());
        assertThat(artioOrderEntryClient.awaitExecReport(stopId, TIMEOUT))
                .isNew().hasClOrdId(stopId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);

        String sellId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("GOOG").side('2')
                .orderType('2').quantity("50").price("105").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // T-0131: subscribe AFTER setup so the initial baseline 35=W reflects
        // the post-setup book state. The original QFJ-side test used
        // `subscribeIncremental` + a `previousBidDepth=-1` reset trick where
        // the first post-reset book change emits a 35=W; that path is more
        // brittle on the relay's primary→Aeron→relay pipeline than just
        // letting the subscribe-time baseline carry the assertion.
        artioMarketDataClient.subscribe("GOOG");
        FixView snap = artioMarketDataClient.awaitSnapshotWith("GOOG", 0, 1, TIMEOUT);
        com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot(snap)
                .hasSymbol("GOOG")
                .hasBidLevels(0)  // stop @ 101 must NOT appear as a bid
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("50"));
    }

    /// Stop-limit buy triggers when the last trade price reaches the stop price.
    /// The stop order receives a second ExecType=New ('0') on promotion.
    ///
    /// Sequence: submit stop (StopPx=101, Price=102), trade at 100 (below stop),
    /// trade at 101 (equals stop) → stop fires.
    @Test
    void stopOrderTwoNewReportsOnTrigger() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String stopId = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopId).symbol("GOOG").side('1')
                .orderType('4').quantity("100").price("102")
                .stopPx(new BigDecimal("101")).build());
        assertThat(artioOrderEntryClient.awaitExecReport(stopId, TIMEOUT)).isNew();

        // Trade at 100 — below stop, must not trigger
        String sell1 = uid();
        String buy1 = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1).symbol("GOOG").side('2')
                .orderType('2').quantity("10").price("100").build());
        client2.awaitExecReport(sell1, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1).symbol("GOOG").side('1')
                .orderType('2').quantity("10").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReportWithType(buy1, 'F', TIMEOUT)).isFill();

        // Trade at 101 — equals stop, must trigger
        String sell2 = uid();
        String buy2 = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2).symbol("GOOG").side('2')
                .orderType('2').quantity("10").price("101").build());
        client2.awaitExecReport(sell2, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2).symbol("GOOG").side('1')
                .orderType('2').quantity("10").price("101").build());
        assertThat(artioOrderEntryClient.awaitExecReportWithType(buy2, 'F', TIMEOUT)).isFill();

        // Stop order is now promoted — second ExecType=New for the original stop clOrdId
        assertThat(artioOrderEntryClient.awaitExecReportWithType(stopId, '0', TIMEOUT))
                .isNew().hasClOrdId(stopId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
