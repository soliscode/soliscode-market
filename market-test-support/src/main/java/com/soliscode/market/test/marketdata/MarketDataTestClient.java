package com.soliscode.market.test.marketdata;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.HeartbeatEncoder;
import com.soliscode.market.session.artiogen.builder.LogonEncoder;
import com.soliscode.market.session.artiogen.builder.LogoutEncoder;
import com.soliscode.market.session.artiogen.builder.MarketDataRequestEncoder;
import com.soliscode.market.test.fix.ArtioFixView;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// TCP-based FIX 4.4 market-data initiator for system / perf / container tests.
///
/// **T-0131 closure** — this class replaces the previous QuickFIX/J-based
/// implementation. It speaks FIX 4.4 over raw TCP using Artio's encoders
/// for outbound bytes and [ArtioFixView] (`OtfParser`-backed) for
/// inbound, with zero `QuickFIX/J *` references.
///
/// **Surface preserved** from the QFJ version: subscribe / subscribeIncremental
/// (and `*AndReturnReqId` variants), `unsubscribe`, `awaitSnapshot`,
/// `awaitSnapshotWith`, `awaitIncremental`, `awaitMarketDataRequestReject`,
/// `assertNoSnapshotWithin`, `assertNoIncrementalWithin`,
/// `capturedSnapshots`, `capturedIncrementalCount`, `clearCaptured`,
/// `drainAndClear`, latency taps (`subscribeSendNanos`,
/// `firstSnapshotArrivalNanos`, `incrementalArrivalNanos`,
/// `clearLatencyTaps`), and the static throughput counters
/// (`THROUGHPUT_RECEIVED_INCREMENTAL` / `_SNAPSHOT`,
/// `setThroughputLeanMode`, `resetThroughputCounters`).
///
/// Return type for inbound messages is [FixView] (not `QuickFIX/J Message`).
public class MarketDataTestClient {

    /// T-0125 throughput-measurement counters. **Static, shared across every
    /// `MarketDataTestClient` instance in the JVM**, so the throughput
    /// benchmark can spin up N subscribers and read one aggregate count.
    /// `35=W` / `35=X` arrivals each bump their own counter.
    public static final AtomicLong THROUGHPUT_RECEIVED_INCREMENTAL = new AtomicLong();
    /// Aggregate count of `35=W` snapshot arrivals across all instances (see
    /// {@link #THROUGHPUT_RECEIVED_INCREMENTAL}).
    public static final AtomicLong THROUGHPUT_RECEIVED_SNAPSHOT = new AtomicLong();

