/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import uk.co.real_logic.artio.session.Session;

/// Artio replacement for the former QFJ `SessionResponsePoller`. T-0129 slice 4c2b.
///
/// Background daemon thread that drains [MatchingEvent] responses from the
/// shared outbound transport, fills an execution-report view via
/// [ArtioExecutionReportBuilder], and hands each ER to the originating session's
/// [OrderEntrySink] (Feature 042 design §4.2): for a FIX session, one that encodes it
/// through the order-entry dialect plugin (F-040, [OeOutboundSender]) and sends it on
/// the Artio [Session] resolved via [ArtioMarketAcceptor#idToSessionMap]. The
/// routing (the session from the order id, its re-resolution by participant, the
/// session held offline) is the poller's, whatever protocol the session speaks.
///
/// **Why a sibling.** The former QFJ-side `SessionResponsePoller` looked up
/// per-session `SessionHandler` instances in an `activeSessions` map and
/// calls `handler.processExecReport(event)` which builds + sends per-handler.
/// Artio has no per-session handler — there is one singleton
/// [ArtioMarketAcceptor] that handles every inbound. So this poller takes on
/// the ER-build responsibility itself.
///
/// **Side effects parity with the QFJ poller**:
///   - `PHASE_CHANGE` events update [SessionTradingStateCache] (Feature 035).
///   - When the encoded sessionId resolves to no live session AND the event
///     is a CANCEL, decrement [PendingCancelAllRegistry] so disconnected
///     sessions can reconnect (mass-cancel CancelAll gate).
///   - Downstream listeners fire in QFJ order: trade-pairing (drop copy),
///     exposure release, position fills.
///
/// **Deferred to a later sub-slice**:
///   - T-0041 mass-cancel `CONFIRMED` semantics — the QFJ-side fires the
///     deferred 35=r summary from inside `processExecReport`. The Artio
///     analog needs an outbound `OrderMassCancelReport` encoder (no Artio
///     sibling exists yet) so the gate is intentionally pass-through for now.
///   - ADR-020 cross-process restart fallback — resolves the live
///     `senderCompID` from `OrderContextStore` when the orderId's encoded
///     sessionId is stale (Topology B/C). Not needed for Topology A which is
///     where slice-4c functional tests live.
public final class ArtioOutboundEventPoller implements Runnable {

    /// The reports that are sent to a session in one turn between two events.
    static final int WAITING_BATCH = 256;

    private static final Logger LOG = LoggerFactory.getLogger(ArtioOutboundEventPoller.class);
    /// T-0271: how often the closed-order retention is applied.
    private static final long EXPIRY_INTERVAL_MILLIS = 100L;

    private final Transport<MatchingCommand, MatchingEvent> sharedTransport;
    private final OrderContextStore orderContextStore;
    /// T-0522: how sessions are numbered; outside a matching cluster until set.
    private volatile SessionIds sessionIds = SessionIds.SINGLE;
    private final ArtioExecutionReportBuilder execReportBuilder;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    private final @Nullable DropCopyPairer dropCopyPairer;
    private final @Nullable ExposureReleaseHandler exposureReleaseHandler;
    private final @Nullable PositionFillHandler positionFillHandler;
    private final @Nullable SessionTradingStateCache sessionTradingStateCache;
    /// T-0041 — sink for per-order Cancel (ER=4) confirmations under
    /// `CONFIRMED` mass-cancel semantics. The acceptor emits the deferred
    /// 35=r once a mass-cancel's confirmations are complete.
    private final ArtioMarketAcceptor massCancelConfirmationSink;
    /// Feature 042: the FIX sessions' sinks, one per Artio session; poll thread only.
    private final ArtioSessionSinks fixSinks;
    /// Feature 042: the session's sink by the venue-internal session id encoded in the order id.
    private volatile IntFunction<@Nullable OrderEntrySink> sinkById;
    /// T-0148 / ADR-020 — restart-stable fallback: participant CompID ->
    /// live session's sink, consulted when the orderId-encoded sessionId
    /// resolves to no live session (recovered orders after a session-
    /// layer restart carry the pre-restart id).
    private volatile Function<String, @Nullable OrderEntrySink> sinkByParticipant;
    /// Feature 042 (design §3.6): where the event being routed comes from in matching's event
    /// journal, for a sink that keeps what it is given; poll thread only.
    private int routedShard = OrderEntrySink.NO_SHARD;
    private long routedPosition = OrderEntrySink.NO_POSITION;
    /// Reusable report view; owned by the poll thread.
    private final MutableOeExecReportView reportView = new MutableOeExecReportView();
    /// T-0230: see [#setGtdExpiryMonitor].
    private volatile @Nullable GtdExpiryMonitor gtdExpiryMonitor;
    /// T-0587: see [#setBlockSweep].
    private volatile @Nullable BlockSweep blockSweep;
    private volatile @Nullable IntConsumer instrumentClosedListener;
    /// T-0246; T-0307: a list, since settlement's in-memory capture and audit's feed both listen.
    /// Replaced, never changed, so the order path loops over it by index without allocating.
    @SuppressWarnings("unchecked")
    private volatile Consumer<MatchingEvent>[] executionListeners = new Consumer[0];
    /// T-0237: the sinks of the sessions held offline, by participant; none until wired.
    private volatile Function<String, @Nullable OrderEntrySink> offlineSinks = compId -> null;
    private volatile @Nullable Consumer<LocalDate> dayEndListener;
    /// T-0523 (ADR 061): told of every shard's `DAY_CLOSED`, with its shard (the end-of-day run's view
    /// of each shard's date, and the daily volumes' reset); `null` for none.
    private volatile @Nullable DayClosedListener dayClosedListener;
    /// T-0323: kept up to date from matching's `BEST_PRICES` events; `null` until wired.
    private volatile @Nullable BestPriceCache bestPrices;
    private final ExpiredView expiredView = new ExpiredView();
    /// Reusable cancel-reject view (T-0219); owned by the poll thread.
    private final MutableOeCancelRejectView cancelRejectView = new MutableOeCancelRejectView();

    /// T-0513 (ADR 056, section 5): on a matching cluster, what each session is owed; `null` elsewhere.
    private volatile @Nullable WaitingReports waiting;
    /// T-0513: work for this thread between two events (a session's waiting reports).
    private final Queue<Runnable> betweenEvents = new ConcurrentLinkedQueue<>();
    /// T-0513: told of a session that did not take a report; see [#setSendFailureListener].
    private volatile Consumer<String> sendFailureListener = compId -> { };

    private volatile boolean running = true;
    private volatile boolean paused;
    private @Nullable Thread thread;
    /// ADR 045: opens the reader of matching's event journal, once [#journalReady] says the
    /// start-up rebuild is done; `null` to poll the transport instead (the cluster topology).
    private volatile @Nullable Supplier<EventLogTailer> journalOpener;
    private volatile BooleanSupplier journalReady = () -> true;
    /// ADR 045: the reader, once opened; on the poll thread.
    private @Nullable EventLogTailer journalReader;
    /// ADR 045: the session's positions in the journal; `null` where nothing is kept (Topology A).
    private volatile @Nullable SessionJournalPosition journalPositions;
    /// ADR 045: when the reader was last at the journal's tail, for the lag.
    private volatile long caughtUpMillis = RealTime.millis();
    private volatile long journalLagAlertMillis = 5_000L;
    private long lagWarnedMillis;
    private long sinceTailCheck;
    /// ADR 045: the lag last measured on the poll thread, in events.
    private volatile long lagEvents;
    /// ADR 045: the test reset has asked for the reader to move to the journal's tail.
    private volatile boolean skipRequested;

