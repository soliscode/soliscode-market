package com.soliscode.market.test.marketdata;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.marketdata.fixmd.MdArtioFixFramer;
import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.artiogen.builder.MarketDataRequestEncoder;
import com.soliscode.market.session.artiogen.builder.TestRequestEncoder;
import com.soliscode.market.test.TestWorkFiles;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.builder.AbstractLogonEncoder;
import uk.co.real_logic.artio.builder.AbstractLogoutEncoder;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.fixt.FixDictionaryImpl;
import uk.co.real_logic.artio.fixt.builder.LogonEncoder;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionCustomisationStrategy;

/// Artio sibling of [MarketDataTestClient]. T-0131 MD-client foundation
/// piece — the analogue of T-0131's (2/2) order-entry work, but for
/// the MD port. Preserves the subset of `MarketDataTestClient`'s public
/// API that the ~10 MD-touching system tests actually use, while
/// retiring the QFJ initiator backend and `QuickFIX/J Message` return
/// types.
///
/// **What's preserved**:
/// - Lifecycle: `start()` / `stop()`
/// - Subscribe / unsubscribe: `subscribe(symbol)`, `subscribeIncremental(symbol)`,
///   `unsubscribe(symbol)`, and the `*AndReturnReqId` variants used by
///   latency-tap perf ITs
/// - Inbound waits: `awaitSnapshot(symbol, timeout)`,
///   `awaitSnapshotWith(symbol, bidLevels, askLevels, timeout)`,
///   `awaitIncremental(symbol, timeout)`,
///   `awaitMarketDataRequestReject(timeout)`
/// - Negative asserts: `assertNoSnapshotWithin(symbol, duration)`,
///   `assertNoIncrementalWithin(symbol, duration)`
/// - Capture management: `clearCaptured()`, `drainAndClear(window)`,
///   `capturedSnapshots(symbol)`, `capturedIncrementalCount(symbol)`
/// - Latency taps (T-0073 / T-0097): `subscribeSendNanos`,
///   `firstSnapshotArrivalNanos`, `incrementalArrivalNanos`,
///   `clearLatencyTaps`
///
/// **What's intentionally not ported**:
/// - The static throughput counters and `setThroughputLeanMode` — these
///   are only used by `MdThroughputBenchmark` which can stay on the QFJ
///   client until benchmark migration becomes worth its own foundation.
/// - The `send(QuickFIX/J Message)` escape hatch — outbound is always
///   Artio-native via the internal `sendMarketDataRequest` helper.
public final class ArtioMarketDataTestClient implements SessionHandler {

