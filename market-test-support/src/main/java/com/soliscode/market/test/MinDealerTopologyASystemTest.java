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

/// JUnit 5 abstract base class for system tests that exercise the MIN_DEALER
/// quote-window strategy.
///
/// Distinct CompIDs (`MINMARKET / MINCLIENT1 / MINCLIENT2 / MINCLIENT3 /
/// MDMINCLIENT1`) and `@DirtiesContext(AFTER_CLASS)`.
///
/// T-0131 variant-base wave: brings up Artio siblings of both clients.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-min-dealer"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class MinDealerTopologyASystemTest {

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 — Artio sibling of [#orderEntryClient].
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 — Artio sibling of [#marketDataClient].
    protected ArtioMarketDataTestClient artioMarketDataClient;

    @Autowired(required = false)
    private @Nullable ArtioMarketAcceptor artioMarketAcceptor;

    @Autowired(required = false)
    private @Nullable MediaDriver autowiredMediaDriver;

    private final CopyOnWriteArrayList<ArtioFixTestClient> additionalArtioClients =
            new CopyOnWriteArrayList<>();

    /// Creates a MinDealerTopologyASystemTest.
    protected MinDealerTopologyASystemTest() {}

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

        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager,
                final MediaDriver mediaDriver) {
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
                } catch (RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                orderEntryClient = null;
                }
                if (marketDataClient != null) {
                try {
                    marketDataClient.stop();
                } catch (RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                marketDataClient = null;
                }
                if (artioOrderEntryClient != null) {
                try {
                    artioOrderEntryClient.stop();
                } catch (RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                artioOrderEntryClient = null;
                }
                if (artioMarketDataClient != null) {
                try {
                    artioMarketDataClient.stop();
                } catch (RuntimeException e) {
                    // best-effort: the engine behind it is already gone
                }
                artioMarketDataClient = null;
                }
                initialized = false;
            }
            marketStateManager.open();

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient("localhost", oePort, "MINCLIENT1", "MINMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient("localhost", mdPort, "MDMINCLIENT1", "MINMARKET");
            marketDataClient.start();

            ArtioFixTestClient artioOe = new ArtioFixTestClient(
                    "localhost", oePort, "ARTIOMINCLIENT1", "MINMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            artioOe.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            artioOe.start();
            artioOrderEntryClient = artioOe;

            ArtioMarketDataTestClient artioMd = new ArtioMarketDataTestClient(
                    "localhost", mdPort, "ARTIOMDMINCLIENT1", "MINMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    mediaDriver.aeronDirectoryName());
            artioMd.start();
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
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager, mediaDriver);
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

    /// Creates an additional order entry client for multi-session min-dealer tests.
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        FixTestClient client = new FixTestClient("localhost",
                        SharedPorts.oePort(), senderCompId, "MINMARKET");
        client.start();
        return client;
    }

    /// T-0131 — Artio sibling OE helper.
    protected ArtioFixTestClient additionalArtioOrderEntryClient(final String senderCompId) {
        MediaDriver driver = Objects.requireNonNull(autowiredMediaDriver,
                "MediaDriver must be available; market.artio.enabled=true required");
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.oePort(), senderCompId, "MINMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                driver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        waitForVenueSessionRegistered("MINMARKET", senderCompId);
        additionalArtioClients.add(client);
        return client;
    }

    @AfterEach
    void stopAdditionalArtioClients() {
        for (ArtioFixTestClient client : additionalArtioClients) {
            try {
                client.stop();
            } catch (RuntimeException e) {
                // Best-effort teardown.
            }
        }
        additionalArtioClients.clear();
    }

    /// Finds a free ephemeral port.
    protected static int findFreePort() {
        try (java.net.ServerSocket ss = new java.net.ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (java.io.IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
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
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
