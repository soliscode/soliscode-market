/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.FillEvent;
import com.soliscode.market.api.InstrumentReference;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueIds;
import com.soliscode.market.api.fixmd.spi.events.HaltContext;
import com.soliscode.market.api.fixmd.spi.events.IncrementalRefreshEvent;
import com.soliscode.market.api.fixmd.spi.events.SecurityStatusEvent;
import com.soliscode.market.api.fixmd.spi.events.SnapshotEvent;
import com.soliscode.market.api.fixmd.spi.events.TradePrintEvent;
import com.soliscode.market.api.fixmd.spi.events.TradingSessionStatusEvent;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheSnapshotProvider;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.plugins.fix50sp2standard.Fix50Sp2StandardPlugin;

import uk.co.real_logic.artio.session.CompositeKey;

/// Wraps the F-038 acceptor-side concerns behind a focused API so
/// `MarketDataArtioAcceptor` can delegate without spreading F-038 details
/// through its main code. Owns:
///
///   - the Artio `Session` → F-038 [Session] translation (allocated
///     once at subscribe time from `Session.compositeKey()`);
///   - the per-instrument [SubscriberSnapshot] map (the `(artio session
///     key, instrumentId) → SubscriberSnapshot` lookup needed for unsubscribe);
///   - the synthetic-`InitialSnapshotRequest` queue (per design.md §4.4.2)
///     consumed by the snapshot-delivery thread;
///   - flyweight [IncrementalRefreshEvent] / [SnapshotEvent] views over
///     matching-layer events (broker-driver thread only).
///
/// **Threading model (T-0143 / ADR-033).**
///   - `onSubscribeArtio` / `onUnsubscribeArtio` / `onSessionDisconnectArtio`
///     run on the FixLibrary poll thread; they may allocate.
///   - The `onBook*` / `onTrade` / `onSecurityState` fan-out callbacks AND
///     `drainPendingInitialSnapshots` run on the broker's driver thread —
///     the MD event pump in primaries (one thread for both, restoring the
///     `MdFixEventDispatcher` single-driver invariant) or the relay-drain /
///     `md-snapshot-delivery` pair on relay shapes — and reuse
///     pre-allocated flyweights.
public final class MdFixAcceptorBridge implements MatchingEventListener {

    /// Generous default book-depth used to size the initial-snapshot reader's
    /// flyweight when constructed without an explicit `maxDepth` (test and
    /// non-config wiring). Comfortably exceeds any test book depth; production
    /// passes the configured `market.market-data.depth` via the four-arg form.
    public static final int DEFAULT_INITIAL_SNAPSHOT_MAX_DEPTH = 256;

    /// T-0307 (ADR 049 §8): the RFQ trade mark's field MDMkt (275), the default.
    public static final int RFQ_MARK_MD_MKT = 275;
    /// T-0307: the RFQ trade mark's field TradingSessionSubID (625).
    public static final int RFQ_MARK_TRADING_SESSION_SUB_ID = 625;
    /// T-0307: the RFQ trade mark's field TradeCondition (277).
    public static final int RFQ_MARK_TRADE_CONDITION = 277;
    /// T-0307: no RFQ trade mark (`NONE`).
    public static final int RFQ_MARK_NONE = 0;
    /// T-0307: the RFQ trade mark's default value.
    public static final String DEFAULT_RFQ_MARK_VALUE = "RFQ";

    /// T-0140: default convergence-refresh cadence (500 ms) when the configured
    /// interval is unset / non-positive.
    private static final long DEFAULT_CONVERGENCE_INTERVAL_NANOS = 500L * 1_000_000L;
    /// T-0216: how often subscribers with a dropped frame are looked for outside event fan-out.
    private static final long DROP_SERVICE_INTERVAL_NANOS = 20L * 1_000_000L;

    private final Logger log = LoggerFactory.getLogger(MdFixAcceptorBridge.class);

    private final MdFixEventDispatcher dispatcher;
    private final MdFixSubscriber subscriber;
    private final DepthCacheStore depthCacheStore;

    /// T-0139 — dedicated seq-lock-consistent reader for the initial-snapshot
    /// drain. The drain runs on the `md-snapshot-delivery` thread, which is not
    /// the writer thread, so reading [DepthCacheEntry] fields directly has no
    /// happens-before with the matching thread's writes and can observe a torn
    /// or stale (empty) book — the initial snapshot then misses an order that
    /// already rested before the subscribe, and nothing re-snapshots it. Reading
    /// through [DepthCacheSnapshotProvider#bookChangedFor] brackets the read with
    /// the entry's volatile `generation`, giving both a consistent (non-torn) and
    /// visible view. Owned per-bridge (single-threaded use on the drain thread),
    /// satisfying the provider's not-thread-safe flyweight contract.
    private final DepthCacheSnapshotProvider initialSnapshotProvider;

    /// Synthetic `InitialSnapshotRequest` queue. The QFJ session thread enqueues
    /// after a successful subscribe; the matching-dispatch thread drains in the
    /// snapshot-delivery loop (after `BookChanged` / `BookDelta` drains).
    private final ConcurrentLinkedQueue<PendingInitialSnapshot> pendingInitialSnapshots =
            new ConcurrentLinkedQueue<>();

    /// T-0169 — synthetic REPLAY-request queue. The FixLibrary poll thread
    /// enqueues a `[fromSeq,toSeq]` range request after decoding a client
    /// gap-recovery request (35=V carrying `ApplBegSeqNo`/`ApplEndSeqNo`); the MD
    /// dispatch thread drains it in [#drainPendingReplayRequests], where the
    /// replay ring lives. Mirrors the [#pendingInitialSnapshots] hand-off so the
    /// single-dispatch-thread invariant holds.
    private final ConcurrentLinkedQueue<PendingReplayRequest> pendingReplayRequests =
            new ConcurrentLinkedQueue<>();

    /// T-0177 — monotonic `ApplReportID (1356)` counter for `35=BY` reports
    /// (MD dispatch thread only).
    private long applReportSeq;
    /// T-0177 — reusable buffer for encoding a `35=BY` body (MD dispatch thread).
    private final byte[] applReportBuffer = new byte[256];
    /// T-0511: each matching shard's log incarnation, as last told ([#onLogIncarnation]); 0 for none.
    private final long[] logIncarnations = new long[VenueIds.TRADE_SHARDS];

