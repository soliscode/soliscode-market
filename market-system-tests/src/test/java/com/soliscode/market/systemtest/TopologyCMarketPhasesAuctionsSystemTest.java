package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0015 phase 2 third batch tier 2: Topology-C port of
/// `MarketPhasesAuctionsSystemTest`. Drives the auction lifecycle through
/// `TradingScheduler` programmatic transitions and asserts FIX-wire behavior
/// across the Aeron primary↔relay split. Uses `subscribeIncremental` /
/// `awaitIncremental` (the topology-c-relay profile has incremental MD on).
@Tag("system")
class TopologyCMarketPhasesAuctionsSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// AON owned by this test class (T-0015 instrument allocation, id 27 in
    /// `application-topology-c-primary.yml`).
    private static final String SYMBOL = "AON";
    private static final int INSTRUMENT_ID = 27;

    private static TradingScheduler scheduler() {
        return primaryContext().getBean(TradingScheduler.class);
    }

    @AfterEach
    void restoreState() {
        // Reset trading state to CONTINUOUS so the next test starts clean.
        // TestResetService.resetAll() does NOT touch SessionTradingStateCache,
        // so explicit transition is required here.
        scheduler().transition(INSTRUMENT_ID, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        pause(200);
    }

    /// AC-MP-08: orders submitted during the COLLECTING sub-phase must not
    /// fill immediately. Both sides receive ExecType='0'; fills only emit
    /// after `triggerOpeningAuctionUncrossing`.
    @Test
    void auctionCollection_holdsOrders_noImmediateFill() {
        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        Message buyAck = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(buyAck, 150))
                .as("buy should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        Message sellAck = orderEntryClient.awaitExecReport(sellId, TIMEOUT);
        assertThat(getCharField(sellAck, 150))
                .as("sell should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(getCharField(buyFill, 150))
                .as("buyer should fill after uncrossing")
                .isEqualTo('F');

        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(getCharField(sellFill, 150))
                .as("seller should fill after uncrossing")
                .isEqualTo('F');
    }

    /// AC-IMD-18: after auction uncrossing, the market-data layer must emit
    /// a 35=X delta reflecting the post-auction state (book went empty).
    @Test
    void auctionUncrossing_emitsMarketDataUpdate_afterFills_AC_IMD_18() throws Exception {
        marketDataClient.subscribeIncremental(SYMBOL);
        Message baseline = marketDataClient.awaitSnapshot(SYMBOL, TIMEOUT);
        assertThat(baseline.getHeader().getString(MsgType.FIELD))
                .as("initial subscription delivers 35=W baseline")
                .isEqualTo("W");

        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(SYMBOL).side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(SYMBOL).side('2').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Drain MD events from the resting phase so the post-uncross delta
        // stands alone.
        marketDataClient.drainAndClear(Duration.ofMillis(300));

        scheduler().triggerOpeningAuctionUncrossing(INSTRUMENT_ID);
        pause(200);

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(getCharField(buyFill, 150))
                .as("buyer fills at uncrossing")
                .isEqualTo('F');
        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(getCharField(sellFill, 150))
                .as("seller fills at uncrossing")
                .isEqualTo('F');

        Message mdUpdate = marketDataClient.awaitIncremental(SYMBOL, TIMEOUT);
        assertThat(mdUpdate).as("35=X market-data delta emitted after auction fills").isNotNull();
        assertThat(mdUpdate.getHeader().getString(MsgType.FIELD))
                .as("post-auction market-data message is 35=X")
                .isEqualTo("X");
    }

    /// Market orders submitted during PRE_OPEN must be rejected at the
    /// session layer (PreTradeValidator step 9).
    @Test
    void nonMatchingPhase_rejectsMarketOrder() {
        scheduler().triggerPreOpen(INSTRUMENT_ID);
        pause(100);

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('1') // '1'=MARKET
                .quantity("50").build());
        Message response = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(response, 150))
                .as("market order rejected during PRE_OPEN")
                .isEqualTo('8');
    }

    /// IOC orders submitted during auction COLLECTING must be rejected.
    @Test
    void auctionCollection_rejectsIocOrder() {
        scheduler().triggerOpeningAuctionCollecting(INSTRUMENT_ID);
        pause(100);

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol(SYMBOL).side('1').orderType('2').timeInForce('3')
                .quantity("50").price("100").build());
        Message response = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(response, 150))
                .as("IOC order rejected during auction COLLECTING")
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
