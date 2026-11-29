/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.MarketDataRelayApplication;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.marketdata.DirectoryOnlyMdPlugin;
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
        // T-0413: the relay's plugin directory (bootRelay), holding one jar that declares a market-data
        // plugin no class-path service file declares, so the relay's registry has it only by
        // discovering the directory.
        Path pluginDir = Files.createDirectories(Path.of(SHARED_RELAY_DIR_BASE + "-plugins"));
        writeServiceJar(pluginDir.resolve("directory-only-md.jar"));

        primaryContext = bootPrimary(relayDir, adminBroadcastDir);
        relayContext = bootRelay(relayDir, adminBroadcastDir, pluginDir);

        // Open the primary's session layer so FIX Logon is accepted.
        // MarketStateManager is gated CLOSED at startup — mirrors the
        // TopologyBSystemTest pattern.
        primaryContext.getBean(com.soliscode.market.session.MarketStateManager.class)
                .open();
    }

    @AfterAll
    static void closeContexts() {
        cachedOrderEntryClient = SharedResources.stopQuietly(cachedOrderEntryClient, FixTestClient::stop);
        cachedMarketDataClient = SharedResources.stopQuietly(cachedMarketDataClient, MarketDataTestClient::stop);
        cachedArtioOrderEntryClient = SharedResources.stopQuietly(cachedArtioOrderEntryClient,
                ArtioFixTestClient::stop);
        cachedArtioMarketDataClient = SharedResources.stopQuietly(cachedArtioMarketDataClient,
                ArtioMarketDataTestClient::stop);
        relayContext = SharedResources.close(relayContext, ConfigurableApplicationContext::close);
        primaryContext = SharedResources.close(primaryContext, ConfigurableApplicationContext::close);
    }

    @BeforeEach
    void ensureClients() {
        // BCLIENT1/BMARKET CompIDs (not CLIENT1/MARKET) — this harness
        // coexists in the same JVM as TopologyASystemTest, which uses
        // CLIENT1/MARKET. QFJ's global session registry is keyed on
        // (FIX version, SenderCompID, TargetCompID); colliding keys
        // across contexts cause every TopologyA-base class that runs
        // after this one to see ghost `SessionNotFound` errors once
        // TopologyBRelay's @AfterAll stops its clients and evicts the
        // shared key.
        cachedOrderEntryClient = SharedResources.orStart(cachedOrderEntryClient, () -> {
            FixTestClient c = new FixTestClient("localhost", SharedPorts.OE_PORT, "BCLIENT1", "BMARKET");
            c.start();
            return c;
        });
        cachedMarketDataClient = SharedResources.orStart(cachedMarketDataClient, () -> {
            MarketDataTestClient c = new MarketDataTestClient("localhost", SharedPorts.MD_PORT, "BMDCLIENT1",
                    "BMARKET");
            c.start();
            return c;
        });
        // T-0131 — Artio siblings on the primary's Artio MediaDriver
        // (OE) and the relay's Artio MediaDriver (MD). Each context has
        // its own embedded MediaDriver bean.
        // T-0157 interim mitigation: the shared session can die mid-fork
        // with heartbeats still flowing (the moving-wedge failure mode).
        // Canary the business path on every lease; on failure rebuild the
        // OE client instead of letting every subsequent class in this fork
        // inherit a dead session (52-flake blast radius observed 2026-06-06).
        cachedArtioOrderEntryClient = SharedResources.keepIf(cachedArtioOrderEntryClient,
                c -> c.probeBusinessPath(java.time.Duration.ofSeconds(3)), ArtioFixTestClient::stop);
        cachedArtioOrderEntryClient = SharedResources.orStart(cachedArtioOrderEntryClient, () -> {
            MediaDriver primaryDriver = primaryContext().getBean(MediaDriver.class);
            ArtioFixTestClient c = new ArtioFixTestClient(
                    "localhost", SharedPorts.OE_PORT, "ARTIOBCLIENT1", "BMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    primaryDriver.aeronDirectoryName());
            c.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            c.start();
            return c;
        });
        cachedArtioMarketDataClient = SharedResources.orStart(cachedArtioMarketDataClient, () -> {
            MediaDriver relayDriver = relayContext().getBean(MediaDriver.class);
            ArtioMarketDataTestClient c = new ArtioMarketDataTestClient(
                    "localhost", SharedPorts.MD_PORT, "ARTIOBMDCLIENT1", "BMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    relayDriver.aeronDirectoryName());
            c.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(relayContext(), "BMARKET", "ARTIOBMDCLIENT1",
                    java.time.Duration.ofSeconds(10));
            return c;
        });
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

    /// Writes a jar holding only a service file that names [DirectoryOnlyMdPlugin].
    private static void writeServiceJar(final Path jar) throws IOException {
        try (OutputStream file = Files.newOutputStream(jar); JarOutputStream out = new JarOutputStream(file)) {
            out.putNextEntry(new JarEntry("META-INF/services/" + MdFixFormatPlugin.class.getName()));
            out.write((DirectoryOnlyMdPlugin.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
    }

    private static ConfigurableApplicationContext bootRelay(final Path relayDir,
                                                             final Path adminBroadcastDir,
                                                             final Path pluginDir) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        app.setAdditionalProfiles("topology-b-relay");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.market-data.port=" + SharedPorts.MD_PORT,
                "--market.market-data.relay-channel.chronicle.path=" + relayDir,
                "--market.admin.broadcast.mode=TAILER",
                "--market.admin.broadcast.log-path=" + adminBroadcastDir,
                "--market.admin.broadcast.park-nanos-on-idle=100000",
                // T-0413: the relay builds a FIX market-data plugin registry from the class path and
                // this directory (MarketDataRelayTopologySystemTest checks DirectoryOnlyMdPlugin is in it).
                "--market.plugins.directory=" + pluginDir);
    }
}
