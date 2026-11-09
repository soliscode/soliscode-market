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
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

/// JUnit 5 abstract base class for Feature 026 (incremental market data feed)
/// system tests on Topology A.
///
/// Mirrors `TopologyASystemTest` but enables `market.market-data.incremental`
/// and uses distinct CompIDs (`IMARKET`, `ICLIENT1`, `MDICLIENT1..MDICLIENT4`).
/// `@DirtiesContext(AFTER_CLASS)` frees QFJ session state between test classes.
///
/// T-0131 variant-base wave: brings up Artio siblings of both clients.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-incremental"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class IncrementalTopologyASystemTest {

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 — Artio sibling of [#orderEntryClient]. Identity
    /// `ARTIOICLIENT1/IMARKET`.
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 — Artio sibling of [#marketDataClient]. Identity
    /// `ARTIOMDICLIENT1/IMARKET`.
    protected ArtioMarketDataTestClient artioMarketDataClient;

    @Autowired(required = false)
    private @Nullable ArtioMarketAcceptor artioMarketAcceptor;

    @Autowired(required = false)
    private @Nullable MediaDriver autowiredMediaDriver;

    /// T-0208: the venue's context, for [ArtioVenueSessions] waits on freshly started clients.
    private org.springframework.context.@Nullable ConfigurableApplicationContext venueContext;

    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
            new CopyOnWriteArrayList<>();

    /// T-0175 — extra MD clients spawned by [#additionalFixtMarketDataClient];
    /// stopped on `@AfterEach`.
    private final CopyOnWriteArrayList<ArtioMarketDataTestClient> additionalMdClients =
            new CopyOnWriteArrayList<>();

    /// Creates an IncrementalTopologyASystemTest.
    protected IncrementalTopologyASystemTest() {}

    private static final class SharedPorts {
        private static volatile int oePortValue = -1;
        private static volatile int mdPortValue = -1;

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
    }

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

        static volatile boolean initialized;

        // boundEnv == env: the same Spring environment object, not an equal one, says the shared
        // session belongs to this context.
        @SuppressWarnings("ReferenceEquality")
        static synchronized void ensureStarted(final Environment env, final MediaDriver mediaDriver,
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

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient("localhost", oePort, "ICLIENT1", "IMARKET");
            orderEntryClient.start();

            // Relax QFJ's strict FIX 4.4 validation so it accepts the
            // top-level RptSeq (tag 83) on 35=X messages.
            marketDataClient = new MarketDataTestClient("localhost",
                            mdPort, "MDICLIENT1", "IMARKET");
            marketDataClient.start();

            // T-0139: pooled, never-reused CompIDs (OE registered at runtime).
            artioOrderEntryClient = PooledArtioClientSupport.startOeClient(
                    "localhost", oePort, "ARTIOIPOOLOE", "IMARKET",
                    mediaDriver.aeronDirectoryName(),
                    OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID, ctx);

            artioMarketDataClient = PooledArtioClientSupport.startMdClient(
                    "localhost", mdPort, "ARTIOIPOOLMD", "IMARKET",
                    mediaDriver.aeronDirectoryName(), ctx);

            boundEnv = env;
            initialized = true;
        }
    }

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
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
        SharedClients.ensureStarted(env, mediaDriver, ctx);
        this.venueContext = ctx;
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        this.artioOrderEntryClient = Objects.requireNonNull(SharedClients.artioOrderEntryClient);
        this.artioMarketDataClient = Objects.requireNonNull(SharedClients.artioMarketDataClient);

        if (testResetService != null) {
            testResetService.resetAll();
        }

        // T-0052: open the market unconditionally on every @BeforeEach.
        marketStateManager.open();

        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
    }

    /// Creates an additional MD client.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started market-data client
    protected MarketDataTestClient additionalMarketDataClient(final String senderCompId) {
        MarketDataTestClient client = new MarketDataTestClient("localhost",
                        SharedPorts.mdPort(), senderCompId, "IMARKET");
        client.start();
        return client;
    }

    /// T-0131 — Artio sibling MD helper.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started Artio market-data client
    protected ArtioMarketDataTestClient additionalArtioMarketDataClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioMarketDataTestClient client = new ArtioMarketDataTestClient(
                "localhost", SharedPorts.mdPort(), senderCompId, "IMARKET",
                ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.start();
        additionalMdClients.add(client);
        awaitMdAcquired(senderCompId);
        return client;
    }

    /// T-0208: a `35=V` sent before the venue's MD library acquires the session is dropped.
    private void awaitMdAcquired(final String senderCompId) {
        ArtioVenueSessions.awaitMdAcquired(Objects.requireNonNull(venueContext, "venue context"),
                "IMARKET", senderCompId, Duration.ofSeconds(10));
    }

    /// T-0228: has the venue log out and disconnect a market-data client's session.
    ///
    /// @param senderCompId the client's SenderCompID
    /// @return `true` if the venue had an active session to drop
    protected boolean dropMarketDataSessionFromVenue(final String senderCompId) {
        return ArtioVenueSessions.disconnectMd(Objects.requireNonNull(venueContext, "venue context"),
                "IMARKET", senderCompId, "system test");
    }

    /// T-0131 — Artio sibling OE helper.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started Artio order-entry client registered with the venue
    protected ArtioFixTestClient additionalArtioOrderEntryClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.oePort(), senderCompId, "IMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        waitForVenueSessionRegistered("IMARKET", senderCompId);
        additionalArtioClients.add(client);
        return client;
    }

    /// T-0175 — spins up an extra MD client that logs on with the **FIXT.1.1**
    /// session layer and the given `DefaultApplVerID (1137)`, pinned to the
    /// venue's embedded `MediaDriver`. The `senderCompId` MUST be mapped to a
    /// FIXT.1.1 dialect plugin in the active profile
    /// (`market.md-fix.dialects.<senderCompId>`). Tracked + stopped on `@AfterEach`.
    ///
    /// @param senderCompId     the FIXT.1.1 client's SenderCompID
    /// @param defaultApplVerId the `DefaultApplVerID` value (e.g. `"9"` for FIX 5.0 SP2)
    /// @return a started FIXT.1.1 [ArtioMarketDataTestClient]
    protected ArtioMarketDataTestClient additionalFixtMarketDataClient(
            final String senderCompId, final String defaultApplVerId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioMarketDataTestClient client = new ArtioMarketDataTestClient(
                "localhost", SharedPorts.mdPort(), senderCompId, "IMARKET",
                ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.enableFixt11(defaultApplVerId);
        client.start();
        additionalMdClients.add(client);
        awaitMdAcquired(senderCompId);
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
        for (final ArtioMarketDataTestClient client : additionalMdClients) {
            try {
                client.stop();
            } catch (final RuntimeException e) {
                // Best-effort teardown.
            }
        }
        additionalMdClients.clear();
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
}
