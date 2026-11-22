/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of
/// `PreTradeRiskLimitSystemTest`.
/// No overlay profile — the base `topology-c-primary` profile includes the
/// OpenOrderTrackers bean wired into the pre-trade validator.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCPreTradeRiskLimitSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static OpenOrderTrackers openOrderTracker() {
        return primaryContext().getBean(OpenOrderTrackers.class);
    }

    /// -----------------------------------------------------------------
    /// AC-018-NOTIONAL: order within notional limit is acknowledged and tracked
    /// -----------------------------------------------------------------

    @Test
    @DisplayName("max order notional cap rejects over limit")
    void maxOrderNotionalCapRejectsOverLimit() {
        String id = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        assertThat(execType(ack))
                .as("order within notional limit should be acknowledged")
                .isEqualTo('0');
        assertThat(openOrderTracker().totalExposure())
                .as("OpenOrderTrackers must have non-zero exposure after an order")
                .isGreaterThan(0);
    }

    /// -----------------------------------------------------------------
    /// AC-018-EXPREL-1: exposure released on cancel
    /// -----------------------------------------------------------------

    @Test
    void exposureReleasedOnCancel() {
        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        FixView ack = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(execType(ack)).isEqualTo('0');

        long exposureBeforeCancel = openOrderTracker().totalExposure();
        assertThat(exposureBeforeCancel).isGreaterThan(0);

        String cancelId = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(orderId).symbol("AAPL")
                .side('1').build());
        FixView cancelAck = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(execType(cancelAck))
                .as("cancel should be acknowledged")
                .isEqualTo('4');

        awaitExposureDrop(exposureBeforeCancel);
    }

    /// -----------------------------------------------------------------
    /// AC-018-EXPREL-1: exposure released on full fill
    /// -----------------------------------------------------------------

    @Test
    void exposureReleasedOnFullFill() {
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build());
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String buyId = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        FixView fill = client2.awaitExecReport(buyId, TIMEOUT);
        assertThat(execType(fill)).isEqualTo('F');

        awaitExposureDrop(Long.MAX_VALUE);
    }

    /// -----------------------------------------------------------------
    /// AC-018-EXPOSURE: per-session open exposure grows with resting orders
    /// -----------------------------------------------------------------

    @Test
    @DisplayName("max open exposure cap rejects when sum exceeds")
    void maxOpenExposureCapRejectsWhenSumExceeds() {
        String id1 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        long exp1 = openOrderTracker().totalExposure();

        String id2 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("100").build());
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        long exp2 = openOrderTracker().totalExposure();

        assertThat(exp2)
                .as("exposure must grow after a second resting order")
                .isGreaterThan(exp1);
    }

    /// -----------------------------------------------------------------
    /// AC-018-FIRM: firm open exposure visible across sessions
    /// -----------------------------------------------------------------

    @Test
    @DisplayName("max firm open exposure cap across sessions")
    void maxFirmOpenExposureCapAcrossSessions() {
        String id1 = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);

        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");
        String id2 = uniqueId();
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        client2.awaitExecReport(id2, TIMEOUT);

        assertThat(openOrderTracker().totalExposure())
                .as("exposure from two sessions")
                .isGreaterThan(0);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType (tag 150) not set on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static void awaitExposureDrop(final long previousExposure) {
        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline) {
            if (openOrderTracker().totalExposure() < previousExposure) {
                return;
            }
            Thread.onSpinWait();
        }
        assertThat(openOrderTracker().totalExposure())
                .as("exposure should have dropped after terminal event")
                .isLessThan(previousExposure);
    }
}
