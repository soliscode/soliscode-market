package com.soliscode.market.test;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestExecutionListeners;

import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

/// JUnit 5 abstract base class for Phase 1 system tests.
///
/// Manages the Spring Boot application context lifecycle, random port wiring,
/// and FIX client lifecycle for Topology A (single-process, InProcessTransport,
/// no persistence).
///
/// All subclasses share a single Spring application context and a single set
/// of FIX test clients (CLIENT1 + MDCLIENT1). The clients are created once on
/// first use and reused across all test classes to avoid QFJ session state
/// issues from repeated connect/disconnect cycles.
///
/// T-0381: if the shared clients cannot be rebuilt against the venue (it no longer takes logons),
/// the failure is kept. Every later test of the class then fails at once with that cause instead
/// of waiting for a logon of its own, and [SharedVenueRecoveryListener] marks the context dirty
/// after the class, so the next class boots a new venue.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles("topology-a")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestExecutionListeners(listeners = SharedVenueRecoveryListener.class,
        mergeMode = TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
public abstract class TopologyASystemTest {

    /// Session-layer OE engine inbound stream ID — see T-0129 slice 4c2b /
    /// `SessionArtioLibraryConfiguration.OE_INBOUND_STREAM_ID`. Test
    /// libraries must match the engine's stream IDs to connect over IPC.
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Session-layer DC engine stream IDs — `SessionArtioLibraryConfiguration
    /// .DC_INBOUND_STREAM_ID` / `DC_OUTBOUND_STREAM_ID` (T-0129 slice 4c2f).
    private static final int DC_INBOUND_STREAM_ID  = 15;
    private static final int DC_OUTBOUND_STREAM_ID = 16;

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 test-harness migration (2/2) — Artio sibling of
    /// [#orderEntryClient], runs alongside the QFJ client during the
    /// per-test migration period. Identity is `ARTIOCLIENT1/MARKET`
    /// (configured in `application-topology-a.yml` Firm Alpha) to avoid
    /// QFJ's process-global session-registry collision with `CLIENT1`.
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 MD-client foundation — Artio sibling of [#marketDataClient],
    /// runs alongside the QFJ MD client during the per-test migration
    /// period. Identity `ARTIOMDCLIENT1/MARKET` (configured in
    /// `application-topology-a.yml` infrastructure sessions list).
    protected ArtioMarketDataTestClient artioMarketDataClient;

    /// T-0129 slice 4c2h — venue acceptor used to wait for the Artio
    /// side's `onSessionAcquired` callback to complete before tests
    /// fire any application messages on freshly-started additional
    /// clients.
    @Autowired(required = false)
    private @Nullable ArtioMarketAcceptor artioMarketAcceptor;

    /// T-0131 test-harness migration (2/2) — captured here so the
    /// `additionalArtioOrderEntryClient` helper can pin every new
    /// `ArtioFixTestClient` to the venue's embedded MediaDriver.
    @Autowired(required = false)
    private @Nullable MediaDriver autowiredMediaDriver;

    /// T-0208: the venue's context, for [ArtioVenueSessions] waits on freshly started clients.
    private org.springframework.context.@Nullable ConfigurableApplicationContext venueContext;

    /// Per-method registry of Artio clients spawned by
    /// [#additionalArtioOrderEntryClient]; stopped on `@AfterEach` to
    /// keep the FIX session free for the next test.
    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
            new CopyOnWriteArrayList<>();

    /// T-0034 / ADR-034 — per-method registry of extra MD clients spawned by
    /// [#additionalFixtMarketDataClient]; stopped on `@AfterEach`.
    private final CopyOnWriteArrayList<ArtioMarketDataTestClient> additionalMdClients =
            new CopyOnWriteArrayList<>();

    /// Creates a TopologyASystemTest.
    protected TopologyASystemTest() {}

    /// Shared port holder — allocated once per JVM, guaranteeing all subclasses
    /// contribute identical values to `@DynamicPropertySource` and thus
    /// share the same cached Spring application context.
    private static final class SharedPorts {
        static final int OE_PORT = SharedPortAllocator.allocate();
        static final int MD_PORT = SharedPortAllocator.allocate();
        static final int DC_PORT = SharedPortAllocator.allocate();
        static final String DC_STORE_PATH =
                System.getProperty("java.io.tmpdir")
                + java.io.File.separator + "market-test-dc-store-"
                + ProcessHandle.current().pid() + "-" + System.nanoTime();

        static String dcStorePath() {
            return DC_STORE_PATH;
        }
    }

    /// Shared FIX client holder — created once per JVM on first access.
    /// All test classes share these clients to avoid QFJ session state issues
    /// from repeated connect/disconnect with the same CompID pair.
    private static final class SharedClients {
        static volatile @Nullable FixTestClient orderEntryClient;
        static volatile @Nullable MarketDataTestClient marketDataClient;
        /// T-0131 test-harness migration (2/2) — Artio sibling of
        /// `orderEntryClient`. Identity `ARTIOCLIENT1/MARKET` (configured
        /// in topology-a Firm Alpha) so it coexists with the QFJ-side
        /// CLIENT1 during the per-test migration period.
        static volatile @Nullable ArtioFixTestClient artioOrderEntryClient;
        /// T-0131 MD-client foundation — Artio sibling of
        /// `marketDataClient`. Identity `ARTIOMDCLIENT1/MARKET` (configured
        /// in topology-a infrastructure sessions list).
        static volatile @Nullable ArtioMarketDataTestClient artioMarketDataClient;
        /// T-0155: identity of the Spring context this bundle was built
        /// against. The bundle is fork-lifetime static, but contexts are not —
        /// the TestContext cache can evict and rebuild a context (notably on
        /// surefire reruns), closing the engine every cached client points at.
        /// Detect the swap via the per-context `Environment` bean and rebuild.
        static volatile @Nullable Environment boundEnv;

        static volatile boolean initialized = false;

        /// T-0381: the context against which the clients last failed to be built, and why. Set by
        /// a failed build, cleared by [#takeFailed] after the class.
        static volatile @Nullable Environment failedEnv;
        static volatile @Nullable String failure;

        // The bound context is told apart by its Environment bean's identity (T-0155), not its value.
        @SuppressWarnings("ReferenceEquality")
        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager,
                final MediaDriver mediaDriver,
                final org.springframework.context.ConfigurableApplicationContext ctx) {
            String failed = failure;
            if (failedEnv == env && failed != null) {
                throw new IllegalStateException("The shared clients could not be built against the Topology-A "
                        + "venue earlier in this class, so this test was not run; the venue is replaced after the "
                        + "class (T-0381). The earlier failure: " + failed);
            }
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
                stopClients();
                initialized = false;
            }
            try {
                build(env, marketStateManager, mediaDriver, ctx);
            } catch (final RuntimeException e) {
                // T-0381: the clients could not be built; keep the cause for the rest of the class.
                stopClients();
                failedEnv = env;
                failure = e.toString();
                throw e;
            }
        }