    /// `(artio-session-key, instrumentId)` → registered subscription. Needed
    /// for the unsubscribe path: the Artio handler receives a `35=V` with
    /// `SubscriptionRequestType=2` carrying just the symbol, but the F-038
    /// subscription registry's `unsubscribe(instrumentId, Session)` requires
    /// the F-038 [Session]. We cache the Session on the snapshot we own.
    private final ConcurrentHashMap<String, SubscriberSnapshot> subscriptions = new ConcurrentHashMap<>();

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
    private final SecurityStatusFlyweight secStatusFlyweight = new SecurityStatusFlyweight();
    /// T-0215: a second flyweight for the status sent after an initial snapshot, so it never
    /// aliases the one a concurrent-in-the-loop fan-out is encoding from.
    private final SecurityStatusFlyweight initialStatusFlyweight = new SecurityStatusFlyweight();
    /// T-0215: each instrument's latest trading state, as last seen by `onSecurityState`.
    /// MD dispatch thread only.
    private final Int2ObjectHashMap<LastState> lastStateByInstrument = new Int2ObjectHashMap<>();
    private final SnapshotFlyweight snapFlyweight = new SnapshotFlyweight(lastStateByInstrument);
    /// T-0216: a third flyweight, for the current status re-sent to a subscriber that lost a
    /// status message.
    private final SecurityStatusFlyweight resyncStatusFlyweight = new SecurityStatusFlyweight();
    /// T-0216: sessions to disconnect as slow consumers. Filled on the MD dispatch thread,
    /// drained by [#drainSlowConsumerDisconnects] on the thread that owns the sessions.
    private final ConcurrentLinkedQueue<Session> slowConsumerDisconnects = new ConcurrentLinkedQueue<>();
    /// `System.nanoTime()` of the last dropped-frame service pass; MD dispatch thread only.
    private long lastDropServiceNanos;
    private final TradeFlyweight tradeFlyweight = new TradeFlyweight();
    /// T-0307: the mark RFQ trade prints carry. Volatile: set at wiring time, read on the MD
    /// dispatch thread; one immutable holder so tag and value are read together.
    private volatile RfqMark rfqMark = new RfqMark(RFQ_MARK_MD_MKT, DEFAULT_RFQ_MARK_VALUE);
    private final SystemEventFlyweight systemEventFlyweight = new SystemEventFlyweight();

    // T-0140 / T-0167 — per-venue delivery profile + periodic refresh.
    /// Seq-lock-consistent current-book source the convergence pass hands to the
    /// dispatcher. Reuses `snapFlyweight` — thread-confined to the single MD
    /// dispatch thread (convergence runs there, sequentially with fan-out/drain).
    private final SnapshotEventSource convergenceSource;
    /// The active venue profile (T-0167). Volatile: set from the config thread,
    /// read on the MD dispatch thread. Defaults to the pre-T-0167 behaviour.
    private volatile MarketDataProfile profile = MarketDataProfile.defaults();
    /// T-0259: each session's own conflation interval (nanos), negative for the venue's.
    private volatile ToLongFunction<String> sessionConflation = compId -> -1L;
    /// `System.nanoTime()` of the last periodic (convergence / periodic-full)
    /// pass; MD-dispatch-thread only.
    private long lastConvergeNanos;

    /// Backward-compatible constructor (tests / non-config wiring): sizes the
    /// initial-snapshot reader to [#DEFAULT_INITIAL_SNAPSHOT_MAX_DEPTH].
    ///
    /// @param dispatcherArg      the FIX event dispatcher
    /// @param subscriberArg      the FIX subscriber registry
    /// @param depthCacheStoreArg the depth-cache store backing initial snapshots
    public MdFixAcceptorBridge(
            final MdFixEventDispatcher dispatcherArg,
            final MdFixSubscriber subscriberArg,
            final DepthCacheStore depthCacheStoreArg) {
        this(dispatcherArg, subscriberArg, depthCacheStoreArg,
                DEFAULT_INITIAL_SNAPSHOT_MAX_DEPTH);
    }

    /// Creates a bridge sizing the initial-snapshot reader to `maxDepth`.
    ///
    /// @param dispatcherArg      the FIX event dispatcher
    /// @param subscriberArg      the FIX subscriber registry
    /// @param depthCacheStoreArg the depth-cache store backing initial snapshots
    /// @param maxDepth           the maximum per-side depth read for initial snapshots
    public MdFixAcceptorBridge(
            final MdFixEventDispatcher dispatcherArg,
            final MdFixSubscriber subscriberArg,
            final DepthCacheStore depthCacheStoreArg,
            final int maxDepth) {
        this.dispatcher = Objects.requireNonNull(dispatcherArg, "dispatcher");
        this.subscriber = Objects.requireNonNull(subscriberArg, "subscriber");
        this.depthCacheStore = Objects.requireNonNull(depthCacheStoreArg, "depthCacheStore");
        this.initialSnapshotProvider = new DepthCacheSnapshotProvider(depthCacheStoreArg, maxDepth);
        // Self-wire the snapshot-event source: the bridge owns the depth-cache
        // view; the dispatcher consumes it on the pre-overflow coalesce path.
        // Done in ctor to avoid a circular bean dependency at the Spring layer
        // (substrate-refactor-design §5).
        dispatcherArg.setSnapshotEventSource(this.snapshotEventSource());
        // T-0215: a new subscriber is told an instrument's trading status after its first
        // snapshot when the instrument is not in normal continuous trading.
        dispatcherArg.setInitialStatusSource(new MdFixEventDispatcher.InitialStatusSource() {
            @Override
            public @Nullable SecurityStatusEvent statusAfterInitialSnapshot(final int instrumentId) {
                return MdFixAcceptorBridge.this.statusAfterInitialSnapshot(instrumentId);
            }

            @Override
            public @Nullable SecurityStatusEvent currentStatus(final int instrumentId) {
                return MdFixAcceptorBridge.this.currentStatus(instrumentId);
            }
        });
        // T-0216: under the DISCONNECT slow-consumer policy the dispatcher names the session;
        // the disconnect itself happens on the thread that owns it.
        dispatcherArg.setSlowConsumerDisconnector(sub -> slowConsumerDisconnects.offer(sub.session()));
        // T-0140: seq-lock-consistent source for the convergence pass — reads the
        // committed (non-torn) book via the same provider the initial-snapshot
        // drain uses, falling back to the direct entry on seq-lock cap-exhaustion.
        this.convergenceSource = instrumentId -> {
            final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
            if (entry == null) {
                return null;
            }
            final BookChanged consistent = initialSnapshotProvider.bookChangedFor(instrumentId);
            if (consistent != null) {
                snapFlyweight.wrap(instrumentId, consistent, entry);
            } else {
                snapFlyweight.wrap(instrumentId, entry);
            }
            return snapFlyweight;
        };
    }

