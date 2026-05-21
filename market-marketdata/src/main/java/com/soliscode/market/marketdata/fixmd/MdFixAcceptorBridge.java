package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.fixmd.spi.events.HaltContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheStore;

import quickfix.SessionID;

import uk.co.real_logic.artio.session.CompositeKey;

/// Wraps the F-038 acceptor-side concerns behind a focused API so
/// `MarketDataFIXAcceptor` can delegate without spreading F-038 details
/// through its main code. Owns:
///
///   - the QFJ `SessionID` → F-038 [Session] translation (cached per QFJ
///     session, allocated once at first subscribe);
///   - the per-instrument [SubscriberSnapshot] map (the `(SessionID,
///     instrumentId) → SubscriberSnapshot` lookup needed for unsubscribe);
///   - the synthetic-`InitialSnapshotRequest` queue (per design.md §4.4.2)
///     consumed by the snapshot-delivery thread;
///   - flyweight [IncrementalRefreshEvent] / [SnapshotEvent] views over
///     matching-layer events (matching-dispatch thread only).
///
/// **Threading model.**
///   - `onSubscribe` / `onUnsubscribe` / `onSessionDisconnect` run on the QFJ
///     session thread; they may allocate.
///   - `deliverIncrementalRefresh` / `deliverSnapshotFullRefresh` /
///     `drainPendingInitialSnapshots` run on the matching-dispatch thread
///     (currently `MarketDataFIXAcceptor.snapshotDeliveryLoop`) and reuse
///     pre-allocated flyweights.
public final class MdFixAcceptorBridge implements MatchingEventListener {

    private final Logger log = LoggerFactory.getLogger(MdFixAcceptorBridge.class);

    private final MdFixEventDispatcher dispatcher;
    private final MdFixSubscriber subscriber;
    private final DepthCacheStore depthCacheStore;

    /// Synthetic `InitialSnapshotRequest` queue. The QFJ session thread enqueues
    /// after a successful subscribe; the matching-dispatch thread drains in the
    /// snapshot-delivery loop (after `BookChanged` / `BookDelta` drains).
    private final ConcurrentLinkedQueue<PendingInitialSnapshot> pendingInitialSnapshots =
            new ConcurrentLinkedQueue<>();

    /// `(SessionID-string, instrumentId)` → registered subscription. Needed for
    /// the unsubscribe path: the QFJ session thread receives a `35=V` with
    /// `SubscriptionRequestType=2` carrying just the symbol, but the F-038
    /// subscription registry's `unsubscribe(instrumentId, Session)` requires
    /// the F-038 [Session]. We cache the Session on the snapshot we own.
    private final ConcurrentHashMap<String, SubscriberSnapshot> subscriptions = new ConcurrentHashMap<>();

    /// Cache of QFJ `SessionID` → F-038 [Session]. The session thread allocates
    /// the F-038 Session on first subscribe; subsequent subscribes / disconnects
    /// reuse the cached record.
    private final ConcurrentHashMap<SessionID, Session> sessionByQfjId = new ConcurrentHashMap<>();

    /// T-0121: `F-038 Session → Artio Session` for the outbound writer's
    /// session resolver. Populated by [#onSubscribeArtio] at subscribe time;
    /// drained by [#onSessionDisconnectArtio] on disconnect. The writer
    /// reads this map on every outbound send via the [ArtioSessionResolver]
    /// returned by [#artioSessionResolver()].
    private final ConcurrentHashMap<Session, uk.co.real_logic.artio.session.Session> artioByF038 =
            new ConcurrentHashMap<>();

    /// T-0113 wake-on-pending callback. Set by
    /// [#setPendingSnapshotWakeup(Runnable)] at boot from
    /// `MarketDataFIXAcceptor.start()` to `LockSupport.unpark(snapshotThread)`.
    /// Invoked on the QFJ session thread immediately after each successful
    /// `pendingInitialSnapshots.offer(...)`, so the snapshot-delivery loop
    /// wakes from its `parkNanos` and drains without waiting for the next
    /// 10-ms tick. Volatile because the QFJ session thread reads it on every
    /// subscribe while the acceptor's startup thread writes it once. Defaults
    /// to a no-op (the acceptor wires the real callback after constructing
    /// the bridge).
    private volatile Runnable pendingSnapshotWakeup = () -> { };

