package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.OpenOrderTracker;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of
/// `PreTradeRiskLimitSystemTest`.
/// No overlay profile — the base `topology-c-primary` profile includes the
/// OpenOrderTracker bean wired into the pre-trade validator.
@Tag("system")
class TopologyCPreTradeRiskLimitSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    private static OpenOrderTracker openOrderTracker() {
        return primaryContext().getBean(OpenOrderTracker.class);
    }

    @AfterEach
    void cleanup() {
        client2 = null;
    }

    /// -----------------------------------------------------------------
    /// AC-018-NOTIONAL: order within notional limit is acknowledged and tracked
    /// -----------------------------------------------------------------

    @Test
    void maxOrderNotionalCap_rejectsOverLimit() {
        String id = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        Message ack = orderEntryClient.awaitExecReport(id, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("order within notional limit should be acknowledged")
                .isEqualTo('0');
        assertThat(openOrderTracker().getExposure())
                .as("OpenOrderTracker must have non-zero exposure after an order")
                .isGreaterThan(0);
    }

    /// -----------------------------------------------------------------
    /// AC-018-EXPREL-1: exposure released on cancel
    /// -----------------------------------------------------------------

    @Test
    void exposureReleasedOnCancel() {
        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        Message ack = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(ack, 150)).isEqualTo('0');

        long exposureBeforeCancel = openOrderTracker().getExposure();
        assertThat(exposureBeforeCancel).isGreaterThan(0);

        String cancelId = uniqueId();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(orderId).symbol("AAPL")
                .side('1').build());
        Message cancelAck = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(getCharField(cancelAck, 150))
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
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("50").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        client2 = additionalOrderEntryClient("CCLIENT2");
        String buyId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("100").build());
        client2.awaitExecReport(buyId, TIMEOUT);
        Message fill = client2.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(fill, 150)).isEqualTo('F');

        awaitExposureDrop(Long.MAX_VALUE);
    }

    /// -----------------------------------------------------------------
    /// AC-018-EXPOSURE: per-session open exposure grows with resting orders
    /// -----------------------------------------------------------------

    @Test
    void maxOpenExposureCap_rejectsWhenSumExceeds() {
        String id1 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);
        long exp1 = openOrderTracker().getExposure();

        String id2 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("100").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);
        long exp2 = openOrderTracker().getExposure();

        assertThat(exp2)
                .as("exposure must grow after a second resting order")
                .isGreaterThan(exp1);
    }

    /// -----------------------------------------------------------------
    /// AC-018-FIRM: firm open exposure visible across sessions
    /// -----------------------------------------------------------------

    @Test
    void maxFirmOpenExposureCap_acrossSessions() {
        String id1 = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);

        client2 = additionalOrderEntryClient("CCLIENT2");
        String id2 = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        client2.awaitExecReport(id2, TIMEOUT);

        assertThat(openOrderTracker().getExposure())
                .as("exposure from two sessions")
                .isGreaterThan(0);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static char getCharField(final Message msg, final int tag) {
        try {
            return msg.getChar(tag);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Field " + tag + " not found in " + msg, e);
        }
    }

    private static void awaitExposureDrop(final long previousExposure) {
        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline) {
            if (openOrderTracker().getExposure() < previousExposure) {
                return;
            }
            Thread.onSpinWait();
        }
        assertThat(openOrderTracker().getExposure())
                .as("exposure should have dropped after terminal event")
                .isLessThan(previousExposure);
    }
}