    /// T-0167: installs the active venue [MarketDataProfile]. All delivery
    /// behaviour (model, periodic cadence, conflation, latency, recovery,
    /// subscribe-consistency) derives from it. Also propagates the per-subscriber
    /// dispatch gating to the dispatcher.
    ///
    /// @param newProfile the venue profile (non-null)
    public void configureProfile(final MarketDataProfile newProfile) {
        this.profile = Objects.requireNonNull(newProfile, "profile");
        dispatcher.setDeliveryModel(newProfile.deliveryModel());
        dispatcher.setSlowConsumerPolicy(newProfile.slowConsumerPolicy());
        // T-0168: latency injection is live — the dispatcher stamps each offered
        // frame's not-before deadline and the writer holds the SPSC head until
        // it is due. 0 (the default) means no added latency.
        dispatcher.setLatencyNanos(newProfile.latencyNanos());
        // T-0169: REPLAY recovery is live — when configured, the dispatcher
        // retains recent 35=X bodies per instrument so a client gap-recovery
        // request can re-stream a missed [fromSeq,toSeq] range (aged-out ranges
        // fall back to a fresh 35=W). Capture is off for the other recovery
        // modes, so non-REPLAY venues pay nothing.
        final boolean replay = newProfile.recoveryMode() == MarketDataProfile.RecoveryMode.REPLAY;
        dispatcher.setReplayRecovery(replay, newProfile.effectiveReplayRingSlots());
        if (replay) {
            // The request carrier is resolved per-session from the bound dialect's
            // FIX version (AUTO → 35=V for FIX 4.x, 35=BW for FIXT.1.1/5.0). Both
            // carriers are wired end-to-end: the 35=V range (T-0169) and the FIX
            // 5.0 35=BW ApplicationMessageRequest (T-0175), routed through the same
            // carrier-agnostic replay engine.
            log.info("MarketDataProfile recovery=REPLAY active: ringSlots={} requestCarrier={}",
                    newProfile.effectiveReplayRingSlots(), newProfile.replayRequestCarrier());
        }
    }

    /// T-0140 back-compatible convergence setter (retained for tests): maps the
    /// boolean+interval onto a [MarketDataProfile] — `enabled` →
    /// EVENTUALLY_CONSISTENT, else AUTHORITATIVE_ON_SUBSCRIBE.
    ///
    /// @param enabled        whether the periodic convergence pass runs
    /// @param intervalNanos  refresh cadence; values &lt;= 0 fall back to 500 ms
    public void configureConvergence(final boolean enabled, final long intervalNanos) {
        final long cadence = intervalNanos > 0 ? intervalNanos : DEFAULT_CONVERGENCE_INTERVAL_NANOS;
        configureProfile(new MarketDataProfile(
                enabled ? MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT
                        : MarketDataProfile.DeliveryModel.AUTHORITATIVE_ON_SUBSCRIBE,
                cadence, /*conflationIntervalNanosArg=*/ 0L, /*latencyNanosArg=*/ 0L, /*bookDepthArg=*/ 0,
                MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE,
                MarketDataProfile.RecoveryMode.RESUBSCRIBE,
                /*replayRingSlotsArg=*/ 0,
                MarketDataProfile.ReplayRequestCarrier.AUTO));
    }

    /// Returns the active venue profile.
    ///
    /// @return the current [MarketDataProfile]
    public MarketDataProfile profile() {
        return profile;
    }

    /// T-0140/T-0167: runs one periodic pass (convergence re-snapshot, or a
    /// PERIODIC_FULL / conflation full broadcast) when the active profile uses a
    /// periodic mechanism and the cadence has elapsed. Invoked on the single MD
    /// dispatch thread from the driver's post-drain hook. Cheap no-op otherwise.
    ///
    /// @return the number of snapshots offered this pass
    public int convergeSnapshots() {
        final MarketDataProfile p = profile;
        // T-0216: act on subscribers with a dropped frame whatever the delivery model, so one
        // whose instrument has gone quiet is still resynchronised (or disconnected).
        final long dropNow = System.nanoTime();
        if (dropNow - lastDropServiceNanos >= DROP_SERVICE_INTERVAL_NANOS) {
            lastDropServiceNanos = dropNow;
            dispatcher.serviceDroppedFrames();
        }
        // T-0259: conflation is per subscriber; each conflated one is sent the latest book at
        // its own interval.
        int offered = dispatcher.flushConflated(convergenceSource, dropNow);
        if (!usesPeriodicRefresh(p)) {
            return offered;
        }
        final long interval = p.refreshIntervalNanos() > 0 ? p.refreshIntervalNanos()
                : DEFAULT_CONVERGENCE_INTERVAL_NANOS;
        final long now = System.nanoTime();
        if (now - lastConvergeNanos < interval) {
            return offered;
        }
        lastConvergeNanos = now;
        // PERIODIC_FULL and PERIODIC_SNAPSHOT-recovery broadcast a full 35=W to
        // every full-refresh subscriber each tick (the snapshot's RptSeq is the
        // rejoin point); the other periodic modes re-snapshot only laggards.
        if (p.deliveryModel() == MarketDataProfile.DeliveryModel.PERIODIC_FULL
                || p.recoveryMode() == MarketDataProfile.RecoveryMode.PERIODIC_SNAPSHOT) {
            return offered + dispatcher.broadcastFullSnapshots(convergenceSource);
        }
        return offered + dispatcher.convergeStaleSnapshots(convergenceSource);
    }

