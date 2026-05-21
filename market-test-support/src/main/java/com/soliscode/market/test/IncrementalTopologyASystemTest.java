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

/// JUnit 5 abstract base class for Feature 026 (incremental market data feed)
/// system tests on Topology A.
///
/// Mirrors `TopologyASystemTest` but enables `market.market-data.incremental`
/// and uses a distinct set of `SenderCompID` / `TargetCompID` pairs
/// (`IMARKET`, `ICLIENT1`, `MDICLIENT1`) so the QuickFIX/J global session
/// registry — keyed on `(FIXVersion, SenderCompID, TargetCompID)` — does not
/// collide with the standard `topology-a` context running in the same JVM.
///
/// Uses `@DirtiesContext(AFTER_CLASS)` to free QFJ session state between
/// test classes, matching the `CollarTopologyASystemTest` pattern.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    classes = com.soliscode.market.app.MarketApplication.class
)
@ActiveProfiles({"topology-a", "topology-a-incremental"})
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class IncrementalTopologyASystemTest {

    /// The shared order entry FIX test client.
    protected FixTestClient orderEntryClient;

    /// The shared market data FIX test client.
    protected MarketDataTestClient marketDataClient;

    /// Creates an IncrementalTopologyASystemTest.
    protected IncrementalTopologyASystemTest() {}

    /// Lazily-allocated ports so the bind window between
    /// `ServerSocket.close()` and the QFJ acceptor's bind is small even when
    /// many test classes load sequentially.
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

        static synchronized void ensureStarted(final Environment env) {
            if (initialized) {
                return;
            }

            int oePort = env.getRequiredProperty("market.order-entry.port", Integer.class);
            int mdPort = env.getRequiredProperty("market.market-data.port", Integer.class);

            orderEntryClient = new FixTestClient(
                    FixTestClient.buildInitiatorSettings(oePort, "ICLIENT1", "IMARKET"),
                    "ICLIENT1", "IMARKET");
            orderEntryClient.start();

            // Relax QFJ's strict FIX 4.4 validation so it accepts the
            // top-level RptSeq (tag 83) on 35=X messages — the placement
            // Rule IMD-05 / Phase 2 chose, which is outside the FIX 4.4
            // standard dictionary (real venues commonly use a custom one).
            // Repeating-group parsing stays enabled so test assertions on
            // NoMDEntries entries still work.
            marketDataClient = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(
                            mdPort, "MDICLIENT1", "IMARKET",
                            /*relaxedFieldValidation=*/true),
                    "MDICLIENT1", "IMARKET");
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
    }

    @BeforeEach
    void ensureClients(
            final @Autowired Environment env,
            final @Autowired com.soliscode.market.session.MarketStateManager marketStateManager,
            final @Autowired(required = false)
            com.soliscode.market.app.config.TestResetService testResetService) {
        SharedClients.ensureStarted(env);
        this.orderEntryClient = Objects.requireNonNull(SharedClients.orderEntryClient);
        this.marketDataClient = Objects.requireNonNull(SharedClients.marketDataClient);

        if (testResetService != null) {
            testResetService.resetAll();
        }

        // T-0052: open the market unconditionally on every @BeforeEach.
        // `@DirtiesContext(AFTER_CLASS)` rebuilds the Spring context for
        // each subclass, giving us a fresh `MarketStateManager` that
        // defaults to closed. The previous `SharedClients.ensureStarted`
        // gate guarded against repeated client creation but also skipped
        // `open()` after the first JVM-wide call — so when this class
        // ran after another `IncrementalTopologyASystemTest` subclass
        // in the same fork, the new context's market stayed closed and
        // every order rejected with "Market not open for trading", with
        // no resulting BookDelta and no 35=X to the subscriber. Also
        // covers the case where a prior test invoked
        // `EodResetScheduler.runEndOfDayReset()`, which transitions the
        // market to CLOSED. `open()` is idempotent.
        marketStateManager.open();

        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }
}
