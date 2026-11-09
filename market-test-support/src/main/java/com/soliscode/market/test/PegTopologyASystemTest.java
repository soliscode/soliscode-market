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

/// JUnit 5 abstract base class for system tests that exercise peg order support
/// (Feature 025).
///
/// Uses a separate Spring application context with distinct CompIDs
/// (PEGMARKET / PEGCLIENT1 / PEGCLIENT2 / MDPEGCLIENT1) and
/// {@code @DirtiesContext(AFTER_CLASS)} to free QFJ's static session registry
/// between test classes.
///
/// T-0131 variant-base wave: brings up Artio siblings of both clients
/// (`ARTIOPEGCLIENT1`/`ARTIOMDPEGCLIENT1`) alongside the QFJ pair so
/// per-test migrations can opt in via the new `artioOrderEntryClient`
/// and `artioMarketDataClient` fields.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-peg"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PegTopologyASystemTest {

    /// Session-layer OE engine inbound stream ID — see T-0129 slice 4c2b.
    /// Test libraries must match the engine's stream IDs to connect over IPC.
    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// The shared order entry FIX test client for peg tests.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client for peg tests.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 — Artio sibling of [#orderEntryClient]. Identity
    /// `ARTIOPEGCLIENT1/PEGMARKET`.
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 — Artio sibling of [#marketDataClient]. Identity
    /// `ARTIOMDPEGCLIENT1/PEGMARKET`.
    protected ArtioMarketDataTestClient artioMarketDataClient;

    @Autowired(required = false)
    private @Nullable ArtioMarketAcceptor artioMarketAcceptor;

    @Autowired(required = false)
    private @Nullable MediaDriver autowiredMediaDriver;

    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
            new CopyOnWriteArrayList<>();

    /// Creates a PegTopologyASystemTest.
    protected PegTopologyASystemTest() {}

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
        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager,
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

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient("localhost", oePort, "PEGCLIENT1", "PEGMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient("localhost", mdPort, "MDPEGCLIENT1", "PEGMARKET");
            marketDataClient.start();

            ArtioFixTestClient artioOe = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOPEGCLIENT1", "PEGMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            artioOe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            artioOe.start();
            artioOrderEntryClient = artioOe;

            ArtioMarketDataTestClient artioMd = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOMDPEGCLIENT1", "PEGMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            artioMd.start();
            // T-0208: a 35=V sent before the venue's MD library acquires the session is dropped.
            com.soliscode.market.test.ArtioVenueSessions.awaitMdAcquired(ctx, "PEGMARKET", "ARTIOMDPEGCLIENT1",
                    java.time.Duration.ofSeconds(10));
            artioMarketDataClient = artioMd;

            boundEnv = env;
            initialized = true;
        }
    }

    @DynamicPropertySource
    static void configureProperties(final DynamicPropertyRegistry registry) {
        registry.add("market.order-entry.port", SharedPorts::oePort);
        registry.add("market.market-data.port", SharedPorts::mdPort);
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
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);
        this.artioOrderEntryClient = Objects.requireNonNull(SharedClients.artioOrderEntryClient);
        this.artioMarketDataClient = Objects.requireNonNull(SharedClients.artioMarketDataClient);

        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
    }

    /// Creates an additional order entry client for multi-session peg tests.
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID)
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        FixTestClient client = new FixTestClient("localhost", SharedPorts.oePort(), senderCompId, "PEGMARKET");
        client.start();
        return client;
    }

    /// T-0131 — Artio sibling of [#additionalOrderEntryClient]. Spawned
    /// clients are tracked and stopped on `@AfterEach`.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started Artio order-entry client
    protected ArtioFixTestClient additionalArtioOrderEntryClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.oePort(), senderCompId, "PEGMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        waitForVenueSessionRegistered("PEGMARKET", senderCompId);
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
}