    /// True when the profile uses a venue-wide periodic snapshot mechanism: the
    /// convergence-bearing delivery models or PERIODIC_SNAPSHOT recovery. (Conflation is per
    /// subscriber, T-0259: [MdFixEventDispatcher#flushConflated].)
    private static boolean usesPeriodicRefresh(final MarketDataProfile p) {
        final MarketDataProfile.DeliveryModel m = p.deliveryModel();
        return m == MarketDataProfile.DeliveryModel.EVENTUALLY_CONSISTENT
                || m == MarketDataProfile.DeliveryModel.SNAPSHOT_ONLY
                || m == MarketDataProfile.DeliveryModel.PERIODIC_FULL
                || p.recoveryMode() == MarketDataProfile.RecoveryMode.PERIODIC_SNAPSHOT;
    }

    /// T-0307 (ADR 049 §8): sets the mark RFQ trade prints carry, in their incremental-refresh
    /// entry and in a snapshot's last-trade entry: `<tag>=<value>` after MDEntrySize (271).
    /// `market-app` calls it from `market.market-data.rfq-trade-mark.field` and `.value`. The
    /// default is MDMkt (275) `RFQ`. Order-book prints never carry a mark.
    ///
    /// @param tag   [#RFQ_MARK_MD_MKT], [#RFQ_MARK_TRADING_SESSION_SUB_ID],
    ///              [#RFQ_MARK_TRADE_CONDITION], or [#RFQ_MARK_NONE] for no mark
    /// @param value the mark's value: printable ASCII without spaces, non-empty unless `tag` is
    ///              [#RFQ_MARK_NONE] (then ignored)
    /// @throws IllegalArgumentException for another tag, or a value that is empty or holds a
    ///         character outside printable ASCII
    public void setRfqTradeMark(final int tag, final String value) {
        Objects.requireNonNull(value, "value");
        if (tag == RFQ_MARK_NONE) {
            this.rfqMark = new RfqMark(RFQ_MARK_NONE, "");
            return;
        }
        if (tag != RFQ_MARK_MD_MKT && tag != RFQ_MARK_TRADING_SESSION_SUB_ID && tag != RFQ_MARK_TRADE_CONDITION) {
            throw new IllegalArgumentException("RFQ trade mark field must be 275, 625, 277 or 0: " + tag);
        }
        if (value.isEmpty()) {
            throw new IllegalArgumentException("RFQ trade mark value must not be empty");
        }
        for (int i = 0; i < value.length(); i++) {
            final char c = value.charAt(i);
            if (c <= ' ' || c > '~') {
                throw new IllegalArgumentException("RFQ trade mark value must be printable ASCII: " + value);
            }
        }
        this.rfqMark = new RfqMark(tag, value);
    }

    /// T-0307: the mark's field.
    ///
    /// @return the tag RFQ prints are marked with, `0` for none
    public int rfqTradeMarkTag() {
        return rfqMark.tag;
    }

    /// T-0307: the mark's value.
    ///
    /// @return the value RFQ prints are marked with, empty for none
    public String rfqTradeMarkValue() {
        return rfqMark.value;
    }

    /// T-0259 — sets each market-data session's own conflation interval, by the session's
    /// `SenderCompID` as the venue sees it (the client's CompID).
    ///
    /// @param byCompId the session's interval in nanoseconds (0 = every update), or a negative
    ///                 value when the session has none of its own and the venue's applies
    public void setSessionConflation(final ToLongFunction<String> byCompId) {
        this.sessionConflation = Objects.requireNonNull(byCompId, "byCompId");
    }

    /// T-0259 — the conflation interval that applies to a session: its own, or the venue's.
    ///
    /// @param artioSession the session
    /// @return the interval in nanoseconds; 0 when every update is sent
    public long conflationNanosFor(final uk.co.real_logic.artio.session.Session artioSession) {
        final long own = sessionConflation.applyAsLong(artioSession.compositeKey().remoteCompId());
        return own >= 0L ? own : Math.max(0L, profile.conflationIntervalNanos());
    }

    /// T-0259 — whether a request for the given update type can be served as asked on this
    /// session: incrementals are not offered to a conflated session.
    ///
    /// @param artioSession the session
    /// @param incremental `true` for `MDUpdateType=1`
    /// @return `true` if the session can be served that mode
    public boolean offers(final uk.co.real_logic.artio.session.Session artioSession, final boolean incremental) {
        return profile.offers(incremental, conflationNanosFor(artioSession) > 0L);
    }

    /// T-0113: wires the snapshot-delivery thread's wake callback. The
    /// acceptor sets this once at start-up to `LockSupport.unpark(thread)`
    /// so that `onSubscribeArtio`-driven enqueues no longer wait for the
    /// loop's `parkNanos` to elapse before drain. Safe to call at most once
    /// at boot (volatile write); no-op fallback prior to that.
    ///
    /// @param wakeup callback invoked synchronously on the FixLibrary poll
    ///               thread immediately after `pendingInitialSnapshots.offer`
    public void setPendingSnapshotWakeup(final Runnable wakeup) {
        this.pendingSnapshotWakeup = Objects.requireNonNull(wakeup, "wakeup");
    }

    // ------------------------------------------------------------------
    // T-0121 — Artio subscribe / unsubscribe / disconnect
    // ------------------------------------------------------------------

