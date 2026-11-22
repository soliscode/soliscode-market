/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System test: simulated disconnect and graceful logout cancel open orders.
///
/// T-0131 wave-2 migration — OE side migrated; T-0131 MD-client wave
/// migrated the MD side onto `artioMarketDataClient`.
class CancelOnDisconnectSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-027: A COD client submits a resting buy. Verify it appears in
    /// market data. Simulate an unclean disconnect. Await market data showing
    /// empty book (order was cancelled on disconnect).
    @Test
    void uncleanDisconnectCancelsRestingOrders() {
        ArtioFixTestClient codClient = additionalArtioOrderEntryClient("CODCLIENT");

        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Submit a resting buy via the COD client
        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build(), clOrdId);
        codClient.awaitExecReport(clOrdId, TIMEOUT);

        // Subscribe and verify the order appears in the book
        artioMarketDataClient.subscribe("AAPL");
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidLevels(1)
                .hasBidAtPrice(new BigDecimal("90"), new BigDecimal("100"));

        // Simulate unclean disconnect (no Logout sent)
        codClient.simulateDisconnect();

        // Await market data showing the order was cancelled
        FixView emptySnapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(emptySnapshot).hasSymbol("AAPL").hasEmptyBook();
    }

    /// ST-026: A COD client submits resting orders, sends a clean Logout.
    /// Orders are cancelled (verified via market data showing empty book).
    @Test
    void cleanLogoutCancelsRestingOrders() {
        ArtioFixTestClient codClient = additionalArtioOrderEntryClient("CODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        // Submit two resting buy orders
        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("88").build(), id1);
        codClient.awaitExecReport(id1, TIMEOUT);

        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("87").build(), id2);
        codClient.awaitExecReport(id2, TIMEOUT);

        // Subscribe and verify orders appear
        artioMarketDataClient.subscribe("AAPL");
        artioMarketDataClient.awaitSnapshotWith("AAPL", 2, 0, TIMEOUT);

        // Graceful logout
        codClient.stop();

        // Await market data showing empty book (orders cancelled on logout)
        FixView emptySnapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(emptySnapshot).hasSymbol("AAPL").hasEmptyBook();
    }

    /// ST-218: Disconnecting one session does not cancel another session's orders.
    /// CODCLIENT1 and CODCLIENT2 each submit a resting buy. Disconnect CODCLIENT1.
    /// CODCLIENT2's order should survive (market data shows 1 bid level at 98).
    @Test
    void disconnectDoesNotCancelOtherSessionOrders() {
        ArtioFixTestClient codClient = additionalArtioOrderEntryClient("CODCLIENT1");
        ArtioFixTestClient codClient2 = additionalArtioOrderEntryClient("CODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        // CODCLIENT1 submits buy 100@99
        codClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").build(), id1);
        codClient.awaitExecReport(id1, TIMEOUT);

        // CODCLIENT2 submits buy 100@98
        codClient2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("98").build(), id2);
        codClient2.awaitExecReport(id2, TIMEOUT);

        // Subscribe and verify 2 bid levels
        artioMarketDataClient.subscribe("AAPL");
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 2, 0, TIMEOUT);
        assertThatSnapshot(snapshot).hasBidLevels(2);

        // Disconnect CODCLIENT1
        codClient.simulateDisconnect();

        // Await market data showing 1 bid level at 98 (CODCLIENT2's order survived)
        FixView updatedSnapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(updatedSnapshot)
                .hasBidLevels(1)
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("100"));
    }
}
