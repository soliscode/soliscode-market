package com.soliscode.market.systemtest;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Programmatic restart harness for persistence-recovery system tests.
///
/// Verifies that the matching-layer order book survives a simulated
/// crash by spinning up a Spring context programmatically (instead of
/// via @SpringBootTest), placing resting orders, closing the context,
/// restarting with the same Chronicle Queue paths, and confirming that
/// the restored book can still match against new orders.
///
/// Uses the "topology-b" + "restart-test" profile combination so
/// TopologyBCConfiguration activates while the session CompIDs are
/// overridden to RCMARKET / RCCLIENT1, avoiding QFJ static-registry
/// collisions with the shared Topology B context (TBMARKET / TBCLIENT1)
/// that runs for all other system tests.
@Tag("system")
class PersistenceRestartSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "RCCLIENT1";

    /// Places a resting buy order in context 1, closes it (simulating
    /// a crash), restarts with the same persistence directories, and
    /// sends a crossing sell in context 2.
    ///
    /// A fill on the sell side proves that MatchingRecoveryCoordinator
    /// replayed the command log and restored the resting buy into the
    /// CLOB during context-2 startup.
    @Test
    void restartMatchingEngine_replaysLog_restoresBook() throws Exception {
        Path dir = Files.createTempDirectory("rc-persist-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";

        String buyClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place resting buy order ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1);

            // Resting buy at price 1: no counter-party at this price,
            // so it rests in the book without filling.
            client1.send(NewOrderSingleBuilder.create()
                    .clOrdId(buyClOrdId)
                    .symbol("AAPL")
                    .side('1')
                    .orderType('2')
                    .quantity("10")
                    .price("1")
                    .build());
            client1.awaitExecReport(buyClOrdId, TIMEOUT); // New ack
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close(); // triggers destroyMethod="stop"/"close" in reverse init order
        }

        // Allow Chronicle Queue memory-mapped files to flush and release
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: recovery should replay the buy ----
        String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();

        // Same commandLogPath / eventLogPath / snapshotPath as context 1.
        // MatchingRecoveryCoordinator.recover() replays the buy command.
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(oePort2);

            // Crossing sell at price 1 hits the recovered resting buy.
            client2.send(NewOrderSingleBuilder.create()
                    .clOrdId(sellClOrdId)
                    .symbol("AAPL")
                    .side('2')
                    .orderType('2')
                    .quantity("10")
                    .price("1")
                    .build());

            // Fill on the sell side proves the book was recovered.
            // (The buy-side fill is silently dropped by the session layer
            // because the original buy's sessionId is absent from context 2's
            // active-session map -- that is expected; only the sell client is
            // connected to context 2.)
            Message fill = client2.awaitExecReportWithType(
                    sellClOrdId, 'F', TIMEOUT);
            assertThat(fill)
                    .isFill()
                    .hasClOrdId(sellClOrdId)
                    .hasCumQty(new BigDecimal("10"))
                    .hasLeavesQty(BigDecimal.ZERO);
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        // Use command-line arg form (--key=value) so these override the YAML
        // defaults (SpringApplicationBuilder.properties() sets lowest-priority
        // defaults and is overridden by profile YAML files).
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                // T-0049: explicitly disable the auto-detected web
                // server. The test is FIX-only; without this, Spring
                // Boot starts an embedded Tomcat on the default port
                // 8080, which collides with parallel forks.
                .web(org.springframework.boot.WebApplicationType.NONE)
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

    private static int findFreePort() {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
    }
}
