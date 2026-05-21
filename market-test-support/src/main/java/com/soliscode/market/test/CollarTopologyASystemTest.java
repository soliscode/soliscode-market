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

/// JUnit 5 abstract base class for system tests that need the matching engine to run with
/// the market-order COLLAR price-protection mode enabled.
///
/// Mirrors `TopologyASystemTest` but adds `@DynamicPropertySource` entries that
/// flip `market.matching.market-order-price-protection` from `NONE` to
/// `COLLAR` and configure the collar width and reference. A separate static port holder
/// (and therefore a separate Spring application context) is used so this base class does not
/// collide with `TopologyASystemTest`'s shared QFJ ports.
///
/// Phase 5.2 of the system test coverage plan (Feature 019, fat-finger collar).
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-collar"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
/// Tear down this context after the test class finishes so QFJ's static session registry
/// is freed before the next test class loads its own context. The collar profile uses
/// distinct CompIDs (CMARKET / CCLIENT1 / CCLIENT2 / MDCCLIENT1) so the global QFJ session
/// registry -- keyed on (FIXVersion, SenderCompID, TargetCompID) -- does not collide with
/// the standard topology-a context running in the same JVM.
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class CollarTopologyASystemTest {

    /// Default collar width in bps used by the test profile (1% = 100 bps).
    public static final int COLLAR_WIDTH_BPS = 100;

    /// The shared order entry FIX test client for collar tests.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client for collar tests.
    protected MarketDataTestClient marketDataClient;

    /// Creates a CollarTopologyASystemTest.
    protected CollarTopologyASystemTest() {}

    /// Lazily-allocated ports. The first call to `oePort()`/`mdPort()`
    /// binds an ephemeral port and stores it in a static holder. We deliberately do NOT
    /// eagerly initialize at class-load time: in a forked surefire JVM with many test
    /// classes, an eagerly captured port can sit unused for several minutes while other
    /// Spring contexts come and go. By the time the collar context loads, another
    /// process or test on the host may have grabbed it, producing a `BindException`.
    /// Allocating just before the Spring context loads keeps the gap between
    /// `ServerSocket.close()` and the QFJ `accept()` bind to milliseconds.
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
                    FixTestClient.buildInitiatorSettings(oePort, "CCLIENT1", "CMARKET"),
                    "CCLIENT1", "CMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "MDCCLIENT1", "CMARKET"),
                    "MDCCLIENT1", "CMARKET");
            marketDataClient.start();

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
        // Enable collar with LAST_TRADE reference and 1% (100 bps) width.
        registry.add("market.matching.market-order-price-protection", () -> "COLLAR");
        registry.add("market.matching.market-order-collar.reference", () -> "LAST_TRADE");
        registry.add("market.matching.market-order-collar.width-bps",
                () -> String.valueOf(COLLAR_WIDTH_BPS));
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

    /// Creates an additional order entry client for multi-session collar tests.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        // Collar profile uses CMARKET as the SenderCompID on the acceptor side; the
        // initiator's TargetCompID must match.
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(SharedPorts.oePort(), senderCompId, "CMARKET"),
                senderCompId, "CMARKET");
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
