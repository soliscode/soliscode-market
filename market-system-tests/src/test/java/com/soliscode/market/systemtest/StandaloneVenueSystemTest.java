/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.BootJars;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.time.VenueTestClock;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0257 — a single-process venue started from outside the project, as the HOWTO
/// (`docs/tech-design/reference/standalone-venue.md`) describes: `java -jar` on the boot jar with
/// an external configuration file, ready when its readiness file appears, stopped with SIGTERM.
///
/// The venue runs in a child process. Its market-data engine is in sole-library mode (the
/// production default; the in-JVM tests turn it off): a client subscribes once, right after its
/// logon, and is served. The test's clients initiate through the venue's order-entry engine over a
/// media driver the test shares with the child (`market.artio.external-driver`), which is a test
/// convenience: a real caller runs its own FIX engine.
@Tag("system")
class StandaloneVenueSystemTest {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /// How long a SIGTERM may take to stop the venue (documented in the HOWTO).
    private static final Duration STOP_BOUND = Duration.ofSeconds(30);
    private static final String ACCEPTOR = "SAMARKET";
    private static final int OE_INBOUND_STREAM_ID = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;
    private static final List<String> JVM_FLAGS = List.of(
            "--enable-preview",
            "--sun-misc-unsafe-memory-access=allow",
            "-XX:+EnableDynamicAgentLoading",
            "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
            "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
            "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang=ALL-UNNAMED");

    private final List<ArtioFixTestClient> clients = new ArrayList<>();
    private int orderEntryPort;
    private ArtioMarketDataTestClient marketData;
    private MediaDriver driver;
    private Process venue;

