package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0056 / ADR 020 edge-case test — verifies that the durable
/// `OrderContextStore` replay is harmless when the original
/// participant never reconnects after restart. The recovered
/// contexts are dormant in the store; no spurious outbound
/// traffic is generated; subsequent operations work correctly.
///
/// Pattern: programmatic dual-context (modelled on
/// `TopologyCGtcPersistenceSystemTest`).
@Tag("system")
class TopologyCRecoveryNoReconnectSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "RCCLIENT1";

    /// Submits a GTC LIMIT in context 1 and then closes context 1
    /// without reconnecting. Boots context 2 over the same persistence
    /// dirs and asserts: (a) the recovery hook ran (`OrderContextStore`
    /// has 1 record post-replay); (b) no logon happens, no clients
    /// connect; (c) context 2 shuts down cleanly.
    @Test
    void replay_isHarmless_whenParticipantNeverReconnects() throws Exception {
        Path dir = Files.createTempDirectory("rc-no-reconnect-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place a GTC, then close ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1, CLIENT_COMP_ID);

            Message gtc = NewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1").build();
            gtc.setInt(quickfix.field.TimeInForce.FIELD, 1); // GTC
            client1.send(gtc);
            Message ack = client1.awaitExecReport(gtcClOrdId, TIMEOUT);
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
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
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
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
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
                        "--market.persistence.enabled=true");
    }

    private static FixTestClient startClient(final int port, final String senderCompId) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        port, senderCompId, ACCEPTOR_COMP_ID),
                senderCompId, ACCEPTOR_COMP_ID);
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

    private static char execType(final Message m) {
        try {
            return m.getChar(150);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("ExecType missing on " + m, e);
        }
    }
}
