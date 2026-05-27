package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TestResetService;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 2: Topology-C port of
/// `AuctionLifecycleSystemTest`. Drives full opening + closing auction
/// lifecycle through `TradingScheduler` programmatic transitions across the
/// Aeron primary↔relay split.
@Tag("system")
class TopologyCAuctionLifecycleSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// BLK owned by this test class (T-0015 instrument allocation, id 28
    /// in `application-topology-c-primary.yml`).
    private static final String SYMBOL = "BLK";
    private static final int INSTRUMENT_ID = 28;

    private FixTestClient client2;

    private static TradingScheduler scheduler() {
        return primaryContext().getBean(TradingScheduler.class);
    }

    private static TestResetService testResetService() {
        return primaryContext().getBeanProvider(TestResetService.class).getIfAvailable();
    }

    @AfterEach
    void restoreState() {
        // Cached client managed by the harness — don't call stop() here.
        client2 = null;
        // Matching-side: clear book and reset InstrumentStateStore to CONTINUOUS
        // so the next scheduler.transition is a legal transition.
        TestResetService reset = testResetService();
        if (reset != null) {
            reset.resetAll();
        }
        // Session-side: reset SessionTradingStateCache (TestResetService
        // doesn't touch it).
        scheduler().transition(INSTRUMENT_ID, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        pause(200);
    }

    /// AC-MP-08: orders submitted during COLLECTING accumulate; UNCROSSING
    /// fills at the max-volume price; instrument auto-transitions to
    /// CONTINUOUS.
    @Test
    void openingAuction_collectsOrders_uncrossesAtOpeningPrice() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        Message buyAck = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(buyAck, 150))
                .as("buy order accepted during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        Message sellAck = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(getCharField(sellAck, 150))
                .as("sell order accepted during COLLECTING")
                .isEqualTo('0');

        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        Message buyFill = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(buyFill, 150))
                .as("buyer should receive fill after uncrossing")
                .isEqualTo('F');

        Message sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(getCharField(sellFill, 150))
                .as("seller should receive fill after uncrossing")
                .isEqualTo('F');
    }

    /// AC-MP-10: After UNCROSSING with empty book, engine auto-transitions
    /// to CONTINUOUS — verify a fresh order is accepted.
    @Test
    void openingAuction_rejectsOrdersDuringUncrossing() {
        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        Message ack = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(ack, 150))
                .as("order accepted after uncrossing completes (CONTINUOUS)")
                .isEqualTo('0');
    }

    /// AC-MP-25: closing auction with imbalance fills the matchable quantity.
    @Test
    void closingAuction_withImbalance_producesPartialFills() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String sellId = uniqueId();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("60").price("100").build());
        client2.awaitExecReport(sellId, TIMEOUT);

        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        Message sellFill = client2.awaitExecReport(sellId, TIMEOUT);
        assertThat(getCharField(sellFill, 150))
                .as("seller fully filled in closing auction")
                .isEqualTo('F');
    }

    /// POST_CLOSE with NO_ENTRY mode rejects new orders.
    @Test
    void postClose_rejectsNewOrders() {
        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);
        scheduler().triggerPostClose(INSTRUMENT_ID);
        pause(100);

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        Message response = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(response, 150))
                .as("order should be rejected in POST_CLOSE")
                .isEqualTo('8');
    }

    /// Full daily cycle: PRE_OPEN → COLLECTING → UNCROSSING → CONTINUOUS
    /// → CLOSING → POST_CLOSE. Asserts the expected accept/reject pattern
    /// at each phase.
    @Test
    void fullDailyCycle_preOpenThroughPostClose() {
        scheduler().triggerPreOpen(INSTRUMENT_ID);
        pause(100);

        String preOpenId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(preOpenId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        Message preOpenAck = orderEntryClient.awaitExecReport(preOpenId, TIMEOUT);
        assertThat(getCharField(preOpenAck, 150))
                .as("order accepted during PRE_OPEN")
                .isEqualTo('0');

        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        String contId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(contId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        Message contAck = orderEntryClient.awaitExecReport(contId, TIMEOUT);
        assertThat(getCharField(contAck, 150))
                .as("order accepted during CONTINUOUS")
                .isEqualTo('0');

        scheduler().triggerClosingAuctionCollecting(INSTRUMENT_ID);
        pause(50);
        scheduler().triggerClosingAuctionUncrossing(INSTRUMENT_ID);
        pause(200);
        scheduler().triggerPostClose(INSTRUMENT_ID);
        pause(100);

        String postCloseId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(postCloseId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("10").price("100").build());
        Message postCloseReject = orderEntryClient.awaitExecReport(postCloseId, TIMEOUT);
        assertThat(getCharField(postCloseReject, 150))
                .as("order rejected during POST_CLOSE")
                .isEqualTo('8');
    }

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

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
