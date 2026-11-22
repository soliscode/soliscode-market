/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.SessionContextRecoveryHook;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;

/// Programmatic context-restart harness for session-layer recovery tests.
///
/// Proves that `EventLogCatchUpReader.catchUp()` can read matching-layer
/// FILL events written in a first context and that the event count is
/// non-zero after restart — i.e., the session layer has durable event-log
/// state that survives a simulated crash.
///
/// Uses the `session-restart-test` profile with CompIDs SRMARKET / ARTIOSRCLIENT1
/// to avoid collisions with `PersistenceRestartSystemTest` (RCMARKET) and the
/// shared topology-b context (TBMARKET).
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class SessionRecoverySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "SRMARKET";
    private static final String CLIENT_COMP_ID   = "ARTIOSRCLIENT1";
    private static final String CLIENT2_COMP_ID  = "ARTIOSRCLIENT2";

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Starts Context 1, places a resting buy and crossing sell to produce
    /// FILL events in the Chronicle Queue event log, then stops Context 1.
    /// Starts Context 2 with the same persistence paths, calls
    /// `EventLogCatchUpReader.catchUp()`, and asserts the event count is > 0.
    @Test
    void sessionLayerRecoversFromCrash() throws Exception {
        Path dir = Files.createTempDirectory("sr-session-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";

        String buyClOrdId  = UUID.randomUUID().toString().substring(0, 8);
        String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place resting buy then crossing sell ----
        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        ArtioFixTestClient client2 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            MediaDriver mediaDriver1 = ctx1.getBean(MediaDriver.class);
            client1 = startClient(ctx1, oePort1, CLIENT_COMP_ID, mediaDriver1);

            // Resting buy — stays in book (no counter-party yet)
            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(buyClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("100")
                    .build(), buyClOrdId);
            client1.awaitExecReport(buyClOrdId, TIMEOUT);

            // Crossing sell — matches against the resting buy, producing FILL
            // events in the Chronicle Queue event log before the exec report
            // is returned to the session layer.
            client2 = startClient(ctx1, oePort1, CLIENT2_COMP_ID, mediaDriver1);
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(sellClOrdId).symbol("AAPL").side('2')
                    .orderType('2').quantity("10").price("100")
                    .build(), sellClOrdId);
            client2.awaitExecReportWithType(sellClOrdId, 'F', TIMEOUT);
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        // Allow Chronicle Queue memory-mapped files to flush before Context 2 opens them
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: start fresh, call catchUp(), assert event count > 0 ----
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        try {
            // The startup catch-up (SessionContextRecoveryHook) is the replay that rebuilds session
            // state; a second catchUp() here would start from its watermark. (Before T-0190 that second
            // call passed only by counting venue-state events written after boot — the recovery fence,
            // scheduler PHASE_CHANGEs — which catch-up now skips.)
            EventLogCatchUpReader.CatchUpResult result = Objects.requireNonNull(
                    ctx2.getBean(SessionContextRecoveryHook.class).catchUpResult());

            Assertions.assertThat(result.eventCount())
                    .as("event log must contain entries after a fill — "
                            + "session-layer recovery has durable state to replay")
                    .isGreaterThan(0);
        } finally {
            ctx2.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("session-restart-test")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.persistence.command-log-path=" + commandLogPath,
                        "--market.persistence.event-log-path=" + eventLogPath,
                        "--market.persistence.snapshot-path=" + snapshotPath,
                        "--market.persistence.enabled=true");
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
                                                  final int port, final String senderCompId,
                                                   final MediaDriver mediaDriver) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, senderCompId, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, senderCompId, Duration.ofSeconds(10));
        return client;
    }

}
