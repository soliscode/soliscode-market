package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MsgType;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for Feature 016: auction-aware order queuing.
///
/// Verifies that the matching gate correctly holds orders during non-matching
/// phases and releases them for uncrossing. Covers AC-IMD-18 by asserting
/// that a market-data update is delivered after auction fills, and verifies
/// that non-LIMIT orders are rejected during collecting phases.
class MarketPhasesAuctionsSystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    @Autowired
    private TradingScheduler scheduler;

    // T-0048: per-test `@AfterEach` removed —
    // `TestResetService.resetAll()` (run in the base @BeforeEach) now
    // bounces every instrument back to CONTINUOUS / NONE. The
    // `scheduler` field is still injected for tests that DRIVE
    // transitions.

    // -----------------------------------------------------------------
    // AC-MP-08: auction COLLECTING holds orders without matching
    // -----------------------------------------------------------------

    /// Orders submitted during the COLLECTING sub-phase must not fill
    /// immediately. Both sides receive New (ExecType='0') acknowledgements;
    /// no fill reports are emitted until UNCROSSING fires.
    @Test
    void auctionCollection_holdsOrders_noImmediateFill() {
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        // Buy and sell from the same client — both should rest without crossing.
        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        Message buyAck = orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(getCharField(buyAck, 150))
                .as("buy should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build());
        Message sellAck = orderEntryClient.awaitExecReport(sellId, TIMEOUT);
        assertThat(getCharField(sellAck, 150))
                .as("sell should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        // Trigger uncrossing — both sides should now fill.
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        // awaitReports collects the next N exec reports for a clOrdId.
        // After uncrossing the buy and sell each get exactly one FILL.
        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(getCharField(buyFill, 150))
                .as("buyer should fill after uncrossing")
                .isEqualTo('F');

        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(getCharField(sellFill, 150))
                .as("seller should fill after uncrossing")
                .isEqualTo('F');
    }

    // -----------------------------------------------------------------
    // AC-IMD-18: post-auction market-data update delivered after fills
    // -----------------------------------------------------------------

    /// After auction uncrossing, the market-data layer must emit a book
    /// update reflecting the post-auction state.
    ///
    /// AC-IMD-18: `emitBookChangedIfNeeded` is called after `applyAuctionFills`.
    /// With a full cross (100 buy vs 100 sell at 100), the book clears; the
    /// incremental subscriber receives a 35=X delta showing the empty book.
    @Test
    void auctionUncrossing_emitsMarketDataUpdate_afterFills_AC_IMD_18() throws Exception {
        // Subscribe for incremental market data — baseline 35=W, then 35=X on changes.
        marketDataClient.subscribeIncremental("AAPL");
        Message baseline = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(baseline.getHeader().getString(MsgType.FIELD))
                .as("initial subscription delivers 35=W baseline")
                .isEqualTo("W");

        // Transition to OPENING_AUCTION COLLECTING.
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        // Place matching orders — they rest without sweeping.
        String buyId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Drain market-data messages from the order-resting phase so the
        // post-uncross delta stands alone.
        marketDataClient.drainAndClear(Duration.ofMillis(300));

        // Trigger uncrossing.
        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        // Both sides fill.
        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(getCharField(buyFill, 150))
                .as("buyer fills at uncrossing")
                .isEqualTo('F');
        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(getCharField(sellFill, 150))
                .as("seller fills at uncrossing")
                .isEqualTo('F');

        // AC-IMD-18: after fills, emitBookChangedIfNeeded fires and emits a 35=X
        // delta showing the book went empty (both bid@100 and ask@100 deleted).
        Message mdUpdate = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(mdUpdate).as("35=X market-data delta emitted after auction fills").isNotNull();
        assertThat(mdUpdate.getHeader().getString(MsgType.FIELD))
                .as("post-auction market-data message is 35=X")
                .isEqualTo("X");
    }

    // -----------------------------------------------------------------
    // Non-LIMIT orders rejected during non-matching phases
    // -----------------------------------------------------------------

    /// Market orders submitted during PRE_OPEN must be rejected at the
    /// session layer (PreTradeValidator step 9).
    @Test
    void nonMatchingPhase_rejectsMarketOrder() {
        scheduler.triggerPreOpen(AAPL);
        pause(100);

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('1') // '1'=MARKET
                .quantity("50").build());
        Message response = orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(getCharField(response, 150))
                .as("market order rejected during PRE_OPEN")
                .isEqualTo('8');
    }

    /// IOC orders submitted during auction COLLECTING must be rejected.
    ///
    /// **T-0061**: bumped the post-transition wait from 100 ms → 500 ms
    /// and the ER timeout to 10 s. Under fork CPU contention the
    /// `STATE_TRANSITION` command's enqueue + matching-thread processing
    /// occasionally exceeded the 100 ms budget, leaving the venue in
    /// `CONTINUOUS` when the IOC arrived; the IOC then took the
    /// no-liquidity path (`ExecType=Cancelled` rather than the
    /// `ExecType=Rejected` the test asserts) and downstream rejection
    /// emission could stretch past the 5 s ER timeout.
    @Test
    void auctionCollection_rejectsIocOrder() {
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(500);

        String orderId = uniqueId();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2').timeInForce('3') // LIMIT IOC
                .quantity("50").price("100").build());
        Message response = orderEntryClient.awaitExecReport(orderId, Duration.ofSeconds(10));
        assertThat(getCharField(response, 150))
                .as("IOC order rejected during auction COLLECTING")
                .isEqualTo('8');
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

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
