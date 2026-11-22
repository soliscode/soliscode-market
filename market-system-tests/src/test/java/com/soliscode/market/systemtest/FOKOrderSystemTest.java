/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for Fill-or-Kill (FOK) order handling.
///
/// Covers ST-036 through ST-043: FOK full fill with exact and excess liquidity,
/// FOK cancelled on insufficient and empty book, FOK across multiple levels,
/// single-cancel guarantee, and resting order quantity reduction.
///
/// T-0131 — migrated after the BOARD-documented "FOK 7/8 broken" baseline
/// turned out to be stale; all 8 methods pass under the live Artio session
/// layer (slice 4c2k+ implicitly fixed the cluster).
class FOKOrderSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-036: FOK buy fills when exact liquidity exists.
    @Test
    void fokFullFillWhenExactLiquidity() {
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);
        FixView report = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(report)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// ST-037: FOK buy fills when excess liquidity exists, no residual cancel.
    @Test
    void fokFullFillWithExcessLiquidity() {
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("200").price("100").build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);
        FixView report = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(report)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// ST-038: FOK buy cancelled when insufficient liquidity.
    @Test
    void fokCancelledWhenInsufficientLiquidity() {
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);
        FixView report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-039: FOK buy cancelled on empty book.
    @Test
    void fokCancelledOnEmptyBook() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-040: FOK buy fills across multiple price levels.
    @Test
    void fokFillsAcrossMultipleLevels() {
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id).symbol("AAPL").side('2').orderType('2')
                .quantity("60").price("99").build(), sell1Id);
        assertThat(artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id).symbol("AAPL").side('2').orderType('2')
                .quantity("60").price("100").build(), sell2Id);
        assertThat(artioOrderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);
        List<FixView> reports = client2.awaitReports(buyId, 3, TIMEOUT);

        // Skip reports.get(0) which is the New ack
        assertThat(reports.get(1))
                .hasExecType('F')
                .hasFillQty(new BigDecimal("60"))
                .hasFillPrice(new BigDecimal("99"))
                .hasCumQty(new BigDecimal("60"));

        assertThat(reports.get(2))
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasFillQty(new BigDecimal("40"))
                .hasFillPrice(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-041: FOK buy cancelled when multi-level liquidity is still insufficient.
    @Test
    void fokCancelledInsufficientMultiLevelLiquidity() {
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id).symbol("AAPL").side('2').orderType('2')
                .quantity("40").price("99").build(), sell1Id);
        assertThat(artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id).symbol("AAPL").side('2').orderType('2')
                .quantity("40").price("100").build(), sell2Id);
        assertThat(artioOrderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);
        FixView report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-042: FOK with insufficient liquidity produces exactly one cancel, never a partial fill.
    @Test
    void fokSingleCancelNeverPartialFill() {
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);

        FixView report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasNoFill();
    }

    /// ST-043: FOK buy reduces the resting order quantity.
    @Test
    void fokFillReducesRestingOrderQty() {
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("200").price("100").build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('4').build(), buyId);

        FixView buyReport = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyReport)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);

        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasOrdStatus('1')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }
}
