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

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for price-time priority matching via FIX wire.
///
/// Covers ST-012: when two orders rest at the same price,
/// the earlier order is filled first (FIFO).
///
/// T-0131 — transport migrated to Artio.
class TopologyCPriceTimePrioritySystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private ArtioFixTestClient client2;
    private ArtioFixTestClient client3;

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-012: ARTIOCCLIENT1 and ARTIOCCLIENT2 both sell 100@100. ARTIOCCLIENT3 buys 100@100.
    /// ARTIOCCLIENT1's order (submitted first) should fill; ARTIOCCLIENT2's order remains resting.
    @Test
    void priceTimePriorityFillsEarlierOrderFirst() {
        client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        client3 = additionalArtioOrderEntryClient("ARTIOCCLIENT3");

        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCCLIENT1 rests sell 100@100 (first)
        Encoder sell1 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("INTC")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(sell1, sell1Id);
        artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT);

        // ARTIOCCLIENT2 rests sell 100@100 (second)
        Encoder sell2 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("INTC")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell2, sell2Id);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // ARTIOCCLIENT3 buys 100@100 -> should match ARTIOCCLIENT1's sell (FIFO)
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("INTC")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client3.send(buy, buyId);

        // ARTIOCCLIENT1 should receive a fill (earlier order has priority)
        FixView sell1Fill = artioOrderEntryClient.awaitExecReportWithType(sell1Id, 'F', TIMEOUT);

        assertThat(sell1Fill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        // ARTIOCCLIENT3 (buyer) should also receive a fill
        FixView buyFill = client3.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(buyFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }
}
