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
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for full order matching via FIX wire.
///
/// Covers ST-009: two clients with opposing limit orders cross,
/// both receive fill reports. Also covers price improvement scenario
/// where aggressor price is better than resting price.
///
/// T-0131 wave-1 migration — `additionalArtioOrderEntryClient` returns
/// an [ArtioFixTestClient] that the base class stops on `@AfterEach`,
/// so no per-test teardown is needed.
class FullMatchSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-009: ARTIOCLIENT1 rests buy 100@100, ARTIOCLIENT2 sells 100@100.
    /// Both sides receive ExecType=Trade(F), LeavesQty=0, CumQty=100,
    /// LastPx=100, LastQty=100.
    @Test
    void fullMatchBothSidesFilled() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 100@100
        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(buyId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 sells 100@100 -> crosses with resting buy
        client2.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(sellId)
                        .symbol("AAPL")
                        .side('2')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                sellId);

        // Await trade reports on both sides
        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        assertThat(buyFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        assertThat(sellFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }

    /// Aggressor price is higher than resting price: fill occurs at resting price.
    /// ARTIOCLIENT1 buys at 105, ARTIOCLIENT2 sells at 100 -> fill at 100.
    @Test
    @DisplayName("aggressor price higher fills at resting price")
    void aggressorPriceHigherFillsAtRestingPrice() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT2 rests sell 100@100
        client2.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(sellId)
                        .symbol("AAPL")
                        .side('2')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        // ARTIOCLIENT1 buys at 105 -> crosses with resting sell at 100
        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(buyId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('2')
                        .quantity("100")
                        .price("105")
                        .build(),
                buyId);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        // Fill at resting price (100), not aggressor price (105)
        assertThat(buyFill)
                .hasExecType('F')
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        assertThat(sellFill)
                .hasExecType('F')
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }
}
