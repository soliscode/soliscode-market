package com.soliscode.market.test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// JUnit 5 abstract base class for Topology B system tests.
///
/// Starts a single Spring Boot application context with persistence
/// enabled (`topology-b` profile, `MULTI_PROCESS_LOCAL` topology).
/// Unlike Topology A, matching events are written to a Chronicle Queue
/// event log and commands are persisted to a command log, enabling
/// crash-recovery testing.
///
/// The single-context model mirrors Topology B on a single host where
/// session and matching layers share the same JVM and local
/// filesystem. Dual-context (separate session and matching JVMs) is
/// the Topology C model tested separately.
///
/// Spring annotations are confined to this test-support module and
/// never appear in production domain modules.
///
/// ## Lifecycle
///
/// 1. `@DynamicPropertySource` -- sets persistence paths to
///    per-JVM temp directories and allocates free ports.
/// 2. Spring Boot starts the context with `topology-b` profile.
/// 3. `@BeforeEach` -- connects FIX test clients on first use.
/// 4. Test methods run against `orderEntryClient` and
///    `marketDataClient`.
/// 5. Context is closed by Spring Boot test support after all tests.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles("topology-b")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class TopologyBSystemTest {

    /// Temporary directory for persistence files (Chronicle Queue
    /// logs, snapshots). Shared across all tests in the class.
    @TempDir
    protected static Path persistenceDir = Path.of(System.getProperty("java.io.tmpdir"));

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// Creates a TopologyBSystemTest.
    protected TopologyBSystemTest() {}

    /// Shared port holder -- allocated once per JVM, guaranteeing
    /// all subclasses contribute identical values to
    /// `@DynamicPropertySource` and thus share the same cached
    /// Spring application context.
    private static final class SharedPorts {
        static final int OE_PORT = SharedPortAllocator.allocate();
        static final int MD_PORT = SharedPortAllocator.allocate();
        static final int DC_PORT = SharedPortAllocator.allocate();
        static final String DC_STORE_PATH =
                System.getProperty("java.io.tmpdir")
                + java.io.File.separator
                + "market-test-b-dc-store-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        static final String COMMAND_LOG =
                System.getProperty("java.io.tmpdir")
                + java.io.File.separator
                + "market-test-b-commands-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        static final String EVENT_LOG =
                System.getProperty("java.io.tmpdir")
                + java.io.File.separator
                + "market-test-b-events-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();
        static final String SNAPSHOT =
                System.getProperty("java.io.tmpdir")
                + java.io.File.separator
                + "market-test-b-snapshots-"
                + ProcessHandle.current().pid()
                + "-" + System.nanoTime();

        static String dcStorePath() {
            return DC_STORE_PATH;
        }

        static String commandLogPath() {
            return COMMAND_LOG;
        }

        static String eventLogPath() {
            return EVENT_LOG;
        }

        static String snapshotPath() {
            return SNAPSHOT;
        }
    }

    /// Shared FIX client holder -- created once per JVM on first
    /// access. All test classes share these clients to avoid QFJ
    /// session state issues from repeated connect/disconnect with
    /// the same CompID pair.
    private static final class SharedClients {
        static volatile @Nullable FixTestClient orderEntryClient;
        static volatile @Nullable MarketDataTestClient marketDataClient;
        static volatile boolean initialized = false;

        static synchronized void ensureStarted(
                final Environment env,
                final com.soliscode.market.session.MarketStateManager
                        marketStateManager) {
            if (initialized) {
                return;
            }
            marketStateManager.open();

            int oePort = env.getRequiredProperty(
                    "market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty(
                    "market.market-data.port", Integer.class);

            // TBCLIENT1/TBMDCLIENT1/TBMARKET CompIDs (not CLIENT1/MDCLIENT1/MARKET)
            // so this harness coexists in the same JVM as TopologyASystemTest,
            // which uses the unprefixed names. QFJ's global static session
            // registry is keyed on (FIXVersion, SenderCompID, TargetCompID);
            // colliding keys across contexts cause every TopologyA-base class
            // that runs after this one to fail with `SessionNotFound` once a
            // TopologyB context closes and evicts the shared entries.
            orderEntryClient = new FixTestClient(
                    FixTestClient.buildInitiatorSettings(
                            oePort, "TBCLIENT1", "TBMARKET"),
                    "TBCLIENT1", "TBMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(
                            mdPort, "TBMDCLIENT1", "TBMARKET"),
                    "TBMDCLIENT1", "TBMARKET");
            marketDataClient.start();

            initialized = true;
        }
    }

    @DynamicPropertySource
    static void configureProperties(
            final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port",
                () -> SharedPorts.OE_PORT);
        registry.add("market.market-data.port",
                () -> SharedPorts.MD_PORT);
        registry.add("market.drop-copy.port",
                () -> SharedPorts.DC_PORT);
        registry.add("market.drop-copy.store-path",
                SharedPorts::dcStorePath);
        registry.add("market.persistence.enabled",
                () -> "true");
        registry.add("market.persistence.command-log-path",
                SharedPorts::commandLogPath);
        registry.add("market.persistence.event-log-path",
                SharedPorts::eventLogPath);
        registry.add("market.persistence.snapshot-path",
                SharedPorts::snapshotPath);
        registry.add("market.transport.type",
                () -> "SOCKET");
        registry.add("market.metrics.enabled",
                () -> "false");
    }

    @BeforeEach
    void ensureClients(
            final @Autowired Environment env,
            final @Autowired com.soliscode.market.session
                    .MarketStateManager marketStateManager,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService
                    testResetService) {
        SharedClients.ensureStarted(env, marketStateManager);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);

        // Reset matching and session state between test methods
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    /// Creates an additional order entry client for multi-session
    /// tests. The target CompID must be registered in the test YAML
    /// sessions list.
    ///
    /// Callers are responsible for calling `stop()` on the returned
    /// client in `@AfterEach` to free the QFJ session for reuse.
    ///
    /// @param senderCompId the SenderCompID (must match a configured
    ///     TargetCompID)
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(
            final String senderCompId) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        SharedPorts.OE_PORT, senderCompId,
                        "TBMARKET"),
                senderCompId, "TBMARKET");
        client.start();
        return client;
    }

    /// Creates a drop-copy client that connects to the dedicated DC
    /// port.
    ///
    /// @param senderCompId the SenderCompID for the drop-copy client
    /// @return a started FixTestClient connected to the drop-copy
    ///     port
    protected FixTestClient dropCopyClient(final String senderCompId) {
        return dropCopyClient(senderCompId, true);
    }

    /// Overload that lets callers disable `ResetOnLogon`.
    ///
    /// @param senderCompId the SenderCompID for the drop-copy client
    /// @param resetOnLogon whether to reset sequence numbers on logon
    /// @return a started FixTestClient connected to the drop-copy
    ///     port
    protected FixTestClient dropCopyClient(
            final String senderCompId, final boolean resetOnLogon) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        SharedPorts.DC_PORT, senderCompId,
                        "TBMARKET", resetOnLogon),
                senderCompId, "TBMARKET");
        client.start();
        return client;
    }

    /// Finds a free port by binding a server socket to port 0 and
    /// immediately closing it.
    ///
    /// @return a free port number
    protected static int findFreePort() {
        try (java.net.ServerSocket ss =
                     new java.net.ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException(
                    "Failed to find free port", e);
        }
    }

    /// Returns the command log path for subclass use (e.g.,
    /// verifying persistence files).
    ///
    /// @return the command log directory path
    protected static String commandLogPath() {
        return SharedPorts.COMMAND_LOG;
    }

    /// Returns the event log path for subclass use.
    ///
    /// @return the event log directory path
    protected static String eventLogPath() {
        return SharedPorts.EVENT_LOG;
    }

    /// Returns the snapshot path for subclass use.
    ///
    /// @return the snapshot directory path
    protected static String snapshotPath() {
        return SharedPorts.SNAPSHOT;
    }
}
