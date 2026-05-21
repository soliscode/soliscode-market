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

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.MarketDataRelayApplication;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.MarketDataFIXAcceptor;
import com.soliscode.market.marketdata.MarketDataLeaseHolder;
import com.soliscode.market.marketdata.StandbyPromotionWatcher;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

/// Feature 013 HA failover three-context test harness for Topology B.
///
/// Starts **three Spring Boot application contexts in one JVM**:
///
/// 1. `MarketApplication` with profile `topology-b-primary` — hosts
///    matching + session + order-entry FIX acceptor. Writes `BookChanged`
///    and `BookDelta` frames to a shared relay-channel Chronicle Queue.
///    Does NOT host a market-data FIX acceptor.
/// 2. `MarketDataRelayApplication` with profile `topology-b-relay` —
///    tails the relay channel, applies frames to a local `DepthCacheStore`,
///    and serves the market-data FIX acceptor (the **active primary**
///    market-data server). Holds the market-data lease.
/// 3. `MarketDataRelayApplication` with profile
///    `topology-b-marketdata-standby` — tails the **same** relay channel
///    Chronicle Queue directory, applies frames to its own `DepthCacheStore`,
///    but does NOT start the FIX acceptor until the market-data lease is
///    acquired.
///
/// All three contexts share the relay-channel Chronicle Queue directory.
/// Ports are allocated via `SharedPortAllocator`.
///
/// Subclasses get:
///
/// - `orderEntryClient` — connects to the primary's order-entry FIX port
/// - `marketDataClient` — connects to the relay's market-data FIX port
///   (the active primary market-data server)
/// - `standbyMarketDataLeaseHolder()` — the standby's `MarketDataLeaseHolder`
/// - `standbyMarketDataLeaseManager()` — the standby's `LeaseManager`
/// - `standbyDepthCacheStore()` — the standby's `DepthCacheStore`
/// - `buildStandbyMarketDataClient(senderCompId)` — creates a new client
///   connecting to the standby FIX port (after promotion)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class TopologyBHaSystemTest {

    private static final String SHARED_RELAY_DIR_BASE =
            System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-b-ha-relay-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();

    private static final String ADMIN_BROADCAST_DIR_BASE =
            System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-b-ha-admin-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();

    private static final class SharedPorts {
        static final int OE_PORT         = SharedPortAllocator.allocate();
        static final int MD_RELAY_PORT   = SharedPortAllocator.allocate();   // active primary MD
        static final int MD_STANDBY_PORT = SharedPortAllocator.allocate();   // standby MD (deferred)
        static final String COMMAND_LOG  = tmpDir("ha-commands");
        static final String EVENT_LOG    = tmpDir("ha-events");
        static final String SNAPSHOT     = tmpDir("ha-snapshots");

        private static String tmpDir(final String tag) {
            return System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-b-" + tag + "-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();
        }
    }

    private static @Nullable ConfigurableApplicationContext matchingPrimaryContext;
    private static @Nullable ConfigurableApplicationContext relayContext;
    private static @Nullable ConfigurableApplicationContext standbyContext;

    private static volatile @Nullable FixTestClient       cachedOrderEntryClient;
    private static volatile @Nullable MarketDataTestClient cachedMarketDataClient;

    /// Primary's order-entry FIX client.
    protected FixTestClient orderEntryClient;

    /// Relay's (active primary) market-data FIX client.
    protected MarketDataTestClient marketDataClient;

    /// Creates a TopologyBHaSystemTest.
    protected TopologyBHaSystemTest() {}

    @BeforeAll
    static void bootContexts() throws Exception {
        Path relayDir = Path.of(SHARED_RELAY_DIR_BASE);
        Files.createDirectories(relayDir);
        Path adminBroadcastDir = Path.of(ADMIN_BROADCAST_DIR_BASE);
        Files.createDirectories(adminBroadcastDir);

        matchingPrimaryContext = bootMatchingPrimary(relayDir, adminBroadcastDir);
        relayContext           = bootRelay(relayDir, adminBroadcastDir);
        standbyContext         = bootStandby(relayDir);

        // Open the matching primary's session layer.
        matchingPrimaryContext.getBean(
                com.soliscode.market.session.MarketStateManager.class).open();
    }

    @AfterAll
    static void closeContexts() {
        stopClient(cachedOrderEntryClient);
        stopClient(cachedMarketDataClient);
        cachedOrderEntryClient = null;
        cachedMarketDataClient = null;

        closeContext(standbyContext);
        closeContext(relayContext);
        closeContext(matchingPrimaryContext);
        standbyContext = null;
        relayContext   = null;
        matchingPrimaryContext = null;
    }

    @BeforeEach
    void ensureClients() {
        if (cachedOrderEntryClient == null) {
            FixTestClient c = new FixTestClient(
                    FixTestClient.buildInitiatorSettings(
                            SharedPorts.OE_PORT, "HACLIENT1", "HAMARKET"),
                    "HACLIENT1", "HAMARKET");
            c.start();
            cachedOrderEntryClient = c;
        }
        if (cachedMarketDataClient == null) {
            MarketDataTestClient c = new MarketDataTestClient(
                    MarketDataTestClient.buildInitiatorSettings(
                            SharedPorts.MD_RELAY_PORT, "HAMDCLIENT1", "HAMARKET"),
                    "HAMDCLIENT1", "HAMARKET");
            c.start();
            cachedMarketDataClient = c;
        }
        this.orderEntryClient = Objects.requireNonNull(cachedOrderEntryClient);
        this.marketDataClient = Objects.requireNonNull(cachedMarketDataClient);
        this.orderEntryClient.clearCaptured();
        this.marketDataClient.clearCaptured();
    }

    // ------------------------------------------------------------------
    // Subclass accessors
    // ------------------------------------------------------------------

    /// Returns the standby's `MarketDataLeaseHolder`.
    ///
    /// @return the standby lease holder
    protected static MarketDataLeaseHolder standbyMarketDataLeaseHolder() {
        return Objects.requireNonNull(standbyContext).getBean(MarketDataLeaseHolder.class);
    }

    /// Returns the standby's `LeaseManager`.
    ///
    /// @return the standby lease manager
    protected static LeaseManager standbyMarketDataLeaseManager() {
        return Objects.requireNonNull(standbyContext).getBean("marketDataLeaseManager",
                LeaseManager.class);
    }

    /// Returns the relay's (active primary) `MarketDataLeaseHolder`.
    ///
    /// @return the relay lease holder
    protected static MarketDataLeaseHolder relayMarketDataLeaseHolder() {
        return Objects.requireNonNull(relayContext).getBean(MarketDataLeaseHolder.class);
    }

    /// Returns the relay's (active primary) `LeaseManager`.
    ///
    /// @return the relay lease manager
    protected static LeaseManager relayMarketDataLeaseManager() {
        return Objects.requireNonNull(relayContext).getBean("marketDataLeaseManager",
                LeaseManager.class);
    }

    /// Returns the standby's `DepthCacheStore`.
    ///
    /// @return the standby depth cache store
    protected static DepthCacheStore standbyDepthCacheStore() {
        return Objects.requireNonNull(standbyContext).getBean(DepthCacheStore.class);
    }

    /// Returns the standby's `MarketDataFIXAcceptor`.
    ///
    /// @return the standby FIX acceptor
    protected static MarketDataFIXAcceptor standbyMarketDataFIXAcceptor() {
        return Objects.requireNonNull(standbyContext).getBean(MarketDataFIXAcceptor.class);
    }

    /// Returns the standby's `StandbyPromotionWatcher`.
    ///
    /// Use this to call `notifyAcquired()` after manually acquiring the lease in
    /// tests that use a large poll interval (i.e. auto-promotion is disabled).
    ///
    /// @return the standby promotion watcher
    protected static StandbyPromotionWatcher standbyPromotionWatcher() {
        return Objects.requireNonNull(standbyContext).getBean(StandbyPromotionWatcher.class);
    }

    /// Returns the relay application context.
    ///
    /// @return the relay Spring application context
    protected static ConfigurableApplicationContext relayContext() {
        return Objects.requireNonNull(relayContext);
    }

    /// Returns the standby application context.
    ///
    /// @return the standby Spring application context
    protected static ConfigurableApplicationContext standbyContext() {
        return Objects.requireNonNull(standbyContext);
    }

    /// Returns the standby FIX port.
    ///
    /// @return the standby FIX port number
    protected static int standbyMdPort() {
        return SharedPorts.MD_STANDBY_PORT;
    }

    /// Returns the relay (active primary) FIX port.
    ///
    /// @return the relay FIX port number
    protected static int relayMdPort() {
        return SharedPorts.MD_RELAY_PORT;
    }

    /// Creates and starts a new market-data client pointing at the standby port.
    /// Callers are responsible for stopping the returned client.
    ///
    /// @param senderCompId the SenderCompID for the new client
    /// @return a started client connected to the standby market-data port
    protected static MarketDataTestClient buildStandbyMarketDataClient(final String senderCompId) {
        MarketDataTestClient c = new MarketDataTestClient(
                MarketDataTestClient.buildInitiatorSettings(
                        SharedPorts.MD_STANDBY_PORT, senderCompId, "HAMARKET"),
                senderCompId, "HAMARKET");
        c.start();
        return c;
    }

    // ------------------------------------------------------------------
    // context bootstrap
    // ------------------------------------------------------------------

    private static ConfigurableApplicationContext bootMatchingPrimary(
            final Path relayDir, final Path adminBroadcastDir) {
        SpringApplication app = new SpringApplication(MarketApplication.class);
        // topology-b-ha-primary provides HA-specific CompIDs (HACLIENT1/HAMARKET)
        // while topology-b-primary activates the TopologyBCConfiguration beans.
        app.setAdditionalProfiles("topology-b-primary", "topology-b-ha-primary");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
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

    private static ConfigurableApplicationContext bootRelay(
            final Path relayDir, final Path adminBroadcastDir) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        // topology-b-ha-relay activates MarketDataRelayConfiguration (profile includes
        // topology-b-ha-relay) and MarketDataConfiguration (!topology-b-primary).
        // Uses HAMDCLIENT1/HAMARKET CompIDs to avoid QFJ session registry collisions
        // with other relay/relay test contexts.
        app.setAdditionalProfiles("topology-b-ha-relay");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.market-data.port=" + SharedPorts.MD_RELAY_PORT,
                "--market.market-data.relay-channel.chronicle.path=" + relayDir,
                "--market.admin.broadcast.mode=TAILER",
                "--market.admin.broadcast.log-path=" + adminBroadcastDir,
                "--market.admin.broadcast.park-nanos-on-idle=100000");
    }

    private static ConfigurableApplicationContext bootStandby(final Path relayDir) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        // topology-b-marketdata-standby activates:
        //   - MarketDataRelayConfiguration (profile includes topology-b-marketdata-standby)
        //   - MarketDataStandbyConfiguration (profile = topology-b-marketdata-standby)
        //   - MarketDataConfiguration (!topology-b-primary)
        // The standby YAML sets allow-bean-definition-overriding=true so the
        // MarketDataStandbyConfiguration.marketDataFIXAcceptor overrides the
        // MarketDataConfiguration version (no initMethod, deferred startup).
        app.setAdditionalProfiles("topology-b-marketdata-standby");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.market-data.port=" + SharedPorts.MD_STANDBY_PORT,
                "--market.market-data.relay-channel.chronicle.path=" + relayDir);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static void stopClient(final @Nullable Object client) {
        if (client instanceof FixTestClient c) {
            try { c.stop(); } catch (Exception ignore) { /* shutdown */ }
        } else if (client instanceof MarketDataTestClient c) {
            try { c.stop(); } catch (Exception ignore) { /* shutdown */ }
        }
    }

    private static void closeContext(final @Nullable ConfigurableApplicationContext ctx) {
        if (ctx != null) {
            try { ctx.close(); } catch (Exception ignore) { /* shutdown */ }
        }
    }
}
