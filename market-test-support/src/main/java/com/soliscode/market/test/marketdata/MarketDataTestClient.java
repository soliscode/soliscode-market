package com.soliscode.market.test.marketdata;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import quickfix.Application;
import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.DoNotSend;
import quickfix.FieldNotFound;
import quickfix.IncorrectDataFormat;
import quickfix.IncorrectTagValue;
import quickfix.MemoryStoreFactory;
import quickfix.Message;
import quickfix.RejectLogon;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.SocketInitiator;
import quickfix.UnsupportedMessageType;
import quickfix.field.MDReqID;
import quickfix.field.MDUpdateType;
import quickfix.field.MarketDepth;
import quickfix.field.MsgType;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;

/// QuickFIX/J Initiator wrapper for FIX port B (market data) system tests.
///
/// Subscribes to instruments and awaits `MarketDataSnapshotFullRefresh`
/// (35=W) messages. Maintains a `ConcurrentHashMap<String, BlockingQueue<Message>>`
/// keyed on Symbol (tag 55). `.awaitSnapshot` polls the queue with the given timeout.
///
/// Thread safety: send/await methods are safe to call from the test thread.
/// The QFJ callback thread enqueues received snapshots.
public class MarketDataTestClient implements Application {

    /// T-0125 throughput-measurement counters. **Static, shared across every
    /// `MarketDataTestClient` instance in the JVM**, so the throughput
    /// benchmark can spin up N subscribers and read one aggregate count
    /// across all of them. `fromApp` increments on every `35=X` (and `35=W`
    /// separately) arrival. The benchmark resets between iterations via
    /// `resetThroughputCounters()`. The counter cost is one
    /// `AtomicLong.incrementAndGet` — keeps the client-side measurement
    /// honest at high event rates.
    public static final AtomicLong THROUGHPUT_RECEIVED_INCREMENTAL = new AtomicLong();
    public static final AtomicLong THROUGHPUT_RECEIVED_SNAPSHOT = new AtomicLong();

    private static final Logger log = LoggerFactory.getLogger(MarketDataTestClient.class);

    /// T-0125 lean-mode flag. When `true`, `fromApp` increments the
    /// throughput counters but **skips** the CoW `allSnapshots` list, the
    /// per-symbol queue offers, and the per-RptSeq arrival map. Without
    /// this, the CoW list's O(N) per-add copy dominates the receiver cost
    /// once event counts exceed a few thousand — making the throughput
    /// measurement reflect the test client's bookkeeping cost instead of
    /// the wire path. Default `false` so correctness tests keep their
    /// per-message capture; the benchmark flips it via
    /// `setThroughputLeanMode(true)` in `@Setup` and back in `@TearDown`.
    private static volatile boolean throughputLeanMode;

    private final SessionSettings settings;
    private final String senderCompId;
    private final String targetCompId;

    private final ConcurrentHashMap<String, BlockingQueue<Message>> snapshotQueues =
        new ConcurrentHashMap<>();
    /// Per-symbol queues for `MarketDataIncrementalRefresh (35=X)` messages
    /// (Feature 026). Symbol is resolved by tracking the last incremental
    /// subscribe for each `MDReqID`.
    private final ConcurrentHashMap<String, BlockingQueue<Message>> incrementalQueues =
        new ConcurrentHashMap<>();
    /// Map of `MDReqID` → symbol for incremental subscriptions, so the
    /// `fromApp` callback can route 35=X messages (which carry only
    /// `MDReqID`, not `Symbol`) into the per-symbol queue.
    private final ConcurrentHashMap<String, String> incrementalReqIdToSymbol =
        new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Message> allSnapshots = new CopyOnWriteArrayList<>();
    private final BlockingQueue<Message> rejectQueue = new LinkedBlockingQueue<>();

