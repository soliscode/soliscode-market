/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for Immediate-or-Cancel (IOC) order handling.
///
/// Covers ST-031 through ST-035: IOC partial fill with residual cancel,
/// IOC on empty book, IOC full fill, IOC sweeping multiple levels,
/// and residual cancel carrying correct CumQty.
///
/// T-0131 — transport migrated to Artio.
class TopologyCIOCOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    // No per-test @BeforeEach / @AfterEach — TopologyCRelaySystemTest base
    // class clears captured messages and manages additional-client lifecycle
    // via the JVM-shared cache.

    /// ST-031: IOC buy partially fills against resting sell, residual is cancelled.
    ///
    /// CLIENT1 places a sell 50@100 (resting). CLIENT2 sends an IOC buy 100@100.
    /// CLIENT2 receives a partial fill (CumQty=50) then a cancel (CumQty=50, LeavesQty=0).
    @Test
    void iocFillsAvailableCancelsResidue() {
        // CLIENT1: place resting sell 50@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AMD")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        FixView sellAck = artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellAck).isNew();

        // CLIENT2: IOC buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder iocBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AMD")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('3')
                .build();

        client2.send(iocBuy);
        List<FixView> reports = client2.awaitReports(buyId, 3, TIMEOUT);

        // First report: new ack (index 0), skip it
        // Second report: partial fill
        assertThat(reports.get(1))
                .hasExecType('F')
                .hasOrdStatus('1')
                .hasCumQty(new BigDecimal("50"))
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("100"));

        // Third report: cancel of residual
        assertThat(reports.get(2))
                .isCancelled()
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-032: IOC buy on empty book is fully cancelled with CumQty=0.
    @Test
    void iocNoLiquidityFullyCancelled() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Encoder iocBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AMD")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('3')
                .build();

        artioOrderEntryClient.send(iocBuy);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(clOrdId, '4', TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-033: IOC buy fully fills when exact liquidity exists. No residual cancel.
    ///
    /// CLIENT1 sells 100@100. CLIENT2 IOC buy 100@100 gets a single fill.
    @Test
    void iocFullFillNoResidualCancel() {
        // CLIENT1: resting sell 100@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AMD")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        FixView sellAck = artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellAck).isNew();

        // CLIENT2: IOC buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder iocBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AMD")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('3')
                .build();

        client2.send(iocBuy);
        FixView report = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(report)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// ST-034: IOC buy sweeps multiple price levels.
    ///
    /// Two resting sells at different prices (50@99, 50@100).
    /// IOC buy 100@100 fills across both levels.
    @Test
    void iocSweepsMultipleLevels() {
        // Resting sell 50@99
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        Encoder sell1 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AMD")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("99")
                .build();

        artioOrderEntryClient.send(sell1);
        assertThat(artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        // Resting sell 50@100
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        Encoder sell2 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AMD")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        artioOrderEntryClient.send(sell2);
        assertThat(artioOrderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        // CLIENT2: IOC buy 100@100 sweeps both levels
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder iocBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AMD")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('3')
                .build();

        client2.send(iocBuy);
        List<FixView> reports = client2.awaitReports(buyId, 3, TIMEOUT);

        // First report: new ack (index 0), skip it
        // Second report: fill at better price (99)
        assertThat(reports.get(1))
                .hasExecType('F')
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("99"))
                .hasCumQty(new BigDecimal("50"));

        // Third report: fill at 100, completing the order
        assertThat(reports.get(2))
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-035: IOC residual cancel carries correct CumQty from partial fill.
    ///
    /// Resting sell 30@100. IOC buy 100@100 fills 30, then cancel carries CumQty=30, LeavesQty=0.
    @Test
    void iocResidualCancelCarriesCumQty() {
        // Resting sell 30@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AMD")
                .side('2')
                .orderType('2')
                .quantity("30")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: IOC buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder iocBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AMD")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('3')
                .build();

        client2.send(iocBuy);
        List<FixView> reports = client2.awaitReports(buyId, 3, TIMEOUT);

        // First report: new ack (index 0), skip it
        // Second report: fill
        assertThat(reports.get(1))
                .hasExecType('F')
                .hasCumQty(new BigDecimal("30"))
                .hasFillQty(new BigDecimal("30"));

        // Third report: cancel carries cumulative fill quantity
        assertThat(reports.get(2))
                .isCancelled()
                .hasCumQty(new BigDecimal("30"))
                .hasLeavesQty(BigDecimal.ZERO);
    }
}