    /// Creates the poller with all collaborators.
    ///
    /// @param sharedTransportArg          outbound matching-event transport to drain
    /// @param orderContextStoreArg        store resolving orderId → ctx for ER build
    /// @param execReportBuilderArg        Artio ER encoder builder
    /// @param idToSessionMapArg           live `intSessionId` → Artio [Session]
    ///                                    (sourced from [ArtioMarketAcceptor])
    /// @param pendingCancelAllRegistryArg pending-CancelAll gate
    /// @param dropCopyPairerArg           drop copy's pairing, off a matching cluster (T-0606; nullable)
    /// @param exposureReleaseHandlerArg   exposure release on terminal events (nullable)
    /// @param positionFillHandlerArg      position-store updater (nullable)
    /// @param sessionTradingStateCacheArg phase-change cache (nullable)
    /// @param massCancelConfirmationSinkArg acceptor that owns the T-0041
    ///                                    CONFIRMED mass-cancel registry
    /// @param sessionByParticipantArg     restart-stable fallback resolver:
    ///                                    participant CompID → live [Session]
    /// @param oeSenderArg                 order-entry dialect sender (F-040)
    public ArtioOutboundEventPoller(
            final Transport<MatchingCommand, MatchingEvent> sharedTransportArg,
            final OrderContextStore orderContextStoreArg,
            final ArtioExecutionReportBuilder execReportBuilderArg,
            final Map<Integer, Session> idToSessionMapArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final @Nullable DropCopyPairer dropCopyPairerArg,
            final @Nullable ExposureReleaseHandler exposureReleaseHandlerArg,
            final @Nullable PositionFillHandler positionFillHandlerArg,
            final @Nullable SessionTradingStateCache sessionTradingStateCacheArg,
            final ArtioMarketAcceptor massCancelConfirmationSinkArg,
            final Function<String, @Nullable Session> sessionByParticipantArg,
            final OeOutboundSender oeSenderArg) {
        this.fixSinks = new ArtioSessionSinks(oeSenderArg);
        this.sinkById = id -> fixSinks.of(idToSessionMapArg.get(id));
        this.sinkByParticipant = compId -> fixSinks.of(sessionByParticipantArg.apply(compId));
        this.sharedTransport = sharedTransportArg;
        this.orderContextStore = orderContextStoreArg;
        this.execReportBuilder = execReportBuilderArg;
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.dropCopyPairer = dropCopyPairerArg;
        this.exposureReleaseHandler = exposureReleaseHandlerArg;
        this.positionFillHandler = positionFillHandlerArg;
        this.sessionTradingStateCache = sessionTradingStateCacheArg;
        if (sessionTradingStateCacheArg != null) {
            sessionTradingStateCacheArg.attachPhaseChangeFeed();
        }
        this.massCancelConfirmationSink = massCancelConfirmationSinkArg;
    }

    /// Feature 042: resolves the sessions through sinks of any protocol, in place of the FIX
    /// sessions given at construction. Set before [#start].
    ///
    /// @param byId the sink of the session with a venue-internal id, or `null`
    /// @param byParticipant the live sink of a participant's session by its CompID, or `null`
    public void setOrderEntrySinks(final IntFunction<@Nullable OrderEntrySink> byId,
            final Function<String, @Nullable OrderEntrySink> byParticipant) {
        this.sinkById = byId;
        this.sinkByParticipant = byParticipant;
    }

    /// T-0439 (Feature 042): adds another protocol's sinks to those set so far (FIX's, from
    /// construction and [#setOfflineSessions]). A session id names one protocol's session, so the
    /// order of the lookup by id does not matter. By participant and offline, the other protocol's
    /// sink is asked first: it answers only for a CompID configured for that protocol, which FIX's
    /// ports refuse, so FIX's lookup (which may wait on the engine for a session it held before, such
    /// as one whose protocol was changed across a restart) is not made for it. The other protocol's
    /// sink of a participant with no live session is its session held offline. Set before
    /// [#start], after [#setOfflineSessions].
    ///
    /// @param byId the other protocol's sink of the session with a venue-internal id, or `null`
    /// @param byParticipant the other protocol's sink of a participant's configured session by its
    ///     CompID, or `null`
    public void addOrderEntrySinks(final IntFunction<@Nullable OrderEntrySink> byId,
            final Function<String, @Nullable OrderEntrySink> byParticipant) {
        IntFunction<@Nullable OrderEntrySink> fixById = sinkById;
        Function<String, @Nullable OrderEntrySink> fixByParticipant = sinkByParticipant;
        Function<String, @Nullable OrderEntrySink> fixOffline = offlineSinks;
        this.sinkById = id -> {
            OrderEntrySink sink = fixById.apply(id);
            return sink != null ? sink : byId.apply(id);
        };
        this.sinkByParticipant = compId -> {
            OrderEntrySink sink = byParticipant.apply(compId);
            return sink != null ? sink : fixByParticipant.apply(compId);
        };
        this.offlineSinks = compId -> {
            OrderEntrySink sink = byParticipant.apply(compId);
            return sink != null ? sink : fixOffline.apply(compId);
        };
    }

    /// Starts the background poll thread.
    public void start() {
        thread = new Thread(this, "artio-outbound-event-poller");
        thread.setDaemon(true);
        thread.start();
        LOG.info("ArtioOutboundEventPoller started");
    }