    /// T-0097 — Latency taps (opt-in via `market.perf.latency-taps`).
    /// Captured timestamps for §4.5 measurement:
    ///   - `subscribeSendNanos` — `System.nanoTime()` immediately before
    ///     `Session.sendToTarget(MarketDataRequest)`. Keyed by `MDReqID`.
    ///   - `firstSnapshotArrivalNanos` — `nanoTime()` of the first `35=W`
    ///     arrival carrying a given `MDReqID`. Keyed by `MDReqID`.
    ///   - `incrementalArrivalNanos` — `nanoTime()` of each `35=X` arrival,
    ///     keyed by the message's top-level `RptSeq` (tag 83 — Feature 026
    ///     Rule IMD-05). Pairs with `LatencyTaps.bookChangedNanos(seqNo)`
    ///     on the matching side to compute push latency.
    private final ConcurrentHashMap<String, Long> subscribeSendNanos = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> firstSnapshotArrivalNanos =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> incrementalArrivalNanos = new ConcurrentHashMap<>();
    /// T-0073 — composite-keyed arrival map for multi-instrument scaling.
    /// Key = `(reqId, rptSeq)` packed as `reqId + ":" + rptSeq`. The
    /// single-key `incrementalArrivalNanos(rptSeq)` map is preserved for
    /// the existing single-instrument ITs.
    private final ConcurrentHashMap<String, Long> incrementalArrivalByReqId =
            new ConcurrentHashMap<>();

    private volatile @Nullable SessionID sessionId;
    private volatile @Nullable SocketInitiator initiator;
    private final CompletableFuture<Void> logonFuture = new CompletableFuture<>();
    private int reqIdCounter = 0;

    /// Creates a market data test client with the given session configuration.
    ///
    /// @param settingsArg QuickFIX/J session settings for the market data initiator
    /// @param senderCompIdArg SenderCompID for the test session
    /// @param targetCompIdArg TargetCompID (the market acceptor)
    public MarketDataTestClient(final SessionSettings settingsArg, final String senderCompIdArg,
                                 final String targetCompIdArg) {
        this.settings = settingsArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
    }

    /// Starts the initiator and blocks until Logon confirmed.
    ///
    /// **T-0060**: timeout widened from 10 s → 30 s. Under fork CPU
    /// contention, QFJ's reconnect cadence (initial connect + one
    /// retry on `Connection refused` while the standby acceptor is
    /// still binding its socket) plus the round-trip Logon handshake
    /// occasionally exceeded 10 s in the `MarketDataHaFailoverSystemTest`
    /// `plannedHandoff` / `unplannedFailover` paths. The previous
    /// timeout flagged this as a venue failure when in fact the
    /// standby acceptor was simply slow to come up under fork
    /// scheduling pressure. 30 s is well above the worst observed
    /// QFJ reconnect cadence on a contended fork and well below any
    /// realistic surefire test-class timeout.
    public void start() {
        log.info("MarketDataTestClient starting: sender={}, target={}", senderCompId, targetCompId);
        try {
            initiator = new SocketInitiator(this, new MemoryStoreFactory(),
                    settings, new DefaultMessageFactory());
            initiator.start();
            logonFuture.get(30, TimeUnit.SECONDS);
            log.info("MarketDataTestClient logon complete: sender={}", senderCompId);
        } catch (TimeoutException e) {
            throw new RuntimeException(
                "Market data logon not confirmed within 30s for sender=" + senderCompId, e);
        } catch (ConfigError e) {
            throw new RuntimeException("QFJ config error for sender=" + senderCompId, e);
        } catch (Exception e) {
            throw new RuntimeException(
                "Failed to start MarketDataTestClient sender=" + senderCompId, e);
        }
    }

    /// Logout and teardown.
    public void stop() {
        log.info("MarketDataTestClient stopping: sender={}", senderCompId);
        try {
            if (initiator != null) {
                initiator.stop();
                initiator = null;
            }
        } catch (Exception e) {
            log.warn("Error stopping MarketDataTestClient: {}", e.getMessage());
        }
    }

    /// Sends a MarketDataRequest (35=V) for the given symbol with
    /// SubscriptionRequestType=1 (snapshot + updates).
    ///
    /// @param symbol the instrument symbol to subscribe to
    public void subscribe(final String symbol) {
        snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
        String reqId = "MDREQ-" + (++reqIdCounter);

        quickfix.fix44.MarketDataRequest request = new quickfix.fix44.MarketDataRequest();
        request.set(new MDReqID(reqId));
        request.set(new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT_UPDATES));
        request.set(new MarketDepth(5));
        request.set(new MDUpdateType(MDUpdateType.FULL_REFRESH));

        // Add MDEntryTypes group — request both Bid and Offer
        quickfix.fix44.MarketDataRequest.NoMDEntryTypes bidGroup =
            new quickfix.fix44.MarketDataRequest.NoMDEntryTypes();
        bidGroup.set(new quickfix.field.MDEntryType(quickfix.field.MDEntryType.BID));
        request.addGroup(bidGroup);

