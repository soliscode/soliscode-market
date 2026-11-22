/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Stop order scenarios on Topology B (Chronicle Queue transport, persistence enabled).
///
/// Mirrors `StopOrderSystemTest` to verify StopPx encoding and stop-list
/// trigger logic survive SBE serialization through Chronicle Queue.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyBStopOrderSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
    }

    /// Stop-limit buy is accepted and held in stop list — not visible in the order book.
    @Test
    void stopOrderAcceptedNotInBook() {
        String clOrdId = uid();

        artioMarketDataClient.subscribe("AAPL");

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('4').quantity("100").price("101")
                .stopPx(new BigDecimal("101")).build());

        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isNew().hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);

        // Place a visible sell so the snapshot has content
        String sellId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("50").price("105").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Stop order must NOT appear as a bid level
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(0).hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("50"));
    }

    /// Stop-limit buy triggers when the last trade price reaches the stop price.
    /// The stop order receives a second ExecType=New ('0') on promotion.
    ///
    /// Sequence: submit stop (StopPx=101, Price=102), trade at 100 (below stop),
    /// trade at 101 (equals stop) → stop fires.
    @Test
    void stopOrderTwoNewReportsOnTrigger() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");

        String stopId = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopId).symbol("AAPL").side('1')
                .orderType('4').quantity("100").price("102")
                .stopPx(new BigDecimal("101")).build());
        assertThat(artioOrderEntryClient.awaitExecReport(stopId, TIMEOUT)).isNew();

        // Trade at 100 — below stop, must not trigger
        String sell1 = uid();
        String buy1 = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1).symbol("AAPL").side('2')
                .orderType('2').quantity("10").price("100").build());
        client2.awaitExecReport(sell1, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1).symbol("AAPL").side('1')
                .orderType('2').quantity("10").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReportWithType(buy1, 'F', TIMEOUT)).isFill();

        // Trade at 101 — equals stop, must trigger
        String sell2 = uid();
        String buy2 = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2).symbol("AAPL").side('2')
                .orderType('2').quantity("10").price("101").build());
        client2.awaitExecReport(sell2, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2).symbol("AAPL").side('1')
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
