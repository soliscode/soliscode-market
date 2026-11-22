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
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Phase 1 container test: happy-path order flow across matching-primary + relay.
///
/// Two crossing limit orders produce fill execution reports on both sides, and the
/// relay delivers a market data snapshot showing an empty book after the cross.
/// Covers AC-CT-05.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HappyPathContainerTest extends ContainerTestBase {

    private static final String SYMBOL = "AAPL";

    @BeforeAll
    static void startContainers() throws Exception {
        startPhase1Containers();
    }

    @BeforeEach
    void resetCaptured() {
        orderEntryClient.clearCaptured();
    }

    @Test
    void crossingLimitOrdersProduceFillsAndMarketDataSnapshot() {
        marketDataClient.subscribe(SYMBOL);

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // Resting buy 100@100
        NewOrderSingleEncoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol(SYMBOL)
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();
        orderEntryClient.send(buy);

        // Await New ack before sending aggressor
        orderEntryClient.awaitExecReportWithType(buyId, '0', TEST_TIMEOUT);

        // Aggressor sell 100@100 — crosses with resting buy
        NewOrderSingleEncoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol(SYMBOL)
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();
        orderEntryClient.send(sell);

        // Both sides receive fill (ExecType=F)
        FixView buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TEST_TIMEOUT);
        FixView sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TEST_TIMEOUT);

        assertThat(buyFill).isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("0"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        assertThat(sellFill).isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("0"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        // Book is empty after the cross — relay delivers an empty snapshot
        FixView snapshot = marketDataClient.awaitSnapshotWith(SYMBOL, 0, 0, TEST_TIMEOUT);
        assertThatSnapshot(snapshot).hasEmptyBook();
    }
}