    /// Default heartbeat interval matching the QFJ-side client's historical
    /// setting. Tests can override with the 5-arg ctor.
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataTestClient.class);
    private static final char SOH = '';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");
    private static final int OUTBOUND_BUFFER_SIZE = 16 * 1024;

    /// T-0125 lean-mode flag. When `true`, `onMessage` increments the
    /// throughput counters but skips the per-symbol queue offers and the
    /// per-RptSeq arrival map. Cuts the receiver bookkeeping cost out of
    /// throughput measurements at high event rates.
    private static volatile boolean throughputLeanMode;

    private final String host;
    private final int port;
    private final String senderCompId;
    private final String targetCompId;
    private final int heartbeatIntervalSeconds;

    private final AtomicInteger outboundSeqNum = new AtomicInteger(1);
    private final ConcurrentHashMap<String, BlockingQueue<FixView>> snapshotQueues =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, BlockingQueue<FixView>> incrementalQueues =
            new ConcurrentHashMap<>();
    /// `MDReqID` → symbol map: `35=X` carries `MDReqID` but not `Symbol`,
    /// so the inbound dispatch path looks up the subscription symbol here.
    private final ConcurrentHashMap<String, String> incrementalReqIdToSymbol =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<FixView> allMessages = new CopyOnWriteArrayList<>();
    private final BlockingQueue<FixView> rejectQueue = new LinkedBlockingQueue<>();

    // Latency taps (T-0073 / T-0097)
    private final ConcurrentHashMap<String, Long> subscribeSendNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> firstSnapshotArrivalNanos =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> incrementalArrivalNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> incrementalArrivalByReqId =
            new ConcurrentHashMap<>();

    // Lifecycle / connection
    private volatile @Nullable Socket socket;
    private volatile @Nullable Thread readerThread;
    private volatile @Nullable Thread heartbeatThread;
    private volatile boolean running;
    private final CountDownLatch logonLatch = new CountDownLatch(1);
    private final CountDownLatch logoutLatch = new CountDownLatch(1);
    private final Object writeLock = new Object();
    private int reqIdCounter;

    /// Convenience constructor with [#DEFAULT_HEARTBEAT_INTERVAL_SECONDS].
    ///
    /// @param hostArg the venue market-data host to connect to
    /// @param portArg the venue market-data TCP port
    /// @param senderCompIdArg the client's FIX SenderCompID
    /// @param targetCompIdArg the venue's FIX TargetCompID
    public MarketDataTestClient(final String hostArg, final int portArg,
                                 final String senderCompIdArg, final String targetCompIdArg) {
        this(hostArg, portArg, senderCompIdArg, targetCompIdArg, DEFAULT_HEARTBEAT_INTERVAL_SECONDS);
    }

    /// Full constructor.
    ///
    /// @param hostArg the venue market-data host to connect to
    /// @param portArg the venue market-data TCP port
    /// @param senderCompIdArg the client's FIX SenderCompID
    /// @param targetCompIdArg the venue's FIX TargetCompID
    /// @param heartbeatSeconds the FIX heartbeat interval, in seconds
    public MarketDataTestClient(final String hostArg, final int portArg,
                                 final String senderCompIdArg, final String targetCompIdArg,
                                 final int heartbeatSeconds) {
        this.host = hostArg;
        this.port = portArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        this.heartbeatIntervalSeconds = heartbeatSeconds;
    }

    // --- Lifecycle ---

    /// Opens the TCP socket, sends Logon, awaits Logon ack, starts the
    /// reader + heartbeat threads. Blocks up to 30 s for the round-trip
    /// Logon (matches the QFJ-side client's widened timeout).
    public void start() {
        start(Duration.ofSeconds(30));
    }

    /// As [#start()], waiting at most `logonTimeout` for the venue's Logon (T-0259: a test of a
    /// refused logon need not wait thirty seconds).
    ///
    /// @param logonTimeout how long to wait for the Logon reply
    public void start(final Duration logonTimeout) {
        LOG.info("MarketDataTestClient starting: sender={}, target={}", senderCompId, targetCompId);
        final Socket s;
        try {
            s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), 5_000);
            s.setSoTimeout(0);
        } catch (final IOException e) {
            throw new RuntimeException("Failed to connect to " + host + ":" + port, e);
        }
        this.socket = s;
        this.running = true;

        Thread reader = new Thread(this::readerLoop, "MarketDataTestClient-reader-" + senderCompId);
        reader.setDaemon(true);
        reader.start();
        this.readerThread = reader;

        outboundSeqNum.set(1);
        LogonEncoder logon = new LogonEncoder();
        logon.encryptMethod(0);
        logon.heartBtInt(heartbeatIntervalSeconds);
        logon.resetSeqNumFlag(true);
        try {
            sendInternal(logon);
        } catch (final IOException e) {
            throw new RuntimeException("Failed to send Logon", e);
        }

        try {
            if (!logonLatch.await(logonTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RuntimeException(
                        "Market data logon not confirmed within " + logonTimeout + " for sender=" + senderCompId);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for Logon", e);
        }

        Thread hb = new Thread(this::heartbeatLoop,
                "MarketDataTestClient-heartbeat-" + senderCompId);
        hb.setDaemon(true);
        hb.start();
        this.heartbeatThread = hb;
        LOG.info("MarketDataTestClient logon complete: sender={}", senderCompId);
    }

    /// Sends Logout, awaits Logout ack (up to 5s), closes the socket.
    public void stop() {
        LOG.info("MarketDataTestClient stopping: sender={}", senderCompId);
        if (socket == null || !running) {
            return;
        }
        try {
            LogoutEncoder logout = new LogoutEncoder();
            try {
                sendInternal(logout);
            } catch (final IOException e) {
                LOG.warn("Failed to send Logout: {}", e.toString());
            }
            try {
                logoutLatch.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } finally {
            running = false;
            Thread r = readerThread;
            if (r != null) {
                r.interrupt();
            }
            Thread hb = heartbeatThread;
            if (hb != null) {
                hb.interrupt();
            }
            try {
                Socket s = socket;
                if (s != null) {
                    s.close();
                }
            } catch (final IOException e) {
                // ignore
            }
            socket = null;
            readerThread = null;
            heartbeatThread = null;
        }
    }

    // --- Subscribe / unsubscribe ---

    /// Sends a `MarketDataRequest (35=V)` for `symbol` with
    /// `SubscriptionRequestType=1 (snapshot+updates)` and `MDUpdateType=0
    /// (FULL_REFRESH)`.
    ///
    /// @param symbol the instrument symbol to subscribe to
    public void subscribe(final String symbol) {
        synchronized (this) {
            snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
            String reqId = "MDREQ-" + ++reqIdCounter;
            subscribeSendNanos.putIfAbsent(reqId, System.nanoTime());
            sendMarketDataRequest(reqId, symbol, '1' /* SNAPSHOT_UPDATES */, 0 /* FULL_REFRESH */);
            LOG.debug("Subscribed to market data for symbol={} reqId={}", symbol, reqId);
        }
    }

    /// Variant of [#subscribe] that returns the generated `MDReqID` so
    /// perf ITs can correlate against [#subscribeSendNanos] /
    /// [#firstSnapshotArrivalNanos].
    ///
    /// @param symbol the instrument symbol to subscribe to
    /// @return the generated `MDReqID` for the subscription
    public String subscribeAndReturnReqId(final String symbol) {
        synchronized (this) {
            int before = reqIdCounter;
            subscribe(symbol);
            return "MDREQ-" + (before + 1);
        }
    }

    /// Sends a `MarketDataRequest (35=V)` with `SubscriptionRequestType=1`
    /// and `MDUpdateType=1 (INCREMENTAL_REFRESH)` — Feature 026 Rule IMD-03.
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
            LOG.debug("Subscribed incremental: symbol={} reqId={}", symbol, reqId);
        }
    }

    /// Variant of [#subscribeIncremental] that returns the generated `MDReqID`.
    ///
    /// @param symbol the instrument symbol to subscribe to
    /// @return the generated `MDReqID` for the incremental subscription
    public String subscribeIncrementalAndReturnReqId(final String symbol) {
        synchronized (this) {
            int before = reqIdCounter;
            subscribeIncremental(symbol);
            return "MDREQ-INC-" + (before + 1);
        }
    }

    /// Sends a `MarketDataRequest` with
    /// `SubscriptionRequestType=2 (DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST)`.
    ///
    /// @param symbol the instrument symbol to unsubscribe from
    public void unsubscribe(final String symbol) {
        synchronized (this) {
            String reqId = "MDREQ-UNSUB-" + ++reqIdCounter;
            sendMarketDataRequest(reqId, symbol, '2' /* DISABLE_PREVIOUS */, -1 /* unused */);
            LOG.debug("Unsubscribed from market data for symbol={}", symbol);
        }
    }

    private void sendMarketDataRequest(final String reqId, final String symbol,
                                        final char subType, final int updateType) {
        MarketDataRequestEncoder enc = new MarketDataRequestEncoder();
        enc.mDReqID(reqId);
        enc.subscriptionRequestType(subType);
        enc.marketDepth(5);
        if (updateType >= 0) {
            enc.mDUpdateType(updateType);
        }

        // NoMDEntryTypes — bid + ask. `.next()` returns the encoder for the
        // next slot; chain the field setter so slot 0 carries '0' and slot 1
        // carries '1'.
        enc.mDEntryTypesGroup(2)
                .mDEntryType('0' /* BID */)
                .next()
                .mDEntryType('1' /* OFFER */);

        // NoRelatedSym
        MarketDataRequestEncoder.RelatedSymGroupEncoder syms = enc.relatedSymGroup(1);
        syms.instrument().symbol(symbol);

        try {
            sendInternal(enc);
        } catch (final IOException e) {
            throw new RuntimeException(
                    "Failed to send MarketDataRequest for reqId=" + reqId + " symbol=" + symbol, e);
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

    /// Returns a snapshot whose bid / ask level counts match, with a 20 ms
    /// quiescence window after the first match so later snapshots can
    /// replace a stale candidate.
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
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        FixView lastMatch = null;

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
                + askLevels + " asks for symbol=" + symbol + " within " + timeout);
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
                                + symbol + " within " + within);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted", e);
        }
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

    /// Number of buffered (not-yet-awaited) incremental refreshes for the symbol.
    ///
    /// @param symbol the instrument symbol to count for
    /// @return the number of queued incremental refreshes, or 0 if none
    public int capturedIncrementalCount(final String symbol) {
        BlockingQueue<FixView> queue = incrementalQueues.get(symbol);
        return queue == null ? 0 : queue.size();
    }

    /// Clears all captured messages and per-symbol / reject queues.
    public void clearCaptured() {
        allMessages.clear();
        snapshotQueues.values().forEach(BlockingQueue::clear);
        incrementalQueues.values().forEach(BlockingQueue::clear);
        rejectQueue.clear();
    }

    /// Drains in-flight snapshots by polling all queues for `window`, then
    /// calls [#clearCaptured]. Use in `@BeforeEach` to absorb any snapshots
    /// from prior tests still in transit. Polls without `Thread.sleep` per
    /// the project style rule that bans sleep in test classes.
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

    // --- Throughput counters / lean mode (T-0125) ---

    /// Resets both throughput counters to zero. Called by
    /// `MdThroughputBenchmark.@Setup(Level.Iteration)` between iterations.
    public static void resetThroughputCounters() {
        THROUGHPUT_RECEIVED_INCREMENTAL.set(0L);
        THROUGHPUT_RECEIVED_SNAPSHOT.set(0L);
    }

    /// Toggles lean-mode for the throughput benchmark. When `true`,
    /// `onMessage` increments the throughput counters but skips per-symbol
    /// queue offers and arrival-map maintenance. See the field doc for
    /// rationale.
    ///
    /// @param leanMode `true` to enable lean-mode, `false` to disable it
    public static void setThroughputLeanMode(final boolean leanMode) {
        throughputLeanMode = leanMode;
    }

    // --- Internal: send + reader + heartbeat ---

    private void sendInternal(final Encoder encoder) throws IOException {
        SessionHeaderEncoder header = encoder.header();
        header.beginString("FIX.4.4");
        header.senderCompID(senderCompId);
        header.targetCompID(targetCompId);
        header.msgSeqNum(outboundSeqNum.getAndIncrement());
        header.sendingTime(SENDING_TIME_FMT.format(LocalDateTime.now(ZoneOffset.UTC))
                .getBytes(StandardCharsets.US_ASCII));

        byte[] backing = new byte[OUTBOUND_BUFFER_SIZE];
        UnsafeBuffer buf = new UnsafeBuffer(backing);
        MutableAsciiBuffer ascii = new MutableAsciiBuffer(buf);
        long result = encoder.encode(ascii, 0);
        int offset = Encoder.offset(result);
        int length = Encoder.length(result);

        Socket s = socket;
        if (s == null) {
            throw new IOException("Socket not connected");
        }
        synchronized (writeLock) {
            OutputStream out = s.getOutputStream();
            out.write(backing, offset, length);
            out.flush();
        }
    }

    private void readerLoop() {
        Socket s = socket;
        if (s == null) {
            return;
        }
        try {
            InputStream in = s.getInputStream();
            byte[] buffer = new byte[64 * 1024];
            int filled = 0;
            while (running && !Thread.currentThread().isInterrupted()) {
                int read = in.read(buffer, filled, buffer.length - filled);
                if (read < 0) {
                    break;
                }
                filled += read;
                int consumed = 0;
                while (true) {
                    int msgEnd = findMessageEnd(buffer, consumed, filled);
                    if (msgEnd < 0) {
                        break;
                    }
                    int msgLen = msgEnd - consumed;
                    onMessage(buffer, consumed, msgLen);
                    consumed = msgEnd;
                }
                if (consumed > 0) {
                    System.arraycopy(buffer, consumed, buffer, 0, filled - consumed);
                    filled -= consumed;
                }
                if (filled == buffer.length) {
                    LOG.warn("Inbound buffer full without message terminator; resetting");
                    filled = 0;
                }
            }
        } catch (final IOException e) {
            if (running) {
                LOG.warn("Reader loop terminated: {}", e.toString());
            }
        } catch (final RuntimeException e) {
            LOG.warn("Reader loop terminated unexpectedly: {}", e.toString());
        }
    }

    private static int findMessageEnd(final byte[] buffer, final int from, final int to) {
        for (int i = from; i + 7 <= to; i++) {
            if (buffer[i] == SOH && i + 7 <= to
                    && buffer[i + 1] == '1' && buffer[i + 2] == '0' && buffer[i + 3] == '=') {
                for (int j = i + 4; j < to; j++) {
                    if (buffer[j] == SOH) {
                        return j + 1;
                    }
                }
                return -1;
            }
        }
        return -1;
    }

    private void onMessage(final byte[] bytes, final int offset, final int length) {
        final long arrivalNs = System.nanoTime();
        FixView view;
        try {
            view = new ArtioFixView(bytes, offset, length);
        } catch (final RuntimeException e) {
            LOG.warn("Failed to decode inbound FIX message (len={}): {}", length, e.toString());
            return;
        }
        String msgType = view.msgType();
        if (msgType == null) {
            return;
        }

        switch (msgType) {
            case "A" -> logonLatch.countDown();
            case "5" -> logoutLatch.countDown();
            case "1" -> {
                if (view.isSetField(FixTags.TEST_REQ_ID)) {
                    HeartbeatEncoder hb = new HeartbeatEncoder();
                    hb.testReqID(view.getString(FixTags.TEST_REQ_ID));
                    try {
                        sendInternal(hb);
                    } catch (final IOException e) {
                        LOG.warn("Failed to reply to TestRequest: {}", e.toString());
                    }
                }
            }
            case "W" -> {
                THROUGHPUT_RECEIVED_SNAPSHOT.incrementAndGet();
                if (!throughputLeanMode) {
                    captureSnapshot(view, arrivalNs);
                }
            }
            case "X" -> {
                THROUGHPUT_RECEIVED_INCREMENTAL.incrementAndGet();
                if (!throughputLeanMode) {
                    captureIncremental(view, arrivalNs);
                }
            }
            case "Y" -> {
                allMessages.add(view);
                rejectQueue.offer(view);
            }
            default -> {
                // session-level (Heartbeat 0, Logout 5, Reject 3, etc.) — no-op
            }
        }
    }

    private void captureSnapshot(final FixView view, final long arrivalNs) {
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
    }

    private void captureIncremental(final FixView view, final long arrivalNs) {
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
    }

    private void heartbeatLoop() {
        long intervalNanos = (long) heartbeatIntervalSeconds * 1_000_000_000L;
        while (running && !Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(intervalNanos);
            if (!running) {
                break;
            }
            try {
                sendInternal(new HeartbeatEncoder());
            } catch (final IOException e) {
                LOG.warn("Failed to send Heartbeat: {}", e.toString());
                break;
            }
        }
    }

    // --- Helpers ---

    /// Counts repeating `NoMDEntries` group entries whose `MDEntryType`
    /// equals `targetType` ('0' = bid, '1' = ask) by scanning the captured
    /// bytes for "269=&lt;c&gt;" patterns preceded by SOH or buffer start.
    private static int countEntries(final FixView view, final char targetType) {
        if (!(view instanceof ArtioFixView artio)) {
            if (view.isSetField(FixTags.MD_ENTRY_TYPE)
                    && view.getChar(FixTags.MD_ENTRY_TYPE) == targetType) {
                return 1;
            }
            return 0;
        }
        byte[] bytes = artio.bytes();
        byte[] pattern = "269=".getBytes(StandardCharsets.US_ASCII);
        int count = 0;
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
}
