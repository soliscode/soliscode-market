package com.soliscode.market.test;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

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

    /// Session-layer OE engine inbound stream ID — T-0129 slice 4c2b.
    /// Artio test libraries must match the engine's stream IDs.
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 — Artio sibling of [#orderEntryClient]. Identity
    /// `ARTIOTBCLIENT1/TBMARKET`.
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 — Artio sibling of [#marketDataClient]. Identity
    /// `ARTIOTBMDCLIENT1/TBMARKET`.
    protected ArtioMarketDataTestClient artioMarketDataClient;

    @Autowired(required = false)
    private @Nullable ArtioMarketAcceptor artioMarketAcceptor;

    @Autowired(required = false)
    private @Nullable MediaDriver autowiredMediaDriver;

    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
            new CopyOnWriteArrayList<>();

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

        static final String ADMIN_BROADCAST =
                System.getProperty("java.io.tmpdir")
                + java.io.File.separator
                + "market-test-b-admin-broadcast-"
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
        static volatile @Nullable ArtioFixTestClient artioOrderEntryClient;
        static volatile @Nullable ArtioMarketDataTestClient artioMarketDataClient;
        /// T-0155: identity of the Spring context this bundle was built
        /// against. The bundle is fork-lifetime static, but contexts are not —
        /// the TestContext cache can evict and rebuild a context (notably on
        /// surefire reruns), closing the engine every cached client points at.
        /// Detect the swap via the per-context `Environment` bean and rebuild.
        static volatile @Nullable Environment boundEnv;

        static volatile boolean initialized = false;

        // The bound context is told apart by its Environment bean's identity (T-0155), not its value.
        @SuppressWarnings("ReferenceEquality")
        static synchronized void ensureStarted(
                final Environment env,
                final com.soliscode.market.session.MarketStateManager
                        marketStateManager,
                final MediaDriver mediaDriver,
                final org.springframework.context.ConfigurableApplicationContext ctx) {
            if (initialized && boundEnv == env) {
                // T-0157 interim mitigation: the shared session can die
                // mid-fork with heartbeats still flowing (the moving-wedge
                // failure mode). Canary the business path on every lease;
                // on failure fall through to a full bundle rebuild instead
                // of letting every subsequent class in this fork inherit a
                // dead session (52-flake blast radius observed 2026-06-06).
                ArtioFixTestClient oe = artioOrderEntryClient;
                if (oe == null || oe.probeBusinessPath(java.time.Duration.ofSeconds(3))) {
                    return;
                }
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
                if (artioOrderEntryClient != null) {
                try {
                    artioOrderEntryClient.stop();
                } catch (final RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                artioOrderEntryClient = null;
                }
                if (artioMarketDataClient != null) {
                try {
                    artioMarketDataClient.stop();
                } catch (final RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                artioMarketDataClient = null;
                }
                initialized = false;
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
            orderEntryClient = new FixTestClient("localhost",
                            oePort, "TBCLIENT1", "TBMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient("localhost",
                            mdPort, "TBMDCLIENT1", "TBMARKET");
            marketDataClient.start();

            // T-0139: pooled, never-reused CompIDs (OE registered at runtime;
            // MD needs none) so parallel/reuseForks runs never collide.
            artioOrderEntryClient = PooledArtioClientSupport.startOeClient(
                    "localhost", oePort, "ARTIOTBPOOLOE", "TBMARKET",
                    mediaDriver.aeronDirectoryName(),
                    OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, ctx);

            artioMarketDataClient = PooledArtioClientSupport.startMdClient(
                    "localhost", mdPort, "ARTIOTBPOOLMD", "TBMARKET",
                    mediaDriver.aeronDirectoryName(), ctx);

            boundEnv = env;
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
        registry.add("market.admin.broadcast.log-path",
                () -> SharedPorts.ADMIN_BROADCAST);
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
            final @Autowired MediaDriver mediaDriver,
            final @Autowired org.springframework.context.ConfigurableApplicationContext ctx,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService
                    testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver, ctx);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        this.artioOrderEntryClient = Objects.requireNonNull(SharedClients.artioOrderEntryClient);
        this.artioMarketDataClient = Objects.requireNonNull(SharedClients.artioMarketDataClient);

        // Reset matching and session state between test methods
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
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
        FixTestClient client = new FixTestClient("localhost",
                        SharedPorts.OE_PORT, senderCompId, "TBMARKET");
        client.start();
        return client;
    }

    /// T-0131 — Artio sibling of [#additionalOrderEntryClient]. Spawned
    /// clients are tracked and stopped on `@AfterEach`.
    ///
    /// @param senderCompId the SenderCompID (must match a configured
    ///     TargetCompID in the topology-b YAML)
    /// @return a started ArtioFixTestClient
    protected ArtioFixTestClient additionalArtioOrderEntryClient(
            final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.OE_PORT, senderCompId, "TBMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        waitForVenueSessionRegistered("TBMARKET", senderCompId);
        additionalArtioClients.add(client);
        return client;
    }

    @AfterEach
    void stopAdditionalArtioClients() {
        for (final ArtioFixTestClient client : additionalArtioClients) {
            try {
                client.stop();
            } catch (final RuntimeException e) {
                // Best-effort teardown.
            }
        }
        additionalArtioClients.clear();
    }

    private void waitForVenueSessionRegistered(final String senderCompId, final String targetCompId) {
        if (artioMarketAcceptor == null) {
            return;
        }
        Duration timeout = Duration.ofSeconds(5);
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (artioMarketAcceptor.isSessionRegistered(senderCompId, targetCompId)) {
                return;
            }
            try {
                Thread.sleep(5L);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /// Finds a free port by binding a server socket to port 0 and
    /// immediately closing it.
    ///
    /// @return a free port number
    protected static int findFreePort() {
        try (java.net.ServerSocket ss =
                     new java.net.ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (final IOException e) {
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

    /// Returns the admin broadcast queue path for subclass use (T-0189: single-JVM Topology B
    /// publishes the admin broadcast in PRIMARY mode).
    ///
    /// @return the admin broadcast directory path
    protected static String adminBroadcastPath() {
        return SharedPorts.ADMIN_BROADCAST;
    }

    /// Returns the snapshot path for subclass use.
    ///
    /// @return the snapshot directory path
    protected static String snapshotPath() {
        return SharedPorts.SNAPSHOT;
    }
}