    // Flyweights — matching-dispatch thread only.
    private final IncrementalRefreshFlyweight incFlyweight = new IncrementalRefreshFlyweight();
    private final SnapshotFlyweight snapFlyweight = new SnapshotFlyweight();
    private final SecurityStatusFlyweight secStatusFlyweight = new SecurityStatusFlyweight();
    private final TradeFlyweight tradeFlyweight = new TradeFlyweight();
    private final SystemEventFlyweight systemEventFlyweight = new SystemEventFlyweight();

    public MdFixAcceptorBridge(
            final MdFixEventDispatcher dispatcherArg,
            final MdFixSubscriber subscriberArg,
            final DepthCacheStore depthCacheStoreArg) {
        this.dispatcher = Objects.requireNonNull(dispatcherArg, "dispatcher");
        this.subscriber = Objects.requireNonNull(subscriberArg, "subscriber");
        this.depthCacheStore = Objects.requireNonNull(depthCacheStoreArg, "depthCacheStore");
        // Self-wire the snapshot-event source: the bridge owns the depth-cache
        // view; the dispatcher consumes it on the pre-overflow coalesce path.
        // Done in ctor to avoid a circular bean dependency at the Spring layer
        // (substrate-refactor-design §5).
        dispatcherArg.setSnapshotEventSource(this.snapshotEventSource());
    }

