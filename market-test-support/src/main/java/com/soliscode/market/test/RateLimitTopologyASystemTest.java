package com.soliscode.market.test;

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

/// JUnit 5 abstract base class for system tests that need the rate-limit
/// subsystem enabled.
///
/// Mirrors `CollarTopologyASystemTest`: uses a separate Spring
/// application context with distinct CompIDs
/// (`RLMARKET / RLCLIENT1 / RLCLIENT2 / MDRLCLIENT1`) and
/// `@DirtiesContext(AFTER_CLASS)` to free QFJ's static session
/// registry between test classes.
///
/// The `topology-a-ratelimit` profile sets tight rate limits
/// (session capacity=10, refill=5/s) so tests can exhaust them in a
/// small burst without needing hundreds of orders.
///
/// Phase B.2 of `docs/implementation-gap-plan.md`.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-ratelimit"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class RateLimitTopologyASystemTest {

    /// The shared order entry FIX test client for rate-limit tests.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client for rate-limit tests.
    protected MarketDataTestClient marketDataClient;

    /// Creates a RateLimitTopologyASystemTest.
    protected RateLimitTopologyASystemTest() {}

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
        static volatile boolean initialized = false;

        static synchronized void ensureStarted(final Environment env,
                final com.soliscode.market.session.MarketStateManager marketStateManager) {
            if (initialized) {
                return;
            }
            marketStateManager.open();

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient(
                    FixTestClient.buildInitiatorSettings(oePort, "RLCLIENT1", "RLMARKET"),
                    "RLCLIENT1", "RLMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "MDRLCLIENT1", "RLMARKET"),
                    "MDRLCLIENT1", "RLMARKET");
            marketDataClient.start();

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
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env, marketStateManager);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);

        if (testResetService != null) {
            testResetService.resetAll();
        }
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    /// Creates an additional order entry client for multi-session rate-limit tests.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(SharedPorts.oePort(), senderCompId, "RLMARKET"),
                senderCompId, "RLMARKET");
        client.start();
        return client;
    }

    /// Finds a free ephemeral port.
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
