/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0259 — a market-data session's own conflation setting, and the venue's limits on
/// market-data sessions and subscriptions.
///
/// One venue (the `restart-test` profile, started on its own), which does not conflate, with
/// four market-data sessions: `MDCONF` sets its own conflation interval of 500 ms, `MDEVERY`
/// none. The venue allows three market-data sessions and three subscriptions.
@Tag("system")
class MarketDataSessionSettingsSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String TRADER_COMP_ID = "ARTIORCCLIENT1";
    private static final int BOOK_CHANGES = 40;

    @Test
    @DisplayName("a conflated and an unconflated session each get what its setting says and the venues limits hold")
    void aConflatedAndAnUnconflatedSessionEachGetWhatItsSettingSaysAndTheVenuesLimitsHold() throws Exception {
        Path dir = Files.createTempDirectory("md-session-settings-");
        int oePort = SharedPortAllocator.allocate();
        int mdPort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(oePort, mdPort, dir);
        List<MarketDataTestClient> clients = new ArrayList<>();
        ArtioFixTestClient trader = null;
        try {
            venue.getBean(MarketStateManager.class).open();
            MarketDataTestClient conflated = start(clients, mdPort, "MDCONF");
            MarketDataTestClient every = start(clients, mdPort, "MDEVERY");
            MarketDataTestClient third = start(clients, mdPort, "MDTHIRD");

            // The venue's limit on sessions: a fourth is refused at logon.
            MarketDataTestClient fourth = new MarketDataTestClient("localhost", mdPort, "MDFOURTH", ACCEPTOR_COMP_ID);
            assertThatThrownBy(() -> fourth.start(Duration.ofSeconds(5)))
                    .as("the venue allows three market-data sessions").isInstanceOf(RuntimeException.class);
            fourth.stop();

            // A conflated session is not offered incrementals: its own setting decides.
            conflated.subscribeIncremental("MSFT");
            FixView refused = conflated.awaitMarketDataRequestReject(TIMEOUT);
            assertThat(refused.getChar(281)).isEqualTo('6');
            assertThat(refused.getString(FixTags.TEXT)).contains("full refreshes only");
            every.subscribeIncremental("MSFT");
            every.awaitSnapshot("MSFT", TIMEOUT);

            conflated.subscribe("AAPL");
            every.subscribe("AAPL");
            conflated.awaitSnapshot("AAPL", TIMEOUT);
            every.awaitSnapshot("AAPL", TIMEOUT);

            // The venue's limit on subscriptions: three are made, a fourth is refused.
            third.subscribe("IBM");
            FixView limit = third.awaitMarketDataRequestReject(TIMEOUT);
            assertThat(limit.getString(FixTags.TEXT)).isEqualTo("Venue subscription limit exceeded");

            // Book changes on AAPL: a bid at each new price, 50 ms apart.
            trader = startTrader(venue, oePort);
            conflated.clearCaptured();
            every.clearCaptured();
            long from = System.nanoTime();
            for (int i = 0; i < BOOK_CHANGES; i++) {
                String price = "1." + String.format("%02d", 10 + i);
                trader.send(ArtioNewOrderSingleBuilder.create().clOrdId("B" + i).symbol("AAPL").side('1')
                        .orderType('2').quantity("1").price(price).build());
                LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
            }
            LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
            long elapsedMillis = Duration.ofNanos(System.nanoTime() - from).toMillis();

            List<FixView> everyUpdate = every.capturedSnapshots("AAPL");
            List<FixView> latest = conflated.capturedSnapshots("AAPL");
            assertThat(everyUpdate).as("the unconflated session: a 35=W for each change").hasSize(BOOK_CHANGES);
            // At most one snapshot per 500 ms while the changes were made (about 2 s; longer on a
            // loaded machine), and one after the last.
            assertThat(latest).as("the conflated session: the latest book at most every 500 ms, over %d ms",
                    elapsedMillis).hasSizeBetween(2, (int) (elapsedMillis / 500) + 2);
            String bestBid = everyUpdate.get(everyUpdate.size() - 1).getString(270);
            assertThat(latest.get(latest.size() - 1).getString(270)).as("ending on the book as it is")
                    .isEqualTo(bestBid);
        } finally {
            if (trader != null) {
                trader.stop();
            }
            for (final MarketDataTestClient client : clients) {
                client.stop();
            }
            venue.close();
        }
    }

    private static MarketDataTestClient start(final List<MarketDataTestClient> clients, final int mdPort,
            final String compId) {
        MarketDataTestClient client = new MarketDataTestClient("localhost", mdPort, compId, ACCEPTOR_COMP_ID);
        client.start();
        clients.add(client);
        return client;
    }

    private static ArtioFixTestClient startTrader(final ConfigurableApplicationContext venue, final int oePort) {
        ArtioFixTestClient trader = new ArtioFixTestClient("localhost", oePort, TRADER_COMP_ID, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        trader.libraryStreamIds(13, 14);
        trader.start();
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, TRADER_COMP_ID, Duration.ofSeconds(10));
        return trader;
    }

    private static ConfigurableApplicationContext startVenue(final int oePort, final int mdPort, final Path dir) {
        List<String> args = new ArrayList<>(List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.persistence.command-log-path=" + dir.resolve("commands"),
                "--market.persistence.event-log-path=" + dir.resolve("events"),
                "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
                "--market.eod.output-dir=" + dir.resolve("eod"),
                "--market.persistence.enabled=true",
                "--market.artio.market-data.sole-library=true",
                "--market.market-data.incremental.enabled=true",
                "--market.market-data.incremental.max-delta-entries=32",
                "--market.market-data.incremental.relay-delta-queue-capacity=64",
                "--market.market-data.max-sessions=3",
                "--market.market-data.max-subscriptions=3"));
        String[] symbols = {"AAPL", "MSFT", "IBM"};
        for (int i = 0; i < symbols.length; i++) {
            String p = "--market.instruments[" + i + "].";
            args.addAll(List.of(p + "id=" + (i + 1), p + "symbol=" + symbols[i], p + "tick=0.01",
                    p + "lowest-price=0.0001", p + "highest-price=10000", p + "min-qty=1", p + "max-qty=1000000",
                    p + "lot-size=1", p + "shard=0"));
        }
        String[] sessions = {"MDCONF", "MDEVERY", "MDTHIRD", "MDFOURTH"};
        for (int s = 0; s < sessions.length; s++) {
            String p = "--market.sessions.list[" + s + "].";
            args.addAll(List.of(p + "target-comp-id=" + sessions[s], p + "heartbeat-interval=30",
                    p + "cancel-on-disconnect=false", p + "session-type=MARKET_DATA"));
        }
        args.add("--market.sessions.list[0].conflation-interval-millis=500");
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
