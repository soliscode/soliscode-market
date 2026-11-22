/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests.phase1;

import java.math.BigDecimal;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import com.soliscode.market.containertests.ContainerTestBase;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.session.artiogen.builder.OrderCancelRequestEncoder;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Phase 1 container test: relay market data path.
///
/// A resting limit order appears in the market data snapshot delivered via the relay;
/// cancelling the order removes the price level from the book. Covers AC-CT-06.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MarketDataRelayContainerTest extends ContainerTestBase {

    private static final String SYMBOL = "MSFT";

    @BeforeAll
    static void startContainers() throws Exception {
        startPhase1Containers();
    }

    @BeforeEach
    void resetCaptured() {
        orderEntryClient.clearCaptured();
    }

    @Test
    void restingOrderAppearsInSnapshotAndCancelRemovesIt() {
        marketDataClient.subscribe(SYMBOL);

        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // Submit resting buy limit 50@99
        NewOrderSingleEncoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol(SYMBOL)
                .side('1')
                .orderType('2')
                .quantity("50")
                .price("99")
                .build();
        orderEntryClient.send(buy);

        // Await New ack
        orderEntryClient.awaitExecReportWithType(buyId, '0', TEST_TIMEOUT);

        // Relay delivers a snapshot with one bid level at 99
        FixView snapshotWithBid = marketDataClient.awaitSnapshotWith(SYMBOL, 1, 0, TEST_TIMEOUT);
        assertThatSnapshot(snapshotWithBid)
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("50"));

        // Cancel the resting order
        OrderCancelRequestEncoder cancel = ArtioOrderCancelRequestBuilder.create()
                .clOrdId(UUID.randomUUID().toString().substring(0, 8))
                .origClOrdId(buyId)
                .symbol(SYMBOL)
                .side('1')
                .build();
        orderEntryClient.send(cancel);

        orderEntryClient.awaitExecReportWithType(buyId, '4', TEST_TIMEOUT);

        // Relay reflects the empty book
        FixView emptySnapshot = marketDataClient.awaitSnapshotWith(SYMBOL, 0, 0, TEST_TIMEOUT);
        assertThatSnapshot(emptySnapshot).hasEmptyBook();
    }
}
