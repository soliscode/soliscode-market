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
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles("topology-a")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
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

    /// Per-method registry of Artio clients spawned by
    /// [#additionalArtioOrderEntryClient]; stopped on `@AfterEach` to
    /// keep the FIX session free for the next test.
    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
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
        static volatile boolean initialized = false;

        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager,
                final MediaDriver mediaDriver) {
            if (initialized) {
                return;
            }
            marketStateManager.open();

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient(
                    FixTestClient.buildInitiatorSettings(oePort, "CLIENT1", "MARKET"),
                    "CLIENT1", "MARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "MDCLIENT1", "MARKET"),
                    "MDCLIENT1", "MARKET");
            marketDataClient.start();

            // T-0131 test-harness migration (2/2): bring up the Artio
            // sibling client on the same OE port, identity ARTIOCLIENT1.
            // The Aeron directory must match the venue's embedded
            // MediaDriver so the FixLibrary connects over IPC; the OE
            // engine pins to stream IDs 13/14 (T-0129 slice 4c2b) so the
            // library must match.
            ArtioFixTestClient artioClient = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOCLIENT1", "MARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            artioClient.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            artioClient.start();
            artioOrderEntryClient = artioClient;

            // T-0131 MD-client foundation: bring up the Artio MD sibling on
            // the same MD port, identity ARTIOMDCLIENT1. The MD engine uses
            // Artio default stream IDs (1/2) per
            // `ArtioInfrastructureConfiguration.artioFixEngine`, so no
            // libraryStreamIds override is needed.
            ArtioMarketDataTestClient artioMdClient = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOMDCLIENT1", "MARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            artioMdClient.start();
            artioMarketDataClient = artioMdClient;

            initialized = true;
        }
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
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver);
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
                FixTestClient.buildInitiatorSettings(SharedPorts.OE_PORT, senderCompId, "MARKET"),
                senderCompId, "MARKET");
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
        for (ArtioFixTestClient client : additionalArtioClients) {
            try {
                client.stop();
            } catch (RuntimeException e) {
                // Best-effort teardown; the next test re-creates as needed.
            }
        }
        additionalArtioClients.clear();
    }

    /// Creates a drop-copy client that connects to the dedicated DC port.
    /// The senderCompId must match a configured DROP_COPY session's TargetCompID.
    ///
    /// @param senderCompId the SenderCompID for the drop-copy client
    /// @return a started FixTestClient connected to the drop-copy port
    protected FixTestClient dropCopyClient(final String senderCompId) {
        return dropCopyClient(senderCompId, /* resetOnLogon */ true);
    }

    /// Overload that lets callers disable `ResetOnLogon` -- required for
    /// the reconnect/resend scenario (AC-DC-06) where the drop-copy client
    /// preserves seqnums so the server can replay missed
    /// `TradeCaptureReport`s from its `FileStore`.
    ///
    /// @param senderCompId the SenderCompID for the drop-copy client
    /// @param resetOnLogon whether to reset sequence numbers on logon
    /// @return a started FixTestClient connected to the drop-copy port
    protected FixTestClient dropCopyClient(final String senderCompId, final boolean resetOnLogon) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        SharedPorts.DC_PORT, senderCompId, "MARKET", resetOnLogon),
                senderCompId, "MARKET");
        client.start();
        waitForVenueSessionRegistered("MARKET", senderCompId);
        return client;
    }

    /// T-0131 DC-port Artio sibling — Artio analogue of [#dropCopyClient].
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
            } catch (InterruptedException e) {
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
        } catch (java.io.IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
    }
}
