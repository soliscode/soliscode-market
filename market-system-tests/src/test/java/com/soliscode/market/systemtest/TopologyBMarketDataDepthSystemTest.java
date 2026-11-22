/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Market-data depth snapshot tests on Topology B (Chronicle Queue, persistence enabled).
///
/// Mirrors `MarketDataDepthSystemTest` to verify that BookChanged events
/// survive SBE serialization and produce correct depth snapshots.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyBMarketDataDepthSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
    }

    /// Subscribe, rest a buy 100@99, snapshot shows 1 bid level at 99.
    @Test
    void snapshotUpdatesAfterOrderRests() {
        String id = uid();
        artioMarketDataClient.subscribe("AAPL");

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("99").build());
        assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT)).isNew().hasClOrdId(id);

        FixView snap = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL").hasBidLevels(1).hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"));
    }

    /// Three buy orders at different prices — snapshot shows 3 bid levels in descending order.
    @Test
    void depthLevelsCorrectInSnapshot() {
        artioMarketDataClient.subscribe("AAPL");

        String id1 = uid();
        String id2 = uid();
        String id3 = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("97").build());
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1')
                .orderType('2').quantity("200").price("98").build());
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('1')
                .orderType('2').quantity("150").price("99").build());
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);

        FixView snap = artioMarketDataClient.awaitSnapshotWith("AAPL", 3, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL").hasBidLevels(3).hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("150"))
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("200"))
                .hasBidAtPrice(new BigDecimal("97"), new BigDecimal("100"));
    }

    /// Rest then cancel an order — snapshot shows empty book afterwards.
    @Test
    @DisplayName("cancelled order removed from snapshot")
    void cancelledOrderRemovedFromSnapshot() {
        String orderId = uid();
        String cancelId = uid();
        artioMarketDataClient.subscribe("AAPL");

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("95").build());
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(orderId).clOrdId(cancelId).symbol("AAPL").side('1').build());
        artioOrderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        assertThatSnapshot(artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT))
                .hasSymbol("AAPL").hasEmptyBook();
    }

    /// Resting bid and ask from two sessions — snapshot shows 1 bid and 1 ask level.
    /// The additional client is auto-stopped by the variant base's @AfterEach.
    @Test
    void snapshotWithBothBidAndAsk() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");

        String buyId = uid();
        String sellId = uid();
        artioMarketDataClient.subscribe("AAPL");

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("99").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("100").price("101").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        FixView snap = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL").hasBidLevels(1).hasAskLevels(1)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"))
                .hasAskAtPrice(new BigDecimal("101"), new BigDecimal("100"));
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
