/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for price-time priority matching via FIX wire.
///
/// Covers ST-012: when two orders rest at the same price,
/// the earlier order is filled first (FIFO).
///
/// T-0131 test-harness migration (2/2) — pilot port from
/// `FixTestClient`/`NewOrderSingleBuilder`/`QuickFIX/J Message` onto
/// `ArtioFixTestClient`/`ArtioNewOrderSingleBuilder`/`FixView`. The
/// primary client comes from `TopologyASystemTest.artioOrderEntryClient`
/// (identity `ARTIOCLIENT1/MARKET`); the two additional sides come from
/// `additionalArtioOrderEntryClient(...)` and are stopped automatically
/// by the base class on `@AfterEach`.
class PriceTimePrioritySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-012: CLIENT1 and CLIENT2 both sell 100@100. CLIENT3 buys 100@100.
    /// CLIENT1's order (submitted first) should fill; CLIENT2's order remains resting.
    @Test
    void priceTimePriorityFillsEarlierOrderFirst() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient client3 = additionalArtioOrderEntryClient("ARTIOCLIENT3");

        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests sell 100@100 (first)
        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(sell1Id)
                        .symbol("AAPL")
                        .side('2')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                sell1Id);
        artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT);

        // ARTIOCLIENT2 rests sell 100@100 (second)
        client2.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(sell2Id)
                        .symbol("AAPL")
                        .side('2')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                sell2Id);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // ARTIOCLIENT3 buys 100@100 -> should match ARTIOCLIENT1's sell (FIFO)
        client3.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(buyId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                buyId);

        // ARTIOCLIENT1 should receive a fill (earlier order has priority)
        FixView sell1Fill = artioOrderEntryClient.awaitExecReportWithType(sell1Id, 'F', TIMEOUT);

        assertThat(sell1Fill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        // ARTIOCLIENT3 (buyer) should also receive a fill
        FixView buyFill = client3.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(buyFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }
}
