package com.soliscode.market.test;

import java.io.File;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// JUnit 5 abstract base class for the Feature 026 incremental market-data
/// feed perf tests on **Topology B** (T-0079). The Topology A peer is
/// `IncrementalTopologyASystemTest`.
///
/// Topology B vs A in this scaffold:
///
///   - **Transport between session and matching**: SOCKET (Topology A uses
///     IN_PROCESS / JCTools SPSC queues). The order-entry hot path therefore
///     includes SBE-encoded command serialisation, TCP send, accept, and
///     decode on the matching side — the IPC cost that Topology A skips.
///   - **Persistence**: enabled. Each accepted command is sequenced to a
///     Chronicle Queue command log and each emitted event to a Chronicle
///     Queue event log before being routed back to the session layer. This
///     adds durable-write cost to the same hot path.
///   - **Same Spring context, same JVM**: matches the task suggestion
///     ("single-JVM-multi-context for the perf measurement to keep test
///     runtime bounded"). GC isolation across processes is not exercised
///     — that's the recorded caveat in `performance-targets.md` §9.
///
/// CompIDs (`IBMARKET`, `IBCLIENT1`, `MDIBCLIENT1`) are distinct from the
/// `IMARKET` / `ICLIENT1` / `MDICLIENT1` set used by Topology A perf tests
/// so the QuickFIX/J global session registry does not collide when both
/// contexts run in the same Maven failsafe fork.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-b", "topology-b-incremental"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class IncrementalTopologyBSystemTest {

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// Creates an IncrementalTopologyBSystemTest.
    protected IncrementalTopologyBSystemTest() {}

    /// Lazily-allocated ports so the bind window between `ServerSocket.close()`
    /// and the QFJ acceptor's bind is small even when many test classes load
    /// sequentially. The matching-side socket transport port is bound at boot
    /// from the same `transport.bind-port` property the production wiring
    /// reads.
    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;
        private static volatile int transportPortValue = -1;

        static synchronized int oePort() {
            if (oePortValue < 0) {
                oePortValue = SharedPortAllocator.allocate();
            }
            return oePortValue;
        }

        static synchronized int mdPort() {
            if (mdPortValue < 0) {
                mdPortValue = SharedPortAllocator.allocate();
            }
            return mdPortValue;
        }

        static synchronized int transportPort() {
            if (transportPortValue < 0) {
                transportPortValue = SharedPortAllocator.allocate();
            }
            return transportPortValue;
        }
    }

    private static final class SharedPaths {
        static final String ADMIN_BROADCAST =
                System.getProperty("java.io.tmpdir")
                + File.separator
                + "market-test-ib-admin-broadcast-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        static final String COMMAND_LOG =
                System.getProperty("java.io.tmpdir")
                + File.separator
                + "market-test-ib-commands-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        static final String EVENT_LOG =
                System.getProperty("java.io.tmpdir")
                + File.separator
                + "market-test-ib-events-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        static final String SNAPSHOT =
                System.getProperty("java.io.tmpdir")
                + File.separator
                + "market-test-ib-snapshots-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
    }

    private static final class SharedClients {
        static volatile @Nullable FixTestClient orderEntryClient;
        static volatile @Nullable MarketDataTestClient marketDataClient;
        /// T-0155: identity of the Spring context this bundle was built
        /// against. The bundle is fork-lifetime static, but contexts are not —
        /// the TestContext cache can evict and rebuild a context (notably on
        /// surefire reruns), closing the engine every cached client points at.
        /// Detect the swap via the per-context `Environment` bean and rebuild.
        static volatile @Nullable Environment boundEnv;

        static volatile boolean initialized;

        // boundEnv == env: the same Spring environment object, not an equal one, says the shared
        // session belongs to this context.
        @SuppressWarnings("ReferenceEquality")
        static synchronized void ensureStarted(final Environment env) {
            if (initialized && boundEnv == env) {
                return;
            }
            if (initialized) {
                // T-0155: context rebuilt — stop the stale clients bound to the
                // closed engine and fall through to a fresh bundle.
                if (orderEntryClient != null) {
                try {
                    orderEntryClient.stop();
                } catch (final RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                orderEntryClient = null;
                }
                if (marketDataClient != null) {
                try {
                    marketDataClient.stop();
                } catch (final RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                marketDataClient = null;
                }
                initialized = false;
            }

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient("localhost", oePort, "IBCLIENT1", "IBMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient("localhost",
                            mdPort, "MDIBCLIENT1", "IBMARKET");
            marketDataClient.start();

            boundEnv = env;
            initialized = true;
        }
    }

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
        registry.add("market.transport.bind-port", SharedPorts::transportPort);
        registry.add("market.persistence.command-log-path", () -> SharedPaths.COMMAND_LOG);
        registry.add("market.persistence.event-log-path", () -> SharedPaths.EVENT_LOG);
        registry.add("market.admin.broadcast.log-path", () -> SharedPaths.ADMIN_BROADCAST);
        registry.add("market.persistence.snapshot-path", () -> SharedPaths.SNAPSHOT);
        registry.add("market.metrics.enabled", () -> "false");
    }

    @BeforeEach
    void ensureClients(
            final @Autowired Environment env,
            final @Autowired com.soliscode.market.session.MarketStateManager marketStateManager,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);

        if (testResetService != null) {
            testResetService.resetAll();
        }

        // Topology B `@DirtiesContext(AFTER_CLASS)` rebuilds the Spring context
        // for each subclass. The fresh `MarketStateManager` defaults to closed
        // and must be opened so each test method sees `CONTINUOUS` trading.
        marketStateManager.open();

        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }
}
