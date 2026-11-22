/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System test: book depth snapshot reflects resting orders, updates after cancel.
///
/// T-0131 MD-client pilot — first system-test class fully migrated off
/// the QFJ `marketDataClient` onto `artioMarketDataClient`. Validates
/// `ArtioMarketDataTestClient.subscribe`, `awaitSnapshotWith`, and the
/// `FixViewMarketDataSnapshotAssert` overload (which dispatches via
/// `MarketAssertions.assertThatSnapshot(FixView)`).
class MarketDataDepthSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-014: Subscribe to AAPL, send a buy limit 100@99, await snapshot showing
    /// a bid at price 99 with size 100.
    @Test
    void snapshotUpdatesAfterOrderRests() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioMarketDataClient.subscribe("AAPL");

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build(), clOrdId);

        FixView ack = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(ack).isNew().hasClOrdId(clOrdId);

        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"));
    }

    /// ST-016: Three buy orders at different prices. Snapshot has 3 bid levels
    /// in descending price order.
    @Test
    void depthLevelsCorrectInSnapshot() {
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        String id3 = UUID.randomUUID().toString().substring(0, 8);

        artioMarketDataClient.subscribe("AAPL");

        // Submit three buy limit orders at different prices
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("97").build(), id1);
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("98").build(), id2);
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('1').orderType('2')
                .quantity("150").price("99").build(), id3);
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);

        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 3, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(3)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("150"))
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("200"))
                .hasBidAtPrice(new BigDecimal("97"), new BigDecimal("100"));
    }

    /// Submit a resting order then cancel it. Snapshot should show zero levels.
    @Test
    @DisplayName("cancelled order removed from snapshot")
    void cancelledOrderRemovedFromSnapshot() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        artioMarketDataClient.subscribe("AAPL");

        // Submit a resting buy
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("95").build(), clOrdId);
        artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // Confirm it appears in the snapshot
        artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // Cancel the order
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(clOrdId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);
        artioOrderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        // Snapshot should now show an empty book
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(snapshot).hasSymbol("AAPL").hasEmptyBook();
    }

    /// ST-210: Submit a buy and a sell from different sessions. Snapshot should
    /// show 1 bid level and 1 ask level.
    @Test
    void snapshotWithBothBidAndAsk() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        artioMarketDataClient.subscribe("AAPL");

        // ARTIOCLIENT1 posts a resting buy at 99
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 posts a resting sell at 101
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("101").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(1)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"))
                .hasAskAtPrice(new BigDecimal("101"), new BigDecimal("100"));
    }

    /// ST-212: Three sell orders at different prices, cancel the middle one.
    /// Snapshot should show only the remaining two ask levels.
    @Test
    void cancelRemovesCorrectLevelFromMultiLevelBook() {
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        String id3 = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        artioMarketDataClient.subscribe("AAPL");

        // Submit three sell orders at ascending prices
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("101").build(), id1);
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("102").build(), id2);
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("103").build(), id3);
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);

        // Confirm 3 ask levels present
        artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 3, TIMEOUT);

        // Cancel the middle order (@ 102)
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(id2).clOrdId(cancelId).symbol("AAPL").side('2').build(), cancelId);
        artioOrderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        // Snapshot should show 2 ask levels: 101 and 103
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 2, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasAskLevels(2)
                .hasAskAtPrice(new BigDecimal("101"), new BigDecimal("100"))
                .hasAskAtPrice(new BigDecimal("103"), new BigDecimal("100"));
    }
}
