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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Smoke tests for core order lifecycle on Topology B
/// (persistence enabled).
///
/// Re-runs the fundamental order operations (new, cancel, match,
/// cancel/replace) with Chronicle Queue persistence active. This
/// validates that `EventLogWriter`, `BookChangedLogWriter`,
/// the venue snapshotter, and the event copy ring buffer do not
/// interfere with normal matching behavior.
///
/// Each test mirrors an equivalent Topology A system test but runs
/// against the `topology-b` Spring profile.
///
/// T-0131 — transport migrated to Artio. Uses `artioOrderEntryClient`
/// from `TopologyBSystemTest`'s Artio sibling wiring;
/// `ARTIOTBCLIENT2` is the multi-session sibling for
/// `additionalArtioOrderEntryClient(...)`.
@Tag("system")
class TopologyBSmokeTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// New limit order is acknowledged with ExecType=New.
    @Test
    @DisplayName("new order acknowledged")
    void newOrderAcknowledged() {
        String clOrdId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build());
        assertThat(artioOrderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT)).isNew();
    }

    /// Resting order can be cancelled.
    @Test
    @DisplayName("cancel order cancelled")
    void cancelOrderCancelled() throws Exception {
        String clOrdId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        FixView ack = artioOrderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT);
        assertThat(ack).isNew();

        String cancelId = uid();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId)
                .origClOrdId(clOrdId)
                .symbol("AAPL").side('1')
                .build());
        assertThat(artioOrderEntryClient.awaitExecReport(
                cancelId, TIMEOUT))
                .hasExecType('4');
    }

    /// Two opposing limit orders cross and produce fills.
    @Test
    @DisplayName("full match produces fills")
    void fullMatchProducesFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");

        String buyId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("100").price("100")
                .build());

        FixView sellFill = client2.awaitExecReportWithType(
                sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);

        FixView buyFill = artioOrderEntryClient
                .awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// Partial fill leaves residual quantity resting.
    @Test
    @DisplayName("partial match leaves residue")
    void partialMatchLeavesResidue() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");

        String buyId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("30").price("100")
                .build());

        FixView sellFill = client2.awaitExecReportWithType(
                sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .isFill()
                .hasCumQty(new BigDecimal("30"))
                .hasLeavesQty(BigDecimal.ZERO);

        FixView buyPartial = artioOrderEntryClient
                .awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyPartial)
                .hasCumQty(new BigDecimal("30"))
                .hasLeavesQty(new BigDecimal("70"));
    }

    /// IOC order that finds no liquidity is cancelled.
    @Test
    @DisplayName("ioc no liquidity cancelled")
    void iocNoLiquidityCancelled() {
        String clOrdId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .timeInForce('3')
                .build());
        assertThat(artioOrderEntryClient.awaitExecReportWithType(
                clOrdId, '4', TIMEOUT))
                .hasExecType('4');
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
