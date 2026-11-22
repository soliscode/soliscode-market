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
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System tests for MinQty (minimum fill quantity) order handling.
///
/// Covers ST-085 through ST-091: MinQty skips insufficient resting liquidity,
/// fills when resting qty is sufficient, rejected when MinQty exceeds OrderQty,
/// rejected with market orders, rejected with FOK, and market data shows full qty.
///
/// T-0131 wave-4 migration — uses the new `minQty(int)` builder method
/// on [ArtioNewOrderSingleBuilder].
class MinQtyOrderSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-085: MinQty skips resting orders with insufficient quantity.
    ///
    /// ARTIOCLIENT1 sells 50@100 (resting). ARTIOCLIENT2 buys 100 with
    /// MinQty=100@100. The resting sell has only 50 which is below MinQty=100,
    /// so no fill occurs. ARTIOCLIENT2's order should rest (ExecType=New) since
    /// MinQty prevents matching.
    @Test
    void minQtySkipsSmallRestingOrders() {
        // ARTIOCLIENT1: resting sell 50@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // ARTIOCLIENT2: buy 100@100 with MinQty=100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .minQty(100)
                .build(), buyId);
        FixView report = client2.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2's order should rest with no fill — resting qty (50) < MinQty (100)
        assertThat(report)
                .isNew()
                .hasClOrdId(buyId)
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(new BigDecimal("100"));
    }

    /// ST-086: MinQty fills when resting quantity is sufficient.
    ///
    /// ARTIOCLIENT1 sells 150@100. ARTIOCLIENT2 buys 100 with MinQty=100@100.
    /// The resting sell has 150 which meets MinQty=100, so both sides fill.
    @Test
    void minQtyFillsWhenRestingQtySufficient() {
        // ARTIOCLIENT1: resting sell 150@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("150")
                .price("100")
                .build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // ARTIOCLIENT2: buy 100@100 with MinQty=100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .minQty(100)
                .build(), buyId);
        FixView buyReport = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // ARTIOCLIENT2 gets a full fill
        assertThat(buyReport)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));

        // ARTIOCLIENT1 gets a partial fill (150 - 100 = 50 remaining)
        FixView sellReport = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellReport)
                .hasExecType('F')
                .hasOrdStatus('1')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("50"))
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// ST-087: MinQty greater than OrderQty is rejected.
    ///
    /// OrderQty=100, MinQty=150 is invalid because the minimum fill quantity
    /// exceeds the total order quantity.
    @Test
    void minQtyGreaterThanOrderQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .minQty(150)
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-088: Market order with MinQty is rejected.
    ///
    /// MinQty is incompatible with market orders because market orders
    /// must execute immediately at whatever quantity is available.
    @Test
    void marketOrderWithMinQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('1')
                .quantity("100")
                .minQty(50)
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-089: FOK order with MinQty is rejected.
    ///
    /// MinQty is incompatible with Fill-or-Kill because FOK already implies
    /// full-quantity-or-nothing semantics.
    @Test
    void fokWithMinQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .minQty(50)
                .build(), clOrdId);
        /// FOK + MinQty is rejected pre-trade by PreTradeValidator step 21.
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId);
    }

    /// ST-092: Aggressor MinQty is satisfied by the *cumulative* quantity from
    /// multiple resting orders at the same price (rule MQ-3 / MQ-4 combined).
    ///
    /// Two ARTIOCLIENT2 sells of 60 each rest at 100. ARTIOCLIENT1 buys 120 with
    /// MinQty=50 — each individual cross fillQty (60) meets the aggressor's
    /// MinQty (50), so the aggressor sweeps both resting orders.
    @Test
    @DisplayName("min qty satisfied by cumulative multiple resting orders")
    void minQtySatisfiedByCumulativeMultipleRestingOrders() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // ARTIOCLIENT2: rest two sells of 60 each @100
        String sellAId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellAId).symbol("AAPL").side('2').orderType('2')
                .quantity("60").price("100").build(), sellAId);
        assertThat(client2.awaitExecReport(sellAId, TIMEOUT)).isNew();

        String sellBId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellBId).symbol("AAPL").side('2').orderType('2')
                .quantity("60").price("100").build(), sellBId);
        assertThat(client2.awaitExecReport(sellBId, TIMEOUT)).isNew();

        /// ARTIOCLIENT1: buy 120@100 with MinQty=50. Each per-fill cross is
        /// min(remaining, restingQty) = 60 >= 50, so both resting orders fill.
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("120").price("100").minQty(50).build(), buyId);

        // Aggressor receives New + two fills (one per resting order); the
        // final fill must show CumQty=120, LeavesQty=0.
        java.util.List<FixView> reports = artioOrderEntryClient.awaitReports(buyId, 3, TIMEOUT);
        FixView finalFill = reports.get(reports.size() - 1);
        assertThat(finalFill)
                .isFill()
                .hasCumQty(new BigDecimal("120"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-093: Resting-side MinQty (rule MQ-3) — a resting order with MinQty
    /// is not matched by an aggressor whose available quantity is below the
    /// resting MinQty. The aggressor partial-fills nothing at that price level
    /// and rests itself.
    @Test
    @DisplayName("resting min qty skipped by aggressor below threshold")
    void restingMinQtySkippedByAggressorBelowThreshold() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        // ARTIOCLIENT2: resting sell 200@100 with MinQty=150
        String restingId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingId).symbol("AAPL").side('2').orderType('2')
                .quantity("200").price("100").minQty(150).build(), restingId);
        assertThat(client2.awaitExecReport(restingId, TIMEOUT)).isNew();

        // ARTIOCLIENT1: buy only 50@100 — below the resting's MinQty=150
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build(), buyId);

        /// Aggressor's order rests (no fill possible — resting side rejected
        /// because fillQty=50 < restingMinQty=150)
        FixView report = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(report)
                .isNew()
                .hasClOrdId(buyId)
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(new BigDecimal("50"));
    }

    /// ST-091: Market data shows full order quantity, not MinQty.
    ///
    /// An order with MinQty=50, OrderQty=100 rests on the book. The market data
    /// snapshot should show qty=100 (the full order quantity), not 50 (the MinQty).
    /// MinQty is private execution information and must not leak into market data.
    @Test
    void minQtyNotInMarketData() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Subscribe before placing the order
        artioMarketDataClient.subscribe("AAPL");

        // Place a buy 100@99 with MinQty=50
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .minQty(50)
                .build(), clOrdId);
        FixView ack = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(ack).isNew().hasClOrdId(clOrdId);

        // Market data should show the full quantity (100), not MinQty (50)
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"));
    }
}
