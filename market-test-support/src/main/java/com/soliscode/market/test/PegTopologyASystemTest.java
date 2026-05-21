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

/// JUnit 5 abstract base class for system tests that exercise peg order support
/// (Feature 025).
///
/// Uses a separate Spring application context with distinct CompIDs
/// (PEGMARKET / PEGCLIENT1 / PEGCLIENT2 / MDPEGCLIENT1) and
/// {@code @DirtiesContext(AFTER_CLASS)} to free QFJ's static session registry
/// between test classes.
///
/// The {@code topology-a-peg} profile enables peg orders
/// ({@code market.matching.peg.enabled=true}), sets {@code offset-mode=ANY_OFFSET},
/// and uses the ACCEPT_AND_HOLD unavailable-reference action.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-peg"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class PegTopologyASystemTest {

    /// The shared order entry FIX test client for peg tests.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client for peg tests.
    protected MarketDataTestClient marketDataClient;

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
                    FixTestClient.buildInitiatorSettings(oePort, "PEGCLIENT1", "PEGMARKET"),
                    "PEGCLIENT1", "PEGMARKET");
            orderEntryClient.start();

            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(mdPort, "MDPEGCLIENT1", "PEGMARKET"),
                    "MDPEGCLIENT1", "PEGMARKET");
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

    /// Creates an additional order entry client for multi-session peg tests.
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID)
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(SharedPorts.oePort(), senderCompId, "PEGMARKET"),
                senderCompId, "PEGMARKET");
        client.start();
        return client;
    }
}
