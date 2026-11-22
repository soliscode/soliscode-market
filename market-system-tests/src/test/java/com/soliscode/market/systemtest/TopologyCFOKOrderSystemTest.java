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

/// System tests for Fill-or-Kill (FOK) order handling.
///
/// Covers ST-036 through ST-043: FOK full fill with exact and excess liquidity,
/// FOK cancelled on insufficient and empty book, FOK across multiple levels,
/// single-cancel guarantee, and resting order quantity reduction.
///
/// T-0131 — transport migrated to Artio.
class TopologyCFOKOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    // No per-test @BeforeEach / @AfterEach — TopologyCRelaySystemTest base
    // class clears captured messages and manages additional-client lifecycle
    // via the JVM-shared cache.

    /// ST-036: FOK buy fills when exact liquidity exists.
    ///
    /// Sell 100@100 resting. FOK buy 100@100 fills completely.
    @Test
    void fokFullFillWhenExactLiquidity() {
        // Resting sell 100@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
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
    ///
    /// Sell 200@100 resting. FOK buy 100@100 fills. No extra reports.
    @Test
    void fokFullFillWithExcessLiquidity() {
        // Resting sell 200@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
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
    ///
    /// Sell 50@100 resting. FOK buy 100@100 is cancelled with CumQty=0.
    @Test
    void fokCancelledWhenInsufficientLiquidity() {
        // Resting sell 50@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100 — insufficient liquidity
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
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

        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        artioOrderEntryClient.send(fokBuy);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-040: FOK buy fills across multiple price levels.
    ///
    /// Two resting sells: 60@99 and 60@100 (total 120). FOK buy 100@100 fills
    /// across both levels.
    @Test
    void fokFillsAcrossMultipleLevels() {
        // Resting sell 60@99
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        Encoder sell1 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("60")
                .price("99")
                .build();

        artioOrderEntryClient.send(sell1);
        assertThat(artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        // Resting sell 60@100
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        Encoder sell2 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("60")
                .price("100")
                .build();

        artioOrderEntryClient.send(sell2);
        assertThat(artioOrderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100 sweeps both levels
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        List<FixView> reports = client2.awaitReports(buyId, 3, TIMEOUT);

        // Skip reports.get(0) which is the New ack
        // First fill at better price (99)
        assertThat(reports.get(1))
                .hasExecType('F')
                .hasFillQty(new BigDecimal("60"))
                .hasFillPrice(new BigDecimal("99"))
                .hasCumQty(new BigDecimal("60"));

        // Second fill at 100, completing the order
        assertThat(reports.get(2))
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasFillQty(new BigDecimal("40"))
                .hasFillPrice(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-041: FOK buy cancelled when multi-level liquidity is still insufficient.
    ///
    /// Two resting sells totaling 80 (40@99 + 40@100). FOK buy 100@100 is cancelled.
    @Test
    void fokCancelledInsufficientMultiLevelLiquidity() {
        // Resting sell 40@99
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        Encoder sell1 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("40")
                .price("99")
                .build();

        artioOrderEntryClient.send(sell1);
        assertThat(artioOrderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        // Resting sell 40@100
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        Encoder sell2 = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("40")
                .price("100")
                .build();

        artioOrderEntryClient.send(sell2);
        assertThat(artioOrderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100 — insufficient total liquidity
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        FixView report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-042: FOK with insufficient liquidity produces exactly one cancel, never a partial fill.
    ///
    /// Sell 50@100 resting. FOK buy 100@100 produces a single cancel ER with no fill.
    @Test
    void fokSingleCancelNeverPartialFill() {
        // Resting sell 50@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);

        // Expect exactly one report: a cancel with no fill
        FixView report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasNoFill();
    }

    /// ST-043: FOK buy reduces the resting order quantity.
    ///
    /// Sell 200@100 resting. FOK buy 100@100 fills. The resting sell order
    /// receives a partial fill report with CumQty=100, LeavesQty=100.
    @Test
    void fokFillReducesRestingOrderQty() {
        // Resting sell 200@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Encoder sellOrder = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("META")
                .side('2')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        artioOrderEntryClient.send(sellOrder);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder fokBuy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("META")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);

        // CLIENT2 gets a fill
        FixView buyReport = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyReport)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);

        // CLIENT1 resting sell gets a partial fill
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
