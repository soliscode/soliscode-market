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
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0455 — FIXT.1.1 market-data Logons to a venue in sole-library mode: with `ResetSeqNumFlag (141) = Y`,
/// at a client's first logon and again after a disconnect, and without it.
///
/// The venue (the `restart-test` profile, started on its own) runs its market-data engine in
/// sole-library mode, as a production venue does (T-0257): the engine hands each accepted session
/// to the market-data library at logon, and the library's session answers the Logon itself. Before
/// T-0455 that reply had no `DefaultApplVerID (1137)`, the FIXT `LogonEncoder` refused it, and the
/// venue dropped the connection, with or without a reset. The clients are mapped to the FIX 5.0 SP2
/// dialect and initiate through the venue's order-entry engine (its library streams 13/14), since a
/// sole-library engine takes no second library.
@Tag("system")
class MarketDataFixt11SoleLibraryLogonSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String MD_COMP_ID = "FIXTRESETMD";
    /// A FIXT.1.1 client that logs on without `ResetSeqNumFlag`.
    private static final String PLAIN_COMP_ID = "FIXTPLAINMD";
    /// `ApplVerID (1128)`, which the FIX 5.0 SP2 dialect sets on each application message.
    private static final int TAG_APPL_VER_ID = 1128;

    @Test
    @DisplayName("a FIXT.1.1 Logon with ResetSeqNumFlag=Y logs on and takes requests, first and after a disconnect")
    void aResetLogonLogsOnAndTakesRequestsFirstAndAfterADisconnect() throws Exception {
        Path dir = Files.createTempDirectory("md-fixt-reset-");
        int mdPort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(SharedPortAllocator.allocate(), mdPort, dir);
        List<ArtioMarketDataTestClient> clients = new ArrayList<>();
        try {
            venue.getBean(MarketStateManager.class).open();

            ArtioMarketDataTestClient first = logOn(venue, mdPort, clients, MD_COMP_ID, true, 1);
            assertThat(first.sessionId()).startsWith("FIXT.1.1:");
            first.subscribe("MSFT");
            assertThat(first.awaitSnapshotWith("MSFT", 0, 0, TIMEOUT).getString(TAG_APPL_VER_ID))
                    .as("a snapshot on the first reset logon").isEqualTo("9");

            first.stop();
            ArtioVenueSessions.awaitMdReleased(venue, ACCEPTOR_COMP_ID, MD_COMP_ID, TIMEOUT);

            // Tried again on a DUPLICATE_SESSION: the engine may not yet have dropped the old connection.
            ArtioMarketDataTestClient again = logOn(venue, mdPort, clients, MD_COMP_ID, true, 3);
            again.subscribe("MSFT");
            assertThat(again.awaitSnapshotWith("MSFT", 0, 0, TIMEOUT).getString(TAG_APPL_VER_ID))
                    .as("a snapshot on the reset logon after a disconnect").isEqualTo("9");
        } finally {
            for (final ArtioMarketDataTestClient client : clients) {
                client.stop();
            }
            venue.close();
        }
    }

    @Test
    @DisplayName("a FIXT.1.1 Logon without ResetSeqNumFlag logs on and takes requests")
    void aPlainLogonLogsOnAndTakesRequests() throws Exception {
        Path dir = Files.createTempDirectory("md-fixt-plain-");
        int mdPort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext venue = startVenue(SharedPortAllocator.allocate(), mdPort, dir);
        List<ArtioMarketDataTestClient> clients = new ArrayList<>();
        try {
            venue.getBean(MarketStateManager.class).open();
            ArtioMarketDataTestClient client = logOn(venue, mdPort, clients, PLAIN_COMP_ID, false, 1);
            client.subscribe("MSFT");
            assertThat(client.awaitSnapshotWith("MSFT", 0, 0, TIMEOUT).getString(TAG_APPL_VER_ID))
                    .as("a snapshot on a logon without a reset").isEqualTo("9");
        } finally {
            for (final ArtioMarketDataTestClient client : clients) {
                client.stop();
            }
            venue.close();
        }
    }

    /// Logs on over FIXT.1.1 (`DefaultApplVerID=9`), with `ResetSeqNumFlag=Y` where `reset` says.
    /// A first logon is made once, so a Logon the venue drops fails the test rather than being tried
    /// again.
    private static ArtioMarketDataTestClient logOn(final ConfigurableApplicationContext venue, final int mdPort,
            final List<ArtioMarketDataTestClient> clients, final String compId, final boolean reset,
            final int attempts) {
        ArtioMarketDataTestClient client = new ArtioMarketDataTestClient("localhost", mdPort, compId,
                ACCEPTOR_COMP_ID, ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        client.libraryStreamIds(13, 14);
        client.enableFixt11("9");
        if (reset) {
            client.resetSeqNumOnLogon();
        }
        client.setMaxStartAttempts(attempts);
        clients.add(client);
        client.start();
        // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
        ArtioVenueSessions.awaitMdAcquired(venue, ACCEPTOR_COMP_ID, compId, TIMEOUT);
        return client;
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
                "--market.md-fix.dialects." + MD_COMP_ID + "=fix.5.0sp2.standard",
                "--market.md-fix.dialects." + PLAIN_COMP_ID + "=fix.5.0sp2.standard"));
        String p = "--market.instruments[0].";
        args.addAll(List.of(p + "id=1", p + "symbol=MSFT", p + "tick=0.01", p + "lowest-price=0.0001",
                p + "highest-price=10000", p + "min-qty=1", p + "max-qty=1000000", p + "lot-size=1", p + "shard=0"));
        String[] sessions = {MD_COMP_ID, PLAIN_COMP_ID};
        for (int i = 0; i < sessions.length; i++) {
            String s = "--market.sessions.list[" + i + "].";
            args.addAll(List.of(s + "target-comp-id=" + sessions[i], s + "heartbeat-interval=30",
                    s + "cancel-on-disconnect=false", s + "session-type=MARKET_DATA"));
        }
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(args.toArray(new String[0]));
    }
}