    /// Registers a subscription. Translates the QFJ `SessionID` to an F-038
    /// [Session], delegates to [MdFixSubscriber#subscribe], stores the resulting
    /// snapshot for later unsubscribe, and enqueues a synthetic
    /// `InitialSnapshotRequest` so the snapshot-delivery thread emits the
    /// initial `35=W`.
    ///
    /// @param sessionId    QFJ session identifier
    /// @param instrumentId the instrument being subscribed
    /// @param mdReqIdAscii the `MDReqID (262)` value (ASCII bytes)
    /// @return `true` on success, `false` when no `formatId` is bound to the
    ///         session (caller falls back to `MarketDataRequestReject`)
    public boolean onSubscribe(final SessionID sessionId, final int instrumentId,
                               final byte[] mdReqIdAscii) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(mdReqIdAscii, "mdReqIdAscii");
        final Session session = sessionByQfjId.computeIfAbsent(sessionId, MdFixAcceptorBridge::toF038Session);
        final Optional<SubscriberSnapshot> snapOpt = subscriber.subscribe(
                session, instrumentId, mdReqIdAscii, /*pluginLocalState=*/ null);
        if (snapOpt.isEmpty()) {
            return false;
        }
        final SubscriberSnapshot snap = snapOpt.get();
        subscriptions.put(subscriptionKey(sessionId, instrumentId), snap);
        pendingInitialSnapshots.offer(new PendingInitialSnapshot(instrumentId, snap));
        pendingSnapshotWakeup.run();
        return true;
    }

    /// T-0113: wires the snapshot-delivery thread's wake callback. The
    /// acceptor sets this once at start-up to `LockSupport.unpark(thread)`
    /// so that `onSubscribe`-driven enqueues no longer wait for the loop's
    /// `parkNanos` to elapse before drain. Safe to call at most once at
    /// boot (volatile write); no-op fallback prior to that.
    ///
    /// @param wakeup callback invoked synchronously on the QFJ session
    ///               thread immediately after `pendingInitialSnapshots.offer`
    public void setPendingSnapshotWakeup(final Runnable wakeup) {
        this.pendingSnapshotWakeup = Objects.requireNonNull(wakeup, "wakeup");
    }

    /// Removes the subscription for `(sessionId, instrumentId)`. No-op if no
    /// such subscription exists.
    ///
    /// @param sessionId    the QFJ session
    /// @param instrumentId the instrument
    public void onUnsubscribe(final SessionID sessionId, final int instrumentId) {
        Objects.requireNonNull(sessionId, "sessionId");
        final SubscriberSnapshot snap = subscriptions.remove(subscriptionKey(sessionId, instrumentId));
        if (snap == null) {
            return;
        }
        subscriber.unsubscribe(snap.session(), instrumentId);
    }

    /// Removes every subscription for the session. Called on QFJ
    /// `onLogout` / transport disconnect.
    ///
    /// @param sessionId the disconnecting session
    public void onSessionDisconnect(final SessionID sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        final Session session = sessionByQfjId.remove(sessionId);
        if (session == null) {
            return;
        }
        // Drop every (sessionId, _) key.
        final String prefix = sessionId.toString() + "|";
        subscriptions.keySet().removeIf(k -> k.startsWith(prefix));
        subscriber.onSessionDisconnect(session);
    }

    // ------------------------------------------------------------------
    // T-0121 — Artio-shaped subscribe / unsubscribe / disconnect
    // ------------------------------------------------------------------

    /// T-0121 Artio-side subscribe. Mirrors [#onSubscribe(SessionID, int, byte[])]
    /// but takes the Artio [uk.co.real_logic.artio.session.Session] directly
    /// (so the outbound writer can call `Session.trySend` without a reverse
    /// lookup).
    ///
    /// @param artioSession  the Artio session that issued the `35=V`
    /// @param instrumentId  the instrument being subscribed
    /// @param mdReqIdAscii  the `MDReqID (262)` value (ASCII bytes)
    /// @return `true` on success, `false` when no `formatId` is bound to
    ///         the session (caller falls back to `MarketDataRequestReject`)
    public boolean onSubscribeArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId,
            final byte[] mdReqIdAscii) {
        Objects.requireNonNull(artioSession, "artioSession");
        Objects.requireNonNull(mdReqIdAscii, "mdReqIdAscii");
        final Session session = artioToF038(artioSession);
        artioByF038.put(session, artioSession);
        final Optional<SubscriberSnapshot> snapOpt = subscriber.subscribe(
                session, instrumentId, mdReqIdAscii, /*pluginLocalState=*/ null);
        if (snapOpt.isEmpty()) {
            return false;
        }
        final SubscriberSnapshot snap = snapOpt.get();
        subscriptions.put(artioSubscriptionKey(artioSession, instrumentId), snap);
        pendingInitialSnapshots.offer(new PendingInitialSnapshot(instrumentId, snap));
        pendingSnapshotWakeup.run();
        return true;
    }

    /// T-0121 Artio-side unsubscribe. No-op if the subscription doesn't exist.
    ///
    /// @param artioSession the Artio session
    /// @param instrumentId the instrument
    public void onUnsubscribeArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId) {
        Objects.requireNonNull(artioSession, "artioSession");
        final SubscriberSnapshot snap = subscriptions.remove(
                artioSubscriptionKey(artioSession, instrumentId));
        if (snap == null) {
            return;
        }
        subscriber.unsubscribe(snap.session(), instrumentId);
    }

    /// T-0121 Artio-side session disconnect. Drops every subscription for
    /// the session and clears the writer's session-resolver entry.
    ///
    /// @param artioSession the disconnecting Artio session
    public void onSessionDisconnectArtio(
            final uk.co.real_logic.artio.session.Session artioSession) {
        Objects.requireNonNull(artioSession, "artioSession");
        final String prefix = artioSessionKeyPrefix(artioSession);
        subscriptions.keySet().removeIf(k -> k.startsWith(prefix));
        // Remove from artioByF038 by scanning entries — F-038 Session is
        // the key; finding it by Artio Session value is O(n) but acceptable
        // on session-disconnect (rare event).
        final Session f038 = artioToF038(artioSession);
        artioByF038.remove(f038);
        subscriber.onSessionDisconnect(f038);
    }

    /// T-0121 — exposes the `F-038 Session → Artio Session` mapping as an
    /// [ArtioSessionResolver] the outbound writer uses on every send.
    /// The mapping is maintained by this bridge's
    /// [#onSubscribeArtio] / [#onSessionDisconnectArtio] callbacks.
    ///
    /// @return the resolver
    public ArtioSessionResolver artioSessionResolver() {
        return subscription -> artioByF038.get(subscription.session());
    }

    /// `MatchingEventListener` callback (T-0110). Delivers an incremental
    /// refresh via the dispatcher. Called by the `MatchingEventBroker` on
    /// the matching-dispatch thread (Topology A primary) or the relay-drain
    /// thread (Topology B/C standby).
    ///
    /// Resolves the instrument symbol from the local depth cache — on the
    /// standby, the broker's `DepthCacheStore`-applier listener (registered
    /// before this bridge) has already applied the upstream event so the
    /// symbol-bearing entry is up to date.
    ///
    /// @param instrumentId the instrument
    /// @param delta        the matching-layer delta (flyweight, call-scoped)
    @Override
    public void onBookDelta(final int instrumentId, final BookDelta delta) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        final CharSequence symbol = entry != null ? entry.symbol() : "";
        incFlyweight.wrap(instrumentId, symbol, delta);
        dispatcher.dispatchIncrementalRefresh(instrumentId, incFlyweight);
    }

    /// `MatchingEventListener` callback (T-0110). Delivers a snapshot
    /// fan-out via the dispatcher. The broker invokes the depth-cache
    /// applier first so the local cache reflects the incoming `book` by
    /// the time this method runs.
    ///
    /// @param instrumentId the instrument
    /// @param book         the matching-layer snapshot (flyweight, call-scoped)
    /// T-0035 sub-scope A: `MatchingEventListener` callback for
    /// per-instrument trading-state transitions. The matching layer fires
    /// these from `InstrumentStateStore.transition` (via the
    /// `TransitionListener` wired in `InstrumentProcessor`). The bridge
    /// wraps the primitives in a flyweight `SecurityStatusEvent`,
    /// resolves the symbol from the local depth cache, maps
    /// `TradingState` → FIX `SecurityTradingStatus (326)` single-digit
    /// char, and invokes the dispatcher to fan `35=f` to every
    /// `ACTIVE` subscriber of the instrument.
    ///
    /// `PENDING_SNAPSHOT` subscribers are skipped by the dispatcher —
    /// the initial-snapshot path's `haltStatus()` field already carries
    /// the trading state inline.
    ///
    /// @param instrumentId   the affected instrument
    /// @param state          the new trading state
    /// @param reasonCode     reason code; `0` if none
    /// @param eventTimeNanos venue-side timestamp
    @Override
    public void onSecurityState(final int instrumentId, final TradingState state,
                                final int reasonCode, final long eventTimeNanos) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return;
        }
        secStatusFlyweight.wrap(instrumentId, entry.symbol(),
                entry.lastSequenceNumber(), state, reasonCode, eventTimeNanos);
        dispatcher.dispatchSecurityStatus(instrumentId, secStatusFlyweight);
    }

    /// T-0116: `MatchingEventListener` callback for continuous-trading
    /// fills. The matching engine fires these via `TradePrintListener`
    /// (T-0102), routed through `InstrumentProcessor.setMatchingEventListener`
    /// to the broker. The bridge wraps the primitives in a flyweight
    /// `TradePrintEvent`, resolves the symbol from the local depth cache,
    /// and invokes the dispatcher to fan `35=X MDEntryType=2 (Trade)` to
    /// every `ACTIVE` subscriber of the instrument.
    ///
    /// `PENDING_SNAPSHOT` subscribers are skipped by the dispatcher —
    /// they receive the catch-up state via the initial 35=W snapshot.
    ///
    /// @param instrumentId       the instrument that traded
    /// @param tradeId            venue-unique trade identifier (used as `RptSeq`)
    /// @param price              execution price (fixed-point × 10,000)
    /// @param quantity           executed quantity
    /// @param aggressorIsBuy     `true` if the buy side was the aggressor (unused on the wire)
    /// @param executionTimeNanos venue-side execution timestamp
    @Override
    public void onTrade(final int instrumentId, final long tradeId,
                        final long price, final long quantity,
                        final boolean aggressorIsBuy, final long executionTimeNanos) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return;
        }
        tradeFlyweight.wrap(instrumentId, entry.symbol(), tradeId, price, quantity,
                executionTimeNanos);
        dispatcher.dispatchTradePrint(instrumentId, tradeFlyweight);
    }

    /// T-0117: `MatchingEventListener` callback for venue-wide system
    /// events (session start/end, market open/close, market-state change).
    /// The bridge wraps `(eventCode, eventTimeNanos)` in a flyweight
    /// `TradingSessionStatusEvent`, applies the SBE→FIX 340 mapping at
    /// the flyweight, and invokes the dispatcher's venue-wide fan-out
    /// (one `35=h` per logged-in session, deduped via
    /// `MdFixSubscriptionRegistry.uniqueSessionSubscribers`).
    ///
    /// @param eventCode      SBE SystemEventCode (1=SESSION_START,
    ///                       2=SESSION_END, 3=MARKET_OPEN, 4=MARKET_CLOSE,
    ///                       5=MARKET_STATE_CHANGE)
    /// @param eventTimeNanos venue-side timestamp
    @Override
    public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
        systemEventFlyweight.wrap(eventCode, eventTimeNanos);
        dispatcher.dispatchSystemEvent(systemEventFlyweight);
    }

    /// Maps the matching-layer `TradingState` enum to a FIX
    /// `SecurityTradingStatus (326)` numeric code. T-0035 widens the SPI
    /// from `char` to `int` so the full FIX 326 vocabulary (including
    /// two-digit values 17/18/20/21/22) round-trips through the plugin.
    ///
    ///   `CLOSED`                    → `2`  (TradingHalt)
    ///   `PRE_OPEN`, `PRE_CLOSE`     → `20` (PreOpen)
    ///   `OPENING_AUCTION`,
    ///   `INTRADAY_AUCTION`          → `21` (PreCross)
    ///   `CONTINUOUS`                → `17` (ReadyToTrade)
    ///   `CLOSING_AUCTION`           → `22` (Cross)
    ///   `POST_CLOSE`                → `18` (NotAvailableForTrading)
    ///   `HALTED`                    → `2`  (TradingHalt)
    ///   `SUSPENDED`                 → `9`  (Halted — reserved for
    ///                                       compliance-driven suspension)
    static int tradingStateTo326(final TradingState state) {
        return switch (state) {
            case CLOSED            -> 2;
            case PRE_OPEN          -> 20;
            case OPENING_AUCTION   -> 21;
            case CONTINUOUS        -> 17;
            case INTRADAY_AUCTION  -> 21;
            case PRE_CLOSE         -> 20;
            case CLOSING_AUCTION   -> 22;
            case POST_CLOSE        -> 18;
            case HALTED            -> 2;
            case SUSPENDED         -> 9;
        };
    }

    @Override
    public void onBookChanged(final int instrumentId, final BookChanged book) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return;
        }
        snapFlyweight.wrap(instrumentId, book, entry);
        dispatcher.dispatchSnapshotFullRefresh(instrumentId, snapFlyweight);
    }

    /// Returns a [SnapshotEventSource] that the dispatcher uses to synthesise
    /// `SnapshotEvent` flyweights for the pre-overflow coalesce path
    /// (`substrate-refactor-design.md §5`). The returned source reads the
    /// bridge's `DepthCacheStore` and is safe to call from the matching
    /// dispatch thread.
    ///
    /// @return the snapshot-event source
    public SnapshotEventSource snapshotEventSource() {
        return instrumentId -> {
            final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
            if (entry == null) {
                return null;
            }
            snapFlyweight.wrap(instrumentId, entry);
            return snapFlyweight;
        };
    }

    /// Drains the synthetic-`InitialSnapshotRequest` queue, dispatching one
    /// initial snapshot per pending subscribe. Called on the
    /// matching-dispatch thread after `BookChanged` / `BookDelta` drains so
    /// the depth cache reflects the latest state.
    ///
    /// @return number of pending snapshots delivered this call
    public int drainPendingInitialSnapshots() {
        int n = 0;
        PendingInitialSnapshot pending;
        while ((pending = pendingInitialSnapshots.poll()) != null) {
            final DepthCacheEntry entry = depthCacheStore.get(pending.instrumentId);
            if (entry == null) {
                log.debug("Initial snapshot skipped: depth cache empty for instrumentId={}",
                        pending.instrumentId);
                continue;
            }
            snapFlyweight.wrap(pending.instrumentId, entry);
            dispatcher.dispatchInitialSnapshotFor(pending.subscription, snapFlyweight);
            n++;
        }
        return n;
    }

    /// Test-only inspection: returns the depth of the synthetic-event queue.
    public int pendingInitialSnapshotCount() {
        return pendingInitialSnapshots.size();
    }

    /// Test-only inspection: returns the currently registered subscription
    /// count tracked by the bridge.
    public int trackedSubscriptionCount() {
        return subscriptions.size();
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    private static Session toF038Session(final SessionID sessionId) {
        // QFJ SessionID is `(beginString, senderCompID, targetCompID)` where
        // `senderCompID` is the acceptor's CompID and `targetCompID` is the
        // client's. The F-038 Session record is `(targetCompId=client,
        // senderCompId=acceptor)` — same fields, swapped naming convention.
        return new Session(
                sessionId.getTargetCompID(),
                sessionId.getSenderCompID(),
                1, SessionType.MARKET_DATA, Set.of(),
                /*restartFlag=*/ false, /*tradingHaltedFlag=*/ false,
                /*lastSeqIn=*/ 0L, /*lastSeqOut=*/ 0L);
    }

    private static String subscriptionKey(final SessionID sessionId, final int instrumentId) {
        return sessionId.toString() + "|" + instrumentId;
    }

    /// T-0121 — F-038 [Session] translation from an Artio session's
    /// composite key. Artio's `localCompId` is the acceptor (sender);
    /// `remoteCompId` is the client (target). The F-038 [Session] record
    /// is `(targetCompId=client, senderCompId=acceptor)` — same fields,
    /// swapped naming convention.
    static Session artioToF038(final uk.co.real_logic.artio.session.Session artioSession) {
        final CompositeKey key = artioSession.compositeKey();
        return new Session(
                key.remoteCompId(),
                key.localCompId(),
                1, SessionType.MARKET_DATA, Set.of(),
                /*restartFlag=*/ false, /*tradingHaltedFlag=*/ false,
                /*lastSeqIn=*/ 0L, /*lastSeqOut=*/ 0L);
    }

    private static String artioSubscriptionKey(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId) {
        return artioSessionKeyPrefix(artioSession) + instrumentId;
    }

    private static String artioSessionKeyPrefix(
            final uk.co.real_logic.artio.session.Session artioSession) {
        return "artio:" + artioSession.id() + "|";
    }

    /// Conversion helper for callers that have an `MDReqID` as a `String`.
    public static byte[] mdReqIdBytes(final String mdReqId) {
        return mdReqId.getBytes(StandardCharsets.US_ASCII);
    }

    // ------------------------------------------------------------------
    // Internal record + flyweights
    // ------------------------------------------------------------------

    private record PendingInitialSnapshot(int instrumentId, SubscriberSnapshot subscription) { }

    private static final class IncrementalRefreshFlyweight implements IncrementalRefreshEvent {
        private int instrumentId;
        private CharSequence symbol = "";
        private @Nullable BookDelta delta;

        void wrap(final int instrumentIdArg, final CharSequence symbolArg, final BookDelta deltaArg) {
            this.instrumentId = instrumentIdArg;
            this.symbol = symbolArg;
            this.delta = deltaArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return symbol; }
        @Override public long rptSeq() { return wrapped().sequenceNumber(); }
        @Override public BookDelta delta() { return wrapped(); }
        @Override public long sendingTimeNanos() { return 0L; }
        @Override public @Nullable Object pluginLocalState() { return null; }

        private BookDelta wrapped() {
            return Objects.requireNonNull(delta, "flyweight accessed before wrap");
        }
    }

    private static final class SnapshotFlyweight implements SnapshotEvent {
        private int instrumentId;
        private @Nullable DepthCacheEntry entry;
        private @Nullable BookChanged externalDepth;
        private long rptSeqOverride;
        private final BookChangedView cachedDepth = new BookChangedView();

        /// Wrap form used on the initial-snapshot synthesis path — no
        /// incoming `BookChanged` event, so the depth view is synthesised
        /// from the cache entry and the rptSeq is the entry's last
        /// sequence number.
        void wrap(final int instrumentIdArg, final DepthCacheEntry entryArg) {
            this.instrumentId = instrumentIdArg;
            this.entry = entryArg;
            this.externalDepth = null;
            this.rptSeqOverride = entryArg.lastSequenceNumber();
            this.cachedDepth.wrap(instrumentIdArg, entryArg);
        }

        /// Wrap form used on the broker-driven `onBookChanged` path —
        /// `book` provides depth + sequence, `entry` provides symbol +
        /// halt status. Both are call-scoped flyweight references.
        void wrap(final int instrumentIdArg, final BookChanged bookArg,
                  final DepthCacheEntry entryArg) {
            this.instrumentId = instrumentIdArg;
            this.entry = entryArg;
            this.externalDepth = bookArg;
            this.rptSeqOverride = bookArg.sequenceNumber();
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return wrapped().symbol(); }
        @Override public long rptSeq() { return rptSeqOverride; }
        @Override public BookChanged depth() {
            return externalDepth != null ? externalDepth : cachedDepth;
        }
        @Override public long sendingTimeNanos() { return 0L; }
        @Override public OptionalInt haltStatus() {
            // tradingStatus 0 = not-halted; any non-zero is a halt code.
            final int s = wrapped().tradingStatus();
            return s == 0 ? OptionalInt.empty() : OptionalInt.of(s);
        }
        @Override public @Nullable Object pluginLocalState() { return null; }

        private DepthCacheEntry wrapped() {
            return Objects.requireNonNull(entry, "flyweight accessed before wrap");
        }
    }

    private static final class BookChangedView implements BookChanged {
        private int instrumentId;
        private @Nullable DepthCacheEntry entry;

        void wrap(final int instrumentIdArg, final DepthCacheEntry entryArg) {
            this.instrumentId = instrumentIdArg;
            this.entry = entryArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public int bidLevelCount() { return wrapped().bidCount(); }
        @Override public int askLevelCount() { return wrapped().askCount(); }
        @Override public long bidPrice(final int level) { return wrapped().bidPrice(level); }
        @Override public long bidQuantity(final int level) { return wrapped().bidQty(level); }
        @Override public long askPrice(final int level) { return wrapped().askPrice(level); }
        @Override public long askQuantity(final int level) { return wrapped().askQty(level); }

        private DepthCacheEntry wrapped() {
            return Objects.requireNonNull(entry, "flyweight accessed before wrap");
        }
    }

    /// T-0116 flyweight backing `TradePrintEvent` reads on the
    /// matching-dispatch thread. Wrapped fresh on each `onTrade`
    /// invocation; reused across calls without allocation. The
    /// `fill()` accessor returns a pre-allocated sentinel
    /// `EMPTY_FILL` record — the plugin SPI's `encodeTradePrintBody`
    /// reads `price()` / `quantity()` directly via T-0116's new
    /// primitive accessors, so `fill()` is never traversed on the
    /// hot path. Tests that legacy-implement `TradePrintEvent` via
    /// the `fill()` accessor still work.
    /// T-0117 flyweight backing `TradingSessionStatusEvent` reads on
    /// the matching-dispatch thread. Wrapped fresh on each `onSystemEvent`
    /// invocation; reused across calls without allocation. The SBE→FIX
    /// 340 mapping is done in `tradSesStatus()` per the T-0117 locked
    /// design.
    private static final class SystemEventFlyweight implements TradingSessionStatusEvent {
        private int eventCode;
        private long sendingTimeNanos;

        void wrap(final int eventCodeArg, final long sendingTimeNanosArg) {
            this.eventCode = eventCodeArg;
            this.sendingTimeNanos = sendingTimeNanosArg;
        }

        @Override public long sendingTimeNanos() { return sendingTimeNanos; }

        /// SBE SystemEventCode → FIX `TradSesStatus (340)` mapping per T-0117 §locked-design.
        /// Returns a digit char so the plugin's `writeCharField` produces a single-byte
        /// FIX 340 value (the standard vocabulary is 1-6 — all single-digit).
        @Override
        public char tradSesStatus() {
            return switch (eventCode) {
                case 1 -> '4'; // SESSION_START      → PreOpen
                case 2 -> '3'; // SESSION_END        → Closed
                case 3 -> '2'; // MARKET_OPEN        → Open
                case 4 -> '3'; // MARKET_CLOSE       → Closed
                case 5 -> '6'; // MARKET_STATE_CHANGE → RequestRejected (placeholder; no clean 4.4 equivalent)
                default -> '0'; // unknown → Unknown
            };
        }

        @Override public long pluginLocalState() { return 0L; }
    }

    private static final class TradeFlyweight implements TradePrintEvent {
        private static final FillEvent EMPTY_FILL =
                new FillEvent(0L, 0L, 0, 0, 0, 0L, 0L, 0L);

        private int instrumentId;
        private CharSequence symbol = "";
        private long tradeId;
        private long price;
        private long quantity;
        private long sendingTimeNanos;

        void wrap(final int instrumentIdArg, final CharSequence symbolArg,
                  final long tradeIdArg, final long priceArg, final long quantityArg,
                  final long sendingTimeNanosArg) {
            this.instrumentId = instrumentIdArg;
            this.symbol = symbolArg;
            this.tradeId = tradeIdArg;
            this.price = priceArg;
            this.quantity = quantityArg;
            this.sendingTimeNanos = sendingTimeNanosArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return symbol; }
        @Override public long rptSeq() { return tradeId; }
        @Override public FillEvent fill() { return EMPTY_FILL; }
        @Override public long price() { return price; }
        @Override public long quantity() { return quantity; }
        @Override public long sendingTimeNanos() { return sendingTimeNanos; }
        @Override public @Nullable Object pluginLocalState() { return null; }
    }

    /// T-0035 flyweight backing `SecurityStatusEvent` reads on the
    /// matching-dispatch thread. Wrapped fresh on each `onSecurityState`
    /// invocation; reused across calls without allocation. T-0035 widens
    /// `tradingStatus` from `char` to `int` to carry the full FIX 326
    /// vocabulary and exposes `reasonCode` via `haltReason()` for emit of
    /// FIX `327` when non-zero.
    private static final class SecurityStatusFlyweight implements SecurityStatusEvent {
        private int instrumentId;
        private CharSequence symbol = "";
        private long rptSeq;
        private int tradingStatus;
        private long sendingTimeNanos;
        private int reasonCode;

        void wrap(final int instrumentIdArg, final CharSequence symbolArg,
                  final long rptSeqArg, final TradingState state,
                  final int reasonCodeArg, final long sendingTimeNanosArg) {
            this.instrumentId = instrumentIdArg;
            this.symbol = symbolArg;
            this.rptSeq = rptSeqArg;
            this.tradingStatus = tradingStateTo326(state);
            this.reasonCode = reasonCodeArg;
            this.sendingTimeNanos = sendingTimeNanosArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return symbol; }
        @Override public long rptSeq() { return rptSeq; }
        @Override public int tradingStatus() { return tradingStatus; }
        @Override public int haltReason() { return reasonCode; }
        @Override public @Nullable HaltContext halt() { return null; }
        @Override public long sendingTimeNanos() { return sendingTimeNanos; }
        @Override public @Nullable Object pluginLocalState() { return null; }
    }
}
