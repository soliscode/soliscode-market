package com.soliscode.market.test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Stream;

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
import com.soliscode.market.marketdata.AeronRelayChannel;
import com.soliscode.market.marketdata.RelayChannel;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;
import com.soliscode.market.test.marketdata.MarketDataTestClient;

import io.aeron.driver.MediaDriver;

/// Feature 026 Phase F test base class for the real two-process
/// Topology C split.
///
/// Starts an embedded Aeron `MediaDriver` and **two Spring Boot application
/// contexts in one JVM**:
///
/// 1. `MarketApplication` with profile `topology-c-primary` — hosts
///    matching + session + order-entry FIX acceptor + primary
///    `BookChangeConsumer` publishing `SNAPSHOT` / `EMPTY_SNAPSHOT` /
///    `DELTA` frames to an `AeronRelayChannel` (Aeron IPC).
/// 2. `MarketDataRelayApplication` with profile `topology-c-relay` —
///    subscribes to the same Aeron IPC channel, routes inbound frames
///    through `RelayFrameDispatcher.onFrame`, and serves a market-data
///    FIX acceptor.
///
/// Both contexts connect to the embedded `MediaDriver` via its
/// `aeronDirectoryName`, passed as
/// `--market.market-data.relay-channel.aeron.media-driver-dir`.
///
/// Subclasses get two FIX clients:
///
/// - `orderEntryClient` — order-entry FIX to the primary (CCLIENT1/CMARKET).
/// - `marketDataClient` — market-data FIX to the relay (CMDCLIENT1/CMARKET).
///
/// Contexts start in `@BeforeAll` and close in `@AfterAll`. The MediaDriver
/// is closed after both contexts.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class TopologyCRelaySystemTest {

    /// Session-layer OE engine inbound stream ID — T-0129 slice 4c2b.
    /// Artio test libraries must match the engine's stream IDs.
    protected static final int OE_INBOUND_STREAM_ID  = 13;
    /// Session-layer OE engine outbound stream ID — companion to
    /// [#OE_INBOUND_STREAM_ID]. Exposed for tests that build ad-hoc
    /// `ArtioFixTestClient` instances (e.g. dynamic-session-acceptance).
    protected static final int OE_OUTBOUND_STREAM_ID = 14;
    /// Session-layer DC (drop-copy) engine inbound stream ID — used by
    /// the migrated drop-copy tests when building ad-hoc Artio clients
    /// that need to connect on the venue's separate DC engine.
    protected static final int DC_INBOUND_STREAM_ID  = 15;
    /// Session-layer DC engine outbound stream ID.
    protected static final int DC_OUTBOUND_STREAM_ID = 16;

    private static final String ADMIN_BROADCAST_DIR_BASE =
            System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-c-admin-broadcast-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();

    private static final class SharedPorts {
        static final int OE_PORT = SharedPortAllocator.allocate();
        static final int MD_PORT = SharedPortAllocator.allocate();
        static final int DC_PORT = SharedPortAllocator.allocate();
        static final int ADMIN_SERVER_PORT = SharedPortAllocator.allocate();
        static final String COMMAND_LOG = tmpDir("commands");
        static final String EVENT_LOG   = tmpDir("events");
        static final String SNAPSHOT    = tmpDir("snapshots");

        private static String tmpDir(final String tag) {
            return System.getProperty("java.io.tmpdir")
                    + File.separator
                    + "market-test-c-relay-" + tag + "-"
                    + ProcessHandle.current().pid()
                    + "-" + System.nanoTime();
        }
    }

    private static @Nullable MediaDriver mediaDriver;
    private static @Nullable ConfigurableApplicationContext primaryContext;
    private static @Nullable ConfigurableApplicationContext relayContext;

    private static volatile @Nullable FixTestClient cachedOrderEntryClient;
    private static volatile @Nullable MarketDataTestClient cachedMarketDataClient;
    /// T-0131 — Artio siblings of the QFJ cached clients. Same JVM-wide
    /// caching pattern: created on first request, torn down on bundle
    /// transition. Connect via Aeron IPC to the same `mediaDriver`
    /// already running for the relay channel.
    private static volatile @Nullable ArtioFixTestClient cachedArtioOrderEntryClient;
    private static volatile @Nullable ArtioMarketDataTestClient cachedArtioMarketDataClient;
    /// T-0139 — the Artio MD client leases a unique CompID slot from the
    /// per-fork {@link MemberIdLeasePool} instead of the fixed `ARTIOCMDCLIENT1`,
    /// so a bucket-transition re-create never collides with the prior (still
    /// closing) session. The MD engine accepts any CompID (no auth strategy),
    /// so no venue registration is needed — only uniqueness + cooldown.
    private static volatile MemberIdLeasePool.@Nullable Lease cachedArtioMdLease;
    /// T-0139 — the Artio OE client likewise leases a unique CompID. Unlike MD,
    /// the OE engine enforces membership, so the leased CompID is registered at
    /// runtime via {@link com.soliscode.market.api.MembershipService} before
    /// logon (re-registered after each context incarnation).
    private static volatile MemberIdLeasePool.@Nullable Lease cachedArtioOeLease;

    /// Harness-level fresh-CompID retry budget for pooled client start. Each
    /// attempt uses a brand-new CompID, so retries never self-collide; the
    /// budget only needs to outlast momentary "Disconnected before session
    /// active" logon-handshake contention.
    private static final int POOLED_START_ATTEMPTS = 12;

    /// Backoff between pooled-start attempts, letting transient logon-handshake
    /// contention subside before the next attempt.
    private static final long POOLED_START_BACKOFF_MS = 400L;

    /// Principal used for the harness's runtime pool-session registrations.
    private static final com.soliscode.market.api.Principal POOL_PRINCIPAL =
            new com.soliscode.market.api.Principal(
                    "t0139-pool", java.util.Set.of("VENUE_OPERATOR"), "t0139:member-pool");
    private static final java.util.concurrent.ConcurrentHashMap<String, ArtioFixTestClient>
            ADDITIONAL_ARTIO_CLIENT_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /// T-0047: identifies the configuration bucket of the currently-alive
    /// shared context bundle. Two test classes with equal `BundleKey`
    /// reuse the same `MediaDriver` + primary + relay contexts; a class
    /// with a different key tears down and re-boots. Within a fork, only
    /// one bundle is alive at a time (QFJ's static session registry would
    /// conflict if two buckets shared CompIDs — all topology-c profiles do).
    private record BundleKey(java.util.List<String> profiles,
                             WebApplicationType webType) {}

    private static @Nullable BundleKey currentBundleKey;

    /// JVM-shared cache of additional order-entry clients keyed by CompID
    /// (Phase 2 item 2). A test class that calls `additionalOrderEntryClient(id)`
    /// and stops it in `@AfterEach` would otherwise leave QFJ's static session
    /// registry with the session in `disabled` state — breaking the next test
    /// method (or next test class) that asks for the same CompID. Caching the
    /// initiator across the whole JVM avoids the stop/restart cycle entirely.
    /// Cleared in `@AfterAll closeContexts()`.
    private static final java.util.concurrent.ConcurrentHashMap<String, FixTestClient>
            ADDITIONAL_CLIENT_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /// Primary's order-entry FIX client.
    protected FixTestClient orderEntryClient;

    /// Relay's market-data FIX client.
    protected MarketDataTestClient marketDataClient;

    /// T-0131 — Artio sibling of [#orderEntryClient]. Identity
    /// `ARTIOCCLIENT1/CMARKET`. Connects via Aeron IPC to the JVM-shared
    /// `mediaDriver`.
    protected ArtioFixTestClient artioOrderEntryClient;

    /// T-0131 — Artio sibling of [#marketDataClient]. Identity
    /// `ARTIOCMDCLIENT1/CMARKET`. Same MediaDriver as
    /// [#artioOrderEntryClient].
    protected ArtioMarketDataTestClient artioMarketDataClient;

    /// Creates a TopologyCRelaySystemTest.
    protected TopologyCRelaySystemTest() {}

    /// Additional Spring profiles to activate on the primary context beyond
    /// "topology-c-primary". Subclasses override to activate overlay YAMLs
    /// (e.g. "topology-c-peg" loads `application-topology-c-peg.yml`).
    protected String[] extraPrimaryProfiles() {
        return new String[0];
    }

    /// Additional CLI args to pass to the primary context beyond the fixed set.
    /// Subclasses override to add e.g. `--server.port=<ADMIN_PORT>` when they
    /// need an embedded web server for admin REST.
    protected String[] extraPrimaryArgs() {
        return new String[0];
    }

    /// Web application type for the primary context.
    /// Default is NONE (no embedded HTTP server). Admin REST test subclasses
    /// override to SERVLET to expose the admin REST endpoints.
    protected WebApplicationType primaryWebApplicationType() {
        return WebApplicationType.NONE;
    }

    /// Returns the admin HTTP server port allocated for this JVM.
    /// Only meaningful when {@link #primaryWebApplicationType()} returns SERVLET.
    protected static int adminServerPort() {
        return SharedPorts.ADMIN_SERVER_PORT;
    }

    /// Returns the order-entry FIX port allocated for this JVM.
    /// Use this when creating FIX clients manually (e.g. dynamic session tests).
    protected static int orderEntryPort() {
        return SharedPorts.OE_PORT;
    }

    /// T-0131: returns the Aeron directory of the JVM-shared MediaDriver
    /// the harness boots in `bootContexts()`. Tests that create ad-hoc
    /// `ArtioFixTestClient` instances (e.g. dynamic-session-acceptance
    /// tests that register new CompIDs at runtime) need this to connect
    /// to the same MediaDriver the venue's Artio engines are using.
    ///
    /// @return the absolute path of the harness MediaDriver's Aeron dir
    protected static String mediaDriverAeronDir() {
        return Objects.requireNonNull(mediaDriver,
                "MediaDriver not initialised; bootContexts must run first")
                .aeronDirectoryName();
    }

    /// Creates a fresh, non-cached order-entry FIX client. Unlike
    /// {@link #additionalOrderEntryClient}, the returned client is not managed
    /// by the harness and MUST be stopped by the caller (e.g. in
    /// {@code @AfterEach}). Safe to stop because this client is not registered
    /// in the JVM-shared cache.
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID)
    /// @return a started FixTestClient
    protected static FixTestClient freshOrderEntryClient(final String senderCompId) {
        FixTestClient client = new FixTestClient("localhost",
                        SharedPorts.OE_PORT, senderCompId, "CMARKET");
        client.start();
        return client;
    }

    /// T-0131 — Artio sibling of [#freshOrderEntryClient]. The returned
    /// client is **not** kept in the JVM-shared cache; callers MUST stop
    /// it themselves (typically in `@AfterEach`). Used by tests that need
    /// per-test session-state isolation — e.g.
    /// `TopologyCCancelOnDisconnectSystemTest` which kills the underlying
    /// connection to verify cancel-on-disconnect fires.
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID)
    /// @return a started ArtioFixTestClient
    protected static ArtioFixTestClient freshArtioOrderEntryClient(final String senderCompId) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.OE_PORT, senderCompId, "CMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriverAeronDir());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        // T-0131 — like the cached helper, wait for the venue acceptor
        // to register the session before returning; callers fire orders
        // immediately afterwards and we must not race the registration.
        waitForArtioVenueSessionRegistered(senderCompId);
        return client;
    }

    /// Boots an Aeron `MediaDriver` and the primary + relay Spring contexts
    /// for this test class's configuration bucket — OR reuses an existing
    /// bundle from a previous test class if the bucket matches.
    ///
    /// **T-0047**: when the prior class shares this class's `BundleKey`
    /// (`extraPrimaryProfiles` + `primaryWebApplicationType`), we keep the
    /// existing contexts alive and skip both teardown and re-boot — saving
    /// ~12s per shared class. When the key differs (a topology-c overlay
    /// profile, e.g. `topology-c-peg` or `topology-c-admin-rest`), we tear
    /// down the prior bundle (releasing its FIX/admin ports) and boot a
    /// fresh one. Only one bundle is alive at a time per fork because
    /// every topology-c profile uses the same QFJ CompIDs and would
    /// collide in QFJ's static `Session.sessions` registry.
    ///
    /// `@AfterAll` is intentionally a no-op; the JVM exit reclaims the
    /// surviving bundle. Within a fork that runs many same-bucket classes
    /// in a row (the common case), context boot happens once.
    @BeforeAll
    void bootContexts() throws Exception {
        BundleKey myKey = new BundleKey(
                java.util.List.copyOf(java.util.Arrays.asList(extraPrimaryProfiles())),
                primaryWebApplicationType());

        if (myKey.equals(currentBundleKey)) {
            // Same bucket as the previous class — reuse the live bundle.
            return;
        }

        if (currentBundleKey != null) {
            // Different bucket — tear down the prior bundle so its FIX
            // ports / QFJ sessions are released before we boot ours.
            tearDownCurrentBundle();
        }

        // **T-0053**: keep ONE MediaDriver alive for the whole JVM
        // lifetime. Closing/relaunching the embedded MediaDriver per
        // bucket transition produced fresh `aeron-${pid}/${uuid}` dirs
        // and (more importantly) a brand-new client-liveness window;
        // under fork CPU contention the Aeron client conductor could
        // miss the driver's ~10s liveness heartbeat, causing the driver
        // to invalidate publications/subscriptions mid-test. The poll
        // thread then SIGSEGVed reading the unmapped log buffer. A
        // long-lived MediaDriver removes the per-transition restart
        // cost AND keeps Aeron's internal liveness state stable.
        //
        // `publicationUnblockTimeoutNs` MUST be > `clientLivenessTimeoutNs`
        // (Aeron `validateUnblockTimeout` in `Configuration.java`); the
        // 15s default is below the 5min liveness here, which fails
        // `MediaDriver.launchEmbedded` validation. Bump to 10min so the
        // constraint holds. The publication unblock timeout governs how
        // long the driver waits before unblocking a publication whose
        // publisher crashed mid-frame — irrelevant for clean test
        // shutdown, so a high value is safe.
        if (mediaDriver == null) {
            mediaDriver = MediaDriver.launchEmbedded(
                    new io.aeron.driver.MediaDriver.Context()
                            .clientLivenessTimeoutNs(java.util.concurrent.TimeUnit.MINUTES.toNanos(5))
                            .publicationUnblockTimeoutNs(java.util.concurrent.TimeUnit.MINUTES.toNanos(10))
                            .timerIntervalNs(java.util.concurrent.TimeUnit.SECONDS.toNanos(1))
                            .dirDeleteOnStart(true)
                            .dirDeleteOnShutdown(true));
        }
        String aeronDir = mediaDriver.aeronDirectoryName();

        Path adminBroadcastDir = Path.of(ADMIN_BROADCAST_DIR_BASE);
        Files.createDirectories(adminBroadcastDir);

        primaryContext = bootPrimary(aeronDir, adminBroadcastDir, extraPrimaryProfiles(),
                primaryWebApplicationType(), extraPrimaryArgs());
        relayContext = bootRelay(aeronDir, adminBroadcastDir);

        awaitAeronPublicationConnected(primaryContext, Duration.ofSeconds(10));

        // T-0131: poll for the relay-side `MarketDataArtioAcceptor` bean to
        // be present, then settle further so the embedded FixEngine's accept
        // loop has time to begin acquiring incoming libraries. Spring bean
        // wiring completes before bootRelay returns but the engine's
        // session-acceptance state machine takes a moment more — without this
        // wait the first test class in a fresh bundle (under parallel
        // forkCount=2 + reuseForks=true) hits `UNABLE_TO_LOGON: Disconnected
        // before session active` on the test-side ArtioMarketDataTestClient.
        awaitRelayMdAcceptorReady();
        try {
            // 8 s settle. The bottleneck under parallel forks is the
            // embedded Artio FixEngine accepting the test-side library's
            // logon. Previously 3 s; 8 s eliminates the
            // `UNABLE_TO_LOGON: Disconnected before session active`
            // race across all waves observed so far. Bumping higher
            // (12 s) regresses the ratelimit-profile test because the
            // session-layer rate-limit tokens deplete during the wait.
            Thread.sleep(10000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        primaryContext.getBean(com.soliscode.market.session.MarketStateManager.class)
                .open();

        currentBundleKey = myKey;
    }

    /// T-0047: no-op. The surviving bundle is reclaimed at JVM exit.
    /// Tearing down here would cost a re-boot for every same-bucket
    /// successor class (the very overhead this task removes).
    @AfterAll
    static void closeContexts() {
        // intentionally empty
    }

    /// Shuts the current shared bundle (FIX clients, contexts, MediaDriver)
    /// so its ports and QFJ sessions are freed before a different-bucket
    /// class boots. Mirrors the pre-T-0047 `closeContexts()` body.
    private static void tearDownCurrentBundle() {
        for (FixTestClient c : ADDITIONAL_CLIENT_CACHE.values()) {
            try { c.stop(); } catch (Exception ignore) { /* shutdown */ }
        }
        ADDITIONAL_CLIENT_CACHE.clear();
        // T-0131 — same JVM-wide-cache lifecycle for the Artio siblings.
        for (ArtioFixTestClient c : ADDITIONAL_ARTIO_CLIENT_CACHE.values()) {
            try { c.stop(); } catch (Exception ignore) { /* shutdown */ }
        }
        ADDITIONAL_ARTIO_CLIENT_CACHE.clear();
        if (cachedOrderEntryClient != null) {
            try { cachedOrderEntryClient.stop(); } catch (Exception ignore) { /* shutdown */ }
            cachedOrderEntryClient = null;
        }
        if (cachedMarketDataClient != null) {
            try { cachedMarketDataClient.stop(); } catch (Exception ignore) { /* shutdown */ }
            cachedMarketDataClient = null;
        }
        if (cachedArtioOrderEntryClient != null) {
            try { cachedArtioOrderEntryClient.stop(); } catch (Exception ignore) { /* shutdown */ }
            cachedArtioOrderEntryClient = null;
        }
        // T-0139: return the OE CompID slot to the pool (client stop() awaited
        // clean disconnect; cooldown bars immediate reuse).
        MemberIdLeasePool.Lease oeLease = cachedArtioOeLease;
        if (oeLease != null) {
            MemberIdLeasePool.forRole(MemberIdLeasePool.Role.ORDER_ENTRY).release(oeLease);
            cachedArtioOeLease = null;
        }
        if (cachedArtioMarketDataClient != null) {
            try { cachedArtioMarketDataClient.stop(); } catch (Exception ignore) { /* shutdown */ }
            cachedArtioMarketDataClient = null;
        }
        // T-0139: return the MD CompID slot to the pool (the client's stop()
        // already awaited clean disconnect); the cooldown bars immediate reuse.
        MemberIdLeasePool.Lease mdLease = cachedArtioMdLease;
        if (mdLease != null) {
            MemberIdLeasePool.forRole(MemberIdLeasePool.Role.MARKET_DATA).release(mdLease);
            cachedArtioMdLease = null;
        }
        if (relayContext != null) {
            relayContext.close();
            relayContext = null;
        }
        if (primaryContext != null) {
            primaryContext.close();
            primaryContext = null;
        }
        // **T-0053**: deliberately do NOT close `mediaDriver` here. It
        // is JVM-static and shared across all bundles in this fork; see
        // `bootContexts()` for rationale.
        currentBundleKey = null;
    }

    @BeforeEach
    void ensureClients() {
        if (cachedOrderEntryClient == null) {
            FixTestClient c = new FixTestClient("localhost",
                            SharedPorts.OE_PORT, "CCLIENT1", "CMARKET");
            c.start();
            cachedOrderEntryClient = c;
        }
        if (cachedMarketDataClient == null) {
            MarketDataTestClient c = new MarketDataTestClient("localhost",
                            SharedPorts.MD_PORT, "CMDCLIENT1", "CMARKET");
            c.start();
            cachedMarketDataClient = c;
        }
        // T-0131 — Artio siblings reuse the same JVM-shared MediaDriver
        // already running for the relay channel. The OE client targets
        // the primary's session-layer Artio engine; the MD client
        // targets the relay's MD Artio engine. Both use stream IDs
        // pinned to OE=13/14 (the engine-side defaults are MD=1/2).
        if (cachedArtioOrderEntryClient == null) {
            cachedArtioOrderEntryClient = startPooledArtioOeClient();
        }
        if (cachedArtioMarketDataClient == null) {
            cachedArtioMarketDataClient = startPooledArtioMdClient();
        }
        this.orderEntryClient = Objects.requireNonNull(cachedOrderEntryClient);
        this.marketDataClient = Objects.requireNonNull(cachedMarketDataClient);
        this.artioOrderEntryClient = Objects.requireNonNull(cachedArtioOrderEntryClient);
        this.artioMarketDataClient = Objects.requireNonNull(cachedArtioMarketDataClient);

        // T-0023: reset matching/session state between test methods.
        // `TestResetService` is now wired on topology-C primary because its
        // `MarketDataFIXAcceptor` dependency was made optional — the MD
        // acceptor lives on the relay process. The reset path skips the
        // acceptor-side steps when the bean is absent.
        com.soliscode.market.app.config.TestResetService resetService =
                primaryContext().getBeanProvider(
                        com.soliscode.market.app.config.TestResetService.class)
                        .getIfAvailable();
        if (resetService != null) {
            resetService.resetAll();
        }

        // T-0047: with shared bundles across same-bucket classes, the
        // relay's `MarketDataFIXAcceptor.activeSubscriptions` and
        // `pendingInitialSnapshots` survive class boundaries. Reset them
        // explicitly so a new test class doesn't see stale subscriptions
        // bound to MDReqIDs from the prior class. The relay's depth cache
        // is reset indirectly via the post-RESET BookChanged frame the
        // primary's BookChangeConsumer emits; we add a defensive direct
        // reset here too in case the timing window slips.
        com.soliscode.market.marketdata.MarketDataArtioAcceptor relayMdAcceptor =
                relayContext().getBeanProvider(
                        com.soliscode.market.marketdata.MarketDataArtioAcceptor.class)
                        .getIfAvailable();
        if (relayMdAcceptor != null) {
            // T-0121 Wave 4: per-session subscription state lives in the
            // Artio bridge + adapter, not the acceptor; the bridge clears it
            // on `onSessionDisconnectArtio` when initiators disconnect.
            relayMdAcceptor.drainPendingEvents();
        }
        com.soliscode.market.marketdata.DepthCacheStore relayDepthCache =
                relayContext().getBeanProvider(
                        com.soliscode.market.marketdata.DepthCacheStore.class)
                        .getIfAvailable();
        if (relayDepthCache != null) {
            relayDepthCache.reset();
        }

        // Re-open the market between tests. `MarketDataRelayTopologyCSystemTest`
        // and other ported tests may invoke `EodResetScheduler.runEndOfDayReset()`
        // which transitions the market to CLOSED; without reopening here, new
        // orders submitted by subsequent test classes are silently rejected.
        // Idempotent — `open()` is a no-op if the market is already open.
        primaryContext().getBean(com.soliscode.market.session.MarketStateManager.class)
                .open();

        this.orderEntryClient.clearCaptured();
        this.marketDataClient.clearCaptured();
        this.artioOrderEntryClient.clearCaptured();
        this.artioMarketDataClient.clearCaptured();
    }

    /// T-0131 — Artio sibling of [#additionalOrderEntryClient]. JVM-wide
    /// cached on first request and reused across test methods / classes
    /// in the same bundle; stopped on bundle transition. The target CompID
    /// must be registered in the topology-c-primary YAML sessions list.
    ///
    /// **Important:** like the QFJ-side helper, callers must NOT call
    /// `stop()` on the returned client — doing so would evict it from
    /// the bundle's cache and any subsequent call for the same CompID
    /// would have to re-register.
    ///
    /// @param senderCompId the SenderCompID
    /// @return a started ArtioFixTestClient
    protected ArtioFixTestClient additionalArtioOrderEntryClient(final String senderCompId) {
        ArtioFixTestClient cached = ADDITIONAL_ARTIO_CLIENT_CACHE.computeIfAbsent(senderCompId, id -> {
            ArtioFixTestClient client = new ArtioFixTestClient(
                    "localhost", SharedPorts.OE_PORT, id, "CMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    Objects.requireNonNull(mediaDriver).aeronDirectoryName());
            client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            client.start();
            waitForArtioVenueSessionRegistered(id);
            return client;
        });
        cached.clearCaptured();
        return cached;
    }

    /// T-0139 — registers a leased order-entry CompID with the running venue at
    /// runtime (so the membership-enforcing OE acceptor accepts the logon),
    /// idempotently: a no-op if already present in the current context
    /// incarnation; re-applied after a bucket-transition context reboot. Uses
    /// the existing `MembershipService.addSession` API under firm 1.
    protected static void registerPooledOeSession(final String clientCompId) {
        com.soliscode.market.api.MembershipService svc = primaryContext()
                .getBeanProvider(com.soliscode.market.api.MembershipService.class)
                .getIfAvailable();
        if (svc == null) {
            return;
        }
        if (svc.findSession("CMARKET", clientCompId).isPresent()) {
            return;
        }
        try {
            svc.addSession(new com.soliscode.market.api.NewSessionRequest(
                            clientCompId, "CMARKET", /*firmId=*/ 1,
                            com.soliscode.market.api.SessionType.ORDER_ENTRY,
                            java.util.Set.of(), /*cancelOnDisconnect=*/ false),
                    POOL_PRINCIPAL, "T-0139 pooled OE session").get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted registering " + clientCompId, e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("Failed to register pooled OE session "
                    + clientCompId, e.getCause());
        }
        waitForArtioVenueSessionRegistered(clientCompId);
    }

    /// T-0139 — starts the cached Artio MD client, retrying transient logon
    /// failures with a **fresh leased CompID** each attempt. The MD client does
    /// a single internal attempt; a same-CompID retry after a "Disconnected
    /// before session active" first attempt collides with its own half-created
    /// engine session, so the retry must re-lease. MD needs no venue
    /// registration (the MD engine accepts any CompID).
    private static ArtioMarketDataTestClient startPooledArtioMdClient() {
        RuntimeException last = null;
        for (int i = 0; i < POOLED_START_ATTEMPTS; i++) {
            MemberIdLeasePool.Lease lease =
                    MemberIdLeasePool.forRole(MemberIdLeasePool.Role.MARKET_DATA).acquire();
            ArtioMarketDataTestClient c = new ArtioMarketDataTestClient(
                    "localhost", SharedPorts.MD_PORT, lease.compId("ARTIOCMDPOOL"), "CMARKET",
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    Objects.requireNonNull(mediaDriver).aeronDirectoryName());
            c.setMaxStartAttempts(1);
            try {
                c.start();
                cachedArtioMdLease = lease;
                return c;
            } catch (RuntimeException e) {
                last = e;
                try { c.stop(); } catch (RuntimeException ignore) { /* half-session */ }
                java.util.concurrent.locks.LockSupport.parkNanos(POOLED_START_BACKOFF_MS * 1_000_000L);
            }
        }
        throw new IllegalStateException("Pooled MD client failed to start after "
                + POOLED_START_ATTEMPTS + " attempts", last);
    }

    /// T-0139 — starts the cached Artio OE client, retrying transient logon
    /// failures with a fresh leased + registered CompID each attempt.
    private static ArtioFixTestClient startPooledArtioOeClient() {
        RuntimeException last = null;
        for (int i = 0; i < POOLED_START_ATTEMPTS; i++) {
            MemberIdLeasePool.Lease lease =
                    MemberIdLeasePool.forRole(MemberIdLeasePool.Role.ORDER_ENTRY).acquire();
            String oeCompId = lease.compId("ARTIOCPOOLOE");
            registerPooledOeSession(oeCompId);
            ArtioFixTestClient c = new ArtioFixTestClient(
                    "localhost", SharedPorts.OE_PORT, oeCompId, "CMARKET",
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    Objects.requireNonNull(mediaDriver).aeronDirectoryName());
            c.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            try {
                c.start();
                cachedArtioOeLease = lease;
                return c;
            } catch (RuntimeException e) {
                last = e;
                try { c.stop(); } catch (RuntimeException ignore) { /* half-session */ }
                java.util.concurrent.locks.LockSupport.parkNanos(POOLED_START_BACKOFF_MS * 1_000_000L);
            }
        }
        throw new IllegalStateException("Pooled OE client failed to start after "
                + POOLED_START_ATTEMPTS + " attempts", last);
    }

    private static void waitForArtioVenueSessionRegistered(final String senderCompId) {
        ArtioMarketAcceptor acceptor = primaryContext()
                .getBeanProvider(ArtioMarketAcceptor.class)
                .getIfAvailable();
        if (acceptor == null) {
            return;
        }
        Duration timeout = Duration.ofSeconds(5);
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (acceptor.isSessionRegistered(senderCompId, "CMARKET")) {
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

    /// Returns a JVM-cached additional order-entry FIX client for the given
    /// CompID. Started on first request, kept alive across all test methods
    /// and test classes, stopped in `@AfterAll closeContexts()`.
    /// The target CompID must be registered in the topology-c-primary YAML
    /// sessions list.
    ///
    /// **Important:** callers must NOT call `stop()` on the returned client
    /// — doing so puts QFJ's static session registry into a `disabled` state
    /// that the next caller's logon attempt will hit as
    /// `Logon attempt when session is disabled` (or `Connection refused` if
    /// the underlying socket is mid-cycle). The harness manages the
    /// lifecycle. Tests should call `clearCaptured()` if they need a clean
    /// message buffer.
    ///
    /// @param senderCompId the SenderCompID (must match a configured TargetCompID)
    /// @return a started FixTestClient
    protected FixTestClient additionalOrderEntryClient(final String senderCompId) {
        FixTestClient cached = ADDITIONAL_CLIENT_CACHE.computeIfAbsent(senderCompId, id -> {
            FixTestClient client = new FixTestClient("localhost",
                            SharedPorts.OE_PORT, id, "CMARKET");
            client.start();
            return client;
        });
        cached.clearCaptured();
        return cached;
    }

    /// T-0131 — Artio drop-copy client. Connects via Aeron
    /// IPC to the venue's DC engine on stream IDs 15/16
    /// ([#DC_INBOUND_STREAM_ID] / [#DC_OUTBOUND_STREAM_ID]) and the
    /// `market.drop-copy.port`. Each call returns a fresh client — not
    /// cached. Callers MUST stop the returned client themselves.
    ///
    /// @param senderCompId the SenderCompID (must match a configured
    ///     DROP_COPY session in the topology-c-primary YAML)
    /// @return a started ArtioFixTestClient connected to the DC port
    protected ArtioFixTestClient artioDropCopyClient(final String senderCompId) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", SharedPorts.DC_PORT, senderCompId, "CMARKET",
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriverAeronDir());
        client.libraryStreamIds(DC_INBOUND_STREAM_ID, DC_OUTBOUND_STREAM_ID);
        client.start();
        // T-0131 — like the OE-side helper, wait for the venue to have
        // registered the DC session before returning, so callers fanning
        // trades immediately afterwards don't race the consumer thread.
        waitForArtioVenueSessionRegistered(senderCompId);
        return client;
    }

    /// Accessor for subclasses that need the primary context directly.
    ///
    /// @return the primary Spring application context
    protected static ConfigurableApplicationContext primaryContext() {
        return Objects.requireNonNull(primaryContext);
    }

    /// Accessor for subclasses that need the relay context directly.
    ///
    /// @return the relay Spring application context
    protected static ConfigurableApplicationContext relayContext() {
        return Objects.requireNonNull(relayContext);
    }

    // ------------------------------------------------------------------
    // context bootstrap
    // ------------------------------------------------------------------

    private static void awaitRelayMdAcceptorReady() {
        if (relayContext == null) {
            return;
        }
        Duration timeout = Duration.ofSeconds(15);
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            com.soliscode.market.marketdata.MarketDataArtioAcceptor acceptor =
                    relayContext.getBeanProvider(
                            com.soliscode.market.marketdata.MarketDataArtioAcceptor.class)
                            .getIfAvailable();
            if (acceptor != null) {
                return;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void awaitAeronPublicationConnected(
            final ConfigurableApplicationContext ctx, final Duration timeout) {
        RelayChannel channel = ctx.getBean(RelayChannel.class);
        if (!(channel instanceof AeronRelayChannel aeronChannel)) {
            return;
        }
        Instant deadline = Instant.now().plus(timeout);
        while (!aeronChannel.isPublicationConnected()) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException(
                        "Aeron publication did not connect within " + timeout);
            }
            Thread.onSpinWait();
        }
    }

    private static ConfigurableApplicationContext bootPrimary(final String aeronDir,
                                                               final Path adminBroadcastDir,
                                                               final String[] extraProfiles,
                                                               final WebApplicationType webType,
                                                               final String[] extraArgs) {
        SpringApplication app = new SpringApplication(MarketApplication.class);
        String[] profiles = Stream.concat(
                Stream.of("topology-c-primary"),
                Arrays.stream(extraProfiles))
                .toArray(String[]::new);
        app.setAdditionalProfiles(profiles);
        app.setWebApplicationType(webType);
        app.setRegisterShutdownHook(false);
        String[] fixedArgs = {
                "--market.order-entry.port=" + SharedPorts.OE_PORT,
                "--market.market-data.port=0",
                "--market.drop-copy.port=" + SharedPorts.DC_PORT,
                "--market.persistence.command-log-path=" + SharedPorts.COMMAND_LOG,
                "--market.persistence.event-log-path=" + SharedPorts.EVENT_LOG,
                "--market.persistence.snapshot-path=" + SharedPorts.SNAPSHOT,
                "--market.market-data.relay-channel.aeron.media-driver-dir=" + aeronDir,
                "--market.market-data.relay-channel.aeron.driver-timeout-ms=300000",
                // T-0131 — point the Artio acceptor at the JVM-shared
                // MediaDriver the test harness already started for the
                // relay channel. Without `external-driver=true` Artio
                // would launch its own embedded driver, which the test
                // harness's ArtioFixTestClient (also pointed at the
                // shared driver) could not see.
                "--market.artio.external-driver=true",
                "--market.artio.aeron-directory=" + aeronDir,
                "--market.admin.broadcast.mode=PRIMARY",
                "--market.admin.broadcast.log-path=" + adminBroadcastDir,
                "--market.admin.broadcast.park-nanos-on-idle=100000"
        };
        String[] allArgs = Stream.concat(Arrays.stream(fixedArgs), Arrays.stream(extraArgs))
                .toArray(String[]::new);
        return app.run(allArgs);
    }

    private static ConfigurableApplicationContext bootRelay(final String aeronDir,
                                                             final Path adminBroadcastDir) {
        SpringApplication app = new SpringApplication(MarketDataRelayApplication.class);
        app.setAdditionalProfiles("topology-c-relay");
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setRegisterShutdownHook(false);
        return app.run(
                "--market.market-data.port=" + SharedPorts.MD_PORT,
                "--market.market-data.relay-channel.aeron.media-driver-dir=" + aeronDir,
                "--market.market-data.relay-channel.aeron.driver-timeout-ms=300000",
                // T-0131 — same external-driver pin as the primary so the
                // relay's MD Artio engine binds to the shared driver, and
                // the test harness's ArtioMarketDataTestClient can find it.
                "--market.artio.external-driver=true",
                "--market.artio.aeron-directory=" + aeronDir,
                "--market.admin.broadcast.mode=TAILER",
                "--market.admin.broadcast.log-path=" + adminBroadcastDir,
                "--market.admin.broadcast.park-nanos-on-idle=100000");
    }
}
