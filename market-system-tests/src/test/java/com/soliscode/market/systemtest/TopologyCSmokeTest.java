/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015: Smoke tests for core order lifecycle on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBSmokeTest` but runs against the
/// `topology-c-primary` / `topology-c-relay` profiles. Validates that the
/// fundamental order operations (new, cancel, match, IOC) traverse the
/// Aeron-backed primary↔relay split correctly.
///
/// **State independence.** Topology C does not call `TestResetService`
/// between tests (the service requires a `MarketDataFIXAcceptor` that
/// lives on the relay process, not the primary — see the
/// `TopologyCRelaySystemTest` `@BeforeEach` comment). Each test uses a
/// distinct price band so resting state from one test doesn't interact
/// with another's matching expectations.
///
/// T-0131 — transport migrated to Artio. Uses `artioOrderEntryClient`
/// from `TopologyCRelaySystemTest`'s Artio sibling wiring (identity
/// `ARTIOCCLIENT1/CMARKET`, connected via the JVM-shared MediaDriver).
@Tag("system")
class TopologyCSmokeTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// New limit order is acknowledged with ExecType=New.
    @Test
    @DisplayName("new order acknowledged")
    void newOrderAcknowledged() {
        String clOrdId = uid();
        // Price 21 — low enough to not be hit by any other test's aggressors.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("21")
                .build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT)).isNew();
    }

    /// Resting order can be cancelled.
    @Test
    @DisplayName("cancel order cancelled")
    void cancelOrderCancelled() throws Exception {
        String clOrdId = uid();
        // Price 22 — order cancels itself; chosen to not interact with other tests.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("22")
                .build());
        FixView ack = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(ack).isNew();

        String cancelId = uid();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId)
                .origClOrdId(clOrdId)
                .symbol("MSFT").side('1')
                .build());
        assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT))
                .hasExecType('4');
    }

    /// Two opposing limit orders cross and produce fills.
    @Test
    @DisplayName("full match produces fills")
    void fullMatchProducesFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = uid();
        // Price 23 — distinct from other test prices so we don't accidentally
        // match against leftover resting state.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("23")
                .build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2')
                .orderType('2').quantity("100").price("23")
                .build());

        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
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
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = uid();
        // Price 24 — distinct from full-match (23) and resting prices (21, 22).
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("24")
                .build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2')
                .orderType('2').quantity("30").price("24")
                .build());

        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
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
        // Price 999 — high buy but no asks at any price ≤ 999 from other
        // tests (all other tests have buy-only resting state at low prices).
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('2')
                .orderType('2').quantity("100").price("999")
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