        quickfix.fix44.MarketDataRequest.NoMDEntryTypes offerGroup =
            new quickfix.fix44.MarketDataRequest.NoMDEntryTypes();
        offerGroup.set(new quickfix.field.MDEntryType(quickfix.field.MDEntryType.OFFER));
        request.addGroup(offerGroup);

        // Add NoRelatedSym group
        quickfix.fix44.MarketDataRequest.NoRelatedSym symGroup =
            new quickfix.fix44.MarketDataRequest.NoRelatedSym();
        symGroup.set(new Symbol(symbol));
        request.addGroup(symGroup);

        try {
            subscribeSendNanos.putIfAbsent(reqId, System.nanoTime());
            Session.sendToTarget(request, sessionId);
            log.debug("Subscribed to market data for symbol={} reqId={}", symbol, reqId);
        } catch (Exception e) {
            throw new RuntimeException("Failed to send MarketDataRequest for " + symbol, e);
        }
    }

    /// T-0097 — Variant of `subscribe(symbol)` that returns the generated
    /// `MDReqID`. The IT uses this to look up `subscribeSendNanos(reqId)`
    /// and `firstSnapshotArrivalNanos(reqId)` after the round-trip lands.
    ///
    /// @param symbol the instrument symbol to subscribe to
    /// @return the `MDReqID` sent on the `35=V`
    public String subscribeAndReturnReqId(final String symbol) {
        int counterBefore = reqIdCounter;
        subscribe(symbol);
        return "MDREQ-" + (counterBefore + 1);
    }

    /// Sends a `MarketDataRequest (35=V)` for the given symbol with
    /// `SubscriptionRequestType=1 (snapshot+updates)` and `MDUpdateType=1
    /// (incremental refresh)` — Feature 026 Rule IMD-03.
    ///
    /// @param symbol the instrument symbol to subscribe to
    public void subscribeIncremental(final String symbol) {
        snapshotQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
        incrementalQueues.putIfAbsent(symbol, new LinkedBlockingQueue<>());
        String reqId = "MDREQ-INC-" + (++reqIdCounter);
        incrementalReqIdToSymbol.put(reqId, symbol);

        quickfix.fix44.MarketDataRequest request = new quickfix.fix44.MarketDataRequest();
        request.set(new MDReqID(reqId));
        request.set(new SubscriptionRequestType(SubscriptionRequestType.SNAPSHOT_UPDATES));
        request.set(new MarketDepth(5));
        request.set(new MDUpdateType(MDUpdateType.INCREMENTAL_REFRESH));

        quickfix.fix44.MarketDataRequest.NoMDEntryTypes bidGroup =
            new quickfix.fix44.MarketDataRequest.NoMDEntryTypes();
        bidGroup.set(new quickfix.field.MDEntryType(quickfix.field.MDEntryType.BID));
        request.addGroup(bidGroup);

        quickfix.fix44.MarketDataRequest.NoMDEntryTypes offerGroup =
            new quickfix.fix44.MarketDataRequest.NoMDEntryTypes();
        offerGroup.set(new quickfix.field.MDEntryType(quickfix.field.MDEntryType.OFFER));
        request.addGroup(offerGroup);

        quickfix.fix44.MarketDataRequest.NoRelatedSym symGroup =
            new quickfix.fix44.MarketDataRequest.NoRelatedSym();
        symGroup.set(new Symbol(symbol));
        request.addGroup(symGroup);

        try {
            subscribeSendNanos.putIfAbsent(reqId, System.nanoTime());
            Session.sendToTarget(request, sessionId);
            log.debug("Subscribed incremental: symbol={} reqId={}", symbol, reqId);
        } catch (Exception e) {
            throw new RuntimeException(
                "Failed to send incremental MarketDataRequest for " + symbol, e);
        }
    }

    /// T-0097 — Variant of `subscribeIncremental(symbol)` that returns the
    /// generated `MDReqID` so the IT can correlate against the captured
    /// `subscribeSendNanos` / `firstSnapshotArrivalNanos` maps.
    ///
    /// @param symbol the instrument symbol to subscribe to
    /// @return the `MDReqID` sent on the `35=V`
    public String subscribeIncrementalAndReturnReqId(final String symbol) {
        int counterBefore = reqIdCounter;
        subscribeIncremental(symbol);
        return "MDREQ-INC-" + (counterBefore + 1);
    }

    /// Awaits the next `MarketDataIncrementalRefresh (35=X)` for the given
    /// symbol within the timeout. Symbol resolution uses the `MDReqID` →
    /// symbol map populated by `subscribeIncremental`.
    ///
    /// @param symbol the instrument symbol
    /// @param timeout maximum wait duration
    /// @return the received `35=X` message
    /// @throws AssertionError if no incremental refresh arrives within the timeout
    public Message awaitIncremental(final String symbol, final Duration timeout) {
        BlockingQueue<Message> queue = incrementalQueues.computeIfAbsent(
            symbol, k -> new LinkedBlockingQueue<>());
        try {
            Message msg = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                    "No MarketDataIncrementalRefresh received for symbol=" + symbol
                    + " within " + timeout);
            }
            return msg;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while awaiting 35=X for " + symbol, e);
        }
    }

    /// Asserts that no `MarketDataIncrementalRefresh (35=X)` for the given
    /// symbol arrives within the supplied duration.
    ///
    /// @param symbol the instrument symbol
    /// @param within the duration to wait
    public void assertNoIncrementalWithin(final String symbol, final Duration within) {
        BlockingQueue<Message> queue = incrementalQueues.computeIfAbsent(
            symbol, k -> new LinkedBlockingQueue<>());
        try {
            Message msg = queue.poll(within.toMillis(), TimeUnit.MILLISECONDS);
            if (msg != null) {
                throw new AssertionError(
                    "Unexpected MarketDataIncrementalRefresh received for symbol="
                    + symbol + " within " + within);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted in assertNoIncrementalWithin", e);
        }
    }

    /// Sends a MarketDataRequest with SubscriptionRequestType=2 (unsubscribe).
    ///
    /// @param symbol the instrument symbol to unsubscribe from
    public void unsubscribe(final String symbol) {
        String reqId = "MDREQ-UNSUB-" + (++reqIdCounter);

        quickfix.fix44.MarketDataRequest request = new quickfix.fix44.MarketDataRequest();
        request.set(new MDReqID(reqId));
        request.set(new SubscriptionRequestType(
            SubscriptionRequestType.DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST));
        request.set(new MarketDepth(0));

        quickfix.fix44.MarketDataRequest.NoMDEntryTypes bidGroup =
            new quickfix.fix44.MarketDataRequest.NoMDEntryTypes();
        bidGroup.set(new quickfix.field.MDEntryType(quickfix.field.MDEntryType.BID));
        request.addGroup(bidGroup);

        quickfix.fix44.MarketDataRequest.NoRelatedSym symGroup =
            new quickfix.fix44.MarketDataRequest.NoRelatedSym();
        symGroup.set(new Symbol(symbol));
        request.addGroup(symGroup);

        try {
            Session.sendToTarget(request, sessionId);
            log.debug("Unsubscribed from market data for symbol={}", symbol);
        } catch (Exception e) {
            throw new RuntimeException("Failed to send unsubscribe for " + symbol, e);
        }
    }

    /// Returns the next MarketDataSnapshotFullRefresh for the symbol within the timeout.
    ///
    /// @param symbol the instrument symbol
    /// @param timeout maximum wait duration
    /// @return the received snapshot message
    /// @throws AssertionError if no snapshot arrives within the timeout
    public Message awaitSnapshot(final String symbol, final Duration timeout) {
        BlockingQueue<Message> queue = snapshotQueues.computeIfAbsent(
            symbol, k -> new LinkedBlockingQueue<>());
        try {
            Message msg = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                    "No MarketDataSnapshotFullRefresh received for symbol=" + symbol
                    + " within " + timeout);
            }
            return msg;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while awaiting snapshot for " + symbol, e);
        }
    }

    /// Returns the latest snapshot where the number of bid and ask levels match,
    /// waiting for quiescence before returning.
    ///
    /// After finding a matching snapshot, the method polls for additional snapshots
    /// for up to 20 ms. If a newer matching snapshot arrives it becomes the
    /// candidate; if 20 ms pass with no new snapshot the latest candidate is
    /// returned. This ensures the caller always sees the fully-settled book state
    /// rather than an intermediate snapshot that happens to have the right level
    /// counts but stale price/qty data.
    ///
    /// @param symbol the instrument symbol
    /// @param bidLevels expected number of bid levels
    /// @param askLevels expected number of ask levels
    /// @param timeout maximum wait duration
    /// @return the received snapshot message
    public Message awaitSnapshotWith(final String symbol, final int bidLevels, final int askLevels,
                                      final Duration timeout) {
        BlockingQueue<Message> queue = snapshotQueues.computeIfAbsent(
            symbol, k -> new LinkedBlockingQueue<>());
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        Message lastMatch = null;

        while (System.currentTimeMillis() < deadline) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            // After a match, poll with a short quiescence window so later
            // snapshots (e.g. peg BookChanged arriving just after subscribe) can
            // replace a stale first match. The market data delivery loop runs on
            // a 10 ms interval; 20 ms covers one full cycle plus FIX round-trip.
            long pollMs = lastMatch != null
                    ? Math.min(remaining, 20L)
                    : remaining;
            try {
                Message msg = queue.poll(pollMs, TimeUnit.MILLISECONDS);
                if (msg == null) {
                    if (lastMatch != null) {
                        // Quiescent — no newer snapshot in 20 ms window
                        return lastMatch;
                    }
                    // Haven't found a match yet; keep waiting until deadline
                    continue;
                }
                int bids = countEntries(msg, quickfix.field.MDEntryType.BID);
                int asks = countEntries(msg, quickfix.field.MDEntryType.OFFER);
                if (bids == bidLevels && asks == askLevels) {
                    lastMatch = msg;
                }
            } catch (InterruptedException e) {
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

    /// Returns all MarketDataSnapshotFullRefresh messages received for the symbol.
    ///
    /// @param symbol the instrument symbol to filter on
    /// @return list of captured snapshot messages for the symbol
    public List<Message> capturedSnapshots(final String symbol) {
        return allSnapshots.stream()
            .filter(m -> {
                try {
                    return m.isSetField(Symbol.FIELD)
                        && symbol.equals(m.getString(Symbol.FIELD));
                } catch (FieldNotFound ignored) {
                    return false;
                }
            })
            .toList();
    }

    /// Returns the number of `MarketDataIncrementalRefresh (35=X)` messages
    /// captured for the given symbol since the last `clearCaptured()`. Used by
    /// load tests that need to verify the incremental delivery path stayed live
    /// without consuming the queue.
    public int capturedIncrementalCount(final String symbol) {
        BlockingQueue<Message> queue = incrementalQueues.get(symbol);
        return queue == null ? 0 : queue.size();
    }

    /// Resets all captured snapshots.
    public void clearCaptured() {
        allSnapshots.clear();
        snapshotQueues.values().forEach(BlockingQueue::clear);
        incrementalQueues.values().forEach(BlockingQueue::clear);
        rejectQueue.clear();
    }

    /// T-0097 — Returns the `nanoTime` captured immediately before the
    /// `35=V MarketDataRequest` with the given `MDReqID` was sent on the
    /// FIX session. `null` if the request was not issued via this client
    /// or the taps were cleared.
    ///
    /// @param mdReqId the `MDReqID` from a subscribe call
    /// @return send-side `nanoTime`, or `null` if absent
    public @Nullable Long subscribeSendNanos(final String mdReqId) {
        return subscribeSendNanos.get(mdReqId);
    }

    /// T-0097 — Returns the `nanoTime` of the first `35=W` arrival carrying
    /// the given `MDReqID`. `null` if no `35=W` has arrived for the reqId
    /// yet (or the taps were cleared).
    ///
    /// @param mdReqId the `MDReqID` from a subscribe call
    /// @return first `35=W` arrival `nanoTime`, or `null` if absent
    public @Nullable Long firstSnapshotArrivalNanos(final String mdReqId) {
        return firstSnapshotArrivalNanos.get(mdReqId);
    }

    /// T-0097 — Returns the `nanoTime` of the `35=X` arrival carrying the
    /// given top-level `RptSeq` (= matching-side `bookSeqNo`). `null` if
    /// that incremental has not arrived (or the taps were cleared).
    /// Single-instrument lookup; for multi-instrument runs use
    /// `incrementalArrivalNanos(reqId, rptSeq)` since `RptSeq` collides
    /// across per-instrument sequence-number domains.
    ///
    /// @param rptSeq the `RptSeq` (tag 83) value
    /// @return `35=X` arrival `nanoTime`, or `null` if absent
    public @Nullable Long incrementalArrivalNanos(final long rptSeq) {
        return incrementalArrivalNanos.get(rptSeq);
    }

    /// T-0073 — Multi-instrument variant. Returns the `nanoTime` of the
    /// `35=X` arrival for the given `(reqId, rptSeq)` pair. Each
    /// `subscribeIncremental*` call produces a distinct `MDReqID`, so
    /// the pair uniquely identifies the per-instrument seqNo even when
    /// two instruments emit BookChanged with the same seqNo.
    ///
    /// @param reqId the `MDReqID` returned by a `subscribe*AndReturnReqId` call
    /// @param rptSeq the `RptSeq` (tag 83) value
    /// @return `35=X` arrival `nanoTime`, or `null` if absent
    public @Nullable Long incrementalArrivalNanos(final String reqId, final long rptSeq) {
        return incrementalArrivalByReqId.get(reqId + ":" + rptSeq);
    }

    /// T-0097 — Clears the latency-tap maps without disturbing the
    /// snapshot / incremental queues. Use between perf-IT scenarios.
    public void clearLatencyTaps() {
        subscribeSendNanos.clear();
        firstSnapshotArrivalNanos.clear();
        incrementalArrivalNanos.clear();
        incrementalArrivalByReqId.clear();
    }

    /// Drains any in-flight snapshots by polling all queues for {@code window},
    /// then calls {@link #clearCaptured()}.
    ///
    /// Use this in {@code @BeforeEach} when prior tests may have produced FIX
    /// snapshots that are still in transit (sent by the server after the
    /// server-side {@code drainPendingEvents()} but before the client's
    /// {@code clearCaptured()} runs). Polling without {@code Thread.sleep}
    /// satisfies the project style rule that bans sleep in test classes.
    ///
    /// @param window maximum time to drain before clearing
    public void drainAndClear(final Duration window) {
        long deadline = System.currentTimeMillis() + window.toMillis();
        for (BlockingQueue<Message> queue : snapshotQueues.values()) {
            long remaining;
            while ((remaining = deadline - System.currentTimeMillis()) > 0) {
                try {
                    if (queue.poll(Math.min(remaining, 10L), TimeUnit.MILLISECONDS) == null) {
                        break;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        clearCaptured();
    }

    /// Asserts that no `MarketDataSnapshotFullRefresh` for the given
    /// symbol arrives within the supplied duration. Used in negative
    /// subscription-lifecycle tests where the test must verify the absence
    /// of further snapshots after an unsubscribe.
    ///
    /// This helper exists in the test-support module so that tests do
    /// not need to call `Thread.sleep` directly (forbidden by the
    /// project checkstyle ruleset).
    ///
    /// @param symbol the instrument symbol
    /// @param duration maximum wait duration during which no snapshot should arrive
    public void assertNoSnapshotWithin(final String symbol, final Duration duration) {
        BlockingQueue<Message> queue = snapshotQueues.computeIfAbsent(
            symbol, k -> new LinkedBlockingQueue<>());
        try {
            Message msg = queue.poll(duration.toMillis(),
                    TimeUnit.MILLISECONDS);
            if (msg != null) {
                throw new AssertionError(
                    "Expected no MarketDataSnapshotFullRefresh for symbol="
                    + symbol + " within " + duration
                    + " but received one");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted", e);
        }
    }

    /// Returns the next `MarketDataRequestReject` (35=Y) within the
    /// timeout, or fails the test if none arrives.
    ///
    /// @param timeout maximum wait duration
    /// @return the received MarketDataRequestReject message
    public Message awaitMarketDataRequestReject(final Duration timeout) {
        try {
            Message msg = rejectQueue.poll(timeout.toMillis(),
                    TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                    "No MarketDataRequestReject received within " + timeout);
            }
            return msg;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted awaiting reject", e);
        }
    }

    /// Sends an arbitrary FIX message on this session.
    ///
    /// @param message the FIX message to send
    public void send(final Message message) {
        try {
            Session.sendToTarget(message, sessionId);
        } catch (Exception e) {
            throw new RuntimeException("Failed to send message on market data session", e);
        }
    }

    /// -------------------------------------------------------------------------
    /// QuickFIX/J Application callbacks
    /// -------------------------------------------------------------------------

    @Override
    public void onCreate(final SessionID sessionIdArg) {
        this.sessionId = sessionIdArg;
    }

    @Override
    public void onLogon(final SessionID sessionIdArg) {
        log.info("Market data logon confirmed: {}", sessionIdArg);
        logonFuture.complete(null);
    }

    @Override
    public void onLogout(final SessionID sessionIdArg) {
        log.info("Market data logout: {}", sessionIdArg);
    }

    @Override
    public void toAdmin(final Message message, final SessionID sessionIdArg) {
        // No-op
    }

    @Override
    public void fromAdmin(final Message message, final SessionID sessionIdArg)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, RejectLogon {
        // No-op
    }

    @Override
    public void toApp(final Message message, final SessionID sessionIdArg) throws DoNotSend {
        // No-op
    }

    @Override
    public void fromApp(final Message message, final SessionID sessionIdArg)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue,
                   UnsupportedMessageType {
        String msgType = message.getHeader().getString(MsgType.FIELD);
        if ("W".equals(msgType)) {
            // MarketDataSnapshotFullRefresh
            THROUGHPUT_RECEIVED_SNAPSHOT.incrementAndGet();
            if (throughputLeanMode) {
                return;
            }
            final long arrivalNs = System.nanoTime();
            allSnapshots.add(message);
            if (message.isSetField(MDReqID.FIELD)) {
                firstSnapshotArrivalNanos.putIfAbsent(
                        message.getString(MDReqID.FIELD), arrivalNs);
            }
            if (message.isSetField(Symbol.FIELD)) {
                String symbol = message.getString(Symbol.FIELD);
                BlockingQueue<Message> queue = snapshotQueues.get(symbol);
                if (queue != null) {
                    queue.offer(message);
                }
            }
        } else if ("X".equals(msgType)) {
            // MarketDataIncrementalRefresh — capture for incremental tests.
            // T-0097: stamp arrival keyed by top-level RptSeq (tag 83) per
            // Feature 026 Rule IMD-05, which is the matching-side bookSeqNo.
            THROUGHPUT_RECEIVED_INCREMENTAL.incrementAndGet();
            if (throughputLeanMode) {
                return;
            }
            final long arrivalNs = System.nanoTime();
            allSnapshots.add(message);
            if (message.isSetField(quickfix.field.RptSeq.FIELD)) {
                long rptSeq = message.getInt(quickfix.field.RptSeq.FIELD);
                incrementalArrivalNanos.putIfAbsent(rptSeq, arrivalNs);
                if (message.isSetField(MDReqID.FIELD)) {
                    String reqId = message.getString(MDReqID.FIELD);
                    incrementalArrivalByReqId.putIfAbsent(reqId + ":" + rptSeq, arrivalNs);
                }
            }
            if (message.isSetField(MDReqID.FIELD)) {
                String reqId = message.getString(MDReqID.FIELD);
                String symbol = incrementalReqIdToSymbol.get(reqId);
                if (symbol != null) {
                    BlockingQueue<Message> q = incrementalQueues.get(symbol);
                    if (q != null) {
                        q.offer(message);
                    }
                }
            }
        } else if ("Y".equals(msgType)) {
            // MarketDataRequestReject — capture
            allSnapshots.add(message);
            rejectQueue.offer(message);
        }
    }

    /// -------------------------------------------------------------------------
    /// Helpers
    /// -------------------------------------------------------------------------

    private int countEntries(final Message msg, final char entryType) {
        try {
            int count = 0;
            int numEntries = msg.getInt(quickfix.field.NoMDEntries.FIELD);
            for (int i = 1; i <= numEntries; i++) {
                quickfix.Group group = msg.getGroup(i, quickfix.field.NoMDEntries.FIELD);
                if (group.getChar(quickfix.field.MDEntryType.FIELD) == entryType) {
                    count++;
                }
            }
            return count;
        } catch (FieldNotFound e) {
            return 0;
        }
    }

    /// Builds QFJ SessionSettings for a market data test initiator.
    ///
    /// @param port the acceptor port to connect to
    /// @param senderCompId the test client's SenderCompID
    /// @param targetCompId the market acceptor's TargetCompID
    /// @return configured SessionSettings
    public static SessionSettings buildInitiatorSettings(final int port, final String senderCompId,
                                                          final String targetCompId) {
        return buildInitiatorSettings(port, senderCompId, targetCompId,
                /*useDataDictionary=*/true);
    }

    /// Variant that lets callers relax QFJ's strict FIX 4.4 dictionary
    /// validation. Required for Feature 026 incremental tests because the
    /// market-data acceptor stamps `RptSeq` (tag 83) at the top level of
    /// `35=X` (per requirements doc Rule IMD-05) — that placement is outside
    /// the FIX 4.4 dictionary, which only allows `RptSeq` inside the
    /// `NoMDEntries` group on `MarketDataIncrementalRefresh`. Real venues
    /// frequently use a custom dictionary; this flag emulates that.
    ///
    /// When `relaxedFieldValidation=true`, the dictionary stays enabled (so
    /// repeating groups still parse correctly), but unknown / out-of-place
    /// fields are tolerated rather than rejected.
    ///
    /// @param port the acceptor port to connect to
    /// @param senderCompId the test client's SenderCompID
    /// @param targetCompId the market acceptor's TargetCompID
    /// @param relaxedFieldValidation `true` to tolerate unknown / out-of-place
    ///        fields; `false` for strict FIX 4.4 validation
    /// @return configured SessionSettings
    public static SessionSettings buildInitiatorSettings(final int port, final String senderCompId,
                                                          final String targetCompId,
                                                          final boolean relaxedFieldValidation) {
        try {
            SessionSettings settings = new SessionSettings();

            quickfix.Dictionary defaults = new quickfix.Dictionary();
            defaults.setString("ConnectionType", "initiator");
            defaults.setString("HeartBtInt", "30");
            defaults.setString("ReconnectInterval", "1");
            defaults.setString("StartTime", "00:00:00");
            defaults.setString("EndTime", "00:00:00");
            defaults.setString("UseDataDictionary", "Y");
            defaults.setString("ResetOnLogon", "Y");
            if (relaxedFieldValidation) {
                defaults.setString("AllowUnknownMsgFields", "Y");
                defaults.setString("ValidateFieldsOutOfOrder", "N");
                defaults.setString("ValidateFieldsHaveValues", "N");
                defaults.setString("ValidateUserDefinedFields", "N");
            }
            settings.set(defaults);

            SessionID sid = new SessionID("FIX.4.4", senderCompId, targetCompId);
            quickfix.Dictionary sessionDict = new quickfix.Dictionary();
            sessionDict.setString("ConnectionType", "initiator");
            sessionDict.setString("SocketConnectHost", "localhost");
            sessionDict.setString("SocketConnectPort", String.valueOf(port));
            sessionDict.setString("HeartBtInt", "30");
            sessionDict.setString("StartTime", "00:00:00");
            sessionDict.setString("EndTime", "00:00:00");
            sessionDict.setString("BeginString", "FIX.4.4");
            sessionDict.setString("SenderCompID", senderCompId);
            sessionDict.setString("TargetCompID", targetCompId);
            sessionDict.setString("UseDataDictionary", "Y");
            sessionDict.setString("ResetOnLogon", "Y");
            if (relaxedFieldValidation) {
                sessionDict.setString("AllowUnknownMsgFields", "Y");
                sessionDict.setString("ValidateFieldsOutOfOrder", "N");
                sessionDict.setString("ValidateFieldsHaveValues", "N");
                sessionDict.setString("ValidateUserDefinedFields", "N");
            }
            settings.set(sid, sessionDict);

            return settings;
        } catch (ConfigError e) {
            throw new RuntimeException("Failed to build initiator settings", e);
        }
    }

    /// T-0125 — resets both throughput counters to zero. Called by
    /// `MdThroughputBenchmark.@Setup(Level.Iteration)` between iterations.
    public static void resetThroughputCounters() {
        THROUGHPUT_RECEIVED_INCREMENTAL.set(0L);
        THROUGHPUT_RECEIVED_SNAPSHOT.set(0L);
    }

    /// T-0125 — toggles lean-mode for the throughput benchmark. See the
    /// `throughputLeanMode` field doc for the rationale.
    ///
    /// @param leanMode when `true`, `fromApp` skips per-message bookkeeping
    public static void setThroughputLeanMode(final boolean leanMode) {
        throughputLeanMode = leanMode;
    }
}