    /// Stops the poll thread and waits briefly for termination.
    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(5_000L);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        EventLogTailer reader = journalReader;
        if (reader != null) {
            reader.close();
        }
        LOG.info("ArtioOutboundEventPoller stopped");
    }

    /// ADR 045 — The poller reads matching's event journal: `opener` opens the reader (of the
    /// events after the session's reported position) once `ready` says the start-up rebuild of
    /// the order contexts is done. `positions` (or `null`) records each event routed. Set before
    /// [#start].
    ///
    /// @param opener opens the journal's reader
    /// @param ready whether the reader may be opened
    /// @param positions the session's positions, or `null` where none are kept
    public void setEventJournal(final Supplier<EventLogTailer> opener, final BooleanSupplier ready,
            final @Nullable SessionJournalPosition positions) {
        this.journalReady = ready;
        this.journalPositions = positions;
        this.journalOpener = opener;
    }

    /// ADR 045: past how long behind the journal's tail the poller warns.
    ///
    /// @param millis the threshold
    public void setJournalLagAlertMillis(final long millis) {
        this.journalLagAlertMillis = millis;
    }

    /// ADR 045: how far behind the journal's tail the poller is, in events; 0 if it cannot tell.
    ///
    /// @return the lag
    public long journalLagEvents() {
        return lagEvents;
    }

    /// ADR 045: measures the lag, on the poll thread only (a journal reader is single-threaded),
    /// and publishes it for [#journalLagEvents]. A failure to measure it costs no event.
    private long measureLag(final EventLogTailer reader) {
        try {
            long tail = reader.tailPosition();
            long lag = tail < 0 ? 0L : Math.max(0L, tail - reader.currentPosition());
            lagEvents = lag;
            return lag;
        } catch (final RuntimeException e) {
            LOG.debug("Event journal lag not measured", e);
            return -1L;
        }
    }

    /// ADR 045: how long since the poller was last at the journal's tail; 0 while it is.
    ///
    /// @return the lag in milliseconds
    public long journalLagMillis() {
        return Math.max(0L, RealTime.millis() - caughtUpMillis);
    }

    /// T-0513 (ADR 056, section 5): on a matching cluster, the gateway keeps no report for a
    /// participant that is logged off. A report of a session that is not on is counted in
    /// `waitingArg` and not sent, and the session's next Logon fetches it from a replica
    /// ([#sendWaiting]). Set before [#start].
    ///
    /// @param waitingArg what each session is owed
    public void setWaitingReports(final WaitingReports waitingArg) {
        this.waiting = waitingArg;
    }

    /// T-0513: runs `task` on this poller's thread, between two events.
    ///
    /// @param task the work; it must not block
    public void betweenEvents(final Runnable task) {
        betweenEvents.add(task);
    }

    void runBetweenEvents() {
        // What is queued now, once: work that queues itself again (a session's waiting reports,
        // sent a batch at a time) has its next turn after the next event.
        Runnable task;
        for (int left = betweenEvents.size(); left > 0 && (task = betweenEvents.poll()) != null; left--) {
            try {
                task.run();
            } catch (final RuntimeException e) {
                LOG.warn("Error in work between two events", e);
            }
        }
    }

    /// What follows the sending of a session's waiting reports.
    public interface AfterWaiting {

        /// The session is on: its reports are sent as they come from here on.
        void on();

        /// The session's Logon came to nothing: it is gone, its tail was not fetched, a report was
        /// not taken, or more reports arrived for it than are held. It stays owed its reports, and
        /// a session that is still connected is to be logged out.
        ///
        /// @param tooMany whether more reports arrived than are held
        void off(boolean tooMany);
    }

    /// T-0513 (ADR 056, section 5): on this poller's thread, between two events, sends a session
    /// what waits for it, in the output's order: the reports of its fetched tail that it lacks,
    /// each as it was and with its original `ExecID`, those that the gateway before this one may
    /// have sent marked `PossResend=Y`; then the reports that were held while the tail was
    /// fetched, as they were made. Then the session is on.
    ///
    /// They are sent [#WAITING_BATCH] at a time, with the other sessions' events routed between
    /// two batches; the session stays pending meanwhile, so its own reports of those events are
    /// held, and sent after. The work is that of one Logon (`attempt`): if the participant has
    /// logged on again since, it does nothing.
    ///
    /// @param compId the participant's CompID
    /// @param attempt the number of the Logon that was registered ([WaitingReports#attempt])
    /// @param after what follows
    void sendWaiting(final String compId, final long attempt, final AfterWaiting after) {
        final WaitingReports w = waiting;
        if (w == null) {
            after.on();
            return;
        }
        if (w.attempt(compId) != attempt) {
            return; // a later Logon of the participant owns its reports now
        }
        if (w.isOn(compId)) {
            // The participant's session was on already (its new connection took the first one's
            // place): nothing waits, and nothing of its reports changes.
            after.on();
            return;
        }
        final OrderEntrySink sink = sinkByParticipant.apply(compId);
        final WaitingReports.Waiting waits = sink == null ? null : w.take(compId);
        if (sink == null || waits == null) {
            boolean tooMany = sink != null && w.overflowed(compId);
            w.off(compId);
            after.off(tooMany);
            return;
        }
        new Sending(w, compId, attempt, sink, waits, after).run();
    }

    /// The sending of one Logon's waiting reports, a batch at a time.
    private final class Sending implements Runnable {
        private final WaitingReports w;
        private final String compId;
        private final long attempt;
        private final OrderEntrySink sink;
        private final AfterWaiting after;
        private final Iterator<WaitingReports.Report> tail;
        private Iterator<WaitingReports.Held> held;

        Sending(final WaitingReports wArg, final String compIdArg, final long attemptArg,
                final OrderEntrySink sinkArg, final WaitingReports.Waiting waits, final AfterWaiting afterArg) {
            this.w = wArg;
            this.compId = compIdArg;
            this.attempt = attemptArg;
            this.sink = sinkArg;
            this.after = afterArg;
            this.tail = waits.tail().iterator();
            this.held = waits.held().iterator();
        }

        @Override
        public void run() {
            if (w.attempt(compId) != attempt) {
                return; // a later Logon of the participant owns its reports now
            }
            if (!w.pending(compId, attempt)) {
                after.off(false); // the session ended, or did not take a report, between two batches
                return;
            }
            for (int left = WAITING_BATCH; left > 0 && (tail.hasNext() || held.hasNext()); left--) {
                if (!sendNext()) {
                    after.off(false);
                    return;
                }
            }
            if (tail.hasNext() || held.hasNext()) {
                betweenEvents(this);
                return;
            }
            // What was held while the batches were sent goes next; with nothing more, the session is on.
            final List<WaitingReports.Held> more = w.takeHeld(compId);
            if (more == null) {
                w.off(compId);
                after.off(true);
            } else if (!more.isEmpty()) {
                held = more.iterator();
                betweenEvents(this);
            } else if (w.on(compId)) {
                after.on();
            } else {
                after.off(false);
            }
        }

        private boolean sendNext() {
            if (tail.hasNext()) {
                final WaitingReports.Report report = tail.next();
                long pos = sendAgain(report, sink, w.possiblySent(report.shard(), report.recordNumber()));
                return taken(w, compId, report.shard(), report.recordNumber(), pos, sink);
            }
            final WaitingReports.Held report = held.next();
            return taken(w, compId, report.shard(), report.recordNumber(), sendHeld(report, sink), sink);
        }
    }

    /// A report that was held, sent as it was made; a cancel's report then confirms its mass cancel.
    private long sendHeld(final WaitingReports.Held held, final OrderEntrySink sink) {
        final MutableOeCancelRejectView reject = held.reject();
        if (reject != null) {
            return sink.cancelReject(reject, held.shard(), held.recordNumber());
        }
        final MutableOeExecReportView report = held.report();
        if (report == null) {
            return 0L;
        }
        long pos = sink.report(report, false, held.shard(), held.recordNumber());
        if (held.cancelledOrder() != 0L) {
            massCancelConfirmationSink.recordMassCancelConfirmation(held.cancelledOrder());
        }
        return pos;
    }

    /// Records whether a session took a report. A report that the session's dialect cannot encode
    /// is passed (it can never be sent, and the gateway says so). Any other report that a session
    /// does not take turns the session off, owed its tail, and the session is told to end
    /// ([#setSendFailureListener]): a session must not stay logged on while its reports wait.
    ///
    /// @return whether the session goes on being sent to
    private boolean taken(final WaitingReports w, final @Nullable String compId, final int shard,
            final long recordNumber, final long pos, final OrderEntrySink sink) {
        if (pos >= 0L || pos == OeOutboundSender.ENCODE_FAILED) {
            if (pos < 0L) {
                LOG.error("The report of record {} of shard {} cannot be encoded for {}: it is passed", recordNumber,
                        shard, sink);
            }
            w.sent(compId, shard, recordNumber, true);
            return true;
        }
        LOG.warn("A report was not taken rc={} session={}: its reports wait for its next Logon", pos, sink);
        w.sent(compId, shard, recordNumber, false);
        if (compId != null) {
            sendFailureListener.accept(compId);
        }
        return false;
    }

    /// T-0513: sets what is told, on this poller's thread, that a session did not take a report:
    /// the session is then off for its reports, and is to be logged out.
    ///
    /// @param listener is given the participant's CompID; it must not block
    public void setSendFailureListener(final Consumer<String> listener) {
        this.sendFailureListener = listener;
    }

    /// T-0513: [#sendWaiting], as work for this poller's thread.
    ///
    /// @param compId the participant's CompID
    /// @param attempt the number of the Logon that was registered ([WaitingReports#attempt])
    /// @param after what follows
    public void sendWaitingBetweenEvents(final String compId, final long attempt, final AfterWaiting after) {
        betweenEvents(() -> sendWaiting(compId, attempt, after));
    }

    /// T-0513 (ADR 056, section 5): as work for this poller's thread, gives a session that keeps its
    /// own reports (a FIXP session) the reports of its tail, in order, before the gateway's first
    /// event: its store then holds what the gateway before this one may not have delivered.
    ///
    /// @param compId the participant's CompID
    /// @param reports the tail's reports
    /// @param done run on this poller's thread at the end, always: with `true` if the session took
    ///        every report that it lacked; with `false` if it has no sink, did not take one, or
    ///        the giving failed
    public void giveTailBetweenEvents(final String compId, final List<WaitingReports.Report> reports,
            final Consumer<Boolean> done) {
        betweenEvents(() -> {
            boolean given = false;
            try {
                final WaitingReports w = waiting;
                final OrderEntrySink sink = sinkByParticipant.apply(compId);
                if (w != null && sink != null) {
                    boolean all = true;
                    final long dropped = sink.droppedUnsent();
                    // What the session was given before (a read-back that started again) is left out.
                    for (final WaitingReports.Report report : w.lacking(compId, reports)) {
                        long pos = sendAgain(report, sink, w.possiblySent(report.shard(), report.recordNumber()));
                        w.sent(compId, report.shard(), report.recordNumber(), pos >= 0L);
                        all &= pos >= 0L;
                    }
                    // A store that is full drops its oldest report to take a new one: then it does
                    // not hold the whole tail, though each report was taken.
                    given = all && sink.droppedUnsent() == dropped; // not reached when the giving throws
                }
            } finally {
                done.accept(given);
            }
        });
    }

    /// One report of a tail: the engine's refusal of a client's cancel or replace as an
    /// `OrderCancelReject`, anything else as an `ExecutionReport`.
    private long sendAgain(final WaitingReports.Report report, final OrderEntrySink sink, final boolean possiblySent) {
        final MatchingEvent event = report.event();
        final MutableOrderContext order = report.after();
        if (order == null) {
            LOG.error("A waiting report of record {} of shard {} has no order: not sent", report.recordNumber(),
                    report.shard());
            return 0L;
        }
        if (event.isRequestRefusal()) {
            if (event.clOrdId() == null || event.clOrdId().isEmpty()) {
                return 0L; // a cancel that the venue made itself: the participant asked for nothing
            }
            final RefusalReason reason = RefusalReason.fromWire(event.refusalReason());
            CancelRejects.fill(cancelRejectView, event.refusedCommandType() == CommandType.CANCEL_REPLACE.wireValue(),
                    CancelRejects.cxlRejReasonFor(reason), order, event.clOrdId(), order.clOrdId(),
                    CancelRejects.textFor(reason));
            return possiblySent ? sink.cancelRejectAgain(cancelRejectView, report.shard(), report.recordNumber())
                    : sink.cancelReject(cancelRejectView, report.shard(), report.recordNumber());
        }
        execReportBuilder.fillAgain(event, order, reportView);
        return sink.report(reportView, possiblySent, report.shard(), report.recordNumber());
    }

    /// Pauses event processing — the poll thread spins idle until [#resume]
    /// is called. Used by `TestResetService` to clear state without racing
    /// event delivery.
    public void pause() {
        paused = true;
    }

    /// Resumes event processing after [#pause].
    public void resume() {
        paused = false;
    }

    @Override
    public void run() {
        final PollIdle.Idler idler = PollIdle.newIdler();
        long nextExpiry = 0L;
        while (running) {
            try {
                // T-0271: what the closed-order retention no longer keeps is released.
                final long now = RealTime.millis();
                if (now >= nextExpiry) {
                    nextExpiry = now + EXPIRY_INTERVAL_MILLIS;
                    orderContextStore.expire(now);
                }
                skipIfRequested();
                if (paused) {
                    idler.idle(0);
                    continue;
                }
                final WaitingReports w = waiting;
                if (w != null) {
                    w.ownedBy(Thread.currentThread()); // T-0513: this thread alone changes that state
                }
                runBetweenEvents();
                final BlockSweep sweep = blockSweep;
                if (sweep != null) {
                    sweep.retryDue(); // T-0587: the sweep's cancels that were not sent
                }
                MatchingEvent event = nextEvent();
                if (event != null) {
                    journalOrigin(event, journalReader);
                    route(event);
                    reported();
                    idler.idle(1);
                } else {
                    caughtUpMillis = RealTime.millis();
                    idler.idle(0);
                }
            } catch (final RuntimeException e) {
                LOG.warn("Error processing outbound event", e);
            }
        }
    }

    /// ADR 045 — For the test reset (with the poller paused): moves the journal's reader to the
    /// journal's tail, passing over the events the reset made, so that none reaches the next test.
    /// The poll thread does it (a journal reader is single-threaded); this waits for it.
    ///
    /// @param timeout how long to wait
    /// @return whether it was done in time
    public boolean skipJournalToTail(final Duration timeout) {
        skipRequested = true;
        long deadline = System.nanoTime() + timeout.toNanos();
        while (skipRequested && System.nanoTime() - deadline < 0) {
            LockSupport.parkNanos(1_000_000L);
        }
        return !skipRequested;
    }

    private void skipIfRequested() {
        if (!skipRequested) {
            return;
        }
        EventLogTailer reader = journalReader;
        if (reader != null) {
            while (reader.poll() != null) {
                // passed over: made by the reset
            }
            reported();
        }
        skipRequested = false;
    }

    /// ADR 045: the next event, from the journal once its reader is open, else from the transport.
    private @Nullable MatchingEvent nextEvent() {
        EventLogTailer reader = journalReader;
        if (reader == null) {
            Supplier<EventLogTailer> opener = journalOpener;
            if (opener == null) {
                return sharedTransport.poll();
            }
            if (!journalReady.getAsBoolean()) {
                return null;
            }
            reader = opener.get();
            journalReader = reader;
            LOG.info("Reading the event journal after position {}", reader.currentPosition());
        }
        MatchingEvent event = reader.poll();
        if (event != null) {
            warnIfBehind(reader);
        } else {
            lagEvents = 0L;
        }
        return event;
    }

    /// ADR 045: records the event just routed as reported.
    private void reported() {
        EventLogTailer reader = journalReader;
        SessionJournalPosition positions = journalPositions;
        if (reader != null && positions != null) {
            positions.reported(reader.currentPosition());
        }
    }

    private void warnIfBehind(final EventLogTailer reader) {
        if ((++sinceTailCheck & 255) == 0 && measureLag(reader) == 0L) {
            caughtUpMillis = RealTime.millis(); // at the tail, though never idle
            return;
        }
        long now = RealTime.millis();
        long lag = now - caughtUpMillis;
        if (lag > journalLagAlertMillis && now - lagWarnedMillis > journalLagAlertMillis) {
            lagWarnedMillis = now;
            LOG.warn("The session layer is {} ms ({} events) behind matching's event journal", lag,
                    measureLag(reader));
        }
    }

    /// Feature 042 (design §3.6): records where an event comes from in matching's event journal:
    /// its journal identity names the shard and the record (the cluster's streams, and the event
    /// log's reader in Topology B, as shard 0); an event from a reader that stamps none, as shard 0
    /// at the reader's position (the event's own). Without a journal (the transport polled),
    /// nowhere. Package-private for the unit tests, which call [#route].
    ///
    /// @param event the event about to be routed
    /// @param reader the journal's reader, or `null`
    void journalOrigin(final MatchingEvent event, final @Nullable EventLogTailer reader) {
        final long streamEventId = event.streamEventId();
        if (streamEventId != 0L) {
            routedShard = (int) (streamEventId >>> 48) - 1;
            routedPosition = streamEventId & 0x0000_FFFF_FFFF_FFFFL;
        } else if (reader != null) {
            routedShard = 0;
            routedPosition = reader.currentPosition();
        } else {
            routedShard = OrderEntrySink.NO_SHARD;
            routedPosition = OrderEntrySink.NO_POSITION;
        }
        final WaitingReports w = waiting;
        if (w != null && routedShard != OrderEntrySink.NO_SHARD) {
            // T-0513: the gateway's place, before the event is routed.
            w.applied(routedShard, routedPosition, event.logIncarnation());
        }
    }

    /// Package-private for direct unit-test access without spinning the
    /// poll thread.
    void route(final MatchingEvent event) {
        // T-0522 (ADR 057, section 4): on a matching cluster another gateway's events are dropped at
        // once, before any context lookup or listener.
        final SessionIds ids = sessionIds;
        if (!ids.isOwn(event)) {
            return;
        }
        if (routeMarker(event)) {
            return;
        }

        int sessionId = ids.sessionOf(event);
        MutableOrderContext ctx = orderContextStore.get(event.orderId());
        if (event.isRequestRefusal()) {
            // T-0219: a refused cancel or cancel/replace. Nothing happened to the order.
            routeRefusal(event, ctx, sessionId);
            return;
        }
        if (ctx == null) {
            routeWithoutContext(event, sessionId);
            return;
        }
        routeOrderEvent(event, ctx, sessionId);
    }

    /// T-0522 (ADR 057, section 4): sets how this gateway numbers its sessions, so that it reads
    /// an event's session and keeps only its own: outside a matching cluster until set. Called
    /// once by the wiring, before the poller starts.
    ///
    /// @param sessionIdsArg the layout
    public void setSessionIds(final SessionIds sessionIdsArg) {
        this.sessionIds = sessionIdsArg;
    }

    /// T-0523 (ADR 061, sections 3 and 4): sets what is told of every shard's `DAY_CLOSED`, whatever its
    /// outcome, with the shard it came from.
    ///
    /// @param listener the listener, or `null` for none
    public void setDayClosedListener(final @Nullable DayClosedListener listener) {
        this.dayClosedListener = listener;
    }

    /// T-0523: told of a shard's answer to a close.
    @FunctionalInterface
    public interface DayClosedListener {

        /// A shard's `DAY_CLOSED`.
        ///
        /// @param shard the shard it came from (0 off a matching cluster)
        /// @param event the record; valid only during the call
        void onDayClosed(int shard, MatchingEvent event);
    }

    /// The events that are not an order's: PHASE_CHANGE, BEST_PRICES, DAY_CLOSED, STATE_ACK, and (T-0587) the
    /// KILL_SWITCH_ACK and BREACH_LEVEL_ACK that a matching cluster writes to its output with
    /// session 0. Their `orderId` is a target id, never an order's, so they must not reach the
    /// order path.
    ///
    /// @return `true` when the event was one of them, and has been handled
    private boolean routeMarker(final MatchingEvent event) {
        // Feature 035 / TD-20 — PHASE_CHANGE updates the session-side cache
        // (decoder pattern lifted from SessionResponsePoller#handlePhaseChange).
        if (event.eventType() == EventType.PHASE_CHANGE.wireValue()) {
            handlePhaseChange(event);
            return true;
        }
        if (event.eventType() == EventType.BEST_PRICES.wireValue()) {
            // T-0323: the instrument's best bid (fillPrice) and ask (fillQuantity), for the
            // pre-trade checks.
            final BestPriceCache cache = bestPrices;
            if (cache != null) {
                cache.update((int) event.orderId(), event.fillPrice(), event.fillQuantity());
            }
            return true;
        }
        if (event.eventType() == EventType.DAY_CLOSED.wireValue()) {
            routeDayClosed(event);
            return true;
        }
        if (event.eventType() == EventType.STATE_ACK.wireValue()
                || event.eventType() == EventType.PRICE_REFERENCE.wireValue()) {
            // T-0523: a venue-wide state change's echo; the instruments' PHASE_CHANGEs carry its effect.
            // T-0524 (ADR 063, section 4): a reference price, in a cluster's output for the event feed.
            return true;
        }
        if (event.eventType() == EventType.KILL_SWITCH_ACK.wireValue()
                || event.eventType() == EventType.BREACH_LEVEL_ACK.wireValue()) {
            routeControlAck(event);
            return true;
        }
        // T-0588 (ADR 060, section 4): an operator's breach release is for the deciding replica; a
        // gateway learns its effect from the state records that follow.
        return event.eventType() == EventType.BREACH_RELEASE_ACK.wireValue();
    }

    /// T-0587 (ADR 059, section 5): a shard's record of a kill switch, its release, or a firm's
    /// breach level, kept by shard and record number in the sweep's [LogBlocks]; a firm at
    /// `cancel-all` or `halt` has this gateway's suspended orders ended. Outside a matching cluster
    /// neither is written into the blocks: the session layer's registry owns a kill switch, and the
    /// decider owns a breach state (it applies both before it sends the command), so a kill switch's
    /// record is passed over, and a cancelling breach record only ends the firm's suspended orders
    /// while the decider's state still cancels.
    private void routeControlAck(final MatchingEvent event) {
        final BlockSweep sweep = blockSweep;
        if (sweep == null) {
            return;
        }
        final int shard = routedShard == OrderEntrySink.NO_SHARD ? 0 : routedShard;
        final long record = Math.max(0L, routedPosition);
        final int target = (int) event.orderId();
        if (event.eventType() == EventType.KILL_SWITCH_ACK.wireValue()) {
            if (!sessionIds.onCluster()) {
                // T-0587 review: outside a cluster the session layer's registry owns the kill switch
                // (it blocks and unblocks before the command is sent), so a record read later from the
                // journal is passed over: kept there, never written into the sweep's blocks, where it
                // would keep refusing orders after an unblock until the release's record is read.
                return;
            }
            final KillSwitchScope scope = KillSwitchScope.fromWireValue(event.execType());
            if (scope == null) {
                LOG.warn("A kill switch's record of scope {} is passed over", event.execType());
                return;
            }
            sweep.blocks().killSwitch(shard, scope, target, event.fillPrice() != 0L, record);
            return;
        }
        final BreachLimit limit = BreachLimit.fromWireValue(event.execType());
        final BreachAction action = BreachAction.fromWireValue(event.fillPrice());
        if (limit == null || action == null) {
            LOG.warn("A breach level's record of limit {} and action {} is passed over", event.execType(),
                    event.fillPrice());
            return;
        }
        if (!sessionIds.onCluster()) {
            // T-0587 review: outside a cluster the decider applies a breach state to the store itself
            // before it sends it (ADR 059, section 3), and is the only writer of it; its records, read
            // later from the journal, are not written over it, so that a late record never overwrites a
            // newer state. A cancelling record still ends the firm's suspended orders, but only while
            // the decider's state still cancels (a record read after a release ends nothing).
            if (action.isCancelling() && sweep.blocks().view().firmAction(target).isCancelling()) {
                sweep.endSuspended(target);
            }
            return;
        }
        sweep.blocks().breach(shard, target, limit, event.fillQuantity(), action, event.cumulativeQuantity(),
                event.receiptTimestampNs(), event.fillId(), record);
        if (action.isCancelling()) {
            sweep.endSuspended(target);
        }
    }

    /// T-0587 (ADR 059, sections 3 and 5): sets the second sweep, whose [LogBlocks] this poller
    /// keeps from the shards' records, and which it tells of each of the gateway's own orders'
    /// acceptances, ends and refused cancels. Set before [#start].
    ///
    /// @param sweep the sweep, or `null` for none
    public void setBlockSweep(final @Nullable BlockSweep sweep) {
        this.blockSweep = sweep;
    }

    /// T-0587: the sweep, for a read-back's installer.
    ///
    /// @return the sweep, or `null` if none is set
    public @Nullable BlockSweep blockSweep() {
        return blockSweep;
    }

    /// T-0523 (ADR 061, section 2): a shard's answer to a close. No order, no report. The execution
    /// listener (the settlement capture) is given it, to know where dates end; only a close ends a day
    /// for the order-entry sessions' numbers (T-0237), once for the last date it closed; and the
    /// day-closed listener is told of every answer, with its shard.
    private void routeDayClosed(final MatchingEvent event) {
        notifyExecution(event);
        final int shard = routedShard == OrderEntrySink.NO_SHARD ? 0 : routedShard;
        final Consumer<LocalDate> dayEnd = dayEndListener;
        if (dayEnd != null && DayClose.endsDay(event.execType()) && event.fillQuantity() > 0L) {
            dayEnd.accept(DayClose.toDate(event.fillQuantity()));
        }
        final DayClosedListener listener = dayClosedListener;
        if (listener != null) {
            listener.onDayClosed(shard, event);
        }
    }

    /// An order's event when the session layer holds no context for the order.
    private void routeWithoutContext(final MatchingEvent event, final int sessionId) {
        // T-0155: CANCELLED with no context is expected during mass-cancel
        // of disconnected sessions (context already removed) — keep DEBUG.
        // Anything else is a dropped client-visible event (ack/fill never
        // reaches the participant) and must be loud: the pre-T-0155 silent
        // DEBUG hid the OrderContextStore visibility race for months.
        if (event.execType() == ExecType.CANCELLED.wireValue()) {
            LOG.debug("No context for orderId={} — dropping CANCELLED event", event.orderId());
            // Still fire the CancelAll-gate decrement for disconnected sessions.
            pendingCancelAllRegistry.decrementBySessionId(sessionId);
        } else {
            LOG.warn("No context for orderId={} execType={} — dropping outbound event",
                    event.orderId(), event.execType());
        }
        if (gtdExpiryMonitor != null) {
            gtdExpiryMonitor.onEvent(event, null);
        }
        final BlockSweep sweep = blockSweep;
        if (sweep != null) {
            sweep.onEvent(event, null);
        }
        // T-0271: an execution of an order whose context is released (a late bust) still counts.
        notifyExecution(event);
        fireDownstream(event);
    }

    /// An order's event, applied to its context and reported to its session.
    private void routeOrderEvent(final MatchingEvent event, final MutableOrderContext ctx, final int sessionId) {
        OrderEntrySink sink = routedSink(event, ctx, sessionId);

        // T-0230: the confirmation of the cancel the expiry monitor sent is the order's expiry.
        final GtdExpiryMonitor gtd = gtdExpiryMonitor;
        final MatchingEvent reported = expiryOrEvent(event, ctx, gtd);

        // T-0246: before the report goes out, so that a fill a participant has been told of is
        // one the listener has been given.
        notifyExecution(event);

        // The event's changes to the order's context are made whether or not the participant is
        // logged on.
        final boolean reportable = execReportBuilder.fill(reported, ctx, 0, reportView, true);
        // T-0286: the terms a confirmed replace gave the order are recorded, for a restart.
        if (reportable && event.execType() == ExecType.REPLACE.wireValue()) {
            orderContextStore.replaced(ctx);
        }
        // T-0378: the request this event answered; its end is recorded once the report is sent
        // (below), so a restart before then answers it again.
        final String resolved = execReportBuilder.resolvedRequest();
        // T-0271: a closed order's context is kept for the retention, then released.
        if (event.execType() == ExecType.FILL.wireValue() || ctx.closedStatus() != 0) {
            orderContextStore.closed(ctx, RealTime.millis());
        }
        try {
            if (!keptForLogon(event, ctx, sessionId, reportable)) {
                if (sink != null && sink.isLive()) {
                    reportLive(event, ctx, sink, reportable);
                } else {
                    reportOffline(event, ctx, sessionId, reportable, sink);
                }
            }
        } finally {
            // T-0378: once the report is sent or held offline (also if it threw: the records then
            // match the context, which has let the request go).
            if (resolved != null) {
                orderContextStore.requestEnded(ctx.orderId(), resolved, false);
            }
        }
        if (gtd != null) {
            gtd.onEvent(event, ctx);
        }
        sweepOnEvent(event, ctx);
        fireDownstream(reported);
    }

    /// T-0587 (ADR 059, section 3): the sweep follows the order; at its acceptance (its first
    /// report, at this record of its shard) it is cancelled if the shard held its target blocked from
    /// an earlier record.
    private void sweepOnEvent(final MatchingEvent event, final MutableOrderContext ctx) {
        final BlockSweep sweep = blockSweep;
        if (sweep == null) {
            return;
        }
        sweep.onEvent(event, ctx);
        if (event.execType() == ExecType.NEW.wireValue()) {
            sweep.onAccepted(ctx, routedShard == OrderEntrySink.NO_SHARD ? 0 : routedShard,
                    Math.max(0L, routedPosition));
        }
    }

    /// T-0148 / ADR-020 fallback: the orderId-encoded sessionId is stale after a session-layer
    /// restart. Two failure shapes:
    ///   - the stale id resolves to NO live session (drop), or
    ///   - it COLLIDES with a different participant's live session
    ///     that received the recycled id post-restart (misroute).
    /// The owning participant's CompID is restart-stable; verify identity and re-resolve through
    /// it when the id lookup is missing or owned by someone else.
    private @Nullable OrderEntrySink routedSink(final MatchingEvent event, final MutableOrderContext ctx,
            final int sessionId) {
        OrderEntrySink sink = sinkById.apply(sessionId);
        String owner = ctx.senderCompID();
        if (owner == null || (sink != null && owner.equals(sink.participantCompId()))) {
            return sink;
        }
        OrderEntrySink byCompId = sinkByParticipant.apply(owner);
        if (byCompId != null) {
            LOG.info("ADR-020 fallback route: orderId={} staleSessionId={} -> compId={}",
                    event.orderId(), sessionId, owner);
        } else if (sink != null) {
            LOG.warn("ADR-020: orderId={} staleSessionId={} owned by '{}' but id maps to "
                    + "'{}' and owner is offline — not delivering to the wrong session",
                    event.orderId(), sessionId, owner,
                    sink.participantCompId());
        }
        return byCompId;
    }

    /// T-0230: a `Cancelled` event that confirms the expiry monitor's cancel, seen as `Expired`;
    /// otherwise the event itself. (Not while the participant's own cancel or replace is pending:
    /// that request is answered as what it is, and the expiry cancel then finds no order.)
    private MatchingEvent expiryOrEvent(final MatchingEvent event, final MutableOrderContext ctx,
            final @Nullable GtdExpiryMonitor gtd) {
        return gtd != null && event.execType() == ExecType.CANCELLED.wireValue()
                && ctx.pendingRequest() == null && gtd.isExpiring(event.orderId())
                ? expiredView.of(event) : event;
    }

    /// Reports an order's event to its logged-on session.
    private void reportLive(final MatchingEvent event, final MutableOrderContext ctx, final OrderEntrySink sink,
            final boolean reportable) {
        if (reportable) {
            // T-0152: all FIX sends serialize through SessionOutboundWriter (inside the sender).
            long pos = sink.report(reportView, false, routedShard, routedPosition);
            final WaitingReports w = waiting;
            if (w != null) {
                // T-0513: a report that the session did not take waits for its next Logon.
                taken(w, ctx.senderCompID(), routedShard, routedPosition, pos, sink);
            } else if (pos < 0L) {
                reportToOfflineAfterFailure(ctx, sink, pos);
            }
        }
        // T-0041 — after the per-order ER=4 is on the wire, record the
        // confirmation. Under CONFIRMED semantics the acceptor emits
        // the deferred 35=r once the mass-cancel completes (no-op under
        // DISPATCHED, or when this orderId is not part of a mass-cancel).
        if (event.execType() == ExecType.CANCELLED.wireValue()) {
            massCancelConfirmationSink.recordMassCancelConfirmation(event.orderId());
        }
    }

    /// ADR 045: a report not sent is not lost. A back-pressured send was already retried; a session
    /// that has just disconnected sends no more, and the report goes to its session held offline,
    /// for the participant's resend request.
    private void reportToOfflineAfterFailure(final MutableOrderContext ctx, final OrderEntrySink sink,
            final long pos) {
        final OrderEntrySink away = offlineSinkOf(ctx.senderCompID());
        // The live and the offline session are told apart by identity: the same
        // Artio Session object is the same session.
        final long offline = away != null && !away.sameSessionAs(sink)
                ? away.report(reportView, false, routedShard, routedPosition) : pos;
        if (offline < 0L) {
            LOG.warn("Execution report not sent rc={} session={}", pos, sink);
        }
    }

    /// T-0237: the participant is logged off. The report goes to its session held offline: Artio
    /// numbers it there and keeps it for the participant's resend request. Feature 042: a session
    /// whose sink is not live keeps it itself.
    private void reportOffline(final MatchingEvent event, final MutableOrderContext ctx, final int sessionId,
            final boolean reportable, final @Nullable OrderEntrySink notLive) {
        final WaitingReports w = waiting;
        final OrderEntrySink away = !reportable ? null
                : notLive != null ? notLive : w != null ? null : offlineSinkOf(ctx.senderCompID());
        if (away != null) {
            long pos = away.report(reportView, false, routedShard, routedPosition);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on an offline ER rc={} session={}", pos, away);
            }
        } else if (w != null && reportable) {
            // T-0513: the session was on and has no connection any more: the report waits.
            w.sent(ctx.senderCompID(), routedShard, routedPosition, false);
        }
        if (event.execType() == ExecType.CANCELLED.wireValue()) {
            // Session disconnected; if this is a CancelAll-driven cancel,
            // clear the pending gate so the participant can reconnect.
            // T-0148: prefer the restart-stable participant CompID — for
            // recovered orders the encoded sessionId predates the gate's
            // registration and would never match.
            releaseCancelAllGate(ctx, sessionId);
        }
    }

    /// T-0513 (ADR 056, section 5): on a matching cluster, a report of a session that is not on is
    /// not sent now. A session that is off is owed it (its next Logon fetches it from a replica),
    /// and a session whose Logon is on its way has it held, to be sent after its tail.
    ///
    /// @return whether the report was dealt with here
    private boolean keptForLogon(final MatchingEvent event, final MutableOrderContext ctx, final int sessionId,
            final boolean reportable) {
        final WaitingReports w = waiting;
        final String compId = ctx.senderCompID();
        if (w == null || !reportable || compId == null) {
            return false;
        }
        final WaitingReports.Now now = w.now(compId);
        if (now == WaitingReports.Now.NOT_SENT) {
            notSent(event, ctx, sessionId);
            return true;
        }
        if (now == WaitingReports.Now.HOLD) {
            w.hold(compId, routedShard, routedPosition, reportView.copy(),
                    event.execType() == ExecType.CANCELLED.wireValue() ? event.orderId() : 0L);
            // A cancel of the participant's cancel on disconnect counts against its CancelAll gate
            // now, held or not: the Logon that is on its way is refused at its registration while
            // the gate is closed, and no later cancel would open it.
            notSent(event, ctx, sessionId);
            return true;
        }
        return false;
    }

    /// T-0513: a report that is not sent now. A cancel still counts against the participant's
    /// CancelAll gate, as one of a logged-off participant's order does.
    private void notSent(final MatchingEvent event, final MutableOrderContext ctx, final int sessionId) {
        if (event.execType() == ExecType.CANCELLED.wireValue()) {
            releaseCancelAllGate(ctx, sessionId);
        }
    }

    /// Counts a cancel of a logged-off participant's order against its CancelAll gate, by its
    /// restart-stable CompID when known (T-0148), else by the order's session id.
    private void releaseCancelAllGate(final MutableOrderContext ctx, final int sessionId) {
        if (ctx.senderCompID() != null) {
            pendingCancelAllRegistry.decrementByParticipant(ctx.senderCompID());
        } else {
            pendingCancelAllRegistry.decrementBySessionId(sessionId);
        }
    }

    /// T-0246: sets a listener given, on this poller's thread, every event of an order (fills,
    /// busts and corrections among them), before the event is reported to the order's session;
    /// T-0271: also those of an order whose context the session layer no longer keeps; T-0247: and
    /// each `EOD_CUT` marker. The event is only valid during the call, and the listener must not
    /// block.
    ///
    /// @param listener the listener, or `null` for none
    @SuppressWarnings("unchecked")
    public synchronized void setExecutionListener(final @Nullable Consumer<MatchingEvent> listener) {
        executionListeners = listener != null ? new Consumer[] {listener} : new Consumer[0];
    }

    /// T-0307: adds a listener given what [#setExecutionListener] describes, besides the others.
    ///
    /// @param listener the listener
    public synchronized void addExecutionListener(final Consumer<MatchingEvent> listener) {
        Consumer<MatchingEvent>[] current = executionListeners;
        Consumer<MatchingEvent>[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = listener;
        executionListeners = next;
    }

    /// The execution listeners.
    private void notifyExecution(final MatchingEvent event) {
        Consumer<MatchingEvent>[] listeners = executionListeners;
        for (int i = 0; i < listeners.length; i++) {
            listeners[i].accept(event);
        }
    }

    /// T-0238: sets a listener told, on this poller's thread, each time an instrument is reported
    /// `CLOSED` by the matching layer, or (T-0250) held halted at the end of its trading day. It
    /// must not block.
    ///
    /// @param listener the listener (it is given the instrument id), or `null` for none
    public void setInstrumentClosedListener(final @Nullable IntConsumer listener) {
        this.instrumentClosedListener = listener;
    }

    /// T-0230: sets the good-till-date expiry monitor this poller keeps informed of each order's
    /// events, and whose expiry cancels it reports as `Expired`.
    ///
    /// @param monitor the monitor, or `null` for none
    public void setGtdExpiryMonitor(final @Nullable GtdExpiryMonitor monitor) {
        this.gtdExpiryMonitor = monitor;
    }

    /// A `Cancelled` event seen as `Expired`: every other field is the event's own. One
    /// instance, reused on the poller thread.
    private static final class ExpiredView implements MatchingEvent {
        private @Nullable MatchingEvent event;

        ExpiredView of(final MatchingEvent eventArg) {
            this.event = eventArg;
            return this;
        }

        private MatchingEvent e() {
            return Objects.requireNonNull(event, "event");
        }

        @Override public int eventType() { return e().eventType(); }
        @Override public long orderId() { return e().orderId(); }
        @Override public int execType() { return ExecType.EXPIRED.wireValue(); }
        @Override public long fillPrice() { return e().fillPrice(); }
        @Override public long fillQuantity() { return e().fillQuantity(); }
        @Override public long leavesQuantity() { return e().leavesQuantity(); }
        @Override public long cumulativeQuantity() { return e().cumulativeQuantity(); }
        @Override public long eventSeqNo() { return e().eventSeqNo(); }
        @Override public long receiptTimestampNs() { return e().receiptTimestampNs(); }
        @Override public long executionTimestampNs() { return e().executionTimestampNs(); }
        @Override public String clOrdId() { return e().clOrdId(); }
        @Override public long fillId() { return e().fillId(); }
        @Override public int refusedCommandType() { return e().refusedCommandType(); }
        @Override public int refusalReason() { return e().refusalReason(); }
        @Override public long streamEventId() { return e().streamEventId(); }
        @Override public long logIncarnation() { return e().logIncarnation(); }
        @Override public int instrumentId() { return e().instrumentId(); }
        @Override public int side() { return e().side(); }
        @Override public int accountId() { return e().accountId(); }
        @Override public boolean isReplaceFill() { return e().isReplaceFill(); }
    }

    /// T-0219 — Handles the matching engine's refusal of a cancel or cancel/replace.
    ///
    /// - **A participant's request** (the order has a matching pending request): everything
    ///   accepting the request changed is put back (the order's `ClOrdID`, its peg and
    ///   `ExecInst` values, the exposure the replacement's pre-trade check added), and the
    ///   participant is answered with an `OrderCancelReject`.
    /// - **A cancel the venue generated** (mass cancel, cancel-on-disconnect, cancel-if-not-
    ///   best): the participant asked for nothing, so nothing is sent; the mass-cancel and
    ///   cancel-all bookkeeping is completed as for a confirmed cancel, so neither waits for
    ///   a confirmation that will not come.
    ///
    /// No execution report is sent and the order's exposure is not released: the order is
    /// exactly as it was.
    private void routeRefusal(final MatchingEvent event, final @Nullable MutableOrderContext ctx,
                              final int sessionId) {
        final long orderId = event.orderId();
        if (ctx == null) {
            refusalWithoutContext(orderId, sessionId);
            return;
        }
        if (!execReportBuilder.acceptOnce(event, 0)) {
            return;
        }
        final boolean cancelReplace = event.refusedCommandType() == CommandType.CANCEL_REPLACE.wireValue();
        final RefusalReason reason = RefusalReason.fromWire(event.refusalReason());
        OrderEntrySink sink = sinkFor(ctx, sessionId);
        MutableOrderContext.PendingRequest request = ctx.pendingRequest();
        if (request != null && request.cancelReplace() == cancelReplace) {
            answerRefusedRequest(ctx, request, cancelReplace, reason, sink);
            return;
        }
        // A cancel the venue generated for this order.
        final GtdExpiryMonitor gtd = gtdExpiryMonitor;
        if (gtd != null) {
            // T-0230: if it was the expiry cancel and the order is still open, it is tried again.
            gtd.onRefusal(orderId, reason != RefusalReason.ORDER_NOT_OPEN, ctx);
        }
        final BlockSweep sweep = blockSweep;
        if (sweep != null) {
            // T-0587: a sweep's cancel is sent again after the client's replace, or later.
            sweep.onRefusal(orderId, reason != RefusalReason.ORDER_NOT_OPEN, ctx);
        }
        if (sink != null && sink.isLive()) {
            massCancelConfirmationSink.recordMassCancelConfirmation(orderId);
        } else {
            releaseCancelAllGate(ctx, sessionId);
        }
    }

    /// A refusal of an order the session layer holds no context for.
    private void refusalWithoutContext(final long orderId, final int sessionId) {
        LOG.debug("No context for orderId={} — dropping refusal event", orderId);
        pendingCancelAllRegistry.decrementBySessionId(sessionId);
        if (gtdExpiryMonitor != null) {
            gtdExpiryMonitor.onRefusal(orderId, false, null);
        }
        final BlockSweep sweep = blockSweep;
        if (sweep != null) {
            sweep.onRefusal(orderId, false, null);
        }
    }

    /// A participant's refused request: everything accepting it changed is put back, and the
    /// participant is answered with an `OrderCancelReject`.
    private void answerRefusedRequest(final MutableOrderContext ctx, final MutableOrderContext.PendingRequest request,
            final boolean cancelReplace, final RefusalReason reason, final @Nullable OrderEntrySink sink) {
        final long orderId = ctx.orderId();
        if (exposureReleaseHandler != null) {
            exposureReleaseHandler.undoRequest(ctx, request);
        }
        // T-0378: the request's end is recorded once the refusal is answered (below), so a
        // restart before then answers it again.
        orderContextStore.restoreRefused(orderId, request);
        LOG.info("Matching refused {} orderId={} reason={}",
                cancelReplace ? "cancel/replace" : "cancel", orderId, reason);
        // T-0237: to the session held offline if the participant has logged off since.
        try {
            CancelRejects.fill(cancelRejectView, cancelReplace, CancelRejects.cxlRejReasonFor(reason), ctx,
                    request.requestClOrdId(), request.priorClOrdId(), CancelRejects.textFor(reason));
            final WaitingReports w = waiting;
            if (w != null) {
                rejectOnACluster(w, ctx.senderCompID(), sink);
            } else {
                final OrderEntrySink target = sink != null ? sink : offlineSinkOf(ctx.senderCompID());
                if (target != null && target.cancelReject(cancelRejectView, routedShard, routedPosition) < 0L) {
                    LOG.warn("Artio backpressure on cancel reject session={}", target);
                }
            }
        } finally {
            // Also if the answer threw: the records then match the context, which has let it go.
            orderContextStore.requestEnded(orderId, request.requestClOrdId(), true);
        }
        final BlockSweep sweep = blockSweep;
        if (sweep != null && cancelReplace) {
            sweep.onReplaceAnswered(orderId); // T-0587: a sweep's cancel that waited for it
        }
    }

    /// T-0513 (ADR 056, section 5): the cancel reject that [#cancelRejectView] holds, on a matching
    /// cluster: sent to a session that is on, held for one whose Logon is on its way, and left for
    /// the next tail of one that is off.
    private void rejectOnACluster(final WaitingReports w, final @Nullable String compId,
            final @Nullable OrderEntrySink sink) {
        final WaitingReports.Now now = w.now(compId);
        if (now == WaitingReports.Now.HOLD && compId != null) {
            w.holdReject(compId, routedShard, routedPosition, cancelRejectView.copy());
        } else if (now == WaitingReports.Now.SEND && sink != null) {
            taken(w, compId, routedShard, routedPosition,
                    sink.cancelReject(cancelRejectView, routedShard, routedPosition), sink);
        } else if (now == WaitingReports.Now.SEND) {
            // The session was on and has no connection any more: the reject waits.
            w.sent(compId, routedShard, routedPosition, false);
        }
    }

    /// Resolves the live session for an order: by the session id encoded in the order id, or
    /// (T-0148 / ADR-020) by the owning participant when that id is stale after a restart.
    private @Nullable OrderEntrySink sinkFor(final MutableOrderContext ctx, final int sessionId) {
        OrderEntrySink sink = sinkById.apply(sessionId);
        String owner = ctx.senderCompID();
        if (owner != null
                && (sink == null || !owner.equals(sink.participantCompId()))) {
            return sinkByParticipant.apply(owner);
        }
        return sink;
    }

    /// T-0237: the session held offline for a logged-off participant, or `null` if there is none.
    /// If the participant logged on while its held session was being looked for, its logged-on
    /// session (the same one, reattached).
    private @Nullable OrderEntrySink offlineSinkOf(final @Nullable String owner) {
        if (owner == null) {
            return null;
        }
        OrderEntrySink away = offlineSinks.apply(owner);
        return away != null ? away : sinkByParticipant.apply(owner);
    }

    /// T-0237: sets where the reports of a logged-off participant go: its session held offline
    /// ([OfflineSessions#sessionFor]), which may wait a moment for the session to be held.
    ///
    /// @param offlineSessionsArg the participant's offline session by its CompID, or `null` if none
    public void setOfflineSessions(final Function<String, @Nullable Session> offlineSessionsArg) {
        this.offlineSinks = compId -> fixSinks.of(offlineSessionsArg.apply(compId));
    }

    /// Feature 042: sets where the reports of a logged-off participant go, as sinks of any protocol,
    /// in place of [#setOfflineSessions].
    ///
    /// @param offlineSinksArg the sink of the participant's session held offline, or `null` if none
    public void setOfflineSinks(final Function<String, @Nullable OrderEntrySink> offlineSinksArg) {
        this.offlineSinks = offlineSinksArg;
    }

    /// T-0323: sets the cache this poller keeps up to date from matching's `BEST_PRICES` events,
    /// on this poller's thread (the cache's one writer).
    ///
    /// @param cache the session layer's best-price cache, or `null` for none
    public void setBestPriceCache(final @Nullable BestPriceCache cache) {
        this.bestPrices = cache;
    }

    /// T-0237: sets the listener told, on this poller's thread, of the end of each business day
    /// (each `EOD_CUT` marker, by its date): the daily sequence reset ([DailySequenceReset]). It
    /// must not block for long.
    ///
    /// @param listener the listener, or `null` for none
    public void setDayEndListener(final @Nullable Consumer<LocalDate> listener) {
        this.dayEndListener = listener;
    }

    private void fireDownstream(final MatchingEvent event) {
        if (dropCopyPairer != null) {
            // T-0606 (ADR 064, section 5): off a cluster, every fill reaches this one gateway.
            dropCopyPairer.onEvent(event, DropCopyPairer.NO_SHARD, 0L, 0L);
        }
        if (exposureReleaseHandler != null) {
            exposureReleaseHandler.onEvent(event);
        }
        if (positionFillHandler != null) {
            positionFillHandler.onEvent(event);
        }
    }

    /// PHASE_CHANGE decoding — encoding matches
    /// `InstrumentProcessor.emitPhaseChange` and the QFJ-side
    /// `SessionResponsePoller#handlePhaseChange`.
    private void handlePhaseChange(final MatchingEvent event) {
        if (sessionTradingStateCache == null) {
            return;
        }
        int instrumentId = (int) (event.orderId() & 0xFFFF_FFFFL);
        int stateOrdinal = event.execType();
        int subPhaseOrdinal = (int) event.fillPrice();
        long deadlineNanos = event.fillQuantity();
        long transitionNanos = event.executionTimestampNs();
        TradingState state = TradingState.fromWireValue(stateOrdinal);
        if (state == null) {
            LOG.warn("PHASE_CHANGE invalid TradingState wire value {}", stateOrdinal);
            return;
        }
        AuctionSubPhase subPhase = AuctionSubPhase.fromWireValue(subPhaseOrdinal);
        if (subPhase == null) {
            LOG.warn("PHASE_CHANGE invalid AuctionSubPhase wire value {}", subPhaseOrdinal);
            return;
        }
        sessionTradingStateCache.updateFromPhaseChange(
                instrumentId, state, subPhase, deadlineNanos, transitionNanos);
        // T-0190: an admin transition's token (leavesQuantity) tells its waiting handler this
        // PHASE_CHANGE — and every earlier one — has been applied.
        if (event.leavesQuantity() > 0) {
            sessionTradingStateCache.recordTransitionToken(instrumentId, event.leavesQuantity());
        }
        // T-0242 (F-004 Rule TIF-2): the instrument closed. Its good-till-date orders due before its
        // next open end with the trading day. Done here, in the session layer, whichever process
        // the schedule runs in. T-0250 (F-016 Rule PH-9): so does the day of an instrument held
        // halted or suspended at the end of its trading day; it stays halted.
        boolean dayEnded = state == TradingState.CLOSED
                || event.cumulativeQuantity() == MatchingEvent.PHASE_CHANGE_TRADING_DAY_ENDED;
        final GtdExpiryMonitor gtd = gtdExpiryMonitor;
        if (gtd != null && dayEnded) {
            gtd.onInstrumentClosed(instrumentId);
        }
        // T-0238: whoever else acts on an instrument's close (the end-of-day run).
        final IntConsumer closed = instrumentClosedListener;
        if (closed != null && dayEnded) {
            closed.accept(instrumentId);
        }
    }
}
