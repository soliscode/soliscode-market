/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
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

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 022 / T-0057 — verifies that the venue-wide `OrderIdAllocator`
/// produces strictly disjoint `orderId`s across a process restart.
///
/// Submits N orders in context 1 (capturing each `OrderID` from the
/// returned `ExecutionReport`), simulates a process restart by closing
/// the context and opening a fresh one over the same persistence
/// directories, then submits M orders in context 2 (capturing their
/// `OrderID`s). Asserts that the two sets are disjoint — no `orderId`
/// is ever issued by both processes.
///
/// T-0131 — transport migrated to Artio. The test method owns the
/// Aeron `MediaDriver`; both Spring contexts share it via
/// `--market.artio.external-driver=true
/// --market.artio.aeron-directory=<dir>`.
@Tag("system")
class TopologyCOrderIdUniquenessSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";

    @Test
    @DisplayName("should issue disjoint order ids across process restart")
    void shouldIssueDisjointOrderIdsAcrossProcessRestart() throws Exception {
        Path dir = Files.createTempDirectory("oc-orderid-uniqueness-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        Set<String> ctx1OrderIds = new HashSet<>();
        Set<String> ctx2OrderIds = new HashSet<>();
        int n = 5;
        int m = 5;

        MediaDriver mediaDriver = launchMediaDriver("oc-orderid-uniqueness");
        try {
            String aeronDir = mediaDriver.aeronDirectoryName();

            // ---- Context 1: submit N orders, capture their orderIds ----
            int oePort1 = SharedPortAllocator.allocate();
            int mdPort1 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx1 = startContext(
                    oePort1, mdPort1, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client1 = null;
            try {
                ctx1.getBean(MarketStateManager.class).open();
                client1 = startClient(ctx1, oePort1, aeronDir);
                for (int i = 0; i < n; i++) {
                    String clOrdId = "C1-" + UUID.randomUUID().toString().substring(0, 8);
                    client1.send(ArtioNewOrderSingleBuilder.create()
                            .clOrdId(clOrdId).symbol("AAPL").side('1')
                            .orderType('2').quantity("10").price("1").build());
                    FixView report = client1.awaitExecReport(clOrdId, TIMEOUT);
                    ctx1OrderIds.add(orderId(report));
                }
            } finally {
                if (client1 != null) {
                    client1.stop();
                }
                ctx1.close();
            }

            // 5 s settle: lets Chronicle Queue mmap files flush AND lets
            // the ctx1 Artio engine's session-registry entries clear via
            // Aeron driver garbage collection. Without this, ctx2's
            // session-layer Artio acquire-handler occasionally races with
            // residual ctx1 session state when both engines share the
            // same external MediaDriver — and fresh ctx2 orders never
            // receive an ExecReport on the test library.
            LockSupport.parkNanos(5_000_000_000L);

            // ---- Context 2: submit M orders, capture their orderIds ----
            int oePort2 = SharedPortAllocator.allocate();
            int mdPort2 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx2 = startContext(
                    oePort2, mdPort2, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client2 = null;
            try {
                ctx2.getBean(MarketStateManager.class).open();
                client2 = startClient(ctx2, oePort2, aeronDir);
                for (int i = 0; i < m; i++) {
                    String clOrdId = "C2-" + UUID.randomUUID().toString().substring(0, 8);
                    client2.send(ArtioNewOrderSingleBuilder.create()
                            .clOrdId(clOrdId).symbol("AAPL").side('1')
                            .orderType('2').quantity("10").price("1").build());
                    FixView report = client2.awaitExecReport(clOrdId, TIMEOUT);
                    ctx2OrderIds.add(orderId(report));
                }
            } finally {
                if (client2 != null) {
                    client2.stop();
                }
                ctx2.close();
            }

            assertThat(ctx1OrderIds)
                    .as("context 1 must issue %d distinct orderIds", n)
                    .hasSize(n);
            assertThat(ctx2OrderIds)
                    .as("context 2 must issue %d distinct orderIds", m)
                    .hasSize(m);

            Set<String> intersection = new HashSet<>(ctx1OrderIds);
            intersection.retainAll(ctx2OrderIds);
            assertThat(intersection)
                    .as("orderIds must not collide across the process restart "
                            + "(ADR 022 / T-0057 — venue-wide `OrderIdAllocator`).%n"
                            + "  ctx1: %s%n  ctx2: %s",
                            ctx1OrderIds, ctx2OrderIds)
                    .isEmpty();
        } finally {
            mediaDriver.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static MediaDriver launchMediaDriver(final String tag) {
        Path aeronDir = Path.of("/tmp", "aeron-" + tag + "-" + UUID.randomUUID());
        return MediaDriver.launchEmbedded(
                new MediaDriver.Context()
                        .aeronDirectoryName(aeronDir.toString())
                        .threadingMode(ThreadingMode.SHARED)
                        .dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true));
    }

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort, final String aeronDir,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.persistence.command-log-path=" + commandLogPath,
                        "--market.persistence.event-log-path=" + eventLogPath,
                        "--market.persistence.snapshot-path=" + snapshotPath,
                        "--market.persistence.enabled=true",
                        "--market.artio.external-driver=true",
                        "--market.artio.aeron-directory=" + aeronDir);
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
                                                  final int port, final String aeronDir) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                aeronDir);
        client.libraryStreamIds(13, 14);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, CLIENT_COMP_ID, Duration.ofSeconds(10));
        return client;
    }


    private static String orderId(final FixView view) {
        if (!view.isSetField(FixTags.ORDER_ID)) {
            throw new AssertionError("OrderID (tag 37) missing on " + view);
        }
        return view.getString(FixTags.ORDER_ID);
    }
}
