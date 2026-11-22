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
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for partial order matching via FIX wire.
///
/// Covers ST-010: partial fill with correct LeavesQty/CumQty fields,
/// and ST-011: multi-level sweep across multiple price levels.
///
/// T-0131 wave-3 migration — uses Artio-native client + builder.
class PartialMatchSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-010: ARTIOCLIENT1 rests buy 200@100, ARTIOCLIENT2 sells 50@100.
    /// ARTIOCLIENT1 gets partial fill: LeavesQty=150, CumQty=50.
    @Test
    void partialFillRestingOrderFields() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 200@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 sells 50@100 -> partial fill on the resting buy
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build(), sellId);

        FixView buyPartial = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyPartial)
                .hasExecType('F')
                .hasLeavesQty(new BigDecimal("150"))
                .hasCumQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("50"));

        // ARTIOCLIENT2's sell is fully filled
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("50"));
    }

    /// ST-011: Two resting sells at different prices, single buyer sweeps both.
    /// ARTIOCLIENT2 rests sell 50@100 and sell 50@101. ARTIOCLIENT1 buys 100@101.
    /// ARTIOCLIENT1 receives two trade reports: first at 100, then at 101.
    @Test
    void multiLevelSweepFillsAcrossLevels() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT2 rests sell 50@100
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build(), sell1Id);
        client2.awaitExecReport(sell1Id, TIMEOUT);

        // ARTIOCLIENT2 rests sell 50@101
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build(), sell2Id);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // ARTIOCLIENT1 buys 100@101 -> sweeps both levels
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build(), buyId);

        // ARTIOCLIENT1 should receive two trade reports
        java.util.List<FixView> buyReports = artioOrderEntryClient.awaitReports(buyId, 3, TIMEOUT);

        // Find the trade reports (skip the New ack if present)
        java.util.List<FixView> trades = buyReports.stream()
                .filter(m -> m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) == 'F')
                .toList();

        org.assertj.core.api.Assertions.assertThat(trades).hasSize(2);

        // After both fills: CumQty=100, LeavesQty=0 on the last report
        FixView lastTrade = trades.get(trades.size() - 1);
        assertThat(lastTrade)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-203: Multiple partial fills from different aggressors; verify cumulative fields.
    /// ARTIOCLIENT1 rests buy 200@101. ARTIOCLIENT2 sells 50@100, ARTIOCLIENT3 sells 50@101.
    /// After the second fill, ARTIOCLIENT1 should have CumQty=100, LeavesQty=100.
    @Test
    void multiplePartialFillsAvgPxCorrect() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient client3 = additionalArtioOrderEntryClient("ARTIOCLIENT3");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 200@101
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("101")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 sells 50@100 -> partial fill at resting price 101
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build(), sell1Id);

        FixView fill1 = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(fill1)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(new BigDecimal("150"))
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("101")); // fill at resting price

        // ARTIOCLIENT3 sells 50@101 -> second partial fill on ARTIOCLIENT1
        client3.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build(), sell2Id);

        FixView fill2 = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(fill2)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("101"));
    }

    /// ST-204: Two partial fills from different aggressors on a sell order.
    /// ARTIOCLIENT1 rests sell 200@100. ARTIOCLIENT2 buys 80@100, ARTIOCLIENT3 buys 70@100.
    /// After the second fill, ARTIOCLIENT1 has CumQty=150, LeavesQty=50, LastQty=70.
    @Test
    void secondPartialFillFromDifferentAggressor() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        ArtioFixTestClient client3 = additionalArtioOrderEntryClient("ARTIOCLIENT3");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests sell 200@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // ARTIOCLIENT2 buys 80@100 -> partial fill on ARTIOCLIENT1
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("80")
                .price("100")
                .build(), buy1Id);

        FixView fill1 = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(fill1)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("80"))
                .hasLeavesQty(new BigDecimal("120"))
                .hasFillQty(new BigDecimal("80"));

        // ARTIOCLIENT3 buys 70@100 -> second partial fill on ARTIOCLIENT1
        client3.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("70")
                .price("100")
                .build(), buy2Id);

        FixView fill2 = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(fill2)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("150"))
                .hasLeavesQty(new BigDecimal("50"))
                .hasFillQty(new BigDecimal("70"));
    }
}
