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
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for new order submission via FIX wire.
///
/// Covers ST-001 through ST-003: limit order acknowledgement,
/// market order rejection on empty book, and tick-size validation.
///
/// T-0131 wave-1 migration — uses the Artio-side
/// `artioOrderEntryClient` (identity `ARTIOCLIENT1/MARKET`) from
/// [TopologyASystemTest]; `FixTestClient` / `NewOrderSingleBuilder` /
/// `QuickFIX/J Message` retired in favour of their Artio siblings.
class NewOrderSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-001: Send a buy limit order with no opposing orders.
    /// Expect ExecType=New, LeavesQty=order qty, CumQty=0, OrderID populated.
    @Test
    void newLimitOrderAcknowledged() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(clOrdId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);

        // OrderID must be populated
        org.assertj.core.api.Assertions.assertThat(report.isSetField(FixTags.ORDER_ID))
                .as("OrderID should be populated")
                .isTrue();
    }

    /// ST-001 (sell side): Send a sell limit order with no opposing orders.
    /// Expect ExecType=New acknowledgement.
    @Test
    void limitSellAcknowledged() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(clOrdId)
                        .symbol("AAPL")
                        .side('2')
                        .orderType('2')
                        .quantity("100")
                        .price("100")
                        .build(),
                clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-002: Market order against an empty book is cancelled.
    /// Config: market-order-no-liquidity=CANCEL, so a market order with no
    /// opposing liquidity receives ExecType=New (the ack) followed by
    /// ExecType=Cancelled (the no-liquidity cancellation).
    @Test
    void marketOrderRejectedWhenBookEmpty() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(clOrdId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('1')
                        .quantity("100")
                        .build(),
                clOrdId);
        /// First ER is the New ack; await the Cancelled report.
        FixView cancelReport = artioOrderEntryClient.awaitExecReportWithType(clOrdId, '4', TIMEOUT);

        assertThat(cancelReport)
                .isCancelled()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-003: Order with bad tick-size price is rejected.
    /// AAPL tick size = 1, so price 100.5 is invalid.
    /// Expect ExecType=Rejected with OrdRejReason populated.
    @Test
    void rejectedOrderHasCorrectFields() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(clOrdId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('2')
                        .quantity("100")
                        .price("100.5")
                        .build(),
                clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId);
    }

    /// ST-215: Limit order with Price tag omitted is rejected.
    /// OrdType=Limit requires Price (tag 44). Omitting it should produce
    /// a rejection (ExecType=8 or session-level Reject).
    @Test
    void limitOrderMissingPriceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(
                ArtioNewOrderSingleBuilder.create()
                        .clOrdId(clOrdId)
                        .symbol("AAPL")
                        .side('1')
                        .orderType('2')
                        .quantity("100")
                        .build(),
                clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }
}
