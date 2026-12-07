/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.app.config.ShardDays;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0291: the U.S. Treasury week over the FIX wire (`topology-a-treasury-week`). UST10Y and UST2Y
/// trade from 18:30 New York time the evening before each trading day to 17:30, without auctions.
/// The break is PRE_OPEN for UST10Y and CLOSED for UST2Y. Settlement is T+1.
///
/// A week is walked in seconds: the venue clock is moved to half a second before each boundary,
/// and the test waits for what happens there.
/// - **Sunday:** in the weekend's break before the open (UST2Y refuses orders); open at 18:30. A trade
///   then is dated Monday.
/// - **Monday's close at 17:30:**
///   - the Day order is cancelled (150=4), and a GTD order good for Monday expires;
///   - the session's sequence numbers are reset (141=Y);
///   - SecurityStatus goes CLOSED (326=18), then PRE_OPEN (326=21);
///   - the day is settled T+1.
/// - **The break:** UST10Y takes orders; UST2Y refuses them.
/// - **Monday 18:30:** both reopen for Tuesday (326=17).
/// - **Friday:** closed at 17:30, with nothing opening that evening or on Saturday.
/// - **The next Sunday:** open again at 18:30.
@Tag("system")
class TreasuryWeekSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final String VENUE = "MARKET";
    private static final int UST10Y = 3;
    private static final int UST2Y = 4;
    /// The week of Sunday 2026-02-01; the shared calendar's special dates are in January.
    private static final LocalDate SUNDAY = LocalDate.of(2026, 2, 1);
    private static final LocalDate MONDAY = SUNDAY.plusDays(1);
    private static final LocalDate FRIDAY = SUNDAY.plusDays(5);
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int DC_INBOUND_STREAM_ID = 15;
    private static final int DC_OUTBOUND_STREAM_ID = 16;

    private static ConfigurableApplicationContext venue;
    private static ArtioFixTestClient buyer;
    private static ArtioFixTestClient seller;
    private static ArtioFixTestClient dropCopy;
    private static Path settlementDir;

    @BeforeAll
    static void startTheTreasuryVenue() throws Exception {
        int oePort = SharedPortAllocator.allocate();
        int dcPort = SharedPortAllocator.allocate();
        settlementDir = Files.createTempDirectory("treasury-week-eod-");
        venue = new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("topology-a", "topology-a-treasury-week")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + SharedPortAllocator.allocate(),
                        "--market.drop-copy.port=" + dcPort,
                        "--market.drop-copy.store-path=" + Files.createTempDirectory("treasury-week-dc-"),
                        "--market.transport.type=IN_PROCESS",
                        "--market.persistence.enabled=false",
                        "--market.metrics.enabled=false",
                        "--market.trading-schedule.timezone=America/New_York",
                        "--market.eod.timezone=America/New_York",
                        "--market.eod.output-dir=" + settlementDir);
        venue.getBean(MarketStateManager.class).open();
        String aeronDirectory = venue.getBean(MediaDriver.class).aeronDirectoryName();
        buyer = client(oePort, "ARTIOCLIENT1", OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, aeronDirectory);
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT1", TIMEOUT);
        seller = client(oePort, "ARTIOCLIENT2", OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, aeronDirectory);
        ArtioVenueSessions.awaitAcquired(venue, VENUE, "ARTIOCLIENT2", TIMEOUT);
        dropCopy = client(dcPort, "ARTIODCCLIENT1", DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID, aeronDirectory);
        awaitRegistered("ARTIODCCLIENT1");
    }

    @AfterAll
    static void stopTheVenue() {
        for (final ArtioFixTestClient client : new ArtioFixTestClient[] {buyer, seller, dropCopy}) {
            if (client != null) {
                client.stop();
            }
        }
        if (venue != null) {
            VenueTestClock.reset(venue);
            venue.close();
            venue = null;
        }
    }

    @Test
    void theTreasuryWeek() throws IOException {
        // Sunday noon: the week has not opened. The venue started on the test JVM's clock (a Monday
        // morning, mid-session for the notes), so it is reconciled to the schedule at Sunday noon,
        // as a venue started then would be.
        moveTo(SUNDAY, 12, 0, 0);
        venue.getBean(TradingScheduler.class).reconcileToSchedule();
        // The end of day catches up the trading days the clock passed, the last on Friday the 30th;
        // after it, the notes are in their break: UST2Y CLOSED, UST10Y PRE_OPEN.
        awaitEndOfDay(SUNDAY.minusDays(2));
        awaitState(UST2Y, TradingState.CLOSED);
        awaitState(UST10Y, TradingState.PRE_OPEN);
        String early = id();
        buyer.send(limit(early, "UST2Y", '1', "5", "99.5"), early);
        assertThat(buyer.awaitExecReport(early, TIMEOUT).getString(FixTags.ORD_STATUS)).as("no trading before the open")
                .isEqualTo("8");

        // Sunday 18:30: Monday's session opens.
        moveTo(SUNDAY, 18, 29, 500);
        awaitState(UST10Y, TradingState.CONTINUOUS);
        awaitState(UST2Y, TradingState.CONTINUOUS);
        assertThat(awaitStatus(buyer, "UST10Y", "17")).as("SecurityStatus: ready to trade").isTrue();

        // A trade on Sunday evening is Monday's.
        String sold = id();
        seller.send(limit(sold, "UST10Y", '2', "10", "99.515625"), sold);
        seller.awaitExecReport(sold, TIMEOUT);
        String bought = id();
        buyer.send(limit(bought, "UST10Y", '1', "10", "99.515625"), bought);
        assertThat(buyer.awaitExecReportWithType(bought, 'F', TIMEOUT).getString(FixTags.LAST_PX))
                .isEqualTo("99.515625");
        FixView tcr = dropCopy.awaitMessage("AE", TIMEOUT);
        assertThat(raw(tcr)).as("TradeDate is the trading date, not Sunday").contains("|75=20260202|");

        // A Day order, and a GTD order good for Monday, rest until Monday's close.
        String day = id();
        buyer.send(limit(day, "UST10Y", '1', "5", "99"), day);
        assertThat(buyer.awaitExecReport(day, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String gtd = id();
        buyer.send(ArtioNewOrderSingleBuilder.create().clOrdId(gtd).symbol("UST10Y").side('1').orderType('2')
                .quantity("5").price("98.5").timeInForce('6').expireDate("20260202").build(), gtd);
        assertThat(buyer.awaitExecReport(gtd, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        int sequenceIndex = buyer.sequenceIndex();

        // Monday 17:30: the session ends, and the end of day runs at the break.
        moveTo(MONDAY, 17, 29, 500);
        assertThat(buyer.awaitExecReportWithType(day, '4', TIMEOUT).getChar(FixTags.ORD_STATUS))
                .as("the Day order is cancelled at the close").isEqualTo('4');
        assertThat(buyer.awaitExecReportWithType(gtd, 'C', TIMEOUT).getChar(FixTags.ORD_STATUS))
                .as("the GTD order expires at its trading date's session end, not at midnight").isEqualTo('C');
        awaitEndOfDay(MONDAY);
        assertThat(awaitStatus(buyer, "UST10Y", "18")).as("SecurityStatus: not available for trading").isTrue();
        awaitState(UST10Y, TradingState.PRE_OPEN);
        assertThat(awaitStatus(buyer, "UST10Y", "21")).as("SecurityStatus: pre-open").isTrue();
        assertThat(awaitSequenceReset(sequenceIndex)).as("the session's sequence numbers are reset (141=Y)").isTrue();
        assertThat(state(UST2Y)).as("UST2Y's break is CLOSED").isEqualTo(TradingState.CLOSED);
        assertThat(Files.readAllLines(settlementDir.resolve("settlement_" + MONDAY + "_0.csv")))
                .as("Monday's trade settles on Tuesday (T+1)")
                .anyMatch(line -> line.startsWith("2026-02-02,") && line.contains(",UST10Y,")
                        && line.endsWith(",2026-02-03"));

        // The break: UST10Y takes orders (PRE_OPEN), UST2Y refuses them (CLOSED).
        String resting = id();
        buyer.send(limit(resting, "UST10Y", '1', "5", "99"), resting);
        assertThat(buyer.awaitExecReport(resting, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String refused = id();
        buyer.send(limit(refused, "UST2Y", '1', "5", "99"), refused);
        assertThat(buyer.awaitExecReport(refused, TIMEOUT).getString(FixTags.ORD_STATUS)).isEqualTo("8");

        // Monday 18:30: Tuesday's session opens.
        moveTo(MONDAY, 18, 29, 500);
        awaitState(UST10Y, TradingState.CONTINUOUS);
        awaitState(UST2Y, TradingState.CONTINUOUS);

        // Friday 17:30: the week ends. Nothing opens on Friday evening, nor on Saturday.
        moveTo(FRIDAY, 17, 29, 500);
        awaitState(UST10Y, TradingState.PRE_OPEN);
        moveTo(FRIDAY, 18, 30, 500);
        LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
        assertThat(state(UST10Y)).as("no session opens on Friday evening").isNotEqualTo(TradingState.CONTINUOUS);
        assertThat(state(UST2Y)).isEqualTo(TradingState.CLOSED);

        // The next Sunday 18:30: the next week opens.
        moveTo(SUNDAY.plusDays(7), 18, 29, 500);
        awaitState(UST10Y, TradingState.CONTINUOUS);
        awaitState(UST2Y, TradingState.CONTINUOUS);
    }

    private static void moveTo(final LocalDate date, final int hour, final int minute, final int millis) {
        Instant at = LocalDateTime.of(date, LocalTime.of(hour, minute, millis >= 500 ? 59 : 0, millis * 1_000_000))
                .atZone(NY).toInstant();
        VenueTestClock.setTime(at, venue);
    }

    private static TradingState state(final int instrument) {
        return venue.getBean(SessionTradingStateCache.class).getState(instrument);
    }

    private static void awaitState(final int instrument, final TradingState expected) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (state(instrument) != expected) {
            assertThat(System.nanoTime()).as("instrument %d reaches %s (it is %s)", instrument, expected,
                    state(instrument)).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static void awaitEndOfDay(final LocalDate date) {
        ShardDays days = venue.getBean(ShardDays.class); // T-0523: the shards' dates, from their records
        EndOfDayRun run = venue.getBean(EndOfDayRun.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        // The shards report the close before the run has settled the date: wait for the run's result too.
        while (!days.closedByAll(date) || run.lastResult() == null || run.lastResult().businessDate().isBefore(date)
                || run.lastResult().outcome() == EndOfDayRun.Outcome.WAITING) {
            assertThat(System.nanoTime()).as("the end of day for %s completes (closed %s)", date, days.closedByAll())
                    .isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    /// Whether the client receives a SecurityStatus for `symbol` with `SecurityTradingStatus (326)`.
    private static boolean awaitStatus(final ArtioFixTestClient client, final String symbol, final String status) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : client.capturedMessages()) {
                if ("f".equals(m.msgType()) && raw(m).contains("|55=" + symbol + "|")
                        && raw(m).contains("|326=" + status + "|")) {
                    return true;
                }
            }
            LockSupport.parkNanos(50_000_000L);
        }
        return false;
    }

    private static boolean awaitSequenceReset(final int before) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (buyer.sequenceIndex() > before) {
                return true;
            }
            LockSupport.parkNanos(50_000_000L);
        }
        return false;
    }

    private static Encoder limit(final String clOrdId, final String symbol, final char side, final String qty,
            final String price) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol(symbol).side(side).orderType('2')
                .quantity(qty).price(price).build();
    }

    private static String raw(final FixView view) {
        return view instanceof ArtioFixView artio
                ? new String(artio.bytes(), StandardCharsets.US_ASCII).replace('\u0001', '|') : view.toString();
    }

    private static ArtioFixTestClient client(final int port, final String compId, final int inbound,
            final int outbound, final String aeronDirectory) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, VENUE,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDirectory);
        client.libraryStreamIds(inbound, outbound);
        client.start();
        return client;
    }

    private static void awaitRegistered(final String compId) {
        ArtioMarketAcceptor acceptor = venue.getBean(ArtioMarketAcceptor.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!acceptor.isSessionRegistered(VENUE, compId) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
