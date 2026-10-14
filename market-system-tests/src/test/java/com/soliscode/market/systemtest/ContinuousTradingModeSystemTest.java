package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.EndOfDayRun;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.time.VenueTestClock;

import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0256 — a venue in continuous mode (`market.trading-schedule.mode: CONTINUOUS`) trades from
/// start to stop, whatever the time and the calendar.
///
/// The venue is started on its own (the `restart-test` profile, as [PersistenceRestartSystemTest]
/// does) at 03:00 UTC on Saturday 2026-01-10: outside the default schedule's trading hours, on a
/// day that does not trade. Nobody opens the market or moves the instrument. The clock is then
/// moved past midnight, and past Monday's close (16:00) and post-close end (16:30), and the
/// venue keeps matching. No end of day runs by itself; an operator's does, and leaves the
/// instrument trading.
@Tag("system")
class ContinuousTradingModeSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    /// Long enough for a boundary the clock was moved half a second short of to have fired, had
    /// it been armed.
    private static final Duration PAST_THE_BOUNDARY = Duration.ofMillis(1_500);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final int AAPL = 1;

    @Test
    void startedOutsideTradingHours_itTrades_acrossMidnight_andPastTheDefaultClose() throws Exception {
        Path dir = Files.createTempDirectory("continuous-mode-");
        int oePort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(oePort, dir,
                "--market.trading-schedule.mode=CONTINUOUS",
                "--market.clock.start=2026-01-10T03:00:00Z",
                "--market.clock.anchor=" + Instant.ofEpochMilli(System.currentTimeMillis()));
        ArtioFixTestClient client = null;
        try {
            assertThat(venue.getBean(MarketStateManager.class).isOpen())
                    .as("the market is open from start: nobody opened it").isTrue();
            awaitContinuous(venue);
            assertThat(venue.getBean(TradingScheduler.class).scheduledTaskCount())
                    .as("no boundary is armed").isZero();
            client = startClient(venue, oePort, venue.getBean(MediaDriver.class));

            trade(client, "5");
            // A Day order, resting below the market: no close cancels it.
            String day = id();
            client.send(limit(day, '1', "1", "1"), day);
            assertThat(client.awaitExecReport(day, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

            // Across midnight into Sunday.
            VenueTestClock.setTime(Instant.parse("2026-01-10T23:59:59.500Z"), venue);
            LockSupport.parkNanos(PAST_THE_BOUNDARY.toNanos());
            assertContinuous(venue);
            trade(client, "6");

            // Monday, half a second before the close, then past the post-close end.
            VenueTestClock.setTime(Instant.parse("2026-01-12T15:59:59.500Z"), venue);
            LockSupport.parkNanos(PAST_THE_BOUNDARY.toNanos());
            assertContinuous(venue);
            VenueTestClock.setTime(Instant.parse("2026-01-12T16:29:59.500Z"), venue);
            LockSupport.parkNanos(PAST_THE_BOUNDARY.toNanos());
            assertContinuous(venue);
            trade(client, "7");

            EndOfDayRun endOfDay = venue.getBean(EndOfDayRun.class);
            assertThat(endOfDay.lastResult()).as("no end of day ran by itself").isNull();
            assertThat(client.capturedMessages()).as("the Day order is still open")
                    .noneMatch(m -> m.isSetField(FixTags.CL_ORD_ID) && day.equals(m.getString(FixTags.CL_ORD_ID))
                            && m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) != '0');

            // An operator's end of day: for the calendar date, and the instrument keeps trading.
            EndOfDayRun.Result result = endOfDay.run(endOfDay.defaultBusinessDate(), "test-operator", "T-0256");
            assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            assertThat(result.businessDate()).isEqualTo(LocalDate.of(2026, 1, 12));
            assertThat(client.awaitExecReportWithType(day, '4', TIMEOUT).getChar(FixTags.ORD_STATUS))
                    .as("the Day order ends with the operator's end of day").isEqualTo('4');
            assertContinuous(venue);
            trade(client, "8");
        } finally {
            if (client != null) {
                client.stop();
            }
            venue.close();
        }
    }

    /// A trade: a buy at 5 rests, and a sell at 5 crosses it. The firm does not prevent self-match.
    private static void trade(final ArtioFixTestClient client, final String quantity) {
        String buyId = id();
        client.send(limit(buyId, '1', quantity, "5"), buyId);
        assertThat(client.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).as("the buy is taken")
                .isEqualTo('0');
        String sellId = id();
        client.send(limit(sellId, '2', quantity, "5"), sellId);
        client.awaitExecReportWithType(buyId, 'F', TIMEOUT);
    }

    private static Encoder limit(final String clOrdId, final char side,
            final String quantity, final String price) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity(quantity).price(price).build();
    }

    private static void awaitContinuous(final ConfigurableApplicationContext venue) {
        SessionTradingStateCache states = venue.getBean(SessionTradingStateCache.class);
        MatchingInstruments matching = venue.getBean(MatchingInstruments.class);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (states.getState(AAPL) != TradingState.CONTINUOUS
                || matching.tradingState(AAPL) != TradingState.CONTINUOUS) {
            assertThat(System.nanoTime()).as("AAPL is put in CONTINUOUS at start (session %s, matching %s)",
                    states.getState(AAPL), matching.tradingState(AAPL)).isLessThan(deadline);
            LockSupport.parkNanos(10_000_000L);
        }
    }

    private static void assertContinuous(final ConfigurableApplicationContext venue) {
        assertThat(venue.getBean(SessionTradingStateCache.class).getState(AAPL)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.getBean(MatchingInstruments.class).tradingState(AAPL)).isEqualTo(TradingState.CONTINUOUS);
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static ConfigurableApplicationContext startVenue(final int oePort, final Path dir, final String... more) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + SharedPortAllocator.allocate(),
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.eod.output-dir=" + dir.resolve("eod"),
                "--market.persistence.enabled=true"));
        args.addAll(List.of(more));
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue, final int port,
            final MediaDriver mediaDriver) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, mediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, CLIENT_COMP_ID, Duration.ofSeconds(10));
        return client;
    }
}