    @AfterEach
    void stopEverything() {
        for (final ArtioFixTestClient client : clients) {
            try {
                client.stop();
            } catch (final RuntimeException ignored) {
                // best effort
            }
        }
        if (marketData != null) {
            try {
                marketData.stop();
            } catch (final RuntimeException ignored) {
                // best effort
            }
        }
        if (venue != null && venue.isAlive()) {
            venue.destroyForcibly();
        }
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("started from its jar it signals readiness trades and serves market data and stops on sigterm")
    void startedFromItsJarItSignalsReadinessTradesAndServesMarketDataAndStopsOnSigterm() throws Exception {
        Path dir = Files.createTempDirectory("standalone-venue-");
        Path ready = dir.resolve("market.ready");
        Path log = dir.resolve("venue.log");
        int oePort = SharedPortAllocator.allocate();
        orderEntryPort = oePort;
        int mdPort = SharedPortAllocator.allocate();
        // T-0281: a free port for the web server too, not the default 8080 another process may hold.
        launch(dir, log, configuration(oePort, mdPort, ready, aeronDirectory(), """
                server:
                  port: 0
                """));

        // Ready: the readiness file appears, with the ports.
        awaitFile(ready, log);
        assertThat(Files.readAllLines(ready)).contains("ready=true", "order-entry-port=" + oePort,
                "market-data-port=" + mdPort);
        assertThat(Files.readString(log)).contains("VENUE_READY");

        // Market data: one subscription, sent right after the logon, is served.
        marketData = new ArtioMarketDataTestClient("localhost", mdPort, "SAMD1", ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        marketData.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        marketData.setMaxStartAttempts(1);
        marketData.start();
        marketData.subscribe("AAPL");
        FixView snapshot = marketData.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snapshot.getString(FixTags.SYMBOL)).isEqualTo("AAPL");

        // Order entry: two participants trade.
        ArtioFixTestClient buyer = orderEntry("SACLIENT1");
        ArtioFixTestClient seller = orderEntry("SACLIENT2");
        String buyId = id();
        buyer.send(order(buyId, '1'), buyId);
        assertThat(buyer.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
        String sellId = id();
        seller.send(order(sellId, '2'), sellId);
        assertThat(seller.awaitExecReportWithType(sellId, 'F', TIMEOUT).getString(FixTags.LAST_PX))
                .isEqualTo("100.25");
        buyer.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Stop: SIGTERM. The sessions are logged out, the readiness file goes, the process exits
        // within the documented bound.
        long stopping = System.nanoTime();
        venue.destroy();
        buyer.awaitLogout(STOP_BOUND);
        assertThat(venue.waitFor(STOP_BOUND.toMillis(), TimeUnit.MILLISECONDS))
                .as("the venue exits within %s of SIGTERM; log %s", STOP_BOUND, log).isTrue();
        assertThat(ready).as("the readiness file is removed").doesNotExist();
        assertThat(venue.exitValue()).as("exit status after SIGTERM (documented)").isEqualTo(143);
        assertThat(Duration.ofNanos(System.nanoTime() - stopping)).isLessThan(STOP_BOUND);
    }

    /// T-0270 — every port key given as 0: the venue binds free ports and its readiness file and
    /// `VENUE_READY` line give them; a client reads them back and connects.
    @Test
    @DisplayName("started with every port at zero it binds free ports and reports them")
    void startedWithEveryPortAtZeroItBindsFreePortsAndReportsThem() throws Exception {
        Path dir = Files.createTempDirectory("standalone-venue-zero-");
        Path ready = dir.resolve("market.ready");
        Path log = dir.resolve("venue.log");
        launch(dir, log, configuration(0, 0, ready, aeronDirectory(), """
                  drop-copy:
                    enabled: true
                    port: 0
                    store-path: %s
                server:
                  port: 0
                """.formatted(dir.resolve("drop-copy"))));

        awaitFile(ready, log);
        Map<String, String> file = readiness(ready);
        int oePort = Integer.parseInt(file.get("order-entry-port"));
        int mdPort = Integer.parseInt(file.get("market-data-port"));
        int dcPort = Integer.parseInt(file.get("drop-copy-port"));
        int httpPort = Integer.parseInt(file.get("http-port"));
        assertThat(List.of(oePort, mdPort, dcPort, httpPort)).as("the ports bound, as the file gives them: %s", file)
                .allMatch(port -> port > 0).doesNotHaveDuplicates();
        assertThat(Files.readString(log)).contains("VENUE_READY: order-entry-port=" + oePort + ", market-data-port="
                + mdPort + ", drop-copy-port=" + dcPort + ", http-port=" + httpPort);

        // Each port takes connections on 127.0.0.1.
        for (final int port : List.of(dcPort, httpPort)) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            }
        }
        marketData = new ArtioMarketDataTestClient("localhost", mdPort, "SAMD1", ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        marketData.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        marketData.setMaxStartAttempts(1);
        marketData.start();
        marketData.subscribe("AAPL");
        assertThat(marketData.awaitSnapshot("AAPL", TIMEOUT).getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        orderEntryPort = oePort;
        ArtioFixTestClient buyer = orderEntry("SACLIENT1");
        String buyId = id();
        buyer.send(order(buyId, '1'), buyId);
        assertThat(buyer.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');
    }

    private String aeronDirectory() {
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .aeronDirectoryName(Path.of("/tmp", "aeron-standalone-" + UUID.randomUUID()).toString())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        return driver.aeronDirectoryName();
    }

    private void launch(final Path dir, final Path log, final String configuration) throws IOException {
        Path config = Files.writeString(dir.resolve("venue.yml"), configuration);
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(JVM_FLAGS);
        command.addAll(VenueTestClock.jvmArgs());
        command.add("-jar");
        command.add(BootJars.in(Path.of("..", "market-app", "target"), "market-app").toString());
        command.add("--spring.config.additional-location=file:" + config);
        venue = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
    }

    private static Map<String, String> readiness(final Path file) throws IOException {
        Map<String, String> values = new HashMap<>();
        for (final String line : Files.readAllLines(file)) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                values.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        return values;
    }

    private ArtioFixTestClient orderEntry(final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, compId, ACCEPTOR,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        clients.add(client);
        client.start();
        // Order entry still has its per-logon window (only market data was closed by T-0257):
        // the client checks its business path is served before it trades, as the HOWTO says.
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!client.probeBusinessPath(Duration.ofSeconds(2))) {
            assertThat(System.nanoTime()).as("the order-entry session is served").isLessThan(deadline);
        }
        return client;
    }

    private static String configuration(final int oePort, final int mdPort, final Path ready, final String aeronDir,
            final String extra) {
        return """
                spring:
                  config:
                    import: classpath:application-features-full.yml
                market:
                  order-entry:
                    port: %d
                  market-data:
                    port: %d
                    depth: 5
                  readiness-file: %s
                  trading-schedule:
                    timezone: UTC
                  trading-scheduler:
                    publish-market-open-on-start: true
                  risk:
                    max-net-long-position: 1000000000
                    max-net-short-position: 1000000000
                    max-gross-position: 2000000000
                    max-daily-qty: 1000000000
                    max-daily-notional: 1000000000000000
                    max-order-notional: 1000000000000000
                  artio:
                    external-driver: true
                    aeron-directory: %s
                  instruments:
                    - id: 1
                      symbol: AAPL
                      tick: "0.01"
                      lowest-price: "10"
                      highest-price: "1500"
                      min-qty: 1
                      max-qty: 1000000
                      lot-size: 1
                      shard: 0
                  firms:
                    - name: "Buyer"
                      id: 1
                      sessions:
                        - target-comp-id: SACLIENT1
                          heartbeat-interval: 30
                          cancel-on-disconnect: false
                          allowed-instruments: "*"
                    - name: "Seller"
                      id: 2
                      sessions:
                        - target-comp-id: SACLIENT2
                          heartbeat-interval: 30
                          cancel-on-disconnect: false
                          allowed-instruments: "*"
                  sessions:
                    acceptor-comp-id: SAMARKET
                    list:
                      - target-comp-id: SAMD1
                        heartbeat-interval: 30
                        cancel-on-disconnect: false
                        session-type: MARKET_DATA
                """.formatted(oePort, mdPort, ready, aeronDir) + extra;
    }

    private static void awaitFile(final Path file, final Path log) throws IOException {
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        while (!Files.exists(file)) {
            assertThat(System.nanoTime()).as("the readiness file appears; log %s:%n%s", log, tail(log))
                    .isLessThan(deadline);
            LockSupport.parkNanos(200_000_000L);
        }
    }

    private static String tail(final Path log) {
        try {
            List<String> lines = Files.readAllLines(log);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
        } catch (final IOException e) {
            return "(no log)";
        }
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static Encoder order(final String clOrdId, final char side) {
        return ArtioNewOrderSingleBuilder.create().clOrdId(clOrdId).symbol("AAPL").side(side).orderType('2')
                .quantity("10").price("100.25").build();
    }
}
