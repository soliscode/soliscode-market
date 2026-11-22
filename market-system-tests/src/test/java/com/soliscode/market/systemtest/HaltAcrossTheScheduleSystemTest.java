/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.TradingStateRestore;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0250 (Feature 016 Rule PH-9) — the schedule does not move an instrument an operator halted,
/// a halted instrument's day is closed out at its end all the same, and a resume puts it into the
/// state the schedule gives for the moment.
///
/// The venue's zone is UTC, its schedule the default one (open 09:30, pre-close 15:55, closing
/// uncross 16:00, post-close end 16:30), and its test clock starts on Monday 2026-01-05 at 12:00.
class HaltAcrossTheScheduleSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final int AAPL = 1;
    private static final int MSFT = 2;

    @Autowired
    private ConfigurableApplicationContext venue;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private SessionTradingStateCache tradingStates;

    @Autowired
    private EndOfDayRun endOfDay;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @Autowired
    private MatchingInstruments matching;

    @AfterEach
    void putTheClockAndTheMarketBack() {
        VenueTestClock.reset(venue);
        for (final int instrument : new int[] {AAPL, MSFT}) {
            TradingStateRestore.toContinuous(scheduler, matching, instrument);
        }
    }

    @Test
    @DisplayName("a halted instrument stays halted across the close and the next open and its day is closed out")
    void aHaltedInstrumentStaysHaltedAcrossTheCloseAndTheNextOpenAndItsDayIsClosedOut() {
        String day = id();
        artioOrderEntryClient.send(limit(day, "AAPL", '1', "10", "60").build(), day);
        String gtdToday = id();
        artioOrderEntryClient.send(limit(gtdToday, "AAPL", '1', "10", "61").timeInForce('6')
                .expireDate("20260105").build(), gtdToday);
        String gtc = id();
        artioOrderEntryClient.send(limit(gtc, "AAPL", '1', "10", "62").timeInForce('1').build(), gtc);
        for (final String id : new String[] {day, gtdToday, gtc}) {
            assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        }
        assertThat(admin(AdminCommandType.HALT_INSTRUMENT, AAPL).status())
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        // Across the pre-close, the closing uncross and the post-close end.
        VenueTestClock.setTime(Instant.parse("2026-01-05T15:54:59.500Z"), venue);
        awaitMatchingState(MSFT, TradingState.CLOSING_AUCTION);
        VenueTestClock.setTime(Instant.parse("2026-01-05T16:29:59.500Z"), venue);

        // The day of the halted instrument is closed out as at a close...
        assertThat(artioOrderEntryClient.awaitExecReportWithType(day, '4', TIMEOUT).getChar(FixTags.ORD_STATUS))
                .as("its Day order is cancelled").isEqualTo('4');
        assertThat(artioOrderEntryClient.awaitExecReportWithType(gtdToday, 'C', TIMEOUT).getChar(FixTags.ORD_STATUS))
                .as("its order good till today expires").isEqualTo('C');
        EndOfDayRun.Result result = awaitEndOfDay();
        assertThat(result.outcome()).as("the venue's end of day is not held up by it")
                .isEqualTo(EndOfDayRun.Outcome.COMPLETED);
        assertThat(result.businessDate()).isEqualTo(MONDAY);
        awaitMatchingState(MSFT, TradingState.PRE_OPEN);
        // ...and it stays halted.
        assertThat(matching.tradingState(AAPL)).isEqualTo(TradingState.HALTED);
        assertThat(tradingStates.getState(AAPL)).isEqualTo(TradingState.HALTED);

        // Tuesday's open: the other instrument trades, the halted one does not.
        VenueTestClock.setTime(Instant.parse("2026-01-06T09:29:59.500Z"), venue);
        awaitMatchingState(MSFT, TradingState.CONTINUOUS);
        assertThat(matching.tradingState(AAPL)).as("the open does not lift the halt").isEqualTo(TradingState.HALTED);
        assertThat(tradingStates.getState(AAPL)).isEqualTo(TradingState.HALTED);
        String refused = id();
        artioOrderEntryClient.send(limit(refused, "AAPL", '1', "5", "100").build(), refused);
        assertThat(artioOrderEntryClient.awaitExecReport(refused, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("an order for the halted instrument is rejected").isEqualTo('8');
        assertThat(artioOrderEntryClient.capturedMessages())
                .as("the GTC order is still open: no cancel or expiry was reported for it")
                .noneMatch(m -> m.isSetField(FixTags.CL_ORD_ID) && m.isSetField(FixTags.EXEC_TYPE)
                        && gtc.equals(m.getString(FixTags.CL_ORD_ID)) && m.getChar(FixTags.EXEC_TYPE) != '0');
    }

    @Test
    @DisplayName("a resume inside trading hours trades again")
    void aResumeInsideTradingHoursTradesAgain() {
        assertThat(admin(AdminCommandType.HALT_INSTRUMENT, AAPL).status())
                .isEqualTo(AdminResponseStatus.OK.wireValue());

        AdminResponse resumed = admin(AdminCommandType.RESUME_INSTRUMENT, AAPL);

        assertThat(resumed.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(matching.tradingState(AAPL)).isEqualTo(TradingState.CONTINUOUS);
        assertTrades("AAPL");
    }

    @Test
    @DisplayName("a resume outside trading hours closes the instrument and the next open opens it")
    void aResumeOutsideTradingHoursClosesTheInstrumentAndTheNextOpenOpensIt() {
        assertThat(admin(AdminCommandType.HALT_INSTRUMENT, AAPL).status())
                .isEqualTo(AdminResponseStatus.OK.wireValue());
        VenueTestClock.setTime(Instant.parse("2026-01-05T16:29:59.500Z"), venue);
        awaitEndOfDay();
        VenueTestClock.setTime(Instant.parse("2026-01-05T18:00:00Z"), venue);

        AdminResponse resumed = admin(AdminCommandType.RESUME_INSTRUMENT, AAPL);

        assertThat(resumed.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(matching.tradingState(AAPL)).as("after the close, a resume does not trade")
                .isEqualTo(TradingState.CLOSED);
        assertThat(tradingStates.getState(AAPL)).isEqualTo(TradingState.CLOSED);
        String refused = id();
        artioOrderEntryClient.send(limit(refused, "AAPL", '1', "5", "100").build(), refused);
        assertThat(artioOrderEntryClient.awaitExecReport(refused, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('8');

        // Tuesday's open opens it.
        VenueTestClock.setTime(Instant.parse("2026-01-06T09:29:59.500Z"), venue);
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);
        awaitState(AAPL, TradingState.CONTINUOUS);
        assertTrades("AAPL");
    }

    @Test
    @DisplayName("an unsuspend in the closing window goes into the closing auction call")
    void anUnsuspendInTheClosingWindowGoesIntoTheClosingAuctionCall() {
        assertThat(admin(AdminCommandType.SUSPEND_INSTRUMENT, AAPL).status())
                .isEqualTo(AdminResponseStatus.OK.wireValue());
        VenueTestClock.setTime(Instant.parse("2026-01-05T15:54:59.500Z"), venue);
        awaitMatchingState(MSFT, TradingState.CLOSING_AUCTION);
        assertThat(matching.tradingState(AAPL)).as("the pre-close does not move it")
                .isEqualTo(TradingState.SUSPENDED);

        AdminResponse unsuspended = admin(AdminCommandType.UNSUSPEND_INSTRUMENT, AAPL);

        assertThat(unsuspended.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(matching.tradingState(AAPL)).isEqualTo(TradingState.CLOSING_AUCTION);
        // A limit order rests for the closing auction; it does not trade at once.
        String resting = id();
        artioOrderEntryClient.send(limit(resting, "AAPL", '1', "5", "100").build(), resting);
        assertThat(artioOrderEntryClient.awaitExecReport(resting, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');
    }

    private void assertTrades(final String symbol) {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String bought = id();
        artioOrderEntryClient.send(limit(bought, symbol, '1', "5", "100").build(), bought);
        assertThat(artioOrderEntryClient.awaitExecReport(bought, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String sold = id();
        seller.send(limit(sold, symbol, '2', "5", "100").build(), sold);
        artioOrderEntryClient.awaitExecReportWithType(bought, 'F', TIMEOUT);
    }

    private AdminResponse admin(final AdminCommandType type, final int instrument) {
        return adminCommandRouter.route(new SimpleAdminCommand().withCommandType(type.wireValue())
                .withInstrumentId(instrument).withCorrelationId(System.nanoTime()), "test-operator");
    }

    private EndOfDayRun.Result awaitEndOfDay() {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (endOfDay.lastResult() == null) {
            assertThat(System.nanoTime()).as("the end-of-day run finishes").isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
        return endOfDay.lastResult();
    }

    /// Waits for the matching layer's own state store, not the session layer's copy of it.
    private void awaitMatchingState(final int instrument, final TradingState state) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (matching.tradingState(instrument) != state) {
            assertThat(System.nanoTime()).as("the matching layer holds %s for instrument %d (now %s)", state,
                    instrument, matching.tradingState(instrument)).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private void awaitState(final int instrument, final TradingState state) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (tradingStates.getState(instrument) != state) {
            assertThat(System.nanoTime()).as("instrument %d reaches %s (now %s)", instrument, state,
                    tradingStates.getState(instrument)).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static ArtioNewOrderSingleBuilder limit(final String clOrdId, final String symbol, final char side,
            final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol(symbol).side(side).orderType('2').quantity(qty).price(price);
    }
}
