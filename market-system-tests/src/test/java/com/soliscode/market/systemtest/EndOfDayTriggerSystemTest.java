/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.app.config.TimedTasks;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.TradingStateRestore;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0238 (ADR-040 decision 5) — the venue's end of day runs by itself when the trading day
/// ends, and an operator can run it.
///
/// The venue's zone is UTC, its schedule the default one (post-close end at 16:30), and its
/// test clock starts on Monday 2026-01-05. No test here calls the end-of-day reset: in the
/// first, the clock is moved to just before the end of the day and runs across it.
class EndOfDayTriggerSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final LocalDate TODAY = LocalDate.of(2026, 1, 5);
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
    private DailyVolumeStore dailyVolumes;

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @Autowired
    private TimedTasks timedTasks;

    @Autowired
    private MatchingInstruments matching;

    @Value("${market.eod.output-dir}")
    private String settlementDir;

    /// A settlement file is written once: the one an earlier test or run left would be kept.
    @BeforeEach
    void noSettlementFileOfAnEarlierRun() throws IOException {
        Files.deleteIfExists(Path.of(settlementDir).resolve("settlement_" + TODAY + "_0.csv"));
    }

    @AfterEach
    void putTheClockAndTheMarketBack() {
        VenueTestClock.reset(venue);
        for (final int instrument : new int[] {AAPL, MSFT}) {
            TradingStateRestore.toContinuous(scheduler, matching, instrument);
        }
    }

    @Test
    @DisplayName("when the trading day ends day orders are cancelled the day is settled and reset and other orders "
            + "stay")
    void whenTheTradingDayEndsDayOrdersAreCancelledTheDayIsSettledAndResetAndOtherOrdersStay() throws IOException {
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        // A trade, so that there is daily volume to reset.
        String bought = id();
        artioOrderEntryClient.send(limit(bought, '1', "5", "100").build(), bought);
        artioOrderEntryClient.awaitExecReport(bought, TIMEOUT);
        String sold = id();
        seller.send(limit(sold, '2', "5", "100").build(), sold);
        artioOrderEntryClient.awaitExecReportWithType(bought, 'F', TIMEOUT);
        assertThat(totalDailyVolume()).as("the day's volume before its end").isPositive();

        String day = id();
        artioOrderEntryClient.send(limit(day, '1', "10", "60").build(), day);
        String gtc = id();
        artioOrderEntryClient.send(limit(gtc, '1', "10", "61").timeInForce('1').build(), gtc);
        String gtd = id();
        artioOrderEntryClient.send(limit(gtd, '1', "10", "62").timeInForce('6').expireDate("20260112").build(), gtd);
        for (final String id : new String[] {day, gtc, gtd}) {
            assertThat(artioOrderEntryClient.awaitExecReport(id, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        }

        // Half a second before the post-close ends. Nothing here cancels an order or resets the day.
        VenueTestClock.setTime(Instant.parse("2026-01-05T16:29:59.500Z"), venue);

        assertThat(artioOrderEntryClient.awaitExecReportWithType(day, '4', TIMEOUT).getChar(FixTags.ORD_STATUS))
                .as("the Day order is cancelled, and its owner told").isEqualTo('4');
        EndOfDayRun.Result result = awaitEndOfDay();
        assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
        assertThat(result.businessDate()).isEqualTo(TODAY);
        assertThat(totalDailyVolume()).as("the daily volume counters are reset").isZero();
        // T-0246: the day's trade is in its settlement file. Neither order named an account, so both
        // sides are account 0's: bought 5, sold 5, two fills, settling two trading days later.
        assertThat(Files.readAllLines(Path.of(settlementDir).resolve("settlement_" + TODAY + "_0.csv")))
                .as("the day is settled").containsSubsequence(
                        "2026-01-05,0,1,AAPL,5,5,0,10,2,2026-01-07", "TRAILER,RecordCount=1,ControlSum=0");
        awaitState(AAPL, TradingState.PRE_OPEN);
        assertThat(timedTasks.all()).as("the run reports what it did")
                .anyMatch(task -> task.name().equals("end-of-day/run/SCHEDULE/closed-by-every-shard-" + TODAY)
                        && task.lastOutcome().startsWith("COMPLETED for " + TODAY));

        // The orders that are not Day orders are still open: each can still be cancelled.
        putTheClockAndTheMarketBack();
        assertThat(artioOrderEntryClient.capturedMessages())
                .as("no cancel or expiry was reported for the GTC and the later-dated GTD order")
                .noneMatch(m -> m.isSetField(FixTags.CL_ORD_ID) && m.isSetField(FixTags.EXEC_TYPE)
                        && (gtc.equals(m.getString(FixTags.CL_ORD_ID)) || gtd.equals(m.getString(FixTags.CL_ORD_ID)))
                        && m.getChar(FixTags.EXEC_TYPE) != '0');
        for (final String open : new String[] {gtc, gtd}) {
            String cancelId = id();
            artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                    .clOrdId(cancelId).origClOrdId(open).symbol("AAPL").side('1').build(), cancelId);
            assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                    .as("still open, so the cancel is taken").isEqualTo('4');
        }
    }

    /// T-0244 — across a close and the next open the matching layer's own state follows the day
    /// by transitions its table allows: `CLOSED` at the end of the day, `PRE_OPEN` after the
    /// end-of-day run, `CONTINUOUS` at the open. Before, the open was a transition the table
    /// does not allow: the market traded again, but the matching layer's state stayed `CLOSED`.
    @Test
    @DisplayName("across a close and the next open the matching layers own state follows the day")
    void acrossACloseAndTheNextOpenTheMatchingLayersOwnStateFollowsTheDay() {
        assertThat(matching.tradingState(AAPL)).isEqualTo(TradingState.CONTINUOUS);

        // Monday's post-close end, then the end-of-day run.
        VenueTestClock.setTime(Instant.parse("2026-01-05T16:29:59.500Z"), venue);
        awaitMatchingState(AAPL, TradingState.PRE_OPEN);
        awaitState(AAPL, TradingState.PRE_OPEN);

        // Tuesday's open.
        VenueTestClock.setTime(Instant.parse("2026-01-06T09:29:59.500Z"), venue);
        awaitMatchingState(AAPL, TradingState.CONTINUOUS);
        awaitState(AAPL, TradingState.CONTINUOUS);

        // And it trades.
        ArtioFixTestClient seller = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String bought = id();
        artioOrderEntryClient.send(limit(bought, '1', "5", "100").build(), bought);
        artioOrderEntryClient.awaitExecReport(bought, TIMEOUT);
        String sold = id();
        seller.send(limit(sold, '2', "5", "100").build(), sold);
        artioOrderEntryClient.awaitExecReportWithType(bought, 'F', TIMEOUT);
        assertThat(matching.tradingState(AAPL)).as("still what the matching layer holds after trading")
                .isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("an operator runs end of day once a second run for the same date changes nothing")
    void anOperatorRunsEndOfDayOnceASecondRunForTheSameDateChangesNothing() {
        String day = id();
        artioOrderEntryClient.send(limit(day, '1', "10", "60").build(), day);
        assertThat(artioOrderEntryClient.awaitExecReport(day, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // Mid-session, for the previous trading day (Friday 2026-01-02).
        AdminResponse first = adminCommandRouter.route(endOfDay(20260102L), "test-operator");

        assertThat(first.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(first.payload()).contains("\"businessDate\":\"2026-01-02\"").contains("\"outcome\":\"COMPLETED\"");
        assertThat(artioOrderEntryClient.awaitExecReportWithType(day, '4', TIMEOUT).getChar(FixTags.ORD_STATUS))
                .as("the Day order is cancelled").isEqualTo('4');
        assertThat(tradingStates.getState(AAPL)).as("mid-session the instrument keeps trading")
                .isEqualTo(TradingState.CONTINUOUS);

        // A Day order entered after the run is for the next end of day.
        String later = id();
        artioOrderEntryClient.send(limit(later, '1', "10", "60").build(), later);
        assertThat(artioOrderEntryClient.awaitExecReport(later, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        AdminResponse again = adminCommandRouter.route(endOfDay(20260102L), "test-operator");

        assertThat(again.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(again.payload()).contains("\"outcome\":\"ALREADY_COMPLETED\"");
        String cancelId = id();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelId).origClOrdId(later).symbol("AAPL").side('1').build(), cancelId);
        assertThat(artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("the second run cancelled nothing: the later order was still open").isEqualTo('4');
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

    private long totalDailyVolume() {
        AtomicLong total = new AtomicLong();
        dailyVolumes.forEach((key, record) -> total.addAndGet(record.dailyCumQty()));
        return total.get();
    }

    private static SimpleAdminCommand endOfDay(final long businessDate) {
        return new SimpleAdminCommand().withCommandType(AdminCommandType.END_OF_DAY.wireValue())
                .withInstrumentId(-1).withParameter(businessDate).withCorrelationId(System.nanoTime());
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static ArtioNewOrderSingleBuilder limit(final String clOrdId, final char side, final String qty,
            final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2').quantity(qty).price(price);
    }
}
