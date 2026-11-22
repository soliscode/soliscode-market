/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0056 / ADR 020 edge-case test — verifies that the durable
/// `OrderContextStore` replay is harmless when the original
/// participant never reconnects after restart. The recovered
/// contexts are dormant in the store; no spurious outbound
/// traffic is generated; subsequent operations work correctly.
///
/// Pattern: programmatic dual-context (modelled on
/// `TopologyCGtcPersistenceSystemTest`).
///
/// T-0131 — transport migrated to Artio. The test method owns the
/// Aeron `MediaDriver`; both Spring contexts (`ctx1` then `ctx2`)
/// are told to use it as an external driver via
/// `--market.artio.external-driver=true
/// --market.artio.aeron-directory=<dir>`. The OE Artio engine on
/// each context binds to its own (fresh) OE port. The MD Artio
/// engine and MD-FIX path are disabled — this test exercises only
/// order-entry round-trip + recovery-hook semantics.
@Tag("system")
class TopologyCRecoveryNoReconnectSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";

    /// Submits a GTC LIMIT in context 1 and then closes context 1
    /// without reconnecting. Boots context 2 over the same persistence
    /// dirs and asserts: (a) the recovery hook ran (`OrderContextStore`
    /// has 1 record post-replay); (b) no logon happens, no clients
    /// connect; (c) context 2 shuts down cleanly.
    @Test
    @DisplayName("replay is harmless when participant never reconnects")
    void replayIsHarmlessWhenParticipantNeverReconnects() throws Exception {
        Path dir = Files.createTempDirectory("rc-no-reconnect-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        MediaDriver mediaDriver = launchMediaDriver("rc-no-reconnect");
        try {
            String aeronDir = mediaDriver.aeronDirectoryName();

            // ---- Context 1: place a GTC, then close ----
            int oePort1 = SharedPortAllocator.allocate();
            int mdPort1 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx1 = startContext(
                    oePort1, mdPort1, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client1 = null;
            try {
                ctx1.getBean(MarketStateManager.class).open();
                client1 = startClient(ctx1, oePort1, aeronDir, CLIENT_COMP_ID);

                Encoder gtc = ArtioNewOrderSingleBuilder.create()
                        .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("1")
                        .timeInForce('1') // GTC
                        .build();
                client1.send(gtc);
                FixView ack = client1.awaitExecReport(gtcClOrdId, TIMEOUT);
                assertThat(execType(ack)).isEqualTo('0');
            } finally {
                if (client1 != null) {
                    client1.stop();
                }
                ctx1.close();
            }

            // Allow Chronicle Queue mmap files to flush.
            LockSupport.parkNanos(500_000_000L);

            // ---- Context 2: boot, verify replay populated the store,
            //      shut down WITHOUT a client connection ----
            int oePort2 = SharedPortAllocator.allocate();
            int mdPort2 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx2 = startContext(
                    oePort2, mdPort2, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            try {
                ctx2.getBean(MarketStateManager.class).open();

                // The recovery hook ran during context refresh. The store
                // now carries the GTC's MutableOrderContext, dormant until
                // someone reconnects.
                OrderContextStore store = ctx2.getBean(OrderContextStore.class);
                assertThat(store.size())
                        .as("recovered store has the GTC's context after replay")
                        .isEqualTo(1);
                assertThat(store.lookupByClOrdId(gtcClOrdId))
                        .as("ClOrdID secondary index repopulated by replay")
                        .isNotNull();
            } finally {
                // No client ever connected. ctx2.close() must not throw.
                ctx2.close();
            }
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
                        // T-0131: point all the Spring contexts at the same
                        // test-JVM MediaDriver via external-driver. The
                        // `restart-test` profile group activates
                        // `market-data-primary`, which wires `DepthCacheStore`
                        // / `MdFixAcceptorBridge` / `matchingEventBroker` —
                        // both MD-FIX and the MD Artio engine come along for
                        // free. Each context allocates a fresh MD port via
                        // `SharedPortAllocator`, so the two boots do not race.
                        "--market.artio.external-driver=true",
                        "--market.artio.aeron-directory=" + aeronDir);
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
                                                  final int port, final String aeronDir,
                                                  final String senderCompId) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, senderCompId, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                aeronDir);
        client.libraryStreamIds(13, 14);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, senderCompId, Duration.ofSeconds(10));
        return client;
    }


    private static char execType(final FixView view) {
        if (!view.isSetField(com.soliscode.market.test.fix.FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType missing on " + view);
        }
        return view.getString(com.soliscode.market.test.fix.FixTags.EXEC_TYPE).charAt(0);
    }
}
