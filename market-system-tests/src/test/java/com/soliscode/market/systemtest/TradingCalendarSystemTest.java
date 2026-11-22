/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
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

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.TradingStateRestore;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0240 / ADR-040 — the venue follows its trading calendar. The tests move the venue clock
/// ([VenueTestClock]) and send no transition for the moments under test: what happens at them
/// is the scheduler's doing.
///
/// The venue's zone is UTC, its schedule the default one (09:30 open, 15:55 pre-close, 16:00
/// close, 16:30 post-close end), and its test clock starts on Monday 2026-01-05. The test
/// profile's calendar (`application-topology-a.yml`) trades Monday to Friday and has, in the
/// following week: Tuesday the 13th closed, Wednesday the 14th closing at 13:00, and Thursday
/// the 15th opening at 11:00.
class TradingCalendarSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// Long enough for a boundary half a second away to have fired, had it been armed.
    private static final Duration PAST_THE_BOUNDARY = Duration.ofMillis(1_500);
    private static final int AAPL = 1;
    private static final int MSFT = 2;

    @Autowired
    private ConfigurableApplicationContext venue;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private SessionTradingStateCache tradingStates;

    @Autowired
    private GtdExpiryMonitor monitor;

    @Autowired
    private TradingCalendar calendar;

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
    @DisplayName("the venues calendar is the configured one")
    void theVenuesCalendarIsTheConfiguredOne() {
        assertThat(calendar.isTradingDay(LocalDate.of(2026, 1, 12))).as("a Monday").isTrue();
        assertThat(calendar.isTradingDay(LocalDate.of(2026, 1, 10))).as("a Saturday").isFalse();
        assertThat(calendar.isTradingDay(LocalDate.of(2026, 1, 13))).as("the closed Tuesday").isFalse();
        assertThat(calendar.specialSessionDates())
                .containsExactlyInAnyOrder(LocalDate.of(2026, 1, 14), LocalDate.of(2026, 1, 15));
    }

    @Test
    @DisplayName("the market does not open on a weekend and opens on monday")
    void theMarketDoesNotOpenOnAWeekendAndOpensOnMonday() {
        close(AAPL);

        // Saturday, half a second before the usual open.
        VenueTestClock.setTime(Instant.parse("2026-01-10T09:29:59.500Z"), venue);
        letTheBoundaryPass();
        assertThat(tradingStates.getState(AAPL)).as("no open on a Saturday").isEqualTo(TradingState.CLOSED);

        // Sunday.
        VenueTestClock.setTime(Instant.parse("2026-01-11T09:29:59.500Z"), venue);
        letTheBoundaryPass();
        assertThat(tradingStates.getState(AAPL)).as("no open on a Sunday").isEqualTo(TradingState.CLOSED);

        // Monday.
        VenueTestClock.setTime(Instant.parse("2026-01-12T09:29:59.500Z"), venue);
        awaitState(AAPL, TradingState.CONTINUOUS);
        // T-0244: in the matching layer too. No end of day ran here, so the instrument was still
        // CLOSED at the open, and the scheduler's open took it through PRE_OPEN.
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("the market does not open on a configured closed date")
    void theMarketDoesNotOpenOnAConfiguredClosedDate() {
        close(AAPL);

        // Tuesday the 13th is closed.
        VenueTestClock.setTime(Instant.parse("2026-01-13T09:29:59.500Z"), venue);
        letTheBoundaryPass();
        assertThat(tradingStates.getState(AAPL)).as("no open on the closed date").isEqualTo(TradingState.CLOSED);

        // Nor does its closing auction start.
        VenueTestClock.setTime(Instant.parse("2026-01-13T15:54:59.500Z"), venue);
        letTheBoundaryPass();
        assertThat(tradingStates.getState(AAPL)).as("no closing auction on the closed date")
                .isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("on a day with a late open the market is closed at the usual open and trades after the moved one")
    void onADayWithALateOpenTheMarketIsClosedAtTheUsualOpenAndTradesAfterTheMovedOne() {
        close(AAPL);

        // Thursday the 15th opens at 11:00. Half a second before the usual 09:30 open:
        VenueTestClock.setTime(Instant.parse("2026-01-15T09:29:59.500Z"), venue);
        letTheBoundaryPass();
        assertThat(tradingStates.getState(AAPL)).as("still closed after the usual open")
                .isEqualTo(TradingState.CLOSED);

        // Half a second before the moved open:
        VenueTestClock.setTime(Instant.parse("2026-01-15T10:59:59.500Z"), venue);
        awaitState(AAPL, TradingState.CONTINUOUS);
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);

        String id = id();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create().clOrdId(id).symbol("AAPL").side('1')
                .orderType('2').quantity("10").price("70").build(), id);
        assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("the market takes an order after the moved open").isEqualTo('0');
        String cancelId = id();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(id).symbol("AAPL").side('1').build(), cancelId);
        assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('4');
    }

    @Test
    @DisplayName("on a day with an early close the closing auction and the close are early and an order good till that "
            + "day expires at it")
    void onADayWithAnEarlyCloseTheClosingAuctionAndTheCloseAreEarlyAndAnOrderGoodTillThatDayExpiresAtIt() {
        String thatDay = id();
        artioOrderEntryClient.send(gtd(thatDay, "80", "20260114"), thatDay);
        assertThat(artioOrderEntryClient.awaitExecReport(thatDay, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');
        String nextDay = id();
        artioOrderEntryClient.send(gtd(nextDay, "79", "20260115"), nextDay);
        assertThat(artioOrderEntryClient.awaitExecReport(nextDay, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');
        awaitRegistered(2);

        // Wednesday the 14th closes at 13:00: its pre-close is at 12:55, three hours early.
        VenueTestClock.setTime(Instant.parse("2026-01-14T12:54:59.500Z"), venue);
        awaitState(AAPL, TradingState.CLOSING_AUCTION);

        // The closing uncross, at 13:00, ends the auction.
        VenueTestClock.setTime(Instant.parse("2026-01-14T12:59:59.500Z"), venue);
        awaitState(AAPL, TradingState.CLOSED);

        // The post-close ends at 13:30: the order good till that day expires.
        VenueTestClock.setTime(Instant.parse("2026-01-14T13:29:59.500Z"), venue);
        FixView expired = artioOrderEntryClient.awaitExecReportWithType(thatDay, 'C', TIMEOUT);
        assertThat(expired.getChar(FixTags.ORD_STATUS)).isEqualTo('C');
        assertThat(new BigDecimal(expired.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        awaitRegistered(1);

        // The order good till Thursday stays, and expires at Thursday's (usual) close, after
        // Thursday's (late) open.
        VenueTestClock.setTime(Instant.parse("2026-01-15T10:59:59.500Z"), venue);
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);
        VenueTestClock.setTime(Instant.parse("2026-01-15T16:29:59.500Z"), venue);
        artioOrderEntryClient.awaitExecReportWithType(nextDay, 'C', TIMEOUT);
        awaitRegistered(0);
    }

    @Test
    @DisplayName("an order good till a day that does not trade expires at the close of the last trading day before it")
    void anOrderGoodTillADayThatDoesNotTradeExpiresAtTheCloseOfTheLastTradingDayBeforeIt() {
        String saturday = id();
        artioOrderEntryClient.send(gtd(saturday, "80", "20260110"), saturday);
        assertThat(artioOrderEntryClient.awaitExecReport(saturday, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');
        String monday = id();
        artioOrderEntryClient.send(gtd(monday, "79", "20260112"), monday);
        assertThat(artioOrderEntryClient.awaitExecReport(monday, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');
        awaitRegistered(2);

        // Friday's close: the market next opens on Monday, after Saturday's order has expired.
        VenueTestClock.setTime(Instant.parse("2026-01-09T16:29:59.500Z"), venue);

        assertThat(artioOrderEntryClient.awaitExecReportWithType(saturday, 'C', TIMEOUT)
                .getChar(FixTags.ORD_STATUS)).isEqualTo('C');
        awaitRegistered(1);

        // Monday's order is still open over the weekend, and expires at Monday's close.
        VenueTestClock.setTime(Instant.parse("2026-01-12T09:29:59.500Z"), venue);
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);
        VenueTestClock.setTime(Instant.parse("2026-01-12T16:29:59.500Z"), venue);
        artioOrderEntryClient.awaitExecReportWithType(monday, 'C', TIMEOUT);
        awaitRegistered(0);
    }

    /// Waits long enough for a boundary half a second away to have fired, had it been armed.
    /// (A loop: `parkNanos` may return early.)
    private static void letTheBoundaryPass() {
        long until = System.nanoTime() + PAST_THE_BOUNDARY.toNanos();
        while (System.nanoTime() < until) {
            LockSupport.parkNanos(20_000_000L);
        }
    }

    /// Puts an instrument into `CLOSED`, as it is outside its trading hours.
    private void close(final int instrument) {
        scheduler.transition(instrument, TradingState.CLOSED, AuctionSubPhase.NONE);
        awaitState(instrument, TradingState.CLOSED);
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

    private void awaitRegistered(final int count) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (monitor.pendingCount() != count) {
            assertThat(System.nanoTime()).as("orders registered for expiry: %d", monitor.pendingCount())
                    .isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /// A good-till-date buy of 10 AAPL.
    private static uk.co.real_logic.artio.builder.Encoder gtd(final String clOrdId, final String price,
            final String expireDate) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2').timeInForce('6')
                .quantity("10").price(price).expireDate(expireDate).build();
    }
}
