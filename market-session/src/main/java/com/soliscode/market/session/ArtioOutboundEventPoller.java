package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongPredicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.RealTime;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.OeOutboundSender;

import uk.co.real_logic.artio.session.Session;

/// Artio replacement for the former QFJ `SessionResponsePoller`. T-0129 slice 4c2b.
///
/// Background daemon thread that drains [MatchingEvent] responses from the
/// shared outbound transport, fills an execution-report view via
/// [ArtioExecutionReportBuilder], and sends each ER — encoded by the order-entry
/// dialect plugin (F-040) through [OeOutboundSender] — on the originating Artio
/// [Session] resolved via [ArtioMarketAcceptor#idToSessionMap].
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

    private static final Logger LOG = LoggerFactory.getLogger(ArtioOutboundEventPoller.class);
    /// T-0271: how often the closed-order retention is applied.
    private static final long EXPIRY_INTERVAL_MILLIS = 100L;

    private final Transport<MatchingCommand, MatchingEvent> sharedTransport;
    private final OrderContextStore orderContextStore;
    private final ArtioExecutionReportBuilder execReportBuilder;
    private final Map<Integer, Session> idToSessionMap;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    private final @Nullable TradePairingCoordinator tradePairingCoordinator;
    private final @Nullable ExposureReleaseHandler exposureReleaseHandler;
    private final @Nullable PositionFillHandler positionFillHandler;
    private final @Nullable SessionTradingStateCache sessionTradingStateCache;
    /// T-0041 — sink for per-order Cancel (ER=4) confirmations under
    /// `CONFIRMED` mass-cancel semantics. The acceptor emits the deferred
    /// 35=r once a mass-cancel's confirmations are complete.
    private final ArtioMarketAcceptor massCancelConfirmationSink;
    /// T-0148 / ADR-020 — restart-stable fallback: participant CompID ->
    /// live Session, consulted when the orderId-encoded sessionId
    /// resolves to no live session (recovered orders after a session-
    /// layer restart carry the pre-restart id).
    private final Function<String, @Nullable Session> sessionByParticipant;

    /// F-040: encodes (through the order-entry dialect plugin), frames and sends each report.
    private final OeOutboundSender oeSender;
    /// Reusable report view; owned by the poll thread.
    private final MutableOeExecReportView reportView = new MutableOeExecReportView();
    /// T-0230: see [#setGtdExpiryMonitor].
    private volatile @Nullable GtdExpiryMonitor gtdExpiryMonitor;
    private volatile @Nullable IntConsumer instrumentClosedListener;
    private volatile @Nullable Consumer<MatchingEvent> executionListener;
    /// T-0237: the sessions held offline, by participant; none until wired.
    private volatile Function<String, @Nullable Session> offlineSessions = compId -> null;
    private volatile @Nullable Consumer<LocalDate> dayEndListener;
    private final ExpiredView expiredView = new ExpiredView();
    /// Reusable cancel-reject view (T-0219); owned by the poll thread.
    private final MutableOeCancelRejectView cancelRejectView = new MutableOeCancelRejectView();

    private volatile boolean running = true;
    private volatile boolean paused;
    private @Nullable Thread thread;
    /// T-0269 (ADR 043): this process's part in the session replication.
    private volatile ReplicaRouting routing = ReplicaRouting.ACTIVE;
    /// T-0269: records the events reported, for the spare.
    private volatile SessionJournal journal = SessionJournal.NONE;
    /// T-0269: a spare that took over keeps here the events of its predecessor's orders it has no
    /// context for; `null` elsewhere.
    private volatile @Nullable OrphanOrders orphans;
    /// T-0269: a predecessor's order, by its order id; consulted with [#orphans].
    private volatile LongPredicate predecessorOrder = orderId -> false;
    /// An event [#routing] has not admitted yet; offered again before the transport is polled.
    private @Nullable MatchingEvent held;

    /// Creates the poller with all collaborators.
    ///
    /// @param sharedTransportArg          outbound matching-event transport to drain
    /// @param orderContextStoreArg        store resolving orderId → ctx for ER build
    /// @param execReportBuilderArg        Artio ER encoder builder
    /// @param idToSessionMapArg           live `intSessionId` → Artio [Session]
    ///                                    (sourced from [ArtioMarketAcceptor])
    /// @param pendingCancelAllRegistryArg pending-CancelAll gate
    /// @param tradePairingCoordinatorArg  drop-copy pairing (nullable)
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
            final @Nullable TradePairingCoordinator tradePairingCoordinatorArg,
            final @Nullable ExposureReleaseHandler exposureReleaseHandlerArg,
            final @Nullable PositionFillHandler positionFillHandlerArg,
            final @Nullable SessionTradingStateCache sessionTradingStateCacheArg,
            final ArtioMarketAcceptor massCancelConfirmationSinkArg,
            final Function<String, @Nullable Session> sessionByParticipantArg,
            final OeOutboundSender oeSenderArg) {
        this.oeSender = oeSenderArg;
        this.sharedTransport = sharedTransportArg;
        this.orderContextStore = orderContextStoreArg;
        this.execReportBuilder = execReportBuilderArg;
        this.idToSessionMap = idToSessionMapArg;
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.tradePairingCoordinator = tradePairingCoordinatorArg;
        this.exposureReleaseHandler = exposureReleaseHandlerArg;
        this.positionFillHandler = positionFillHandlerArg;
        this.sessionTradingStateCache = sessionTradingStateCacheArg;
        if (sessionTradingStateCacheArg != null) {
            sessionTradingStateCacheArg.attachPhaseChangeFeed();
        }
        this.massCancelConfirmationSink = massCancelConfirmationSinkArg;
        this.sessionByParticipant = sessionByParticipantArg;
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
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        LOG.info("ArtioOutboundEventPoller stopped");
    }

    /// T-0269 (ADR 043): sets how events are routed: as the active, following it (a spare), or
    /// taken over.
    ///
    /// @param routingArg the routing
    public void setRouting(final ReplicaRouting routingArg) {
        this.routing = routingArg;
    }

    /// T-0269: sets what records the events reported, for the spare.
    ///
    /// @param journalArg the record
    public void setJournal(final SessionJournal journalArg) {
        this.journal = journalArg;
    }

    /// T-0269: a spare that takes over keeps the events of its predecessor's orders it has no
    /// context for in `orphansArg`, until the participant sends the order again.
    ///
    /// @param orphansArg the kept orders
    /// @param predecessorOrderArg whether an order id is one the predecessor issued
    public void setOrphans(final OrphanOrders orphansArg, final LongPredicate predecessorOrderArg) {
        this.predecessorOrder = predecessorOrderArg;
        this.orphans = orphansArg;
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
                    final OrphanOrders kept = orphans;
                    if (kept != null && kept.expire(now)) {
                        orphans = null;
                    }
                }
                if (paused) {
                    idler.idle(0);
                    continue;
                }
                final ReplicaRouting r = routing;
                MatchingEvent event = held != null ? held : sharedTransport.poll();
                if (event != null) {
                    if (!r.admit(event)) {
                        // T-0269: a spare holds what its active has not reported yet.
                        held = event;
                        r.onPolled();
                        idler.idle(0);
                        continue;
                    }
                    held = null;
                    route(event);
                    final long streamEventId = event.streamEventId();
                    if (streamEventId != 0L) {
                        journal.onRouted(streamEventId);
                    }
                    r.onPolled();
                    idler.idle(1);
                } else {
                    routeReleasedOrphans();
                    r.onPolled();
                    idler.idle(0);
                }
            } catch (RuntimeException e) {
                LOG.warn("Error processing outbound event", e);
            }
        }
    }

    /// T-0269: reports the events of the predecessor's orders whose resends have arrived.
    private void routeReleasedOrphans() {
        final OrphanOrders kept = orphans;
        if (kept == null) {
            return;
        }
        for (MatchingEvent event : kept.takeReleased()) {
            route(event);
        }
    }

    /// Package-private for direct unit-test access without spinning the
    /// poll thread.
    void route(final MatchingEvent event) {
        // Feature 035 / TD-20 — PHASE_CHANGE updates the session-side cache
        // (decoder pattern lifted from SessionResponsePoller#handlePhaseChange).
        if (event.eventType() == EventType.PHASE_CHANGE.wireValue()) {
            handlePhaseChange(event);
            return;
        }
        if (event.eventType() == EventType.EOD_CUT.wireValue()) {
            // T-0247: the end of a business day. No order, no report: the execution listener (the
            // settlement capture) is given it, to know where the day ends.
            final Consumer<MatchingEvent> executions = executionListener;
            if (executions != null && !routing.following()) {
                executions.accept(event);
            }
            // T-0237: the order-entry sessions' numbers start again for the next day.
            final Consumer<LocalDate> dayEnd = dayEndListener;
            if (dayEnd != null && !routing.following()) {
                final long date = event.fillPrice();
                dayEnd.accept(LocalDate.of((int) (date / 10_000L), (int) (date / 100L % 100L), (int) (date % 100L)));
            }
            return;
        }

        int sessionId = (int) (event.orderId() >>> 48);
        Session session = idToSessionMap.get(sessionId);

        MutableOrderContext ctx = orderContextStore.get(event.orderId());
        final boolean following = routing.following();
        final OrphanOrders kept = orphans;
        if (kept != null && !following) {
            // T-0269: the events of claimed orders go first, in their order; then an order of the
            // replaced process this spare has no context for is kept until the participant sends it
            // again (OrphanOrders).
            routeReleasedOrphans();
            if (kept.offer(event, ctx != null, predecessorOrder.test(event.orderId()))) {
                return;
            }
            if (routing.uncertain(event)) {
                kept.applied(event.clOrdId());
            }
        }
        if (event.isRequestRefusal()) {
            // T-0219: a refused cancel or cancel/replace. Nothing happened to the order.
            routeRefusal(event, ctx, sessionId);
            return;
        }
        if (ctx == null && following) {
            // T-0269: a spare has the contexts of the orders its active reported; nothing else to do.
            LOG.debug("Following: no context for orderId={}", event.orderId());
            return;
        }
        if (ctx == null) {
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
            // T-0271: an execution of an order whose context is released (a late bust) still counts.
            final Consumer<MatchingEvent> late = executionListener;
            if (late != null) {
                late.accept(event);
            }
            fireDownstream(event);
            return;
        }

        // T-0148 / ADR-020 fallback: the orderId-encoded sessionId is
        // stale after a session-layer restart. Two failure shapes:
        //   - the stale id resolves to NO live session (drop), or
        //   - it COLLIDES with a different participant's live session
        //     that received the recycled id post-restart (misroute).
        // The owning participant's CompID is restart-stable; verify
        // identity and re-resolve through it when the id lookup is
        // missing or owned by someone else.
        String owner = ctx.senderCompID();
        if (owner != null
                && (session == null
                    || !owner.equals(session.compositeKey().remoteCompId()))) {
            Session byCompId = sessionByParticipant.apply(owner);
            if (byCompId != null) {
                LOG.info("ADR-020 fallback route: orderId={} staleSessionId={} -> compId={}",
                        event.orderId(), sessionId, owner);
            } else if (session != null) {
                LOG.warn("ADR-020: orderId={} staleSessionId={} owned by '{}' but id maps to "
                        + "'{}' and owner is offline — not delivering to the wrong session",
                        event.orderId(), sessionId, owner,
                        session.compositeKey().remoteCompId());
            }
            session = byCompId;
        }

        // T-0230: the confirmation of the cancel the expiry monitor sent is the order's expiry.
        final GtdExpiryMonitor gtd = gtdExpiryMonitor;
        // (Not while the participant's own cancel or replace is pending: that request is answered
        // as what it is, and the expiry cancel then finds no order.)
        final MatchingEvent reported = gtd != null && event.execType() == ExecType.CANCELLED.wireValue()
                && ctx.pendingRequest() == null && gtd.isExpiring(event.orderId())
                ? expiredView.of(event) : event;

        // T-0246: before the report goes out, so that a fill a participant has been told of is
        // one the listener has been given.
        final Consumer<MatchingEvent> executions = executionListener;
        if (executions != null && !following) {
            executions.accept(event);
        }

        // T-0269: the event's changes to the order's context are made whether or not the participant
        // is logged on (a spare following its active makes the same ones, with no session).
        final boolean reportable = execReportBuilder.fill(reported, ctx, 0, reportView);
        // T-0271: a closed order's context is kept for the retention, then released.
        if (event.execType() == ExecType.FILL.wireValue() || ctx.closedStatus() != 0) {
            orderContextStore.closed(ctx, RealTime.millis());
        }
        if (following) {
            return;
        }
        if (session != null) {
            if (reportable) {
                // T-0152: all sends serialize through SessionOutboundWriter (inside the sender).
                long pos = oeSender.sendExecutionReport(session, reportView, routing.uncertain(event));
                if (pos < 0L) {
                    LOG.warn("Artio backpressure on outbound ER rc={} session={}",
                            pos, session.compositeKey());
                }
            }
            // T-0041 — after the per-order ER=4 is on the wire, record the
            // confirmation. Under CONFIRMED semantics the acceptor emits
            // the deferred 35=r once the mass-cancel completes (no-op under
            // DISPATCHED, or when this orderId is not part of a mass-cancel).
            if (event.execType() == ExecType.CANCELLED.wireValue()) {
                massCancelConfirmationSink.recordMassCancelConfirmation(event.orderId());
            }
        } else {
            // T-0237: the participant is logged off. The report goes to its session held offline:
            // Artio numbers it there and keeps it for the participant's resend request.
            final Session away = reportable ? offlineSessionOf(ctx.senderCompID()) : null;
            if (away != null) {
                long pos = oeSender.sendExecutionReport(away, reportView, routing.uncertain(event));
                if (pos < 0L) {
                    LOG.warn("Artio backpressure on an offline ER rc={} session={}", pos, away.compositeKey());
                }
            }
            if (event.execType() == ExecType.CANCELLED.wireValue()) {
                // Session disconnected; if this is a CancelAll-driven cancel,
                // clear the pending gate so the participant can reconnect.
                // T-0148: prefer the restart-stable participant CompID — for
                // recovered orders the encoded sessionId predates the gate's
                // registration and would never match.
                if (ctx.senderCompID() != null) {
                    pendingCancelAllRegistry.decrementByParticipant(ctx.senderCompID());
                } else {
                    pendingCancelAllRegistry.decrementBySessionId(sessionId);
                }
            }
        }

        if (gtd != null) {
            gtd.onEvent(event, ctx);
        }
        fireDownstream(reported);
    }

    /// T-0246: sets a listener given, on this poller's thread, every event of an order (fills,
    /// busts and corrections among them), before the event is reported to the order's session;
    /// T-0271: also those of an order whose context the session layer no longer keeps; T-0247: and
    /// each `EOD_CUT` marker. The event is only valid during the call, and the listener must not
    /// block.
    ///
    /// @param listener the listener, or `null` for none
    public void setExecutionListener(final @Nullable Consumer<MatchingEvent> listener) {
        this.executionListener = listener;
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
        @Override public int instrumentId() { return e().instrumentId(); }
        @Override public int side() { return e().side(); }
        @Override public int accountId() { return e().accountId(); }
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
        if (ctx == null && routing.following()) {
            return;
        }
        if (ctx == null) {
            LOG.debug("No context for orderId={} — dropping refusal event", orderId);
            pendingCancelAllRegistry.decrementBySessionId(sessionId);
            if (gtdExpiryMonitor != null) {
                gtdExpiryMonitor.onRefusal(orderId, false, null);
            }
            return;
        }
        if (!execReportBuilder.acceptOnce(event, 0)) {
            return;
        }
        final boolean cancelReplace = event.refusedCommandType() == CommandType.CANCEL_REPLACE.wireValue();
        final RefusalReason reason = RefusalReason.fromWire(event.refusalReason());
        if (routing.following()) {
            // T-0269: a spare puts the order's context back as its active does, and sends nothing.
            MutableOrderContext.PendingRequest pending = ctx.pendingRequest();
            if (pending != null && pending.cancelReplace() == cancelReplace) {
                orderContextStore.restoreAfterRefusal(orderId, pending);
            }
            return;
        }
        Session session = sessionFor(ctx, sessionId);
        MutableOrderContext.PendingRequest request = ctx.pendingRequest();
        if (request != null && request.cancelReplace() == cancelReplace) {
            if (exposureReleaseHandler != null) {
                exposureReleaseHandler.undoRequest(ctx, request);
            }
            orderContextStore.restoreAfterRefusal(orderId, request);
            LOG.info("Matching refused {} orderId={} reason={}",
                    cancelReplace ? "cancel/replace" : "cancel", orderId, reason);
            // T-0237: to the session held offline if the participant has logged off since.
            final Session target = session != null ? session : offlineSessionOf(ctx.senderCompID());
            if (target != null) {
                CancelRejects.fill(cancelRejectView, cancelReplace, CancelRejects.cxlRejReasonFor(reason), ctx,
                        request.requestClOrdId(), request.priorClOrdId(), CancelRejects.textFor(reason));
                long pos = oeSender.sendOrderCancelReject(target, cancelRejectView);
                if (pos < 0L) {
                    LOG.warn("Artio backpressure on cancel reject rc={} session={}", pos, target.compositeKey());
                }
            }
            return;
        }
        // A cancel the venue generated for this order.
        final GtdExpiryMonitor gtd = gtdExpiryMonitor;
        if (gtd != null) {
            // T-0230: if it was the expiry cancel and the order is still open, it is tried again.
            gtd.onRefusal(orderId, reason != RefusalReason.ORDER_NOT_OPEN, ctx);
        }
        if (session != null) {
            massCancelConfirmationSink.recordMassCancelConfirmation(orderId);
        } else if (ctx.senderCompID() != null) {
            pendingCancelAllRegistry.decrementByParticipant(ctx.senderCompID());
        } else {
            pendingCancelAllRegistry.decrementBySessionId(sessionId);
        }
    }

    /// Resolves the live session for an order: by the session id encoded in the order id, or
    /// (T-0148 / ADR-020) by the owning participant when that id is stale after a restart.
    private @Nullable Session sessionFor(final MutableOrderContext ctx, final int sessionId) {
        Session session = idToSessionMap.get(sessionId);
        String owner = ctx.senderCompID();
        if (owner != null
                && (session == null || !owner.equals(session.compositeKey().remoteCompId()))) {
            return sessionByParticipant.apply(owner);
        }
        return session;
    }

    /// T-0237: the session held offline for a logged-off participant, or `null` if there is none.
    /// If the participant logged on while its held session was being looked for, its logged-on
    /// session (the same one, reattached).
    private @Nullable Session offlineSessionOf(final @Nullable String owner) {
        if (owner == null) {
            return null;
        }
        Session away = offlineSessions.apply(owner);
        return away != null ? away : sessionByParticipant.apply(owner);
    }

    /// T-0237: sets where the reports of a logged-off participant go: its session held offline
    /// ([OfflineSessions#sessionFor]), which may wait a moment for the session to be held.
    ///
    /// @param offlineSessionsArg the participant's offline session by its CompID, or `null` if none
    public void setOfflineSessions(final Function<String, @Nullable Session> offlineSessionsArg) {
        this.offlineSessions = offlineSessionsArg;
    }

    /// T-0237: sets the listener told, on this poller's thread, of the end of each business day
    /// (each `EOD_CUT` marker, by its date): the daily sequence reset ([DailySequenceReset]). Not
    /// told on a spare following its active. It must not block for long.
    ///
    /// @param listener the listener, or `null` for none
    public void setDayEndListener(final @Nullable Consumer<LocalDate> listener) {
        this.dayEndListener = listener;
    }

    private void fireDownstream(final MatchingEvent event) {
        if (tradePairingCoordinator != null) {
            tradePairingCoordinator.onEvent(event);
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
        if (routing.following()) {
            return; // T-0269: a spare keeps the trading states; the day's end is its active's to act on
        }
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