    /// Default heartbeat interval (matches the QFJ-side client).
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;

    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketDataTestClient.class);
    /// T-0207: bound on an [#awaitVenueProcessed] barrier.
    private static final Duration BARRIER_TIMEOUT = Duration.ofSeconds(10);

    private static final int POLL_FRAGMENT_LIMIT = 10;

    /// FIX field separator (`SOH`), used when hand-building the `35=BW` body.
    private static final char SOH_CHAR = (char) 0x01;

    private final String host;
    private final int port;
    private final String senderCompId;
    private final String targetCompId;
    @SuppressWarnings("UnusedVariable")
    private final int heartbeatIntervalSeconds;
    private final @Nullable String aeronDirectory;

    /// T-0034 / ADR-034: when non-null, the client logs on with the **FIXT.1.1**
    /// session layer (`BeginString=FIXT.1.1`) and sets this value as the Logon's
    /// `DefaultApplVerID (1137)`. `null` (the default) keeps the FIX 4.4 logon.
    /// Set via [#enableFixt11] before [#start].
    private volatile @Nullable String fixtDefaultApplVerId;

    /// T-0216: when true, subscription requests list `MDEntryType=2 (Trade)` after Bid and
    /// Offer. Off by default; [#clearCaptured] turns it off again.
    private volatile boolean requestTrades;

    // Inbound capture
    private final ConcurrentHashMap<String, BlockingQueue<FixView>> snapshotQueues =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, BlockingQueue<FixView>> incrementalQueues =
            new ConcurrentHashMap<>();
    /// `MDReqID` → symbol map for incremental subscriptions — `35=X`
    /// carries `MDReqID` but not `Symbol`, so we look it up.
    private final ConcurrentHashMap<String, String> incrementalReqIdToSymbol =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<FixView> allMessages = new CopyOnWriteArrayList<>();
    /// T-0215: captured `SecurityStatus (35=f)` messages, by symbol.
    private final ConcurrentHashMap<String, BlockingQueue<FixView>> securityStatusQueues =
            new ConcurrentHashMap<>();
    private final BlockingQueue<FixView> rejectQueue = new LinkedBlockingQueue<>();
    /// T-0175: captured `ApplicationMessageRequestAck (35=BX)` responses to a
    /// FIX 5.0 `35=BW` REPLAY request.
    private final BlockingQueue<FixView> applicationMessageAckQueue = new LinkedBlockingQueue<>();
    /// T-0207: pending [#awaitVenueProcessed] barriers, by `TestReqID`.
    private final ConcurrentHashMap<String, CountDownLatch> heartbeatWaiters = new ConcurrentHashMap<>();
    /// T-0177: captured `ApplicationMessageReport (35=BY)` retransmission-complete
    /// reports.
    private final BlockingQueue<FixView> applicationMessageReportQueue = new LinkedBlockingQueue<>();
    /// Symbols this client currently believes it has open subscriptions for.
    /// The bridge tracks subscription state per `(session, instrumentId)` and
    /// makes a second `subscribe` for the same pair a no-op (no fresh initial
    /// snapshot). Because the test client lives for the full JVM run
    /// (SharedClients pattern), `onSessionDisconnectArtio` — which would
    /// normally drop these on logout — never fires between tests. So we
    /// auto-unsubscribe in [#clearCaptured] to give each `@BeforeEach` a
    /// clean slate. Guarded by `this` since subscribe/unsubscribe also bump
    /// `reqIdCounter` which is not thread-safe.
    private final Set<String> activeSubscriptions = new HashSet<>();

    // Latency taps (T-0073 / T-0097)
    private final ConcurrentHashMap<String, Long> subscribeSendNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> firstSnapshotArrivalNanos =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> incrementalArrivalNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> incrementalArrivalByReqId =
            new ConcurrentHashMap<>();

    // Lifecycle
    private volatile @Nullable FixLibrary library;
    /// T-0262: the library's monitoring file, removed on [#stop].
    private volatile @Nullable Path monitoringFile;
    private volatile @Nullable Session session;
    private volatile @Nullable Thread pollThread;
    private volatile boolean running;
    private final CountDownLatch logonLatch = new CountDownLatch(1);
    private int reqIdCounter;
    /// Internal same-CompID logon retry budget. Defaults to 10 (helps
    /// fixed-CompID callers under load). Pooled callers set this to 1 and retry
    /// at the harness level with a *fresh* CompID instead — a same-CompID retry
    /// after a "Disconnected before session active" first attempt collides with
    /// its own half-created engine session (T-0139).
    private volatile int maxStartAttempts = 10;
    /// T-0257: the library streams of the engine this client initiates through; `-1` for the
    /// default (the venue's market-data engine, in the in-JVM test harness).
    private int inboundLibraryStream = -1;
    private int outboundLibraryStream = -1;

    /// Production ctor.
    ///
    /// @param hostArg                          remote host of the Artio MD acceptor
    /// @param portArg                          remote MD port
    /// @param senderCompIdArg                  sender CompID (own side)
    /// @param targetCompIdArg                  target CompID (peer side)
    /// @param heartbeatIntervalSecondsArg      heartbeat interval (FIX tag 108)
    /// @param aeronDirectoryArg                Aeron MediaDriver dir (must match the acceptor's
    ///                                          driver); `null` to use the system default
    public ArtioMarketDataTestClient(final String hostArg, final int portArg,
                                      final String senderCompIdArg, final String targetCompIdArg,
                                      final int heartbeatIntervalSecondsArg,
                                      final @Nullable String aeronDirectoryArg) {
        this.host = hostArg;
        this.port = portArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        this.heartbeatIntervalSeconds = heartbeatIntervalSecondsArg;
        this.aeronDirectory = aeronDirectoryArg;
    }

    // --- Lifecycle ---

    /// T-0034 / ADR-034 — switches this client to a **FIXT.1.1** logon. After
    /// calling this (before [#start]), the initiator selects the FIXT session
    /// dictionary (`BeginString=FIXT.1.1`) and stamps the Logon's
    /// `DefaultApplVerID (1137)` with `defaultApplVerId` (e.g. `"9"` for FIX 5.0
    /// SP2), so the venue's `MdLogonAuthenticationStrategy` negotiates the
    /// application version per F-038 DIA-4 / DIA-5.
    ///
    /// @param defaultApplVerId the FIX `ApplVerID` enum value for the Logon's
    ///                         `DefaultApplVerID (1137)` (e.g. `"9"`)
    public void enableFixt11(final String defaultApplVerId) {
        this.fixtDefaultApplVerId = defaultApplVerId;
    }

    /// Boots the `FixLibrary`, awaits its handshake with the MD engine,
    /// and initiates the FIX session. Blocks up to 20s for the round-trip
    /// Logon.
    ///
    /// Retries *transient* logon failures with backoff: when many heavy
    /// shared-context test classes churn (bucket transitions) faster than the
    /// engine releases the prior session for this CompID, the initiate can come
    /// back `DUPLICATE_SESSION` ("Currently owned by ...") or "Disconnected
    /// before session active". These clear once the stale session is reaped, so
    /// we tear down the partial library and retry rather than failing the test.
    /// T-0257: initiates through the engine with these library streams instead of the default
    /// one. A venue whose market-data engine runs in sole-library mode takes no second library,
    /// so a client initiates through another engine on the same media driver (the venue's
    /// order-entry engine: 13/14). Must be called before [#start].
    ///
    /// @param inboundArg  inbound stream ID (library → engine); `-1` for default
    /// @param outboundArg outbound stream ID (engine → library); `-1` for default
    public void libraryStreamIds(final int inboundArg, final int outboundArg) {
        this.inboundLibraryStream = inboundArg;
        this.outboundLibraryStream = outboundArg;
    }

    /// Sets the internal same-CompID logon retry budget (see field doc). Pooled
    /// callers set this to 1 so the harness can retry with a fresh CompID.
    ///
    /// @param attempts the maximum number of logon attempts (clamped to at least 1)
    public void setMaxStartAttempts(final int attempts) {
        this.maxStartAttempts = Math.max(1, attempts);
    }

    /// Connects and logs on, retrying transient same-CompID logon failures up to
    /// the configured [#setMaxStartAttempts] budget.
    public void start() {
        final int maxAttempts = maxStartAttempts;
        IllegalStateException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                startOnce();
                return;
            } catch (final IllegalStateException e) {
                last = e;
                cleanupAfterFailedStart();
                if (!isTransientLogonFailure(e) || attempt == maxAttempts) {
                    throw e;
                }
                LOG.warn("ArtioMarketDataTestClient logon attempt {}/{} failed transiently"
                                + " (sender={}): {} — retrying",
                        attempt, maxAttempts, senderCompId, e.getMessage());
                LockSupport.parkNanos(Duration.ofMillis(500L * attempt).toNanos());
            }
        }
        throw last; // unreachable: the loop either returns or throws on the last attempt
    }

    private void startOnce() {
        final String fixtApplVerId = fixtDefaultApplVerId;

        LibraryConfiguration cfg = new LibraryConfiguration();
        cfg.libraryAeronChannels(List.of("aeron:ipc"));
        // T-0262: removed when the client stops (Artio's default is never removed).
        final Path monitoring = TestWorkFiles.newMonitoringFile("artio-test-md-client");
        monitoringFile = monitoring;
        cfg.monitoringFile(monitoring.toString());
        cfg.sessionAcquireHandler((acquiredSession, info) -> this);
        if (aeronDirectory != null) {
            cfg.aeronContext().aeronDirectoryName(aeronDirectory);
        }
        if (inboundLibraryStream != -1) {
            cfg.inboundLibraryStream(inboundLibraryStream);
        }
        if (outboundLibraryStream != -1) {
            cfg.outboundLibraryStream(outboundLibraryStream);
        }
        // T-0034 / ADR-034: stamp DefaultApplVerID (1137) on the FIXT.1.1 Logon.
        if (fixtApplVerId != null) {
            cfg.sessionCustomisationStrategy(new Fixt11LogonCustomisation(fixtApplVerId));
        }

        FixLibrary lib = FixLibrary.connect(cfg);
        this.library = lib;
        startPollThread(lib);

        // The library handshakes with the MD engine on the poll thread.
        awaitLibraryConnected(lib, Duration.ofSeconds(10));

        SessionConfiguration.Builder sessionBuilder = SessionConfiguration.builder()
                .address(host, port)
                .senderCompId(senderCompId)
                .targetCompId(targetCompId);
        if (fixtApplVerId != null) {
            // Select the FIXT.1.1 session dictionary so the initiator frames
            // BeginString=FIXT.1.1 and uses the FIXT LogonEncoder.
            sessionBuilder.fixDictionary(FixDictionaryImpl.class);
        }
        SessionConfiguration sessionCfg = sessionBuilder.build();

        // T-0255: under the library's send lock; the poll thread writes through the same publication.
        Reply<Session> reply = SessionOutboundWriter.initiate(lib, sessionCfg);
        awaitReply(reply, Duration.ofSeconds(20));
        Session newSession = reply.resultIfPresent();
        if (newSession == null) {
            throw new IllegalStateException(
                    "Artio MD session initiate returned no session; state=" + reply.state());
        }
        this.session = newSession;
        logonLatch.countDown();
        LOG.info("ArtioMarketDataTestClient logon complete: sender={}", senderCompId);
    }

    /// True for logon errors that resolve once the engine reaps a stale session
    /// for this CompID — safe to retry.
    private static boolean isTransientLogonFailure(final IllegalStateException e) {
        String msg = e.getMessage();
        return msg != null
                && (msg.contains("DUPLICATE_SESSION")
                || msg.contains("Disconnected before session active"));
    }

    /// Tears down a partially-started library + poll thread so a retry of
    /// {@link #startOnce()} begins from a clean slate.
    private void cleanupAfterFailedStart() {
        stopPollThread();
        FixLibrary lib = library;
        if (lib != null) {
            try {
                lib.close();
            } catch (final RuntimeException e) {
                LOG.warn("FixLibrary.close (failed-start cleanup) threw: {}", e.toString());
            }
            library = null;
        }
        session = null;
    }

    /// Logout, disconnect, and shut down the poll thread + library.
    public void stop() {
        LOG.info("ArtioMarketDataTestClient stopping: sender={}", senderCompId);
        Session s = session;
        if (s != null) {
            try {
                SessionOutboundWriter.logoutAndDisconnect(s);
            } catch (final RuntimeException e) {
                LOG.warn("logoutAndDisconnect threw: {}", e.toString());
            }
            // Keep the poll thread running while the logout/disconnect propagates
            // to the engine, so it releases this CompID's session before the next
            // (bucket-transition) client logs on — otherwise the re-logon races the
            // stale session and the engine answers DUPLICATE_SESSION.
            awaitDisconnected(s, Duration.ofSeconds(5));
        }
        stopPollThread();
        FixLibrary lib = library;
        if (lib != null) {
            try {
                lib.close();
            } catch (final RuntimeException e) {
                LOG.warn("FixLibrary.close threw: {}", e.toString());
            }
            library = null;
        }
        final Path monitoring = monitoringFile;
        if (monitoring != null) {
            TestWorkFiles.delete(monitoring);
            monitoringFile = null;
        }
        session = null;
    }

    // --- Subscribe / unsubscribe ---

    /// Sends a `MarketDataRequest (35=V)` with
    /// `SubscriptionRequestType=1 (snapshot+updates)` and
    /// `MDUpdateType=0 (FULL_REFRESH)`.
    ///
    /// @param symbol the instrument symbol to subscribe to
    public void subscribe(final String symbol) {
        synchronized (this) {
            snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
            String reqId = "MDREQ-" + ++reqIdCounter;
            subscribeSendNanos.putIfAbsent(reqId, System.nanoTime());
            sendMarketDataRequest(reqId, symbol, '1' /* SNAPSHOT_UPDATES */, 0 /* FULL_REFRESH */);
            activeSubscriptions.add(symbol);
        }
    }

    /// Feature 041 (T-0294): subscribes to the instrument a SecurityID (48) and SecurityIDSource (22)
    /// identify, without its Symbol; the snapshots arrive under the Symbol the venue reports,
    /// `symbol`.
    ///
    /// @param symbol     the Symbol the venue reports the instrument under
    /// @param securityId the SecurityID
    /// @param source     the SecurityIDSource FIX value, e.g. `"1"` for CUSIP
    /// @return the request's `MDReqID`
    public String subscribeBySecurityId(final String symbol, final String securityId, final String source) {
        synchronized (this) {
            snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
            String reqId = "MDREQ-" + ++reqIdCounter;
            subscribeSendNanos.putIfAbsent(reqId, System.nanoTime());
            MarketDataRequestEncoder enc = new MarketDataRequestEncoder();
            if (fixtDefaultApplVerId != null) {
                enc.header().beginString("FIXT.1.1");
            }
            enc.mDReqID(reqId);
            enc.subscriptionRequestType('1');
            enc.marketDepth(5);
            enc.mDUpdateType(0);
            enc.mDEntryTypesGroup(2).mDEntryType('0').next().mDEntryType('1');
            MarketDataRequestEncoder.RelatedSymGroupEncoder sym = enc.relatedSymGroup(1);
            sym.instrument().securityID(securityId);
            sym.instrument().securityIDSource(source);
            send(enc);
            activeSubscriptions.add(symbol);
            return reqId;
        }
    }

    /// Feature 041 (T-0294): sends an application message as it is, e.g. a SecurityListRequest; on
    /// a FIXT.1.1 session its BeginString is set to FIXT.1.1.
    ///
    /// @param encoder the message
    public void send(final Encoder encoder) {
        if (fixtDefaultApplVerId != null) {
            encoder.header().beginString("FIXT.1.1");
        }
        long result = SessionOutboundWriter.send(sessionOrThrow(), encoder);
        if (result < 0) {
            throw new IllegalStateException("send(" + encoder.getClass().getSimpleName() + ") returned " + result);
        }
    }

    /// T-0231: subscribes to several symbols with **one** `MarketDataRequest (35=V)` naming all
    /// of them in its `NoRelatedSym` group (snapshot + updates, full refresh).
    ///
    /// @param symbols the instrument symbols to subscribe to
    /// @return the request's `MDReqID`
    public String subscribeAll(final String... symbols) {
        synchronized (this) {
            for (final String symbol : symbols) {
                snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
            }
            String reqId = "MDREQ-" + ++reqIdCounter;
            sendMarketDataRequest(reqId, symbols, '1' /* SNAPSHOT_UPDATES */, 0 /* FULL_REFRESH */, 0L, 0L);
            activeSubscriptions.addAll(List.of(symbols));
            return reqId;
        }
    }

    /// T-0231: unsubscribes from several symbols with one `35=V`, and returns once the venue has
    /// applied it (as [#unsubscribe] does).
    ///
    /// @param symbols the instrument symbols to unsubscribe from
    public void unsubscribeAll(final String... symbols) {
        synchronized (this) {
            String reqId = "MDREQ-UNSUB-" + ++reqIdCounter;
            sendMarketDataRequest(reqId, symbols, '2' /* DISABLE_PREVIOUS */, -1 /* unused */, 0L, 0L);
            activeSubscriptions.removeAll(List.of(symbols));
        }
        if (!awaitVenueProcessed(BARRIER_TIMEOUT)) {
            throw new AssertionError("Venue did not answer the unsubscribe barrier within " + BARRIER_TIMEOUT);
        }
    }

    /// Variant that returns the generated `MDReqID` so latency-tap perf
    /// ITs can correlate against `subscribeSendNanos(reqId)`.
    ///
    /// @param symbol the instrument symbol to subscribe to
    /// @return the generated `MDReqID` for the subscription
    public String subscribeAndReturnReqId(final String symbol) {
        int before = reqIdCounter;
        subscribe(symbol);
        return "MDREQ-" + (before + 1);
    }

    /// T-0216: makes the subscription requests that follow list Trade (`MDEntryType=2`) as well
    /// as Bid and Offer, so the venue sends this client trades (trade-print `35=X` to an
    /// incremental subscription, a trade entry in each `35=W`). Reset by [#clearCaptured].
    ///
    /// @param on `true` to request trades
    public void requestTrades(final boolean on) {
        this.requestTrades = on;
    }

    /// Subscribe for incremental refreshes (`MDUpdateType=1`).
    ///
    /// @param symbol the instrument symbol to subscribe to
    public void subscribeIncremental(final String symbol) {
        synchronized (this) {
            snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
            incrementalQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
            String reqId = "MDREQ-INC-" + ++reqIdCounter;
            incrementalReqIdToSymbol.put(reqId, symbol);
            subscribeSendNanos.putIfAbsent(reqId, System.nanoTime());
            sendMarketDataRequest(reqId, symbol,
                    '1' /* SNAPSHOT_UPDATES */, 1 /* INCREMENTAL_REFRESH */);
            activeSubscriptions.add(symbol);
        }
    }

    /// Variant of [#subscribeIncremental] that returns the generated `MDReqID`.
    ///
    /// @param symbol the instrument symbol to subscribe to
    /// @return the generated `MDReqID` for the incremental subscription
    public String subscribeIncrementalAndReturnReqId(final String symbol) {
        int before = reqIdCounter;
        subscribeIncremental(symbol);
        return "MDREQ-INC-" + (before + 1);
    }

    /// Sends a `MarketDataRequest (35=V)` with
    /// `SubscriptionRequestType=2 (DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST)`.
    ///
    /// @param symbol the instrument symbol to unsubscribe from
    ///
    /// T-0207: returns only once the venue has applied the unsubscribe ([#awaitVenueProcessed]).
    /// FIX has no acknowledgement for an unsubscribe, so without that barrier a book change caused
    /// right after this call can still be fanned out to the subscription and arrive as a `35=X`.
    public void unsubscribe(final String symbol) {
        synchronized (this) {
            String reqId = "MDREQ-UNSUB-" + ++reqIdCounter;
            sendMarketDataRequest(reqId, symbol, '2' /* DISABLE_PREVIOUS */, -1 /* unused */);
            activeSubscriptions.remove(symbol);
        }
        if (!awaitVenueProcessed(BARRIER_TIMEOUT)) {
            throw new AssertionError("Venue did not answer the unsubscribe barrier for " + symbol
                    + " within " + BARRIER_TIMEOUT);
        }
    }

    /// T-0207: waits until the venue has processed every message this client sent before the call.
    ///
    /// Sends a `TestRequest (35=1)` with a fresh `TestReqID` and waits for the venue's `Heartbeat
    /// (35=0)` echoing it. The venue handles a session's inbound messages in order on one poll thread
    /// (a `35=V` subscribe / unsubscribe is applied to the subscription registry there, synchronously),
    /// so the heartbeat is sent only after every earlier request has been applied; and anything the
    /// venue sent before the heartbeat reaches this client first, on the same session.
    ///
    /// @param timeout how long to wait for the heartbeat
    /// @return `true` if the heartbeat arrived in time
    public boolean awaitVenueProcessed(final Duration timeout) {
        final String testReqId = "BARRIER-" + System.nanoTime();
        final CountDownLatch answered = new CountDownLatch(1);
        heartbeatWaiters.put(testReqId, answered);
        try {
            final TestRequestEncoder request = new TestRequestEncoder();
            if (fixtDefaultApplVerId != null) {
                request.header().beginString("FIXT.1.1"); // as for the 35=V, see sendMarketDataRequest
            }
            request.testReqID(testReqId);
            final long result = SessionOutboundWriter.send(sessionOrThrow(), request);
            if (result < 0) {
                throw new IllegalStateException("send(TestRequestEncoder) returned " + result);
            }
            return answered.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            heartbeatWaiters.remove(testReqId);
        }
    }

    /// T-0169 — sends a REPLAY recovery request: a `MarketDataRequest (35=V,
    /// SubscriptionRequestType=1)` carrying `ApplBegSeqNo (1182)` /
    /// `ApplEndSeqNo (1183)` for the missed `[fromSeq, toSeq]` range. The venue
    /// re-streams the retained `35=X` for that range (in `RptSeq` order) to the
    /// session's existing subscription, or sends a fresh `35=W` if aged out.
    ///
    /// @param symbol  the instrument symbol whose subscription to recover
    /// @param fromSeq first `RptSeq` of the missed range (inclusive)
    /// @param toSeq   last `RptSeq` of the missed range (inclusive)
    public void requestReplay(final String symbol, final long fromSeq, final long toSeq) {
        synchronized (this) {
            String reqId = "MDREQ-REPLAY-" + ++reqIdCounter;
            sendMarketDataRequest(reqId, symbol, '1' /* SNAPSHOT_UPDATES */,
                    1 /* INCREMENTAL_REFRESH */, fromSeq, toSeq);
        }
    }

    /// T-0175 — sends a FIX 5.0 `ApplicationMessageRequest (35=BW)` REPLAY
    /// recovery request for the missed `[fromSeq, toSeq]` range (the FIXT.1.1
    /// carrier; counterpart of [#requestReplay]'s `35=V`). Requires [#enableFixt11]
    /// (the venue routes `35=BW` only on FIXT.1.1 sessions). The venue replies
    /// with a `35=BX` ack (see [#awaitApplicationMessageAck]) and re-streams the
    /// retained `35=X` to the session's existing subscription.
    ///
    /// @param symbol  the instrument symbol whose subscription to recover
    /// @param fromSeq first `RptSeq` of the missed range (inclusive)
    /// @param toSeq   last `RptSeq` of the missed range (inclusive)
    public void requestReplayApplicationMessage(final String symbol, final long fromSeq, final long toSeq) {
        if (fixtDefaultApplVerId == null) {
            throw new IllegalStateException(
                    "requestReplayApplicationMessage requires enableFixt11(...) — 35=BW is FIXT.1.1 only");
        }
        final Session s = sessionOrThrow();
        final String reqId;
        synchronized (this) {
            reqId = "AMR-" + ++reqIdCounter;
        }
        // T-0177: spec-accurate 35=BW body — ApplReqID(1346), ApplReqType(1347)=0,
        // and a NoApplIDs(1351) group { RefApplID(1355)=symbol, ApplBegSeqNum(1182),
        // ApplEndSeqNum(1183) } per FIX 5.0 SP2 application sequencing.
        final String body = "35=BW" + SOH_CHAR
                + "1346=" + reqId + SOH_CHAR
                + "1347=0" + SOH_CHAR
                + "1351=1" + SOH_CHAR
                + "1355=" + symbol + SOH_CHAR
                + "1182=" + fromSeq + SOH_CHAR
                + "1183=" + toSeq + SOH_CHAR;
        final byte[] bodyBytes = body.getBytes(StandardCharsets.US_ASCII);
        final byte[] sender = senderCompId.getBytes(StandardCharsets.US_ASCII);
        final byte[] target = targetCompId.getBytes(StandardCharsets.US_ASCII);
        final byte[] beginString = "8=FIXT.1.1".getBytes(StandardCharsets.US_ASCII);
        final byte[] applVerId = fixtDefaultApplVerId.getBytes(StandardCharsets.US_ASCII);
        final MdArtioFixFramer framer = new MdArtioFixFramer(512);
        final long result = SessionOutboundWriter.sendNextInSequence(s, new SessionOutboundWriter.SequencedFrame() {
            @Override
            public void frame(final int seqNum) {
                framer.frame(bodyBytes, 0, bodyBytes.length,
                        bodyBytes, 0, 0, /*spliceOffset=*/ -1,
                        sender, 0, sender.length,
                        target, 0, target.length,
                        beginString, applVerId, 0, applVerId.length,
                        seqNum, System.currentTimeMillis());
            }

            @Override
            public DirectBuffer buffer() {
                return framer.buffer();
            }

            @Override
            public int offset() {
                return framer.frameOffset();
            }

            @Override
            public int length() {
                return framer.frameLength();
            }
        }, /*messageType=*/ 'B' | ('W' << 8));
        if (result < 0) {
            throw new IllegalStateException(
                    "send(35=BW) returned " + result + " for symbol=" + symbol);
        }
    }

    /// T-0175 — returns the next `ApplicationMessageRequestAck (35=BX)` within
    /// `timeout`, or throws `AssertionError` on timeout.
    ///
    /// @param timeout the maximum time to wait
    /// @return the next `35=BX` ack
    public FixView awaitApplicationMessageAck(final Duration timeout) {
        try {
            final FixView msg = applicationMessageAckQueue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError("No 35=BX ApplicationMessageRequestAck within " + timeout);
            }
            return msg;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted awaiting 35=BX", e);
        }
    }

    /// T-0177 — returns the next `ApplicationMessageReport (35=BY)` (REPLAY
    /// retransmission complete) within `timeout`, or throws on timeout.
    ///
    /// @param timeout the maximum time to wait
    /// @return the next `35=BY` report
    public FixView awaitApplicationMessageReport(final Duration timeout) {
        try {
            final FixView msg =
                    applicationMessageReportQueue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError("No 35=BY ApplicationMessageReport within " + timeout);
            }
            return msg;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted awaiting 35=BY", e);
        }
    }

    private void sendMarketDataRequest(final String reqId, final String symbol,
                                        final char subType, final int updateType) {
        sendMarketDataRequest(reqId, symbol, subType, updateType,
                /*fromSeq=*/ 0L, /*toSeq=*/ 0L);
    }

    private void sendMarketDataRequest(final String reqId, final String symbol,
                                        final char subType, final int updateType,
                                        final long fromSeq, final long toSeq) {
        sendMarketDataRequest(reqId, new String[] {symbol}, subType, updateType, fromSeq, toSeq);
    }

    /// Sends one `35=V` naming every symbol in `symbols` in its `NoRelatedSym` group (T-0231).
    private void sendMarketDataRequest(final String reqId, final String[] symbols,
                                        final char subType, final int updateType,
                                        final long fromSeq, final long toSeq) {
        Session s = sessionOrThrow();
        MarketDataRequestEncoder enc = new MarketDataRequestEncoder();
        // T-0034 / ADR-034: the generated MarketDataRequestEncoder is the FIX 4.4
        // application codec and stamps BeginString=FIX.4.4 by default. On a
        // FIXT.1.1 session the session-layer BeginString must be FIXT.1.1
        // (Artio's begin-string check rejects a FIX.4.4 message on a FIXT
        // session), so override the header BeginString. The application body
        // fields are version-stable and the application version is conveyed by
        // the Logon's DefaultApplVerID (1137).
        final String fixtApplVerId = fixtDefaultApplVerId;
        if (fixtApplVerId != null) {
            enc.header().beginString("FIXT.1.1");
        }
        enc.mDReqID(reqId);
        enc.subscriptionRequestType(subType);
        enc.marketDepth(5);
        if (updateType >= 0) {
            enc.mDUpdateType(updateType);
        }
        // T-0169 REPLAY range (FIX 5.0 application-sequencing fields back-ported
        // into the 4.4 dictionary); only set when a positive range is supplied.
        if (fromSeq > 0L && toSeq >= fromSeq) {
            enc.applBegSeqNo((int) fromSeq);
            enc.applEndSeqNo((int) toSeq);
        }

        // NoMDEntryTypes — bid + ask. `.next()` returns the encoder for the
        // next slot; chain the field setter on it so slot 0 carries '0' and
        // slot 1 carries '1'.
        if (requestTrades) {
            // T-0216: the venue sends trades only to a subscriber that lists Trade.
            enc.mDEntryTypesGroup(3)
                    .mDEntryType('0' /* BID */)
                    .next()
                    .mDEntryType('1' /* OFFER */)
                    .next()
                    .mDEntryType('2' /* TRADE */);
        } else {
            enc.mDEntryTypesGroup(2)
                    .mDEntryType('0' /* BID */)
                    .next()
                    .mDEntryType('1' /* OFFER */);
        }

        // NoRelatedSym
        MarketDataRequestEncoder.RelatedSymGroupEncoder syms = enc.relatedSymGroup(symbols.length);
        for (int i = 0; i < symbols.length; i++) {
            syms.instrument().symbol(symbols[i]);
            if (i < symbols.length - 1) {
                syms = syms.next();
            }
        }

        long result = SessionOutboundWriter.send(s, enc);
        if (result < 0) {
            throw new IllegalStateException(
                    "send(MarketDataRequestEncoder) returned " + result
                            + " for reqId=" + reqId + " symbols=" + String.join(",", symbols));
        }
    }

    // --- Inbound waits ---

    /// Returns the next `MarketDataSnapshotFullRefresh (35=W)` for the
    /// symbol within `timeout`, or throws `AssertionError` on timeout.
    ///
    /// @param symbol the instrument symbol to await a snapshot for
    /// @param timeout the maximum time to wait
    /// @return the next snapshot received for the symbol
    public FixView awaitSnapshot(final String symbol, final Duration timeout) {
        BlockingQueue<FixView> queue = snapshotQueues.computeIfAbsent(
                symbol, k -> new LinkedBlockingQueue<>());
        try {
            FixView msg = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                        "No MarketDataSnapshotFullRefresh received for symbol="
                                + symbol + " within " + timeout);
            }
            return msg;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while awaiting snapshot for " + symbol, e);
        }
    }

    /// Returns a snapshot whose bid/ask level counts match, with a 20ms
    /// quiescence window after the first match so later snapshots can
    /// replace a stale candidate. Mirrors
    /// [MarketDataTestClient#awaitSnapshotWith] tag-for-tag.
    ///
    /// @param symbol the instrument symbol to await a snapshot for
    /// @param bidLevels the expected number of bid levels
    /// @param askLevels the expected number of ask levels
    /// @param timeout the maximum time to wait
    /// @return the matching snapshot
    public FixView awaitSnapshotWith(final String symbol, final int bidLevels,
                                      final int askLevels, final Duration timeout) {
        BlockingQueue<FixView> queue = snapshotQueues.computeIfAbsent(
                symbol, k -> new LinkedBlockingQueue<>());
        long start = System.currentTimeMillis();
        long deadline = start + timeout.toMillis();
        FixView lastMatch = null;
        // T-0139 diagnostic: record every snapshot observed during the wait so a
        // timeout can distinguish "nothing delivered" (MD pipeline starved) from
        // "delivered but wrong book shape" (order never rested) from a late arrival.
        int observed = 0;
        long firstSeenMs = -1L;
        long lastSeenMs = -1L;
        final StringBuilder shapes = new StringBuilder();

        while (System.currentTimeMillis() < deadline) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            long pollMs = lastMatch != null ? Math.min(remaining, 20L) : remaining;
            try {
                FixView msg = queue.poll(pollMs, TimeUnit.MILLISECONDS);
                if (msg == null) {
                    if (lastMatch != null) {
                        return lastMatch;
                    }
                    continue;
                }
                int bids = countEntries(msg, '0');
                int asks = countEntries(msg, '1');
                long sinceStart = System.currentTimeMillis() - start;
                observed++;
                if (firstSeenMs < 0L) {
                    firstSeenMs = sinceStart;
                }
                lastSeenMs = sinceStart;
                if (shapes.length() < 400) {
                    shapes.append(bids).append('/').append(asks)
                          .append('@').append(sinceStart).append("ms ");
                }
                if (bids == bidLevels && asks == askLevels) {
                    lastMatch = msg;
                }
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        if (lastMatch != null) {
            return lastMatch;
        }
        throw new AssertionError("No snapshot with " + bidLevels + " bids and "
                + askLevels + " asks for symbol=" + symbol + " within " + timeout
                + " [T-0139 diag: observed=" + observed + " snapshots"
                + (observed == 0 ? " (NONE delivered — MD pipeline starved or not subscribed)"
                        : " firstSeen=" + firstSeenMs + "ms lastSeen=" + lastSeenMs
                          + "ms shapes(bids/asks@ms)=[" + shapes.toString().trim() + "]")
                + "]");
    }

    /// Next `MarketDataIncrementalRefresh (35=X)` for the symbol.
    ///
    /// @param symbol the instrument symbol to await an incremental refresh for
    /// @param timeout the maximum time to wait
    /// @return the next incremental refresh received for the symbol
    public FixView awaitIncremental(final String symbol, final Duration timeout) {
        BlockingQueue<FixView> queue = incrementalQueues.computeIfAbsent(
                symbol, k -> new LinkedBlockingQueue<>());
        try {
            FixView msg = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                        "No MarketDataIncrementalRefresh received for symbol="
                                + symbol + " within " + timeout);
            }
            return msg;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while awaiting 35=X for " + symbol, e);
        }
    }

    /// Returns the next `SecurityStatus (35=f)` for the symbol within `timeout`,
    /// or throws `AssertionError` on timeout.
    ///
    /// @param symbol the instrument symbol to await a status message for
    /// @param timeout the maximum time to wait
    /// @return the next security status received for the symbol
    public FixView awaitSecurityStatus(final String symbol, final Duration timeout) {
        BlockingQueue<FixView> queue = securityStatusQueues.computeIfAbsent(
                symbol, k -> new LinkedBlockingQueue<>());
        try {
            FixView msg = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                        "No SecurityStatus received for symbol=" + symbol + " within " + timeout);
            }
            return msg;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while awaiting 35=f for " + symbol, e);
        }
    }

    /// Next `MarketDataRequestReject (35=Y)`.
    ///
    /// @param timeout the maximum time to wait
    /// @return the next market-data request reject received
    public FixView awaitMarketDataRequestReject(final Duration timeout) {
        try {
            FixView msg = rejectQueue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                        "No MarketDataRequestReject received within " + timeout);
            }
            return msg;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted awaiting reject", e);
        }
    }

    // --- Negative asserts ---

    /// Asserts that no `MarketDataSnapshotFullRefresh (35=W)` arrives for the
    /// symbol within the given duration.
    ///
    /// @param symbol the instrument symbol to watch
    /// @param duration the window during which no snapshot must arrive
    public void assertNoSnapshotWithin(final String symbol, final Duration duration) {
        BlockingQueue<FixView> queue = snapshotQueues.computeIfAbsent(
                symbol, k -> new LinkedBlockingQueue<>());
        try {
            FixView msg = queue.poll(duration.toMillis(), TimeUnit.MILLISECONDS);
            if (msg != null) {
                throw new AssertionError(
                        "Expected no MarketDataSnapshotFullRefresh for symbol="
                                + symbol + " within " + duration + " but received one");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted", e);
        }
    }

    /// Asserts that no `MarketDataIncrementalRefresh (35=X)` arrives for the
    /// symbol within the given duration.
    ///
    /// @param symbol the instrument symbol to watch
    /// @param within the window during which no incremental refresh must arrive
    public void assertNoIncrementalWithin(final String symbol, final Duration within) {
        BlockingQueue<FixView> queue = incrementalQueues.computeIfAbsent(
                symbol, k -> new LinkedBlockingQueue<>());
        try {
            FixView msg = queue.poll(within.toMillis(), TimeUnit.MILLISECONDS);
            if (msg != null) {
                throw new AssertionError(
                        "Unexpected MarketDataIncrementalRefresh received for symbol="
                                + symbol + " within " + within + ": " + describe(msg));
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted", e);
        }
    }

    /// The fields of a captured message that identify it in a failure message.
    private static String describe(final FixView msg) {
        StringBuilder text = new StringBuilder();
        for (final int tag
                : new int[] {FixTags.MD_REQ_ID, FixTags.RPT_SEQ, FixTags.MD_ENTRY_PX, FixTags.MD_ENTRY_SIZE}) {
            if (msg.isSetField(tag)) {
                text.append(tag).append('=').append(msg.getString(tag)).append(' ');
            }
        }
        return text.toString().trim();
    }

    // --- Capture management ---

    /// All captured `MarketDataSnapshotFullRefresh (35=W)` messages for the symbol.
    ///
    /// @param symbol the instrument symbol to filter on
    /// @return the captured snapshots for the symbol, in arrival order
    public List<FixView> capturedSnapshots(final String symbol) {
        return allMessages.stream()
                .filter(m -> "W".equals(m.msgType())
                        && m.isSetField(FixTags.SYMBOL)
                        && symbol.equals(m.getString(FixTags.SYMBOL)))
                .toList();
    }

    /// Every captured application message, in arrival order (a copy).
    ///
    /// @return the captured messages
    public List<FixView> capturedMessages() {
        return List.copyOf(allMessages);
    }

    /// Number of buffered (not-yet-awaited) incremental refreshes for the symbol.
    ///
    /// @param symbol the instrument symbol to count for
    /// @return the number of queued incremental refreshes, or 0 if none
    public int capturedIncrementalCount(final String symbol) {
        BlockingQueue<FixView> queue = incrementalQueues.get(symbol);
        return queue == null ? 0 : queue.size();
    }

    /// Unsubscribes all active subscriptions and clears all captured messages
    /// and per-symbol / reject queues.
    public void clearCaptured() {
        // Unsubscribe everything we believe is open so the bridge's
        // per-(session,instrumentId) registry releases the slot and the
        // next `subscribe` triggers a fresh initial snapshot. Without this
        // the bridge treats a repeat subscribe as a no-op (the test client
        // session stays connected for the JVM run, so the disconnect-time
        // cleanup never fires between tests).
        //
        // The bridge processes the 35=V on the library poll thread, which
        // is asynchronous to this call. Wait for the venue to apply it so a
        // subsequent `subscribe` from the same test method does not race past
        // the unsubscribe — otherwise the bridge sees the new subscribe before
        // the old subscription is dropped, treats it as a duplicate, and
        // the test misses both the initial snapshot AND every
        // BookChanged-driven update that follows.
        boolean anyUnsubscribed = false;
        synchronized (this) {
            Session s = session;
            if (s != null && !activeSubscriptions.isEmpty()) {
                for (final String symbol : activeSubscriptions) {
                    try {
                        String reqId = "MDREQ-UNSUB-" + ++reqIdCounter;
                        sendMarketDataRequest(reqId, symbol,
                                '2' /* DISABLE_PREVIOUS */, -1 /* unused */);
                        anyUnsubscribed = true;
                    } catch (final RuntimeException e) {
                        // Best-effort — leave the symbol in the set so we
                        // try again on the next clearCaptured call.
                        LOG.warn("clearCaptured unsubscribe for {} failed: {}",
                                symbol, e.toString());
                    }
                }
                activeSubscriptions.clear();
            }
        }
        if (anyUnsubscribed && !awaitVenueProcessed(BARRIER_TIMEOUT)) {
            // T-0207: replaces an empirically tuned 50 ms pause with a barrier that proves the venue
            // has applied the unsubscribes (see awaitVenueProcessed). Best-effort here: a missed
            // barrier only risks the next subscribe racing the unsubscribe, as the pause did.
            LOG.warn("clearCaptured: venue did not answer the unsubscribe barrier within {}", BARRIER_TIMEOUT);
        }
        requestTrades = false;
        allMessages.clear();
        snapshotQueues.values().forEach(BlockingQueue::clear);
        incrementalQueues.values().forEach(BlockingQueue::clear);
        securityStatusQueues.values().forEach(BlockingQueue::clear);
        rejectQueue.clear();
        applicationMessageAckQueue.clear();
        applicationMessageReportQueue.clear();
    }

    /// Drains in-flight snapshots by polling all queues for `window`, then
    /// calls [#clearCaptured]. Use in `@BeforeEach` to absorb any
    /// snapshots from prior tests still in transit.
    ///
    /// @param window how long to drain in-flight snapshots before clearing
    public void drainAndClear(final Duration window) {
        long deadline = System.currentTimeMillis() + window.toMillis();
        for (final BlockingQueue<FixView> queue : snapshotQueues.values()) {
            long remaining;
            while ((remaining = deadline - System.currentTimeMillis()) > 0) {
                try {
                    if (queue.poll(Math.min(remaining, 10L), TimeUnit.MILLISECONDS) == null) {
                        break;
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        clearCaptured();
    }

    // --- Latency taps ---

    /// Nanotime at which the subscribe `MarketDataRequest` was sent.
    ///
    /// @param mdReqId the `MDReqID` of the subscription
    /// @return the send nanotime, or `null` if not recorded
    public @Nullable Long subscribeSendNanos(final String mdReqId) {
        return subscribeSendNanos.get(mdReqId);
    }

    /// Nanotime at which the first snapshot for a subscription arrived.
    ///
    /// @param mdReqId the `MDReqID` of the subscription
    /// @return the first-snapshot arrival nanotime, or `null` if not recorded
    public @Nullable Long firstSnapshotArrivalNanos(final String mdReqId) {
        return firstSnapshotArrivalNanos.get(mdReqId);
    }

    /// Nanotime at which the incremental refresh with the given `RptSeq` arrived.
    ///
    /// @param rptSeq the incremental refresh `RptSeq`
    /// @return the arrival nanotime, or `null` if not recorded
    public @Nullable Long incrementalArrivalNanos(final long rptSeq) {
        return incrementalArrivalNanos.get(rptSeq);
    }

    /// Nanotime at which the incremental refresh with the given request id and
    /// `RptSeq` arrived.
    ///
    /// @param reqId the `MDReqID` of the subscription
    /// @param rptSeq the incremental refresh `RptSeq`
    /// @return the arrival nanotime, or `null` if not recorded
    public @Nullable Long incrementalArrivalNanos(final String reqId, final long rptSeq) {
        return incrementalArrivalByReqId.get(reqId + ":" + rptSeq);
    }

    /// Clears all recorded latency-tap timestamps.
    public void clearLatencyTaps() {
        subscribeSendNanos.clear();
        firstSnapshotArrivalNanos.clear();
        incrementalArrivalNanos.clear();
        incrementalArrivalByReqId.clear();
    }

    // --- Identity ---

    /// String-projection session id, matching the OE-side
    /// [com.soliscode.market.test.fix.ArtioFixTestClient#sessionId]. Reflects
    /// the negotiated session layer (`FIXT.1.1` when [#enableFixt11] was used).
    ///
    /// @return the string-form session id `<beginString>:sender->target`
    public String sessionId() {
        final String beginString = fixtDefaultApplVerId != null ? "FIXT.1.1" : "FIX.4.4";
        return beginString + ":" + senderCompId + "->" + targetCompId;
    }

    /// T-0034 / ADR-034 — stamps `DefaultApplVerID (1137)` on the outbound
    /// FIXT.1.1 Logon by casting the encoder to the FIXT [LogonEncoder]. Other
    /// session messages are left untouched (Artio's FIXT codecs handle them).
    private static final class Fixt11LogonCustomisation implements SessionCustomisationStrategy {

        private final String defaultApplVerId;

        Fixt11LogonCustomisation(final String defaultApplVerIdArg) {
            this.defaultApplVerId = defaultApplVerIdArg;
        }

        @Override
        public void configureLogon(final AbstractLogonEncoder logon, final long sessionId) {
            if (logon instanceof LogonEncoder fixtLogon) {
                fixtLogon.defaultApplVerID(defaultApplVerId);
            }
        }

        @Override
        public void configureLogout(final AbstractLogoutEncoder logout, final long sessionId) {
            // No customisation required for Logout.
        }
    }

    /// Sender CompID configured at construction.
    ///
    /// @return the client's FIX SenderCompID
    public String senderCompId() {
        return senderCompId;
    }

    // --- SessionHandler callback ---

    @Override
    public Action onMessage(final org.agrona.DirectBuffer buffer, final int offset,
                             final int length, final int libraryId, final Session session1,
                             final int sequenceIndex, final long messageType,
                             final long timestampInNs, final long position,
                             final OnMessageInfo messageInfo) {
        byte[] bytes = new byte[length];
        buffer.getBytes(offset, bytes);
        FixView view = new ArtioFixView(bytes);
        String msgType = view.msgType();
        final long arrivalNs = System.nanoTime();

        if ("W".equals(msgType)) {
            allMessages.add(view);
            if (view.isSetField(FixTags.MD_REQ_ID)) {
                firstSnapshotArrivalNanos.putIfAbsent(view.getString(FixTags.MD_REQ_ID), arrivalNs);
            }
            if (view.isSetField(FixTags.SYMBOL)) {
                String symbol = view.getString(FixTags.SYMBOL);
                BlockingQueue<FixView> queue = snapshotQueues.get(symbol);
                if (queue != null) {
                    queue.offer(view);
                }
            }
        } else if ("X".equals(msgType)) {
            allMessages.add(view);
            if (view.isSetField(FixTags.RPT_SEQ)) {
                long rptSeq = view.getLong(FixTags.RPT_SEQ);
                incrementalArrivalNanos.putIfAbsent(rptSeq, arrivalNs);
                if (view.isSetField(FixTags.MD_REQ_ID)) {
                    String reqId = view.getString(FixTags.MD_REQ_ID);
                    incrementalArrivalByReqId.putIfAbsent(reqId + ":" + rptSeq, arrivalNs);
                }
            }
            if (view.isSetField(FixTags.MD_REQ_ID)) {
                String reqId = view.getString(FixTags.MD_REQ_ID);
                String symbol = incrementalReqIdToSymbol.get(reqId);
                if (symbol != null) {
                    BlockingQueue<FixView> q = incrementalQueues.get(symbol);
                    if (q != null) {
                        q.offer(view);
                    }
                }
            }
        } else if ("f".equals(msgType)) {
            // T-0215: SecurityStatus — sent on a state change and after a joiner's first snapshot.
            allMessages.add(view);
            if (view.isSetField(FixTags.SYMBOL)) {
                securityStatusQueues.computeIfAbsent(view.getString(FixTags.SYMBOL),
                        k -> new LinkedBlockingQueue<>()).offer(view);
            }
        } else if ("0".equals(msgType)) {
            // T-0207: a heartbeat answering an awaitVenueProcessed barrier.
            if (view.isSetField(FixTags.TEST_REQ_ID)) {
                final CountDownLatch waiter = heartbeatWaiters.get(view.getString(FixTags.TEST_REQ_ID));
                if (waiter != null) {
                    waiter.countDown();
                }
            }
        } else if ("Y".equals(msgType)) {
            allMessages.add(view);
            rejectQueue.offer(view);
        } else if ("BX".equals(msgType)) {
            // T-0175: ApplicationMessageRequestAck for a 35=BW REPLAY request.
            allMessages.add(view);
            applicationMessageAckQueue.offer(view);
        } else if ("BY".equals(msgType)) {
            // T-0177: ApplicationMessageReport — retransmission complete.
            allMessages.add(view);
            applicationMessageReportQueue.offer(view);
        } else if ("y".equals(msgType) || "d".equals(msgType) || "j".equals(msgType)) {
            // Feature 041: SecurityList, SecurityDefinition, and the BusinessMessageReject that
            // refuses a disabled one; read through capturedMessages().
            allMessages.add(view);
        }
        return Action.CONTINUE;
    }

    @Override
    public void onTimeout(final int libraryId, final Session session1) {
        LOG.debug("Artio MD session timeout: libraryId={}", libraryId);
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session1, final boolean hasBecomeSlow) {
        // No-op.
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session1,
                                final DisconnectReason reason) {
        LOG.info("Artio MD session disconnected: libraryId={} reason={}", libraryId, reason);
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(final Session session1) {
        // No-op.
    }

    // --- Internals ---

    private Session sessionOrThrow() {
        Session s = session;
        if (s == null) {
            throw new IllegalStateException("ArtioMarketDataTestClient not started");
        }
        return s;
    }

    private void startPollThread(final FixLibrary lib) {
        running = true;
        Thread t = new Thread(() -> {
            while (running && !lib.isClosed()) {
                int work = SessionOutboundWriter.poll(lib, POLL_FRAGMENT_LIMIT);
                if (work == 0) {
                    LockSupport.parkNanos(1_000_000L);
                }
            }
        }, "artio-md-test-client-poll-" + senderCompId);
        t.setDaemon(true);
        t.start();
        this.pollThread = t;
    }

    private void stopPollThread() {
        running = false;
        Thread t = pollThread;
        if (t != null) {
            try {
                t.join(Duration.ofSeconds(5).toMillis());
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            pollThread = null;
        }
    }

    /// Waits (bounded) for {@code s} to reach {@link SessionState#DISCONNECTED}
    /// after a logout request. The poll thread must still be running so it can
    /// process the disconnect. Returns early once disconnected; falls through on
    /// timeout (best-effort — teardown proceeds regardless).
    /// T-0228: waits for this client's session to be disconnected, e.g. by the venue.
    ///
    /// @param timeout how long to wait
    /// @return `true` if the session is disconnected (or was never established)
    public boolean awaitDisconnected(final Duration timeout) {
        Session s = session;
        if (s == null) {
            return true;
        }
        awaitDisconnected(s, timeout);
        return s.state() == SessionState.DISCONNECTED;
    }

    private void awaitDisconnected(final Session s, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (running && s.state() != SessionState.DISCONNECTED
                && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(1_000_000L);
        }
    }

    private static void awaitLibraryConnected(final FixLibrary lib, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (!lib.isConnected() && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(1_000_000L);
        }
        if (!lib.isConnected()) {
            throw new IllegalStateException(
                    "MD FixLibrary did not connect to the engine within " + timeout);
        }
    }

    private static void awaitReply(final Reply<?> reply, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (reply.isExecuting() && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(1_000_000L);
        }
        if (!reply.hasCompleted()) {
            throw new IllegalStateException(
                    "Artio MD Reply did not complete within " + timeout
                            + "; state=" + reply.state()
                            + (reply.hasErrored() ? " error=" + reply.error() : ""));
        }
    }

    /// Counts repeating `NoMDEntries` group entries whose `MDEntryType`
    /// equals `targetType` ('0' = bid, '1' = ask). Walks the captured
    /// bytes via [ArtioFixView]'s underlying buffer with a one-shot
    /// `OtfParser` pass.
    private static int countEntries(final FixView view, final char targetType) {
        if (!(view instanceof ArtioFixView artio)) {
            // Defensive: fall back to top-level lookup (returns the LAST
            // group occurrence) — only meaningful when the snapshot has
            // exactly one entry.
            if (view.isSetField(FixTags.MD_ENTRY_TYPE)
                    && view.getChar(FixTags.MD_ENTRY_TYPE) == targetType) {
                return 1;
            }
            return 0;
        }
        byte[] bytes = artio.bytes();
        // Scan for tag-269 (MDEntryType) occurrences in the byte stream.
        // FIX SOH-delimited fields encode tag as ASCII digits followed by '=',
        // value bytes, then SOH (0x01). We look for "269=<c>" patterns.
        int count = 0;
        // Look for "269=" preceded by SOH or at start
        byte[] pattern = "269=".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i <= bytes.length - pattern.length - 1; i++) {
            boolean prevDelim = (i == 0) || bytes[i - 1] == 0x01;
            if (!prevDelim) {
                continue;
            }
            boolean match = true;
            for (int j = 0; j < pattern.length; j++) {
                if (bytes[i + j] != pattern[j]) {
                    match = false;
                    break;
                }
            }
            if (match && i + pattern.length < bytes.length
                    && bytes[i + pattern.length] == (byte) targetType) {
                count++;
            }
        }
        return count;
    }

    // --- Internal helper: build an UnsafeBuffer from a byte[] (testing) ---

    @SuppressWarnings("unused")
    private static UnsafeBuffer wrap(final byte[] bytes) {
        return new UnsafeBuffer(bytes);
    }
}