    /// Artio-side subscribe. Takes the Artio
    /// [uk.co.real_logic.artio.session.Session] directly so the outbound
    /// writer can call `Session.trySend` without a reverse lookup.
    ///
    /// @param artioSession  the Artio session that issued the `35=V`
    /// @param instrumentId  the instrument being subscribed
    /// @param mdReqIdAscii  the `MDReqID (262)` value (ASCII bytes)
    /// @param incremental   true for an incremental (`MDUpdateType=1`) subscriber;
    ///                      false for full-refresh. Recorded on the subscription
    ///                      so the convergence refresher (T-0140) re-snapshots
    ///                      full-refresh subscribers only.
    /// @return `true` on success, `false` when no `formatId` is bound to
    ///         the session (caller falls back to `MarketDataRequestReject`)
    public boolean onSubscribeArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId,
            final byte[] mdReqIdAscii,
            final boolean incremental) {
        // No entry-type list: the book and every trade print, in the mode asked for when the
        // delivery model offers it, otherwise in the venue's own mode.
        final long conflation = conflationNanosFor(artioSession);
        return subscribeArtio(artioSession, instrumentId, mdReqIdAscii,
                profile.effectiveIncremental(incremental, conflation > 0L), SubscriberSnapshot.CONTENT_LEGACY,
                conflation);
    }

    /// Artio-side subscribe for a request with an `MDEntryType (269)` list (T-0216). The caller
    /// has already checked the request against the profile ([MarketDataProfile#offers],
    /// [MdRequestedEntryTypes#acceptable]) and rejected what the venue's policies refuse. What
    /// arrives here is served: in the requested mode when the delivery model offers it,
    /// otherwise in the venue's own mode, and with the content the entry types select.
    ///
    /// @param artioSession the Artio session that issued the `35=V`
    /// @param instrumentId the instrument being subscribed
    /// @param mdReqIdAscii the `MDReqID (262)` value (ASCII bytes)
    /// @param incremental  the requested `MDUpdateType`: true for `1`
    /// @param entryTypes   the requested entry types, a [MdRequestedEntryTypes] bit set
    /// @return `true` on success, `false` when no `formatId` is bound to the session
    public boolean onSubscribeArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId,
            final byte[] mdReqIdAscii,
            final boolean incremental,
            final int entryTypes) {
        final MarketDataProfile p = profile;
        final long conflation = conflationNanosFor(artioSession);
        final boolean served = p.effectiveIncremental(incremental, conflation > 0L);
        return subscribeArtio(artioSession, instrumentId, mdReqIdAscii, served,
                MdRequestedEntryTypes.contentFor(p.entryTypePolicy(), served, entryTypes), conflation);
    }

    private boolean subscribeArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId,
            final byte[] mdReqIdAscii,
            final boolean incremental,
            final int content,
            final long conflationNanos) {
        Objects.requireNonNull(artioSession, "artioSession");
        Objects.requireNonNull(mdReqIdAscii, "mdReqIdAscii");
        final Session session = artioToF038(artioSession);
        artioByF038.put(session, artioSession);
        final Optional<SubscriberSnapshot> snapOpt = subscriber.subscribe(
                session, instrumentId, mdReqIdAscii, /*pluginLocalState=*/ null, incremental, content);
        if (snapOpt.isEmpty()) {
            return false;
        }
        final SubscriberSnapshot snap = snapOpt.get();
        // T-0259: before the dispatch thread sees the subscription (the queue below publishes it).
        snap.conflationIntervalNanos(conflationNanos);
        subscriptions.put(artioSubscriptionKey(artioSession, instrumentId), snap);
        pendingInitialSnapshots.offer(new PendingInitialSnapshot(instrumentId, snap));
        pendingSnapshotWakeup.run();
        return true;
    }

    /// Back-compatible overload defaulting to a full-refresh subscriber
    /// (`incremental=false`). Retained for callers (mostly tests) that pre-date
    /// the T-0140 update-type parameter.
    ///
    /// @param artioSession the Artio session that issued the `35=V`
    /// @param instrumentId the instrument being subscribed
    /// @param mdReqIdAscii the `MDReqID (262)` value (ASCII bytes)
    /// @return `true` on success, `false` when no `formatId` is bound
    public boolean onSubscribeArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId,
            final byte[] mdReqIdAscii) {
        return onSubscribeArtio(artioSession, instrumentId, mdReqIdAscii, /*incremental=*/ false);
    }

    /// T-0169 — Artio-side REPLAY recovery request. The carrier-agnostic entry
    /// point: the inbound layer (or, in future, an out-of-band TCP replay service)
    /// decodes the `[fromSeq,toSeq]` range and calls this. Looks up the session's
    /// existing subscription for the instrument and enqueues a synthetic replay
    /// request drained on the MD dispatch thread (where the replay ring lives);
    /// the wake callback unparks the drain.
    ///
    /// No-op (returns `false`) if the session has no active subscription for the
    /// instrument, or the range is malformed (`fromSeq < 1` or `toSeq < fromSeq`).
    ///
    /// @param artioSession the Artio session that issued the request
    /// @param instrumentId the instrument to recover
    /// @param fromSeq      first `RptSeq` of the requested range (inclusive)
    /// @param toSeq        last `RptSeq` of the requested range (inclusive)
    /// @return `true` if a replay was queued; `false` if there was no matching
    ///         subscription or the range was malformed
    public boolean onReplayRequestArtio(
            final uk.co.real_logic.artio.session.Session artioSession,
            final int instrumentId,
            final long fromSeq,
            final long toSeq) {
        Objects.requireNonNull(artioSession, "artioSession");
        if (fromSeq < 1L || toSeq < fromSeq) {
            log.debug("Discarding REPLAY request with bad range: session={} instrument={} [{}, {}]",
                    artioSession.id(), instrumentId, fromSeq, toSeq);
            return false;
        }
        final SubscriberSnapshot snap =
                subscriptions.get(artioSubscriptionKey(artioSession, instrumentId));
        if (snap == null) {
            log.debug("Discarding REPLAY request with no active subscription: session={} instrument={}",
                    artioSession.id(), instrumentId);
            return false;
        }
        pendingReplayRequests.offer(new PendingReplayRequest(instrumentId, snap, fromSeq, toSeq));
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
        incFlyweight.wrap(instrumentId, symbol, entry != null ? entry.reference() : InstrumentReference.NONE, delta);
        dispatcher.dispatchIncrementalRefresh(instrumentId, incFlyweight);
    }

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
    /// they are sent the latest state remembered here, as a `35=f` straight
    /// after their initial snapshot (T-0215).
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
        rememberState(instrumentId, state, reasonCode);
        secStatusFlyweight.wrap(instrumentId, entry.symbol(), entry.reference(),
                entry.lastSequenceNumber(), state, reasonCode, eventTimeNanos);
        dispatcher.dispatchSecurityStatus(instrumentId, secStatusFlyweight);
    }

    /// T-0215 — keeps the instrument's latest trading state for subscribers that join later.
    private void rememberState(final int instrumentId, final TradingState state, final int reasonCode) {
        final LastState last = stateOf(instrumentId);
        last.state = state;
        last.reasonCode = reasonCode;
    }

    private LastState stateOf(final int instrumentId) {
        LastState last = lastStateByInstrument.get(instrumentId);
        if (last == null) {
            last = new LastState();
            lastStateByInstrument.put(instrumentId, last);
        }
        return last;
    }

    /// T-0216 — the instrument's status whatever it is (an instrument with no recorded state
    /// change is in continuous trading), for a subscriber that lost a status message. MD
    /// dispatch thread only; the returned event is a reused flyweight.
    private @Nullable SecurityStatusEvent currentStatus(final int instrumentId) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return null;
        }
        final LastState last = lastStateByInstrument.get(instrumentId);
        resyncStatusFlyweight.wrap(instrumentId, entry.symbol(), entry.reference(), entry.lastSequenceNumber(),
                last != null ? last.state : TradingState.CONTINUOUS, last != null ? last.reasonCode : 0, 0L);
        return resyncStatusFlyweight;
    }

    /// T-0255 — whether [#drainSlowConsumerDisconnects] has anything to do. The drain writes to
    /// the sessions' library, so its caller takes the library's send lock for it, and only then.
    ///
    /// @return `true` if a slow consumer is waiting to be disconnected
    public boolean slowConsumerDisconnectsPending() {
        return !slowConsumerDisconnects.isEmpty();
    }

    /// T-0216 — disconnects the sessions the dispatcher named as slow consumers
    /// ([MarketDataProfile.SlowConsumerPolicy#DISCONNECT]). Call on the thread that owns the
    /// Artio sessions (the market-data library's poll thread), holding the library's send lock
    /// (T-0255): other threads send to the same library.
    ///
    /// @param disconnect disconnects one session; the venue passes
    ///        `SessionOutboundWriter.requestDisconnect` (T-0259: this module does not touch a
    ///        session's publication itself)
    /// @return the number of sessions disconnected
    public int drainSlowConsumerDisconnects(final Consumer<uk.co.real_logic.artio.session.Session> disconnect) {
        int n = 0;
        Session session;
        while ((session = slowConsumerDisconnects.poll()) != null) {
            final uk.co.real_logic.artio.session.Session artio = artioByF038.get(session);
            if (artio != null && artio.isConnected()) {
                log.warn("Disconnecting slow market-data consumer: session={}", artio.id());
                disconnect.accept(artio);
                n++;
            }
        }
        return n;
    }

    /// T-0215 — the status a new subscriber is sent after its first snapshot: the instrument's
    /// latest trading state, unless that is normal continuous trading or no state change has
    /// been seen for it (an instrument starts in continuous trading). MD dispatch thread only;
    /// the returned event is a reused flyweight.
    private @Nullable SecurityStatusEvent statusAfterInitialSnapshot(final int instrumentId) {
        final LastState last = lastStateByInstrument.get(instrumentId);
        if (last == null || last.state == TradingState.CONTINUOUS) {
            return null;
        }
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return null;
        }
        initialStatusFlyweight.wrap(instrumentId, entry.symbol(), entry.reference(), entry.lastSequenceNumber(),
                last.state, last.reasonCode, 0L);
        return initialStatusFlyweight;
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
    /// @param tradeId            venue-unique trade identifier (emitted as `MDEntryID`)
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
        // T-0216: kept for the trade entry of later snapshots.
        final LastState last = stateOf(instrumentId);
        last.tradeId = tradeId;
        last.tradePrice = price;
        last.tradeQuantity = quantity;
        last.tradeMarkTag = 0;
        last.tradeMarkValue = "";
        // T-0511: the trade's id is its shard's log incarnation and its number.
        tradeFlyweight.wrap(instrumentId, entry.symbol(), entry.reference(), tradeId,
                logIncarnations[VenueIds.shardOfTrade(tradeId)], price, quantity, executionTimeNanos, 0, "");
        dispatcher.dispatchTradePrint(instrumentId, tradeFlyweight);
    }

    /// T-0511: a matching shard's log incarnation, kept for the ids of its later trade prints.
    @Override
    public void onLogIncarnation(final int shard, final long logIncarnation) {
        if (shard >= 0 && shard < logIncarnations.length) {
            logIncarnations[shard] = logIncarnation;
        }
    }

    /// T-0307 (Feature 011 Rule MD-1, ADR 049 §5): an RFQ trade print. Kept as the instrument's
    /// last trade for later snapshots, with the configured mark ([#setRfqTradeMark]), and fanned
    /// out as a `35=X MDEntryType=2` entry carrying the mark. An RFQ trade changes no book, so a
    /// full-refresh subscriber that asked for trades is sent a snapshot with it. It carries
    /// nothing of the quotes, the dealer or the requester (MD-2).
    ///
    /// @param instrumentId       the instrument that traded
    /// @param tradeId            the RFQ trade id (emitted as `MDEntryID`)
    /// @param price              execution price
    /// @param quantity           executed quantity
    /// @param aggressorIsBuy     `true` if the requester bought (unused on the wire)
    /// @param executionTimeNanos venue-side execution timestamp
    @Override
    public void onRfqTrade(final int instrumentId, final long tradeId,
                           final long price, final long quantity,
                           final boolean aggressorIsBuy, final long executionTimeNanos) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return;
        }
        final RfqMark mark = rfqMark;
        final LastState last = stateOf(instrumentId);
        last.tradeId = tradeId;
        last.tradePrice = price;
        last.tradeQuantity = quantity;
        last.tradeMarkTag = mark.tag;
        last.tradeMarkValue = mark.value;
        tradeFlyweight.wrap(instrumentId, entry.symbol(), entry.reference(), tradeId, 0L, price, quantity,
                executionTimeNanos, mark.tag, mark.value);
        dispatcher.dispatchTradePrint(instrumentId, tradeFlyweight, /*bookChangeFollows=*/ false);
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
    ///   `CLOSED`                    → `18` (NotAvailableForTrading; T-0291, was 2)
    ///   `PRE_OPEN`                  → `21` (PreOpen; T-0291, was 20)
    ///   `PRE_CLOSE`                 → `20` (UnknownOrInvalid)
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
            // T-0291: FIX values for the closed and pre-open states (they were 2 "Trading halt" and
            // 20 "Unknown or invalid").
            case CLOSED            -> 18;
            case PRE_OPEN          -> 21;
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
            // T-0139/T-0167: under CONSISTENT_CAPTURE (the default) read depth via
            // the seq-lock-consistent provider so the cross-thread read sees the
            // committed (non-torn, visible) book; on seq-lock cap-exhaustion fall
            // back to the direct entry read. Under BEST_EFFORT_CONVERGE skip the
            // seq-lock and read the entry directly (cheaper, possibly stale) —
            // the subscriber converges via the delivery model's refresh.
            // `entry` always supplies symbol + halt status.
            final BookChanged consistentDepth =
                    profile.subscribeConsistency()
                                    == MarketDataProfile.SubscribeConsistency.CONSISTENT_CAPTURE
                            ? initialSnapshotProvider.bookChangedFor(pending.instrumentId)
                            : null;
            if (consistentDepth != null) {
                snapFlyweight.wrap(pending.instrumentId, consistentDepth, entry);
            } else {
                snapFlyweight.wrap(pending.instrumentId, entry);
            }
            dispatcher.dispatchInitialSnapshotFor(pending.subscription, snapFlyweight);
            n++;
        }
        return n;
    }

    /// T-0169 — drains the synthetic REPLAY-request queue, streaming each
    /// requested `[fromSeq,toSeq]` range to its subscriber via the dispatcher's
    /// replay engine (retained `35=X` in `RptSeq` order, or a fresh `35=W`
    /// snapshot fallback when any of the range has aged out). Called on the MD
    /// dispatch thread alongside [#drainPendingInitialSnapshots] / [#convergeSnapshots].
    ///
    /// @return the number of replay requests processed this call
    public int drainPendingReplayRequests() {
        int n = 0;
        PendingReplayRequest pending;
        while ((pending = pendingReplayRequests.poll()) != null) {
            final int replayed = dispatcher.replayRange(pending.subscription, pending.instrumentId,
                    pending.fromSeq, pending.toSeq, convergenceSource);
            // T-0177: on a successful retransmission (35=X actually re-streamed)
            // to a FIXT.1.1 / FIX 5.0 SP2 subscriber, emit a 35=BY
            // ApplicationMessageReport (ApplReportType=3 ApplLastSeqNum) so the
            // client gets an explicit retransmission-complete report. Emitted here
            // on the dispatch thread after the replayed 35=X, so its sequence
            // number follows them monotonically. (The aged-out fallback re-streams
            // a fresh 35=W instead of the range and gets no 35=BY.)
            if (replayed > 0 && pending.subscription.applVerIdAscii().length > 0) {
                emitReplayCompleteReport(pending.subscription, pending.instrumentId, pending.toSeq);
            }
            n++;
        }
        return n;
    }

    /// T-0177 — encodes and emits a FIX 5.0 SP2 `35=BY ApplicationMessageReport`
    /// (REPLAY complete) for a FIXT.1.1 subscriber. `RefApplID (1355)` = the
    /// instrument Symbol (ADR-035), resolved from the depth cache;
    /// `ApplLastSeqNum (1357)` = the last replayed `RptSeq`. The 5.0-only message
    /// is encoded by the FIX 5.0 plugin; the dispatcher frames + sends it.
    /// MD dispatch thread only — `applReportBuffer` / `applReportSeq` need no
    /// synchronisation.
    private void emitReplayCompleteReport(final SubscriberSnapshot sub, final int instrumentId,
                                          final long lastSeq) {
        final DepthCacheEntry entry = depthCacheStore.get(instrumentId);
        if (entry == null) {
            return;
        }
        final byte[] refApplId = entry.symbol().getBytes(StandardCharsets.US_ASCII);
        final byte[] reportId =
                ("AMR-RPT-" + ++applReportSeq).getBytes(StandardCharsets.US_ASCII);
        final int len = Fix50Sp2StandardPlugin.encodeApplicationMessageReport(
                reportId, 0, reportId.length, refApplId, 0, refApplId.length,
                lastSeq, applReportBuffer, 0);
        dispatcher.emitApplicationMessageReport(sub, applReportBuffer, len);
    }

    /// Test-only inspection: returns the depth of the synthetic-event queue.
    ///
    /// @return the number of pending initial snapshots awaiting delivery
    public int pendingInitialSnapshotCount() {
        return pendingInitialSnapshots.size();
    }

    /// Test-only inspection: returns the depth of the pending REPLAY-request queue.
    ///
    /// @return the number of pending replay requests awaiting drain
    public int pendingReplayRequestCount() {
        return pendingReplayRequests.size();
    }

    /// Test-only inspection: returns the currently registered subscription
    /// count tracked by the bridge.
    ///
    /// @return the number of subscriptions currently tracked by the bridge
    public int trackedSubscriptionCount() {
        return subscriptions.size();
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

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
                /*cancelOnDisconnectArg=*/ false, /*removedArg=*/ false,
                /*createdAtNanosArg=*/ 0L, /*updatedAtNanosArg=*/ 0L);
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
    ///
    /// @param mdReqId the market-data request id as a string
    /// @return the request id encoded as US-ASCII bytes
    public static byte[] mdReqIdBytes(final String mdReqId) {
        return mdReqId.getBytes(StandardCharsets.US_ASCII);
    }

    // ------------------------------------------------------------------
    // Internal record + flyweights
    // ------------------------------------------------------------------

    private record PendingInitialSnapshot(int instrumentId, SubscriberSnapshot subscription) { }

    private record PendingReplayRequest(int instrumentId, SubscriberSnapshot subscription,
                                        long fromSeq, long toSeq) { }

    private static final class IncrementalRefreshFlyweight implements IncrementalRefreshEvent {
        private int instrumentId;
        private CharSequence symbol = "";
        private InstrumentReference reference = InstrumentReference.NONE;
        private @Nullable BookDelta delta;

        void wrap(final int instrumentIdArg, final CharSequence symbolArg, final InstrumentReference referenceArg,
                  final BookDelta deltaArg) {
            this.instrumentId = instrumentIdArg;
            this.symbol = symbolArg;
            this.reference = referenceArg;
            this.delta = deltaArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return symbol; }
        @Override public InstrumentReference reference() { return reference; }
        @Override public long rptSeq() { return wrapped().sequenceNumber(); }
        @Override public BookDelta delta() { return wrapped(); }
        @Override public long sendingTimeNanos() { return 0L; }
        @Override public @Nullable Object pluginLocalState() { return null; }

        private BookDelta wrapped() {
            return Objects.requireNonNull(delta, "flyweight accessed before wrap");
        }
    }

    private static final class SnapshotFlyweight implements SnapshotEvent {
        private final Int2ObjectHashMap<LastState> lastStates;
        private int instrumentId;
        private @Nullable DepthCacheEntry entry;
        private @Nullable BookChanged externalDepth;
        private long rptSeqOverride;
        private final BookChangedView cachedDepth = new BookChangedView();

        SnapshotFlyweight(final Int2ObjectHashMap<LastState> lastStatesArg) {
            this.lastStates = lastStatesArg;
        }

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
        @Override public InstrumentReference reference() { return wrapped().reference(); }
        @Override public long rptSeq() { return rptSeqOverride; }
        @Override public BookChanged depth() {
            return externalDepth != null ? externalDepth : cachedDepth;
        }
        @Override public long sendingTimeNanos() { return 0L; }
        @Override public OptionalInt haltStatus() {
            // T-0215: a snapshot carries book levels only; trading status is sent as a
            // SecurityStatus after a new subscriber's first snapshot.
            return OptionalInt.empty();
        }
        @Override public @Nullable Object pluginLocalState() { return null; }
        @Override public long lastTradeId() {
            final LastState last = lastStates.get(instrumentId);
            return last != null ? last.tradeId : 0L;
        }
        @Override public long lastTradePrice() {
            final LastState last = lastStates.get(instrumentId);
            return last != null ? last.tradePrice : 0L;
        }
        @Override public long lastTradeQuantity() {
            final LastState last = lastStates.get(instrumentId);
            return last != null ? last.tradeQuantity : 0L;
        }
        @Override public int lastTradeMarkTag() {
            final LastState last = lastStates.get(instrumentId);
            return last != null ? last.tradeMarkTag : 0;
        }
        @Override public CharSequence lastTradeMarkValue() {
            final LastState last = lastStates.get(instrumentId);
            return last != null ? last.tradeMarkValue : "";
        }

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
        private InstrumentReference reference = InstrumentReference.NONE;
        private long tradeId;
        private long tradeIncarnation;
        private long price;
        private long quantity;
        private long sendingTimeNanos;
        private int markTag;
        private CharSequence markValue = "";

        void wrap(final int instrumentIdArg, final CharSequence symbolArg, final InstrumentReference referenceArg,
                  final long tradeIdArg, final long tradeIncarnationArg, final long priceArg, final long quantityArg,
                  final long sendingTimeNanosArg, final int markTagArg, final CharSequence markValueArg) {
            this.tradeIncarnation = tradeIncarnationArg;
            this.markTag = markTagArg;
            this.markValue = markValueArg;
            this.instrumentId = instrumentIdArg;
            this.symbol = symbolArg;
            this.reference = referenceArg;
            this.tradeId = tradeIdArg;
            this.price = priceArg;
            this.quantity = quantityArg;
            this.sendingTimeNanos = sendingTimeNanosArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return symbol; }
        @Override public InstrumentReference reference() { return reference; }
        @Override public long rptSeq() { return tradeId; }
        @Override public long tradeId() { return tradeId; }
        @Override public long tradeIncarnation() { return tradeIncarnation; }
        @Override public FillEvent fill() { return EMPTY_FILL; }
        @Override public long price() { return price; }
        @Override public long quantity() { return quantity; }
        @Override public long sendingTimeNanos() { return sendingTimeNanos; }
        @Override public int markTag() { return markTag; }
        @Override public CharSequence markValue() { return markValue; }
        @Override public @Nullable Object pluginLocalState() { return null; }
    }

    /// T-0307: the RFQ trade mark, immutable so one volatile read gets tag and value together.
    private static final class RfqMark {
        private final int tag;
        private final String value;

        RfqMark(final int tagArg, final String valueArg) {
            this.tag = tagArg;
            this.value = valueArg;
        }
    }

    /// T-0215: an instrument's latest trading state and the reason it was given.
    private static final class LastState {
        private TradingState state = TradingState.CONTINUOUS;
        private int reasonCode;
        private long tradeId;
        private long tradePrice;
        private long tradeQuantity;
        /// T-0307: the last trade's mark (an RFQ trade's), `0` / empty for none.
        private int tradeMarkTag;
        private CharSequence tradeMarkValue = "";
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
        private InstrumentReference reference = InstrumentReference.NONE;
        private long rptSeq;
        private int tradingStatus;
        private long sendingTimeNanos;
        private int reasonCode;

        void wrap(final int instrumentIdArg, final CharSequence symbolArg, final InstrumentReference referenceArg,
                  final long rptSeqArg, final TradingState state,
                  final int reasonCodeArg, final long sendingTimeNanosArg) {
            this.instrumentId = instrumentIdArg;
            this.symbol = symbolArg;
            this.reference = referenceArg;
            this.rptSeq = rptSeqArg;
            this.tradingStatus = tradingStateTo326(state);
            this.reasonCode = reasonCodeArg;
            this.sendingTimeNanos = sendingTimeNanosArg;
        }

        @Override public int instrumentId() { return instrumentId; }
        @Override public CharSequence symbol() { return symbol; }
        @Override public InstrumentReference reference() { return reference; }
        @Override public long rptSeq() { return rptSeq; }
        @Override public int tradingStatus() { return tradingStatus; }
        @Override public int haltReason() { return reasonCode; }
        @Override public @Nullable HaltContext halt() { return null; }
        @Override public long sendingTimeNanos() { return sendingTimeNanos; }
        @Override public @Nullable Object pluginLocalState() { return null; }
    }
}
