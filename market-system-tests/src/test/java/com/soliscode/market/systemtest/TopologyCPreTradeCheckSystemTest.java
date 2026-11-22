/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of
/// `PreTradeCheckSystemTest`.
/// Covers tick-size, price-band, quantity, duplicate ClOrdID, and symbol
/// validation checks across the Aeron primary↔relay split.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCPreTradeCheckSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    void tickSizeViolationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100.5").build();
        artioOrderEntryClient.send(nos);
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void priceBeyondMaxPriceBandRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("1100000").build();
        artioOrderEntryClient.send(nos);
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void duplicateClOrdIdRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isNew().hasClOrdId(clOrdId);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("101").build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId).hasOrdRejReason(6);
    }

    @Test
    void duplicateClOrdIdAfterCancelRejected() {
        String origClOrdId = UUID.randomUUID().toString().substring(0, 8);
        String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origClOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReport(origClOrdId, TIMEOUT)).isNew();

        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(origClOrdId).clOrdId(cancelClOrdId)
                .symbol("AAPL").side('1').build());
        assertThat(artioOrderEntryClient.awaitExecReport(cancelClOrdId, TIMEOUT)).isCancelled();

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origClOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("101").build());
        assertThat(artioOrderEntryClient.awaitExecReport(origClOrdId, TIMEOUT))
                .isNew().hasClOrdId(origClOrdId);
    }

    @Test
    void orderQtyBelowMinQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("0").price("100").build());
        // T-0264: Rule Q-1 is a limit refusal, OrdRejReason=3.
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO).hasOrdRejReason(3);
    }

    @Test
    void orderQtyZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("0").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void limitOrderPriceZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("0").build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void orderQtyAboveMaxQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("11000000").price("100").build());
        // T-0264: Rule Q-2 is a limit refusal, OrdRejReason=3.
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO).hasOrdRejReason(3);
    }

    @Test
    void priceBelowMinPriceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("0").build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO).hasOrdRejReason(11);
    }

    @Test
    void unknownSymbolRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("ZZZZZZ").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void handlInstNonAutomatedRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100")
                .handlInst('3')
                .build();
        artioOrderEntryClient.send(nos);
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId);
    }

    @Test
    void unsupportedTimeInForceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('2').build());
        assertThat(artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId);
    }

    @Test
    void rejectionTextPresentInTag58() throws Exception {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100.5").build());
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasClOrdId(clOrdId);
        org.assertj.core.api.Assertions.assertThat(report.isSetField(FixTags.TEXT))
                .as("rejection ER should set FIX tag 58 (Text)").isTrue();
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
                .as("Text field should be non-empty and human-readable").isNotBlank();
    }
}