        private static void build(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager,
                final MediaDriver mediaDriver,
                final org.springframework.context.ConfigurableApplicationContext ctx) {
            marketStateManager.open();

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient(
                    "localhost", oePort, "CLIENT1", "MARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient(
                    "localhost", mdPort, "MDCLIENT1", "MARKET");
            marketDataClient.start();

            // T-0139: lease unique, never-reused pooled CompIDs (registered at
            // runtime for OE; MD needs none) so parallel/reuseForks runs never
            // collide on a fixed CompID. The OE engine pins stream IDs 13/14.
            artioOrderEntryClient = PooledArtioClientSupport.startOeClient(
                    "localhost", oePort, "ARTIOAPOOLOE", "MARKET",
                    mediaDriver.aeronDirectoryName(),
                    OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, ctx);

            artioMarketDataClient = PooledArtioClientSupport.startMdClient(
                    "localhost", mdPort, "ARTIOAPOOLMD", "MARKET",
                    mediaDriver.aeronDirectoryName(), ctx);

            boundEnv = env;
            initialized = true;
        }

        /// Stops every shared client, best effort: the engine behind it may already be gone.
        private static void stopClients() {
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
        }

        /// T-0381: whether the clients failed to be built against `env`; clears the record.
        ///
        /// @param env the context's environment
        /// @return `true` if the context's venue no longer takes logons
        // The context is told apart by its Environment bean's identity (T-0155), not its value.
        @SuppressWarnings("ReferenceEquality")
        static synchronized boolean takeFailed(final Environment env) {
            if (failedEnv != env) {
                return false;
            }
            failedEnv = null;
            failure = null;
            return true;
        }
    }

    /// T-0381: whether the shared clients failed to be built against the context whose
    /// environment is `env`, clearing the record; [SharedVenueRecoveryListener] then replaces it.
    ///
    /// @param env the context's environment
    /// @return `true` if the context's venue no longer takes logons
    static boolean takeFailedVenue(final Environment env) {
        return SharedClients.takeFailed(env);
    }

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", () -> SharedPorts.OE_PORT);
        registry.add("market.market-data.port", () -> SharedPorts.MD_PORT);
        registry.add("market.drop-copy.port", () -> SharedPorts.DC_PORT);
        // Per-JVM-run unique directory for the drop-copy FileStore so stale
        // seqnum files from prior test runs never leak into this JVM.
        // AC-DC-06 relies on persistent seqnums within one test method.
        registry.add("market.drop-copy.store-path", SharedPorts::dcStorePath);
        registry.add("market.transport.type", () -> "IN_PROCESS");
        registry.add("market.persistence.enabled", () -> "false");
        registry.add("market.metrics.enabled", () -> "false");
    }

    @BeforeEach
    void ensureClients(
            final @Autowired Environment env,
            final @Autowired com.soliscode.market.session.MarketStateManager marketStateManager,
            final @Autowired MediaDriver mediaDriver,
            final @Autowired org.springframework.context.ConfigurableApplicationContext ctx,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver, ctx);
        this.venueContext = ctx;
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        this.artioOrderEntryClient = Objects.requireNonNull(SharedClients.artioOrderEntryClient);
        this.artioMarketDataClient = Objects.requireNonNull(SharedClients.artioMarketDataClient);

        // Reset all matching and session state between test methods
        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
    }

    /// Creates an additional order entry client for multi-session tests.
    /// The target CompID must be registered in the test YAML sessions list.
    ///
    /// Callers are responsible for calling `stop()` on the returned
    /// client in `@AfterEach` to free the QFJ session for reuse.
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID)
    ///
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        FixTestClient client = new FixTestClient(
                "localhost", SharedPorts.OE_PORT, senderCompId, "MARKET");
        client.start();
        waitForVenueSessionRegistered("MARKET", senderCompId);
        return client;
    }

    /// T-0131 test-harness migration (2/2) — Artio sibling of
    /// [#additionalOrderEntryClient]. Constructs the client with the
    /// venue's embedded `MediaDriver` directory so the `FixLibrary`
    /// connects over IPC, starts it, and waits for the venue's
    /// `onSessionAcquired` to complete via `waitForVenueSessionRegistered`.
    /// The returned client is tracked in `additionalArtioClients` and
    /// stopped automatically in `@AfterEach` so test cases don't have to
    /// manage their own teardown (different from the QFJ-side helper).
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID
    ///                     such as `ARTIOCLIENT2` / `ARTIOCLIENT3`)
    ///
    /// @return a started [ArtioFixTestClient]
    protected ArtioFixTestClient additionalArtioOrderEntryClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.OE_PORT, senderCompId, "MARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        waitForVenueSessionRegistered("MARKET", senderCompId);
        additionalArtioClients.add(client);
        return client;
    }

    /// Stops Artio clients spawned by [#additionalArtioOrderEntryClient]
    /// during the previous test method.
    @AfterEach
    void stopAdditionalArtioClients() {
        for (final ArtioFixTestClient client : additionalArtioClients) {
            try {
                client.stop();
            } catch (final RuntimeException e) {
                // Best-effort teardown; the next test re-creates as needed.
            }
        }
        additionalArtioClients.clear();
        for (final ArtioMarketDataTestClient client : additionalMdClients) {
            try {
                client.stop();
            } catch (final RuntimeException e) {
                // Best-effort teardown; the next test re-creates as needed.
            }
        }
        additionalMdClients.clear();
    }

    /// T-0034 / ADR-034 — spins up an extra market-data client that logs on with
    /// the **FIXT.1.1** session layer and the given `DefaultApplVerID (1137)`,
    /// pinned to the venue's embedded `MediaDriver`. The `senderCompId` MUST be
    /// mapped to a FIXT.1.1 dialect plugin in the active profile
    /// (`market.md-fix.dialects.<senderCompId>`) so the venue's
    /// `MdLogonAuthenticationStrategy` negotiates the version. The client is
    /// tracked and stopped on `@AfterEach`.
    ///
    /// @param senderCompId    the FIXT.1.1 client's SenderCompID (a configured
    ///                        FIXT dialect mapping)
    /// @param defaultApplVerId the `DefaultApplVerID` value (e.g. `"9"` for FIX 5.0 SP2)
    /// @return a started FIXT.1.1 [ArtioMarketDataTestClient]
    protected ArtioMarketDataTestClient additionalFixtMarketDataClient(
            final String senderCompId, final String defaultApplVerId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioMarketDataTestClient client = new ArtioMarketDataTestClient(
                "localhost", SharedPorts.MD_PORT, senderCompId, "MARKET",
                ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.enableFixt11(defaultApplVerId);
        client.start();
        additionalMdClients.add(client);
        // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
        ArtioVenueSessions.awaitMdAcquired(Objects.requireNonNull(venueContext, "venue context"),
                "MARKET", senderCompId, Duration.ofSeconds(10));
        return client;
    }

    /// T-0131 DC-port Artio sibling — drop-copy helper. The legacy
    /// `dropCopyClient(...)` QFJ helpers were retired alongside the
    /// QuickFIX/J initiator; all live drop-copy tests now use this
    /// Artio-library form. The helper used to be the QFJ `dropCopyClient`.
    /// Connects an [ArtioFixTestClient] to the venue's DC engine using the
    /// engine's pinned stream IDs (15/16, per `SessionArtioLibraryConfiguration
    /// .DC_INBOUND_STREAM_ID`/`DC_OUTBOUND_STREAM_ID`). The spawned client is
    /// tracked alongside the OE-side additional Artio clients and stopped
    /// on `@AfterEach`.
    ///
    /// @param senderCompId the SenderCompID (must match a configured
    ///                      DROP_COPY session, e.g. `ARTIODCCLIENT1`)
    /// @return a started [ArtioFixTestClient] connected to the DC port
    protected ArtioFixTestClient additionalArtioDropCopyClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.DC_PORT, senderCompId, "MARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID);
        client.start();
        waitForVenueSessionRegistered("MARKET", senderCompId);
        additionalArtioClients.add(client);
        return client;
    }

    /// T-0129 slice 4c2h — polls the venue's `ArtioMarketAcceptor`
    /// until the session for (local, remote) has completed
    /// `onSessionAcquired`. QFJ's `awaitLogon` returns when the wire
    /// Logon round-trip completes, but Artio's library asynchronously
    /// acquires the session a few ms later. Tests that fire
    /// application messages immediately after `client.start()` would
    /// otherwise race with venue-side registration.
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
        // Timeout — proceed; the per-acceptor lazy-register in onMessage
        // is a safety net for the first inbound.
    }

    /// Finds a free port by binding a server socket to port 0 and immediately closing it.
    ///
    /// @return a free port number
    protected static int findFreePort() {
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (final java.io.IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
    }
}
