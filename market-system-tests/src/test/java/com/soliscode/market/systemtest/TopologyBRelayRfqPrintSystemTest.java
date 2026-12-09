/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.MarketDataRelayApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.SharedPortAllocator;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0617 (ADR 067, section 3): Topology B's market-data relay prints RFQ trades. The session process
/// (`topology-b-primary`, with RFQ on its one-member cluster: `topology-b-primary-rfq`) runs the primary pump,
/// whose gateway's poller reads RFQ's output and prints each trade once; the pump forwards the print to the relay
/// (`topology-b-relay`), whose market-data client receives it, marked `MDMkt=RFQ` (275).
///
/// The venue is this class's own (not `TopologyBRelaySystemTest`'s shared one, which has no RFQ), its clients
/// plain FIX over TCP ([RawFixClient]).
@Tag("system")
class TopologyBRelayRfqPrintSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final String VENUE = "BMARKET";
    private static final String REQUESTER = "ARTIORBREQ";
    private static final String DEALER = "ARTIORBDLR";
    private static final String MD = "RBMDCLIENT1";

    private final List<ConfigurableApplicationContext> contexts = new ArrayList<>();
    private final List<RawFixClient> clients = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (final RawFixClient client : clients) {
            try {
                client.close();
            } catch (final IOException ignored) {
                // best effort
            }
        }
        // The relay first, then the primary.
        for (int i = contexts.size() - 1; i >= 0; i--) {
            contexts.get(i).close();
        }
    }

    @Test
    @DisplayName("a relay's market-data client receives an rfq trade's print")
    void aRelaysMarketDataClientReceivesAnRfqTradesPrint() throws Exception {
        Path dir = Files.createTempDirectory("rfq-relay-print-");
        Path relayChannel = Files.createDirectories(dir.resolve("relay-channel"));
        Path adminBroadcast = Files.createDirectories(dir.resolve("admin-broadcast"));
        int orderEntryPort = SharedPortAllocator.allocate();
        int marketDataPort = SharedPortAllocator.allocate();
        ConfigurableApplicationContext primary = bootPrimary(dir, relayChannel, adminBroadcast, orderEntryPort);
        contexts.add(primary);
        contexts.add(bootRelay(relayChannel, adminBroadcast, marketDataPort));
        primary.getBean(MarketStateManager.class).open();

        // The relay's client subscribes to AAPL's book and trades.
        RawFixClient md = client(marketDataPort, MD);
        subscribe(md, "AAPL");

        // An RFQ trade on AAPL: the dealer offers 11, the requester takes it.
        RawFixClient dealer = client(orderEntryPort, DEALER);
        RawFixClient requester = client(orderEntryPort, REQUESTER);
        LockSupport.parkNanos(Duration.ofSeconds(1).toNanos()); // the dealer is invited once RFQ has its logon
        String quoteReqId = "QR-" + System.nanoTime();
        String shown = requester.requestQuote(dealer, quoteReqId, "11", "");
        String hitId = "HIT-" + System.nanoTime();
        requester.hit(hitId, shown);
        requester.report(hitId, 'F');
        dealer.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 150).equals("F"),
            "the dealer's fill");

        // The print reaches the relay's client, marked as RFQ's.
        String print = awaitRfqPrint(md, "AAPL");
        assertThat(RawFixClient.value(print, 275)).isEqualTo("RFQ");
        assertThat(print).as("the trade's price, %s", print).contains("|269=2|");
    }

    private RawFixClient client(final int port, final String compId) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    /// Subscribes to a symbol's book and trades, again until its first snapshot arrives: a request sent before
    /// the venue's market-data library has the session is dropped (T-0208).
    static void subscribe(final RawFixClient md, final String symbol) throws IOException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        int request = 0;
        while (true) {
            md.send("V", "262=" + md.hashCode() + "-" + ++request + "|263=1|264=5|265=0|267=3|269=0|269=1|269=2|"
                + "146=1|55=" + symbol + "|");
            long wait = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (System.nanoTime() < wait) {
                if (md.received().stream().anyMatch(m -> RawFixClient.type(m).equals("W")
                        && RawFixClient.value(m, 55).equals(symbol))) {
                    return;
                }
                LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
            }
            assertThat(System.nanoTime()).as("no snapshot of %s; received %s", symbol, md.received())
                .isLessThan(deadline);
        }
    }

    /// The first market-data message of a symbol with an RFQ trade's print (`MDMkt=RFQ`).
    static String awaitRfqPrint(final RawFixClient md, final String symbol) {
        return md.await(m -> (RawFixClient.type(m).equals("W") || RawFixClient.type(m).equals("X"))
            && m.contains("|55=" + symbol + "|") && m.contains("|275=RFQ|"), "an RFQ print of " + symbol);
    }

    private static ConfigurableApplicationContext bootPrimary(final Path dir, final Path relayChannel,
            final Path adminBroadcast, final int orderEntryPort) {
        SpringApplication app = new SpringApplication(MarketApplication.class);
        app.setAdditionalProfiles("topology-b-primary", "topology-b-primary-rfq");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
            "--market.order-entry.port=" + orderEntryPort,
            "--market.market-data.port=0",
            "--market.persistence.command-log-path=" + dir.resolve("commands"),
            "--market.persistence.event-log-path=" + dir.resolve("events"),
            "--market.persistence.snapshot-path=" + dir.resolve("snapshots"),
            "--market.eod.output-dir=" + dir.resolve("eod"),
            "--market.market-data.relay-channel.chronicle.path=" + relayChannel,
            "--market.admin.broadcast.mode=PRIMARY",
            "--market.admin.broadcast.log-path=" + adminBroadcast,
            "--market.admin.broadcast.park-nanos-on-idle=100000");
    }

    private static ConfigurableApplicationContext bootRelay(final Path relayChannel, final Path adminBroadcast,
            final int marketDataPort) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        app.setAdditionalProfiles("topology-b-relay");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
            "--market.market-data.port=" + marketDataPort,
            "--market.market-data.relay-channel.chronicle.path=" + relayChannel,
            "--market.admin.broadcast.mode=TAILER",
            "--market.admin.broadcast.log-path=" + adminBroadcast,
            "--market.admin.broadcast.park-nanos-on-idle=100000");
    }
}
