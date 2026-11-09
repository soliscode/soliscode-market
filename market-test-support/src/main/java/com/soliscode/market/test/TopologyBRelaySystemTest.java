package com.soliscode.market.test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.MarketDataRelayApplication;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

/// Feature 026 Phase E2a test base class for the real two-process
/// Topology B split.
///
/// Starts **two Spring Boot application contexts in one JVM**:
///
/// 1. `MarketApplication` with profile `topology-b-primary` — hosts
///    matching + session + order-entry FIX acceptor + primary
///    `BookChangeConsumer` publishing `SNAPSHOT` / `EMPTY_SNAPSHOT` /
///    `DELTA` frames to a `ChronicleRelayChannel`. Does NOT host a
///    market-data FIX acceptor.
/// 2. `MarketDataRelayApplication` with profile `topology-b-relay` —
///    tails the same Chronicle Queue directory, routes inbound frames
///    through `RelayFrameDispatcher.onFrame`, and serves a market-data
///    FIX acceptor. Does NOT host matching, session, sequencer, or
///    audit.
///
/// Both contexts share the Chronicle Queue directory via a single
/// `@TempDir`-backed path injected as `RELAY_CHRONICLE_DIR`. Ports are
/// allocated via `SharedPortAllocator` so each context owns its own
/// non-overlapping set.
///
/// Subclasses get two FIX clients:
///
/// - `orderEntryClient` connects to the primary's order-entry FIX port
///   (submits `NewOrderSingle`, receives `ExecutionReport`).
/// - `marketDataClient` connects to the relay's market-data FIX port
///   (subscribes, receives `35=W` and `35=X`).
///
/// Contexts start in `@BeforeAll` and close in `@AfterAll`. FIX clients
/// start lazily on first `@BeforeEach` and stay alive across the class
/// to avoid QFJ session-reset churn.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class TopologyBRelaySystemTest {

    /// Topology B's session-layer Artio OE engine binds streams 13/14
    /// (mirrors TopologyC / IncrementalTopologyA pinning).
    protected static final int OE_INBOUND_STREAM_ID  = 13;
    /// Topology B's session-layer Artio OE engine outbound Aeron stream id.
    protected static final int OE_OUTBOUND_STREAM_ID = 14;

    private static final String SHARED_RELAY_DIR_BASE =
            System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-b-relay-channel-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();

    /// Feature 031 Phase 2: shared admin-broadcast Chronicle Queue path.
    /// Primary writes, relay tails. Additive to Feature 026's relay
    /// channel — these are two distinct Chronicle Queue directories.
    private static final String ADMIN_BROADCAST_DIR_BASE =
            System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-b-admin-broadcast-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();

    private static final class SharedPorts {
        static final int OE_PORT = SharedPortAllocator.allocate();
        static final int MD_PORT = SharedPortAllocator.allocate();
        static final String COMMAND_LOG =
                tmpDir("commands");
        static final String EVENT_LOG =
                tmpDir("events");
        static final String SNAPSHOT =
                tmpDir("snapshots");

        private static String tmpDir(final String tag) {
            return System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-b-relay-" + tag + "-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();
        }
    }

    private static @Nullable ConfigurableApplicationContext primaryContext;
    private static @Nullable ConfigurableApplicationContext relayContext;

    private static volatile @Nullable FixTestClient cachedOrderEntryClient;
    private static volatile @Nullable MarketDataTestClient cachedMarketDataClient;
    private static volatile @Nullable ArtioFixTestClient cachedArtioOrderEntryClient;
    private static volatile @Nullable ArtioMarketDataTestClient cachedArtioMarketDataClient;

    /// Primary's order-entry FIX client — submits orders against the
    /// primary's matching engine.
    protected FixTestClient orderEntryClient;

    /// Relay's market-data FIX client — subscribes to instruments.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 — Artio sibling OE client. Connects to the primary's
    /// session-layer Artio OE engine via the primary context's embedded
    /// MediaDriver.
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 — Artio sibling MD client. Connects to the relay's MD
    /// engine via the relay context's embedded MediaDriver.
    protected ArtioMarketDataTestClient artioMarketDataClient;

    /// Creates a TopologyBRelaySystemTest.
    protected TopologyBRelaySystemTest() {}

    /// Boots both contexts. Two parallel `SpringApplication.run(...)`
    /// calls wouldn't help — they're short enough sequentially and
    /// parallel boot makes startup logs unreadable.
    @BeforeAll
    static void bootContexts() throws Exception {
        Path relayDir = Path.of(SHARED_RELAY_DIR_BASE);
        Files.createDirectories(relayDir);
        Path adminBroadcastDir = Path.of(ADMIN_BROADCAST_DIR_BASE);
        Files.createDirectories(adminBroadcastDir);

        primaryContext = bootPrimary(relayDir, adminBroadcastDir);
        relayContext = bootRelay(relayDir, adminBroadcastDir);

        // Open the primary's session layer so FIX Logon is accepted.
        // MarketStateManager is gated CLOSED at startup — mirrors the
        // TopologyBSystemTest pattern.
        primaryContext.getBean(com.soliscode.market.session.MarketStateManager.class)
                .open();
    }

    @AfterAll
    static void closeContexts() {
        if (cachedOrderEntryClient != null) {
            try { cachedOrderEntryClient.stop(); } catch (final Exception ignore) { /* shutdown */ }
            cachedOrderEntryClient = null;
        }
        if (cachedMarketDataClient != null) {
            try { cachedMarketDataClient.stop(); } catch (final Exception ignore) { /* shutdown */ }
            cachedMarketDataClient = null;
        }
        if (cachedArtioOrderEntryClient != null) {
            try { cachedArtioOrderEntryClient.stop(); } catch (final Exception ignore) { /* shutdown */ }
            cachedArtioOrderEntryClient = null;
        }
        if (cachedArtioMarketDataClient != null) {
            try { cachedArtioMarketDataClient.stop(); } catch (final Exception ignore) { /* shutdown */ }
            cachedArtioMarketDataClient = null;
        }
        if (relayContext != null) {
            relayContext.close();
            relayContext = null;
        }
        if (primaryContext != null) {
            primaryContext.close();
            primaryContext = null;
        }
    }

    @BeforeEach
    void ensureClients() {
        if (cachedOrderEntryClient == null) {
            // BCLIENT1/BMARKET CompIDs (not CLIENT1/MARKET) — this harness
            // coexists in the same JVM as TopologyASystemTest, which uses
            // CLIENT1/MARKET. QFJ's global session registry is keyed on
            // (FIX version, SenderCompID, TargetCompID); colliding keys
            // across contexts cause every TopologyA-base class that runs
            // after this one to see ghost `SessionNotFound` errors once
            // TopologyBRelay's @AfterAll stops its clients and evicts the
            // shared key.
            FixTestClient c = new FixTestClient("localhost",
                            SharedPorts.OE_PORT, "BCLIENT1", "BMARKET");
            c.start();
            cachedOrderEntryClient = c;
        }
        if (cachedMarketDataClient == null) {
            MarketDataTestClient c = new MarketDataTestClient("localhost",
                            SharedPorts.MD_PORT, "BMDCLIENT1", "BMARKET");
            c.start();
            cachedMarketDataClient = c;
        }
        // T-0131 — Artio siblings on the primary's Artio MediaDriver
        // (OE) and the relay's Artio MediaDriver (MD). Each context has
        // its own embedded MediaDriver bean.
        // T-0157 interim mitigation: the shared session can die mid-fork
        // with heartbeats still flowing (the moving-wedge failure mode).
        // Canary the business path on every lease; on failure rebuild the
        // OE client instead of letting every subsequent class in this fork
        // inherit a dead session (52-flake blast radius observed 2026-06-06).
        if (cachedArtioOrderEntryClient != null
                && !cachedArtioOrderEntryClient.probeBusinessPath(java.time.Duration.ofSeconds(3))) {
            try {
                cachedArtioOrderEntryClient.stop();
            } catch (final Exception ignore) {
                // rebuild path — the engine behind it may already be gone
            }
            cachedArtioOrderEntryClient = null;
        }
        if (cachedArtioOrderEntryClient == null) {
            MediaDriver primaryDriver = primaryContext().getBean(MediaDriver.class);
            ArtioFixTestClient c = new ArtioFixTestClient(
                    "localhost", SharedPorts.OE_PORT, "ARTIOBCLIENT1", "BMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    primaryDriver.aeronDirectoryName());
            c.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            c.start();
            cachedArtioOrderEntryClient = c;
        }
        if (cachedArtioMarketDataClient == null) {
            MediaDriver relayDriver = relayContext().getBean(MediaDriver.class);
            ArtioMarketDataTestClient c = new ArtioMarketDataTestClient(
                    "localhost", SharedPorts.MD_PORT, "ARTIOBMDCLIENT1", "BMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    relayDriver.aeronDirectoryName());
            c.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(relayContext(), "BMARKET", "ARTIOBMDCLIENT1",
                    java.time.Duration.ofSeconds(10));
            cachedArtioMarketDataClient = c;
        }
        this.orderEntryClient = Objects.requireNonNull(cachedOrderEntryClient);
        this.marketDataClient = Objects.requireNonNull(cachedMarketDataClient);
        this.artioOrderEntryClient = Objects.requireNonNull(cachedArtioOrderEntryClient);
        this.artioMarketDataClient = Objects.requireNonNull(cachedArtioMarketDataClient);
        this.orderEntryClient.clearCaptured();
        this.marketDataClient.clearCaptured();
        this.artioOrderEntryClient.clearCaptured();
        this.artioMarketDataClient.clearCaptured();
    }

    /// Accessor for subclasses that need the primary context directly
    /// (e.g. autowiring a `TestResetService`, driving matching fills
    /// explicitly).
    ///
    /// @return the primary Spring application context
    protected static ConfigurableApplicationContext primaryContext() {
        return Objects.requireNonNull(primaryContext);
    }

    /// Accessor for subclasses that need the relay context directly
    /// (e.g. injecting a `ToggleableWritabilityProbe` to drive Rule
    /// IMD-08 coalesce tests through the relay-side substrate).
    ///
    /// @return the relay Spring application context
    protected static ConfigurableApplicationContext relayContext() {
        return Objects.requireNonNull(relayContext);
    }

    // ------------------------------------------------------------------
    // context bootstrap
    // ------------------------------------------------------------------

    private static ConfigurableApplicationContext bootPrimary(final Path relayDir,
                                                               final Path adminBroadcastDir) {
        SpringApplication app = new SpringApplication(MarketApplication.class);
        app.setAdditionalProfiles("topology-b-primary");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        // Command-line args have higher precedence than YAML, so port / path
        // overrides actually stick.
        return app.run(
                "--market.order-entry.port=" + SharedPorts.OE_PORT,
                "--market.market-data.port=0",
                "--market.persistence.command-log-path=" + SharedPorts.COMMAND_LOG,
                "--market.persistence.event-log-path=" + SharedPorts.EVENT_LOG,
                "--market.persistence.snapshot-path=" + SharedPorts.SNAPSHOT,
                "--market.market-data.relay-channel.chronicle.path=" + relayDir,
                "--market.admin.broadcast.mode=PRIMARY",
                "--market.admin.broadcast.log-path=" + adminBroadcastDir,
                "--market.admin.broadcast.park-nanos-on-idle=100000");
    }

    private static ConfigurableApplicationContext bootRelay(final Path relayDir,
                                                             final Path adminBroadcastDir) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        app.setAdditionalProfiles("topology-b-relay");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.market-data.port=" + SharedPorts.MD_PORT,
                "--market.market-data.relay-channel.chronicle.path=" + relayDir,
                "--market.admin.broadcast.mode=TAILER",
                "--market.admin.broadcast.log-path=" + adminBroadcastDir,
                "--market.admin.broadcast.park-nanos-on-idle=100000");
    }
}
