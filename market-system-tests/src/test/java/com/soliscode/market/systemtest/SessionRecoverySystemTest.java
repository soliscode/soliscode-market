package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

/// Programmatic context-restart harness for session-layer recovery tests.
///
/// Proves that `EventLogCatchUpReader.catchUp()` can read matching-layer
/// FILL events written in a first context and that the event count is
/// non-zero after restart — i.e., the session layer has durable event-log
/// state that survives a simulated crash.
///
/// Uses the `session-restart-test` profile with CompIDs SRMARKET / SRCLIENT1
/// to avoid QFJ static-registry collisions with `PersistenceRestartSystemTest`
/// (RCMARKET / RCCLIENT1) and the shared topology-b context (TBMARKET).
@Tag("system")
class SessionRecoverySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "SRMARKET";
    private static final String CLIENT_COMP_ID   = "SRCLIENT1";

    /// Starts Context 1, places a resting buy and crossing sell to produce
    /// FILL events in the Chronicle Queue event log, then stops Context 1.
    /// Starts Context 2 with the same persistence paths, calls
    /// `EventLogCatchUpReader.catchUp()`, and asserts the event count is > 0.
    ///
    /// A non-zero event count proves:
    /// (a) the matching layer durably wrote events to the Chronicle Queue log
    ///     before acknowledging fills, and
    /// (b) `EventLogCatchUpReader` can open the log in a new JVM context and
    ///     replay those entries — the foundational requirement for session-layer
    ///     crash recovery (Feature 014).
    @Test
    void sessionLayerRecoversFromCrash() throws Exception {
        Path dir = Files.createTempDirectory("sr-session-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";

        String buyClOrdId  = UUID.randomUUID().toString().substring(0, 8);
        String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place resting buy then crossing sell ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        try {
            ctx1.getBean(MarketStateManager.class).open();
            FixTestClient client1 = startClient(oePort1);
            try {
                // Resting buy — stays in book (no counter-party yet)
                client1.send(NewOrderSingleBuilder.create()
                        .clOrdId(buyClOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("100")
                        .build());
                client1.awaitExecReport(buyClOrdId, TIMEOUT);

                // Crossing sell — matches against the resting buy, producing FILL
                // events in the Chronicle Queue event log before the exec report
                // is returned to the session layer.
                FixTestClient client2 = startClient2(oePort1);
                try {
                    client2.send(NewOrderSingleBuilder.create()
                            .clOrdId(sellClOrdId).symbol("AAPL").side('2')
                            .orderType('2').quantity("10").price("100")
                            .build());
                    client2.awaitExecReportWithType(sellClOrdId, 'F', TIMEOUT);
                } finally {
                    client2.stop();
                }
            } finally {
                client1.stop();
            }
        } finally {
            ctx1.close();
        }

        // Allow Chronicle Queue memory-mapped files to flush before Context 2 opens them
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: start fresh, call catchUp(), assert event count > 0 ----
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        try {
            // catchUp() reads the event log from position 0 (watermark is fresh)
            // and replays all events into the session-layer state.
            EventLogCatchUpReader catchUpReader =
                    ctx2.getBean(EventLogCatchUpReader.class);
            EventLogCatchUpReader.CatchUpResult result = catchUpReader.catchUp();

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
                // T-0049: explicitly disable the auto-detected web
                // server. The HA tests are FIX-only; without this,
                // Spring Boot starts an embedded Tomcat on the default
                // port 8080, which collides with parallel forks (and
                // with itself across multiple test classes in the same
                // JVM if a context isn't fully torn down).
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.persistence.command-log-path=" + commandLogPath,
                        "--market.persistence.event-log-path=" + eventLogPath,
                        "--market.persistence.snapshot-path=" + snapshotPath,
                        "--market.persistence.enabled=true");
    }

    private static FixTestClient startClient(final int port) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID),
                CLIENT_COMP_ID, ACCEPTOR_COMP_ID);
        client.start();
        return client;
    }

    private static FixTestClient startClient2(final int port) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        port, "SRCLIENT2", ACCEPTOR_COMP_ID),
                "SRCLIENT2", ACCEPTOR_COMP_ID);
        client.start();
        return client;
    }

    private static int findFreePort() {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
    }
}
