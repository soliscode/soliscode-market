/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.TradingStateRestore;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0230 — a good-till-date order expires when the venue clock reaches its expiry, and the
/// participant is told `Expired`. The tests move the venue clock ([VenueTestClock]); none waits
/// in real time. The venue's zone is UTC and its test clock starts on 2026-01-05.
///
/// Before T-0230 a good-till-date order never expired: the expiry monitor was not running, no
/// order was registered with it, and the expiry time was not taken from the order.
class GtdExpirySystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String TODAY = "20260105";
    private static final int AAPL = 1;
    private static final int MSFT = 2;

    @Autowired
    private ConfigurableApplicationContext venue;

    @Autowired
    private GtdExpiryMonitor monitor;

    @Autowired
    private TradingScheduler scheduler;

    @Autowired
    private MatchingInstruments matching;

    @Autowired
    private SessionTradingStateCache tradingStates;

    @AfterEach
    void putTheClockAndTheMarketBack() {
        VenueTestClock.reset(venue);
        for (final int instrument : new int[] {AAPL, MSFT}) {
            TradingStateRestore.toContinuous(scheduler, matching, instrument);
        }
    }

    /// T-0236 (F-004 Rule TIF-2) — at the market close a good-till-date order due before the
    /// next open expires; one due later stays overnight. The venue's schedule (in UTC) ends the
    /// post-close at 16:30 and opens at 09:30. Nothing here sends a transition or a cancel: the
    /// clock is moved to just before the close and runs across it.
    @Test
    @DisplayName("at the close an order good till today expires and one good till tomorrow stays until tomorrows close")
    void atTheCloseAnOrderGoodTillTodayExpiresAndOneGoodTillTomorrowStaysUntilTomorrowsClose() {
        String today = id();
        artioOrderEntryClient.send(gtd(today, '1', "10", "80").expireDate(TODAY).build(), today);
        assertThat(artioOrderEntryClient.awaitExecReport(today, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String tomorrow = id();
        artioOrderEntryClient.send(gtd(tomorrow, '1', "10", "79").expireDate("20260106").build(), tomorrow);
        assertThat(artioOrderEntryClient.awaitExecReport(tomorrow, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');
        awaitRegistered(2);

        VenueTestClock.setTime(Instant.parse("2026-01-05T16:29:59.500Z"), venue);

        FixView expired = artioOrderEntryClient.awaitExecReportWithType(today, 'C', TIMEOUT);
        assertThat(expired.getChar(FixTags.ORD_STATUS)).as("OrdStatus").isEqualTo('C');
        assertThat(new BigDecimal(expired.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        // Closed; the end-of-day run that follows the close moves it on to PRE_OPEN (T-0238).
        assertThat(tradingStates.getState(AAPL)).as("the instrument closed")
                .isIn(TradingState.CLOSED, TradingState.PRE_OPEN);
        awaitRegistered(1);
        assertThat(artioOrderEntryClient.capturedMessages())
                .as("the order good till tomorrow is still open after today's close")
                .noneMatch(m -> m.isSetField(FixTags.CL_ORD_ID) && tomorrow.equals(m.getString(FixTags.CL_ORD_ID))
                        && m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) != '0');

        // Tomorrow: the open (a day's close closes an instrument that opened), then the close,
        // hours before that order's own expiry at midnight.
        VenueTestClock.setTime(Instant.parse("2026-01-06T09:29:59.500Z"), venue);
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);
        VenueTestClock.setTime(Instant.parse("2026-01-06T16:29:59.500Z"), venue);

        assertThat(artioOrderEntryClient.awaitExecReportWithType(tomorrow, 'C', TIMEOUT)
                .getChar(FixTags.ORD_STATUS)).isEqualTo('C');
        awaitRegistered(0);
    }

    @Test
    @DisplayName("an order with an expire date expires at the end of that day")
    void anOrderWithAnExpireDateExpiresAtTheEndOfThatDay() {
        String id = id();
        artioOrderEntryClient.send(gtd(id, '1', "10", "80").expireDate(TODAY).build(), id);
        assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // Half a second before midnight on the expire date.
        VenueTestClock.setTime(Instant.parse("2026-01-05T23:59:59.500Z"), venue);

        FixView expired = artioOrderEntryClient.awaitExecReportWithType(id, 'C', TIMEOUT);
        assertThat(expired.getChar(FixTags.ORD_STATUS)).as("OrdStatus").isEqualTo('C');
        assertThat(new BigDecimal(expired.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        assertThat(new BigDecimal(expired.getString(FixTags.CUM_QTY))).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("an order with an expire time expires at that time keeping what it filled")
    void anOrderWithAnExpireTimeExpiresAtThatTimeKeepingWhatItFilled() {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String id = id();
        artioOrderEntryClient.send(gtd(id, '1', "100", "81").expireTime("20260105-18:00:00").build(), id);
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        String sellId = id();
        seller.send(ArtioNewOrderSingleBuilder.create().clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("40").price("81").build(), sellId);
        artioOrderEntryClient.awaitExecReportWithType(id, 'F', TIMEOUT);

        VenueTestClock.setTime(Instant.parse("2026-01-05T17:59:59.500Z"), venue);

        FixView expired = artioOrderEntryClient.awaitExecReportWithType(id, 'C', TIMEOUT);
        assertThat(expired.getChar(FixTags.ORD_STATUS)).isEqualTo('C');
        assertThat(new BigDecimal(expired.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        assertThat(new BigDecimal(expired.getString(FixTags.CUM_QTY))).as("the earlier fill stands")
                .isEqualByComparingTo("40");
    }

    @Test
    @DisplayName("an order whose expiry is not in the future or that names none is rejected")
    void anOrderWhoseExpiryIsNotInTheFutureOrThatNamesNoneIsRejected() {
        String past = id();
        artioOrderEntryClient.send(gtd(past, '1', "10", "80").expireDate("20260104").build(), past);
        FixView rejected = artioOrderEntryClient.awaitExecReport(past, TIMEOUT);
        assertThat(rejected.getChar(FixTags.EXEC_TYPE)).isEqualTo('8');
        assertThat(rejected.getString(FixTags.TEXT)).contains("GTD expiry is in the past");

        String none = id();
        artioOrderEntryClient.send(gtd(none, '1', "10", "80").build(), none);
        assertThat(artioOrderEntryClient.awaitExecReport(none, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("a good-till-date order must say when it expires").isEqualTo('8');
    }

    @Test
    @DisplayName("an order cancelled before its expiry is not expired later")
    void anOrderCancelledBeforeItsExpiryIsNotExpiredLater() {
        String id = id();
        artioOrderEntryClient.send(gtd(id, '1', "10", "80").expireDate(TODAY).build(), id);
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        awaitRegistered(1);
        String cancelId = id();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(id).symbol("AAPL").side('1').build(), cancelId);
        assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('4');

        awaitRegistered(0);
        VenueTestClock.setTime(Instant.parse("2026-01-06T00:00:01Z"), venue);
        LockSupport.parkNanos(Duration.ofMillis(600).toNanos());

        assertThat(artioOrderEntryClient.capturedMessages())
                .as("no expiry report for an order that was already cancelled")
                .noneMatch(m -> m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) == 'C');
    }

    /// Waits for the matching layer's own state.
    private void awaitMatchingState(final int instrument, final TradingState state) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (matching.tradingState(instrument) != state) {
            assertThat(System.nanoTime()).as("the matching layer holds %s for instrument %d (now %s)", state,
                    instrument, matching.tradingState(instrument)).isLessThan(deadline);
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

    /// A good-till-date (`TimeInForce=6`) limit order for AAPL.
    private static ArtioNewOrderSingleBuilder gtd(final String clOrdId, final char side, final String qty,
            final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2').timeInForce('6')
                .quantity(qty).price(price);
    }
}
