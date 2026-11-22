/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Cancel/replace scenarios on Topology B (Chronicle Queue transport, persistence enabled).
///
/// Mirrors `OrderCancelReplaceSystemTest` to verify that OrderCancelReplaceRequest
/// round-trips correctly through SBE serialization and Chronicle Queue.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyBCancelReplaceSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// Submit buy 100@99, cancel/replace price to 98. Expect ExecType=Replaced ('5').
    @Test
    void cancelReplaceRestingOrder() {
        String origId = uid();
        String replaceId = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("99").build());
        artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);

        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100")).price(new BigDecimal("98")).build());

        FixView report = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(report)
                .hasExecType('5').hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);
    }

    /// Replace on a fully-filled order produces OrderCancelReject (35=9).
    @Test
    void replaceOnFilledOrderRejected() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");

        String buyId = uid();
        String sellId = uid();
        String replaceId = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100")).price(new BigDecimal("99")).build());

        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// Submit buy 200@100, partial fill 50, then cancel/replace price to 99.
    /// CumQty and LeavesQty survive the replace.
    @Test
    void cancelReplacePartiallyFilledOrder() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOTBCLIENT2");

        String origId = uid();
        String sellId = uid();
        String replaceId = uid();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL").side('1')
                .orderType('2').quantity("200").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("50").price("100").build());

        assertThat(artioOrderEntryClient.awaitExecReportWithType(origId, 'F', TIMEOUT)).isFill()
                .hasCumQty(new BigDecimal("50")).hasLeavesQty(new BigDecimal("150"));

        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("200")).price(new BigDecimal("99")).build());

        FixView replaced = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaced).hasExecType('5')
                .hasCumQty(new BigDecimal("50")).hasLeavesQty(new BigDecimal("150"));
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
