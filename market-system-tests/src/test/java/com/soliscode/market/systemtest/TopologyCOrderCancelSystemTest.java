/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for order cancellation via FIX wire.
///
/// Covers ST-004 through ST-007: cancel resting order, cancel partially filled
/// order, cancel fully filled order (rejected), cancel unknown order (rejected).
///
/// T-0131 — transport migrated to Artio.
class TopologyCOrderCancelSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-004: Submit a buy limit order, await New ack, then cancel it.
    /// Expect ExecType=Cancelled, LeavesQty=0.
    @Test
    void cancelRestingOrderAcknowledged() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("CRM")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(nos);
        artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);

        Encoder cancel = ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(cancelId)
                .symbol("CRM")
                .side('1')
                .build();

        artioOrderEntryClient.send(cancel);
        FixView report = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasClOrdId(cancelId)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-005: CLIENT1 rests buy 200@100, CLIENT2 sells 100@100 (partial fill),
    /// then CLIENT1 cancels the remainder. Expect ExecType=Cancelled, CumQty=100.
    @Test
    void cancelPartiallyFilledOrder() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 200@100
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("CRM")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        artioOrderEntryClient.send(buy);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 sells 100@100 -> partial fill on the buy
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("CRM")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        // Await the trade report on CLIENT1's buy (partial fill)
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now cancel the remaining 100
        Encoder cancel = ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(cancelId)
                .symbol("CRM")
                .side('1')
                .build();

        artioOrderEntryClient.send(cancel);
        FixView report = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasClOrdId(cancelId)
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-006: After a full fill, attempting to cancel produces an OrderCancelReject.
    @Test
    void cancelFullyFilledOrderRejected() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 100@100
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("CRM")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(buy);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 sells 100@100 -> full fill
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("CRM")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        // Await trade on CLIENT1
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now try to cancel the fully filled order
        Encoder cancel = ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(cancelId)
                .symbol("CRM")
                .side('1')
                .build();

        artioOrderEntryClient.send(cancel);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

        // OrderCancelReject (35=9) received
        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// ST-007: Cancel a non-existent order produces an OrderCancelReject.
    @Test
    void cancelUnknownOrderProducesReject() {
        String unknownOrigId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        Encoder cancel = ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(unknownOrigId)
                .clOrdId(cancelId)
                .symbol("CRM")
                .side('1')
                .build();

        artioOrderEntryClient.send(cancel);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }
}
