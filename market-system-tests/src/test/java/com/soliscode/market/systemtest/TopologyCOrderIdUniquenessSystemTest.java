package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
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
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.OrderID;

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
/// Pre-T-0057 this test would fail: the per-`SessionHandler`
/// `orderCounter` resets to 0 on every process startup, and the
/// process-local `sessionIdCounter` re-issues the same low-16 bits, so
/// the very first `orderId` in context 2 (`(1 << 48) | 1`) collides
/// with the first `orderId` in context 1. Post-T-0057 the
/// `OrderIdAllocator`'s persistent forward-buffered counter ensures
/// every counter value issued by context 2 is strictly greater than
/// every counter value issued by context 1, so no `orderId` collides
/// across the two processes.
@Tag("system")
class TopologyCOrderIdUniquenessSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "RCCLIENT1";

    @Test
    void should_issueDisjointOrderIds_acrossProcessRestart() throws Exception {
        Path dir = Files.createTempDirectory("oc-orderid-uniqueness-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        Set<String> ctx1OrderIds = new HashSet<>();
        Set<String> ctx2OrderIds = new HashSet<>();
        int n = 5;
        int m = 5;

        // ---- Context 1: submit N orders, capture their orderIds ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1);
            for (int i = 0; i < n; i++) {
                String clOrdId = "C1-" + UUID.randomUUID().toString().substring(0, 8);
                client1.send(NewOrderSingleBuilder.create()
                        .clOrdId(clOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("1").build());
                Message report = client1.awaitExecReport(clOrdId, TIMEOUT);
                ctx1OrderIds.add(orderId(report));
            }
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: submit M orders, capture their orderIds ----
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(oePort2);
            for (int i = 0; i < m; i++) {
                String clOrdId = "C2-" + UUID.randomUUID().toString().substring(0, 8);
                client2.send(NewOrderSingleBuilder.create()
                        .clOrdId(clOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("1").build());
                Message report = client2.awaitExecReport(clOrdId, TIMEOUT);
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

    private static String orderId(final Message m) {
        try {
            return m.getString(OrderID.FIELD);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("OrderID (tag 37) missing on " + m, e);
        }
    }
}
