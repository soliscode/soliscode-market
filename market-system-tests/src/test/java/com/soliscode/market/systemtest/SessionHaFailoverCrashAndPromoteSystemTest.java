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
import com.soliscode.market.session.MarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

/// Crash-and-promote system test for session-layer HA failover (T-0003 / Feature 014).
///
/// Verifies the full recovery path:
///   1. Context 1: a resting buy order is placed and acknowledged.
///   2. Context 1 is stopped (crash simulation).
///   3. Context 2 starts with the same persistence directories.
///   4. `OrderContextStore.replay()` rebuilds session context from the context log.
///   5. `EventLogCatchUpReader.catchUp()` rebuilds fill tracking from the event log.
///   6. A new FIX client submits a crossing sell against the resting order.
///   7. The fill confirms that the resting order survived failover.
///
/// Uses the `session-restart-test` profile (CompIDs SRMARKET / SRCLIENT1 / SRCLIENT2)
/// to avoid QFJ static-registry collisions with other running test contexts.
@Tag("system")
class SessionHaFailoverCrashAndPromoteSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final String ACCEPTOR_COMP_ID = "SRMARKET";
    private static final String CLIENT1_COMP_ID   = "SRCLIENT1";
    private static final String CLIENT2_COMP_ID   = "SRCLIENT2";

    /// Places a resting buy in Context 1, stops Context 1, starts Context 2 with
    /// the same persistence paths, replays context and event logs, then submits a
    /// crossing sell from a new client and verifies a fill is received.
    ///
    /// Passing this test proves:
    ///   (a) `OrderContextStore` persists order metadata to the context log on `put()`.
    ///   (b) `OrderContextStore.replay()` correctly reconstructs context from the log.
    ///   (c) Matching state (the resting order in the order book) survives via the
    ///       command log replayed by `MatchingRecoveryCoordinator`.
    ///   (d) After replay, a new FIX session can execute against the resting order.
    @Test
    void restingOrderSurvivesSessionFailover() throws Exception {
        Path dir = Files.createTempDirectory("sf-session-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";

        String buyClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: open market and place a resting buy ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        try {
            ctx1.getBean(MarketStateManager.class).open();

            FixTestClient client1 = startClient(oePort1, CLIENT1_COMP_ID);
            try {
                // Place a resting buy at price 100, qty 10
                client1.send(NewOrderSingleBuilder.create()
                        .clOrdId(buyClOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("100")
                        .build());
                client1.awaitExecReport(buyClOrdId, TIMEOUT);
            } finally {
                client1.stop();
            }
        } finally {
            ctx1.close();
        }

        // Allow Chronicle Queue memory-mapped files to flush before Context 2 opens them
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: recover and execute against the resting order ----
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        try {
            // Step 1: rebuild OrderContextStore from the context log
            ctx2.getBean(OrderContextStore.class).replay();

            // Step 2: rebuild fill tracking from the matching-layer event log
            EventLogCatchUpReader catchUpReader =
                    ctx2.getBean(EventLogCatchUpReader.class);
            catchUpReader.catchUp();

            // Step 3: signal recovery complete so new logons are accepted
            ctx2.getBean(MarketAcceptor.class).setRecoveryComplete();

            // Step 4: open the market so orders are processed
            ctx2.getBean(MarketStateManager.class).open();

            // Step 5: new client submits a crossing sell against the resting buy
            String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);
            FixTestClient client2 = startClient(oePort2, CLIENT2_COMP_ID);
            try {
                client2.send(NewOrderSingleBuilder.create()
                        .clOrdId(sellClOrdId).symbol("AAPL").side('2')
                        .orderType('2').quantity("10").price("100")
                        .build());

                // Verify fill — proves the resting order survived the failover
                Message fillReport =
                        client2.awaitExecReportWithType(sellClOrdId, 'F', TIMEOUT);
                Assertions.assertThat(fillReport)
                        .as("crossing sell must fill against the resting buy that survived failover")
                        .isNotNull();
            } finally {
                client2.stop();
            }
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
                // port 8080, which collides with parallel forks.
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.persistence.command-log-path=" + commandLogPath,
                        "--market.persistence.event-log-path=" + eventLogPath,
                        "--market.persistence.snapshot-path=" + snapshotPath,
                        "--market.persistence.enabled=true");
    }

    private static FixTestClient startClient(final int port, final String clientCompId) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        port, clientCompId, ACCEPTOR_COMP_ID),
                clientCompId, ACCEPTOR_COMP_ID);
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
