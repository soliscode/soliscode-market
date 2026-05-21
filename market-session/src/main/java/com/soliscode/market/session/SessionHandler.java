package com.soliscode.market.session;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.LatencyTaps;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.ParticipantIdWriter;
import com.soliscode.market.api.PriceReference;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.CatalogValue;
import com.soliscode.market.api.features.FeatureRejectText;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.session.features.SessionMsgTypeFeatureMap;

import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.UnsupportedMessageType;
import quickfix.field.AvgPx;
import quickfix.field.BusinessRejectReason;
import quickfix.field.ClOrdID;
import quickfix.field.CumQty;
import quickfix.field.CxlRejReason;
import quickfix.field.CxlRejResponseTo;
import quickfix.field.ExecID;
import quickfix.field.ExecType;
import quickfix.field.HandlInst;
import quickfix.field.LeavesQty;
import quickfix.field.MsgSeqNum;
import quickfix.field.MsgType;
import quickfix.field.OrdRejReason;
import quickfix.field.OrdStatus;
import quickfix.field.OrdType;
import quickfix.field.OrderID;
import quickfix.field.OrderQty;
import quickfix.field.OrigClOrdID;
import quickfix.field.Price;
import quickfix.field.RefMsgType;
import quickfix.field.RefSeqNum;
import quickfix.field.Side;
import quickfix.field.StopPx;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TimeInForce;
import quickfix.field.TransactTime;
import quickfix.fix44.BusinessMessageReject;
import quickfix.fix44.ExecutionReport;
import quickfix.fix44.OrderCancelReject;

/// Per-session QFJ callback handler. One instance per active FIX order-entry session.
///
/// Routes inbound FIX messages to `FIXTranslator`, drains the per-session outbound SPSC
/// queue, and forwards execution reports to the FIX client.
///
/// Thread safety: session thread (T1) only — no synchronization. The per-session SPSC queue
/// used for outbound events is safe for one producer (matching/sequencer thread) and one consumer
/// (this session thread).
public final class SessionHandler {

    private static final Logger log = LoggerFactory.getLogger(SessionHandler.class);
    private static final int DRAIN_BATCH_SIZE = 256;

    private final int sessionId;
    /// ADR 023 / T-0062: stable per-participant identifier (allocated
    /// from senderCompID via `ParticipantIdAllocator`). Embedded on
    /// every outbound `MatchingCommand` via [`FIXTranslator`][FIXTranslator]
    /// so the matching layer's `participantOrders` index keys orders on
    /// this stable identity rather than the volatile `sessionId`.
    /// Defaults to `0` for handlers built without a participantId
    /// (Topology A test paths or persistence-disabled deployments) —
    /// the matching layer then skips per-participant indexing.
    private final int participantId;
    private final SessionID fixSessionId;
    private final FIXTranslator translator;
    private final SessionDispatcher sessionDispatcher;
    private final OrderContextStore orderContextStore;
    private final @Nullable ExecutionReportBuilder execReportBuilder;
    private final BestPriceCache bestPriceCache;
    private final Transport<MatchingCommand, MatchingEvent> sessionTransport;
    private final MarketFeatureSet featureSet;
    private final OrderMassCancelReportBuilder massCancelReportBuilder
            = new OrderMassCancelReportBuilder();
    private final CancelOnDisconnectHandler.CancelAllCommandFactory cancelAllCommandFactory;
    private final MassCancelTotalAffectedSemantics massCancelSemantics;
    private final int massCancelConfirmationTimeoutSeconds;
    private final @Nullable ScheduledExecutorService massCancelTimeoutExecutor;
    private final PendingMassCancelRegistry pendingMassCancelRegistry =
            new PendingMassCancelRegistry();

    /// ADR 022 / T-0057: venue-wide allocator for the lower-48-bit
    /// counter portion of `orderId`. When non-null, `nextOrderId()`
    /// delegates to this allocator (Topology B/C with persistence
    /// enabled). When null, falls back to the per-handler `orderCounter`
    /// below (Topology A, no restart scenario, no collision concern).
    private final @Nullable OrderIdAllocator orderIdAllocator;

    /// Per-session monotonic order counter (lower 48 bits of orderId).
    /// Fallback for deployments without an `OrderIdAllocator` (Topology A).
    private long orderCounter = 0L;

    /// Rate-limit context — set at Logon, cleared at Logout.
    private @Nullable SessionRateLimitContext rateLimitCtx;

    /// Number of currently resting (non-terminal) orders for this session.
    private int restingOrderCount = 0;

    /// Constructs a per-session handler.
    ///
    /// Phase A.2 of `docs/implementation-gap-plan.md` removed the
    /// `TradeCaptureReportBuilder` and `DropCopyDispatcher`
    /// constructor parameters from this class — drop-copy
    /// aggressor/passive pairing is now performed by
    /// `TradePairingCoordinator`, invoked from
    /// `SessionResponsePoller`, so per-handler pending state is
    /// gone.
    ///
    /// Construction goes through [Builder] rather than a long
    /// positional constructor. `SessionHandler` is built once per
    /// FIX session at logon, off the allocation-sensitive critical
    /// path, so the small allocation overhead of the builder is not
    /// a concern.
    private SessionHandler(final Builder b) {
        this.sessionId = b.sessionId;
        this.participantId = b.participantId;
        this.fixSessionId = Objects.requireNonNull(
                b.fixSessionId, "fixSessionId");
        this.translator = Objects.requireNonNull(
                b.translator, "translator");
        this.sessionDispatcher = Objects.requireNonNull(
                b.sessionDispatcher, "sessionDispatcher");
        this.orderContextStore = Objects.requireNonNull(
                b.orderContextStore, "orderContextStore");
        this.execReportBuilder = b.execReportBuilder;
        this.bestPriceCache = Objects.requireNonNull(
                b.bestPriceCache, "bestPriceCache");
        this.sessionTransport = Objects.requireNonNull(
                b.sessionTransport, "sessionTransport");
        this.rateLimitCtx = b.rateLimitCtx;
        this.featureSet = Objects.requireNonNull(
                b.featureSet, "featureSet");
        this.cancelAllCommandFactory = Objects.requireNonNull(
                b.cancelAllCommandFactory, "cancelAllCommandFactory");
        this.massCancelSemantics = b.massCancelSemantics != null
                ? b.massCancelSemantics
                : MassCancelTotalAffectedSemantics.DISPATCHED;
        this.massCancelConfirmationTimeoutSeconds = b.massCancelConfirmationTimeoutSeconds > 0
                ? b.massCancelConfirmationTimeoutSeconds
                : 5;
        this.massCancelTimeoutExecutor = b.massCancelTimeoutExecutor;
        this.orderIdAllocator = b.orderIdAllocator;
        if (this.massCancelSemantics == MassCancelTotalAffectedSemantics.CONFIRMED
                && this.massCancelTimeoutExecutor == null) {
            throw new IllegalStateException(
                    "massCancelTimeoutExecutor is required when "
                            + "massCancelSemantics=CONFIRMED");
        }
        if (execReportBuilder != null) {
            execReportBuilder.setSessionRateLimitCtx(rateLimitCtx);
        }
    }

    /// Returns a new [Builder] for [SessionHandler]. The builder
    /// guarantees every required collaborator is supplied before
    /// `build()` returns; missing fields throw `NullPointerException`
    /// from the constructor's `requireNonNull` checks.
    ///
    /// @return a fresh builder instance
    public static Builder builder() {
        return new Builder();
    }

    /// Builder for [SessionHandler]. All setters return `this` for
    /// fluent chaining; the constructor enforces non-null required
    /// collaborators. Tests use [Builder] to assemble a handler
    /// without writing a 10-arg positional call.
    ///
    /// Required: every field except `execReportBuilder` and
    /// `rateLimitCtx`. Required fields are non-nullable in the
    /// constructed handler; the optional fields are typed as
    /// `@Nullable` and mirror the legacy positional constructor's
    /// nullable parameters.
    public static final class Builder {
        private int sessionId;
        private int participantId;
        private @Nullable SessionID fixSessionId;
        private @Nullable FIXTranslator translator;
        private @Nullable SessionDispatcher sessionDispatcher;
        private @Nullable OrderContextStore orderContextStore;
        private @Nullable ExecutionReportBuilder execReportBuilder;
        private @Nullable BestPriceCache bestPriceCache;
        private @Nullable Transport<MatchingCommand, MatchingEvent> sessionTransport;
        private @Nullable SessionRateLimitContext rateLimitCtx;
        private @Nullable MarketFeatureSet featureSet;
        private CancelOnDisconnectHandler.@Nullable CancelAllCommandFactory cancelAllCommandFactory;
        private @Nullable MassCancelTotalAffectedSemantics massCancelSemantics;
        private int massCancelConfirmationTimeoutSeconds;
        private @Nullable ScheduledExecutorService massCancelTimeoutExecutor;
        private @Nullable OrderIdAllocator orderIdAllocator;

        private Builder() {}

        /// Sets the integer session identifier (upper 16 bits of orderId).
        /// @param v session id
        /// @return this
        public Builder sessionId(final int v) { this.sessionId = v; return this; }

        /// ADR 023 / T-0062: sets the stable participantId (allocated
        /// from senderCompID via `ParticipantIdAllocator`). Defaults to
        /// `0` when not set; the matching layer then skips per-
        /// participant indexing for commands from this handler.
        ///
        /// @param v participant id
        /// @return this
        public Builder participantId(final int v) { this.participantId = v; return this; }

        /// Sets the QFJ [SessionID] for outbound message routing.
        /// @param v fix session id
        /// @return this
        public Builder fixSessionId(final SessionID v) { this.fixSessionId = v; return this; }

        /// Sets the [FIXTranslator] used to translate inbound D/F/G/q messages.
        /// @param v translator
        /// @return this
        public Builder translator(final FIXTranslator v) { this.translator = v; return this; }

        /// Sets the [SessionDispatcher] used to route matching commands.
        /// @param v dispatcher
        /// @return this
        public Builder sessionDispatcher(final SessionDispatcher v) {
            this.sessionDispatcher = v; return this;
        }

        /// Sets the [OrderContextStore] used to track per-order session context.
        /// @param v store
        /// @return this
        public Builder orderContextStore(final OrderContextStore v) {
            this.orderContextStore = v; return this;
        }

        /// Optional [ExecutionReportBuilder] for outbound 35=8 messages.
        /// May be `null` in tests that do not exercise the response path.
        ///
        /// @param v execution-report builder
        /// @return this
        public Builder execReportBuilder(final @Nullable ExecutionReportBuilder v) {
            this.execReportBuilder = v; return this;
        }

        /// Sets the [BestPriceCache] used by the handler for fills.
        /// @param v cache
        /// @return this
        public Builder bestPriceCache(final BestPriceCache v) {
            this.bestPriceCache = v; return this;
        }

        /// Sets the per-session transport (outbound event drain).
        /// @param v transport
        /// @return this
        public Builder sessionTransport(final Transport<MatchingCommand, MatchingEvent> v) {
            this.sessionTransport = v; return this;
        }

        /// Optional [SessionRateLimitContext]; `null` disables rate limiting.
        /// @param v rate-limit context
        /// @return this
        public Builder rateLimitCtx(final @Nullable SessionRateLimitContext v) {
            this.rateLimitCtx = v; return this;
        }

        /// Sets the resolved [MarketFeatureSet] (Feature 034).
        /// @param v feature set
        /// @return this
        public Builder featureSet(final MarketFeatureSet v) {
            this.featureSet = v; return this;
        }

        /// Sets the shared [CancelOnDisconnectHandler.CancelAllCommandFactory]
        /// used by [#handleMassCancel] for `MassCancelRequestType=7`.
        /// Required even when no test exercises mass-cancel — the
        /// constructor enforces non-null. Tests may pass a trivial
        /// lambda that returns any [MatchingCommand] when the per-all
        /// path is not exercised.
        ///
        /// @param v cancel-all factory
        /// @return this
        public Builder cancelAllCommandFactory(
                final CancelOnDisconnectHandler.CancelAllCommandFactory v) {
            this.cancelAllCommandFactory = v; return this;
        }

        /// Sets the [MassCancelTotalAffectedSemantics] used by
        /// [#handleMassCancel] to populate `TotalAffectedOrders`
        /// (tag 533) on the 35=r summary. Defaults to `DISPATCHED`
        /// when null — matches T-0029 shipped behaviour.
        ///
        /// @param v semantics policy
        /// @return this
        public Builder massCancelSemantics(final @Nullable MassCancelTotalAffectedSemantics v) {
            this.massCancelSemantics = v; return this;
        }

        /// Upper bound (seconds) on how long the deferred 35=r
        /// summary will wait for per-order ER=4 confirmations under
        /// `CONFIRMED` semantics. Values `<= 0` fall back to the
        /// 5-second default. Ignored under `DISPATCHED` /
        /// `REQUESTED`.
        ///
        /// @param v timeout seconds
        /// @return this
        public Builder massCancelConfirmationTimeoutSeconds(final int v) {
            this.massCancelConfirmationTimeoutSeconds = v; return this;
        }

        /// Sets the [java.util.concurrent.ScheduledExecutorService]
        /// used to fire timeout fallbacks under `CONFIRMED`
        /// semantics. Required when `massCancelSemantics ==
        /// CONFIRMED`; otherwise unused.
        ///
        /// @param v scheduler
        /// @return this
        public Builder massCancelTimeoutExecutor(
                final @Nullable ScheduledExecutorService v) {
            this.massCancelTimeoutExecutor = v; return this;
        }

        /// ADR 022 / T-0057: optional venue-wide allocator for the
        /// lower-48-bit counter portion of `orderId`. When set,
        /// [`SessionHandler.nextOrderId`][long] delegates to this
        /// allocator (Topology B/C with persistence). When `null`,
        /// the handler falls back to a per-handler counter
        /// (Topology A; no restart scenario, no collision concern).
        ///
        /// @param v venue-wide allocator (may be `null`)
        /// @return this
        public Builder orderIdAllocator(final @Nullable OrderIdAllocator v) {
            this.orderIdAllocator = v; return this;
        }

        /// Constructs the [SessionHandler]. Throws `NullPointerException`
        /// when any required field has not been set.
        ///
        /// @return a configured handler
        public SessionHandler build() {
            return new SessionHandler(this);
        }
    }

    /// Generates the next orderId for this session.
    /// Upper 16 bits = sessionId; lower 48 bits = per-session
    /// counter (or, when an [OrderIdAllocator] is wired, a
    /// venue-globally-unique counter that does not collide across
    /// process restart — ADR 022 / T-0057).
    ///
    /// @return the next order identifier
    public long nextOrderId() {
        long counterValue;
        if (orderIdAllocator != null) {
            counterValue = orderIdAllocator.allocateNext();
        } else {
            counterValue = ++orderCounter;
        }
        return ((long) sessionId << 48) | (counterValue & 0x0000_FFFF_FFFF_FFFFL);
    }

    /// Routes an inbound FIX application message to the appropriate handler.
    ///
    /// @param message the inbound FIX message
    /// @param firmId firmId for this session from SessionRegistry
    /// @param senderCompId the FIX SenderCompID
    /// @throws UnsupportedMessageType if the MsgType is
    ///         not D, F, or G
    public void onMessage(final Message message, final int firmId, final String senderCompId)
            throws UnsupportedMessageType {
        String msgType;
        try {
            msgType = message.getHeader().getString(MsgType.FIELD);
        } catch (Exception e) {
            log.warn("Could not read MsgType from inbound message sessionId={}", sessionId);
            return;
        }

        switch (msgType) {
            case "D" -> handleNewOrder(message, firmId, senderCompId);
            case "F" -> handleCancelRequest(message, firmId, senderCompId);
            case "G" -> handleCancelReplace(message, firmId, senderCompId);
            case "q" -> handleMassCancel(message);
            case "AF" -> handleMassStatusRequest(message);
            default -> {
                // Feature 034 gate: if the inbound MsgType is one the
                // catalog tracks (mass-ops, quote-mgmt, post-trade, etc.),
                // route through the appropriate reject path:
                //
                //   - catalog disables the feature → `BusinessRejectReason=3
                //     (UnsupportedMessageType)` with the FeatureRejectText
                //     vocabulary
                //   - catalog enables the feature AND the MsgType is
                //     admin-only on the business port (e.g. 35=CA) →
                //     `BusinessRejectReason=6 (Application Not Available)`
                //     with `Text="MASS_ACTION requires admin session"`
                //     (T-0042 / FIX 4.4 §3 reject-response semantics)
                //   - catalog enables the feature AND the MsgType is
                //     business-port-valid → fall through to the
                //     normal handler dispatch (caller wires the
                //     `case` for it earlier in the switch)
                //
                // Anything not in the catalog map (genuinely unknown
                // MsgType) propagates as `UnsupportedMessageType`.
                CatalogValue gated = SessionMsgTypeFeatureMap.lookup(msgType);
                if (gated != null) {
                    if (!featureSet.supports(gated)) {
                        sendCatalogDisabledReject(message, msgType, gated);
                        return;
                    }
                    if (SessionMsgTypeFeatureMap.isAdminOnly(msgType)) {
                        sendApplicationNotAvailableReject(message, msgType, gated);
                        return;
                    }
                    // catalog-enabled, business-port-valid — but no
                    // explicit `case` above matched. This means the
                    // handler-dispatch table is incomplete for a
                    // catalog value the venue says it supports. Log a
                    // FATAL and fall through to UnsupportedMessageType
                    // so the misconfiguration is loud rather than
                    // silently dropping the request.
                    log.error("session.dispatch.gap msgType={} feature={}.{} — catalog enables "
                                    + "the feature but SessionHandler.onMessage has no case for "
                                    + "this MsgType. Add the case or remove the value from "
                                    + "market.features.", msgType, gated.category(), gated.name());
                }
                log.warn("Rejecting unsupported MsgType={} on order-entry session sessionId={}",
                        msgType, sessionId);
                throw new UnsupportedMessageType();
            }
        }
    }

    /// Sends a `BusinessMessageReject (35=j)` `BusinessRejectReason=3
    /// (UnsupportedMessageType)` carrying the catalog disabled-feature
    /// vocabulary. Used when the inbound MsgType maps to a catalog
    /// value that is disabled in `market.features.*`.
    private void sendCatalogDisabledReject(final Message original, final String msgType, final CatalogValue gated) {
        String text = FeatureRejectText.forValue(gated);
        log.info("Rejecting catalog-disabled MsgType={} ({}) on session={}: {}",
                msgType, gated.category() + "." + gated.name(), sessionId, text);
        sendBusinessReject(original, msgType,
                BusinessRejectReason.UNSUPPORTED_MESSAGE_TYPE,
                text);
    }

    /// Sends a `BusinessMessageReject (35=j)` `BusinessRejectReason=6
    /// (Application Not Available)` for a catalog-enabled but
    /// admin-only MsgType arriving on the business port (T-0042). The
    /// `Text (58)` payload names the catalog value and the required
    /// session type so operators can correlate logs to per-session
    /// authorisation.
    private void sendApplicationNotAvailableReject(final Message original, final String msgType,
                                                    final CatalogValue gated) {
        String text = gated.category() + "." + gated.name()
                + " requires admin session";
        log.info("Rejecting admin-only MsgType={} ({}) on order-entry session={}: {}",
                msgType, gated.category() + "." + gated.name(), sessionId, text);
        sendBusinessReject(original, msgType,
                BusinessRejectReason.APPLICATION_NOT_AVAILABLE,
                text);
    }

    /// Common helper for emitting a `BusinessMessageReject (35=j)` with
    /// the supplied reason code and text. Echoes `RefMsgType (372)`
    /// and best-effort `RefSeqNum (45)` per FIX 4.4 §4.
    private void sendBusinessReject(final Message original, final String msgType,
                                     final int businessRejectReason, final String text) {
        BusinessMessageReject reject = new BusinessMessageReject();
        reject.set(new RefMsgType(msgType));
        reject.set(new BusinessRejectReason(businessRejectReason));
        reject.set(new Text(text));
        try {
            int seqNum = original.getHeader().getInt(MsgSeqNum.FIELD);
            reject.set(new RefSeqNum(seqNum));
        } catch (FieldNotFound ignored) {
            // not fatal
        }
        sendToTarget(reject);
    }

    /// Drains up to `DRAIN_BATCH_SIZE` events from the session
    /// outbound SPSC queue. Called periodically by the QFJ session
    /// thread event loop.
    ///
    /// @return the number of events drained
    public int drainEvents() {
        return sessionTransport.drain(event -> {
            int eventType = event.eventType();
            // ExecReport
            if (eventType == 1) {
                processExecReport(event);
            // PriceReference
            } else if (eventType == 3) {
                if (event instanceof PriceReference pr) {
                    bestPriceCache.update(pr.instrumentId(), pr.bestBidPrice(), pr.bestAskPrice());
                }
            }
        }, DRAIN_BATCH_SIZE);
    }

    /// Resets mutable per-session state. Test-only.
    public void resetState() {
        restingOrderCount = 0;
    }

    /// Returns the per-session rate-limit context.
    /// @return the context, or `null` if disabled
    public @Nullable SessionRateLimitContext sessionRateLimitCtx() {
        return rateLimitCtx;
    }

    // --- private message handlers ---

    private void handleNewOrder(final Message nos, final int firmId, final String senderCompId) {
        long orderId = nextOrderId();
        MatchingCommand cmd = translator.translateNewOrder(
                nos, sessionId, orderId, firmId, senderCompId,
                restingOrderCount, rateLimitCtx,
                new FIXTranslator.RejectionCallback() {
                @Override
                public void rejectOrder(final Message original, final long oid, final String reason) {
                    sendExecutionReportReject(original, oid, /* default */ 0, reason);
                }
                @Override
                public void rejectOrderWithReason(final Message original, final long oid,
                                                   final int ordRejReason, final String reason) {
                    sendExecutionReportReject(original, oid, ordRejReason, reason);
                }
                @Override
                public void rejectCancel(final Message original, final String reason) {
                    // Not called for new orders
                }
                @Override
                public void onOrderSuspended(final MutableOrderContext ctx) {
                    // T-0045: emit ER `ExecType=9 (Suspended)`. The
                    // context is already stored; the matching layer
                    // never sees this order, so `restingOrderCount`
                    // is NOT incremented — the suspended order does
                    // not occupy a matching-side slot.
                    if (execReportBuilder != null) {
                        sendToTarget(execReportBuilder.buildSuspended(ctx));
                    }
                }
            });

        if (cmd != null) {
            cmd = stampParticipantId(cmd);
            // T-0037: t2 — just before the inbound SPSC enqueue.
            LatencyTaps.record(
                    LatencyTaps.T2_DISPATCH, cmd.clOrdId());
            boolean sent = sessionDispatcher.dispatch(cmd);
            if (!sent) {
                // Inbound queue full — reject the order
                sendExecutionReportReject(nos, orderId, "Throttled — internal queue full");
                orderContextStore.remove(orderId);
            } else {
                restingOrderCount++;
            }
        }
    }

    @SuppressWarnings("UnusedVariable") // firmId/senderCompId reserved for future kill-switch and audit checks
    private void handleCancelRequest(final Message ocr, final int firmId, final String senderCompId) {
        MatchingCommand cmd = translator.translateCancel(
                ocr, sessionId,
                new FIXTranslator.RejectionCallback() {
                @Override
                public void rejectOrder(final Message original, final long oid, final String reason) { }
                @Override
                public void rejectCancel(final Message original, final String reason) {
                    sendOrderCancelReject(original, reason);
                }
                @Override
                public void onSuspendedCancel(final MutableOrderContext ctx) {
                    // T-0045: emit ER `ExecType=4 (Cancelled)` and
                    // drop the context. No `MatchingCommand` is sent
                    // — the matching layer never saw this order.
                    if (execReportBuilder != null) {
                        sendToTarget(execReportBuilder.buildSuspendedCancel(ctx));
                    }
                    orderContextStore.remove(ctx.orderId());
                }
            });

        if (cmd != null) {
            sessionDispatcher.dispatch(stampParticipantId(cmd));
        }
    }

    private void handleCancelReplace(final Message ocrr, final int firmId, final String senderCompId) {
        MatchingCommand cmd = translator.translateCancelReplace(
                ocrr, sessionId, firmId, senderCompId,
                restingOrderCount, rateLimitCtx,
                new FIXTranslator.RejectionCallback() {
                @Override
                public void rejectOrder(final Message original, final long oid, final String reason) {
                    sendExecutionReportReject(original, oid, reason);
                }
                @Override
                public void rejectCancel(final Message original, final String reason) {
                    sendOrderCancelReject(original, reason);
                }
            });

        if (cmd != null) {
            cmd = stampParticipantId(cmd);
            boolean sent = sessionDispatcher.dispatch(cmd);
            if (!sent) {
                sendOrderCancelReject(ocrr, "Throttled — internal queue full");
                // Clear pending replace flag since command was not sent
                MutableOrderContext ctx = orderContextStore.get(cmd.orderId());
                if (ctx != null) {
                    ctx.setPendingReplace(false);
                }
            }
        }
    }

    /// ADR 023 / T-0062: stamps this handler's stable `participantId`
    /// onto a freshly-built `MatchingCommand` before dispatch. The
    /// production `MatchingCommandFactory` returns
    /// [`com.soliscode.market.api.ParticipantIdWriter`]-implementing
    /// instances; tests that wire custom command types skip this step
    /// (their commands carry `participantId=0` and the matching
    /// layer's index entry lands in the sentinel bucket — fine for
    /// tests that do not exercise per-participant matching-side
    /// bucketing).
    private MatchingCommand stampParticipantId(final MatchingCommand cmd) {
        if (cmd instanceof ParticipantIdWriter w) {
            w.setParticipantId(participantId);
        }
        return cmd;
    }

    /// Handles `OrderMassCancelRequest (35=q)` per FIX 4.4 §6.5.
    ///
    /// Two scopes are supported in v1:
    ///
    /// - `MassCancelRequestType=1 (CancelOrdersForASecurity)` —
    ///   enumerates the session's open orders matching the requested
    ///   `Symbol` via [OrderContextStore#enumerateOpenOrders] and
    ///   emits one `Cancel` matching command per matched order. The
    ///   per-order `ExecType=4 (Canceled)` reports flow asynchronously
    ///   via the matching engine response path; the `35=r` summary is
    ///   emitted immediately after dispatching all Cancels and
    ///   reports `TotalAffectedOrders` = count of dispatched Cancels.
    /// - `MassCancelRequestType=7 (CancelAllOrders)` — builds a single
    ///   `CancelAll` matching command via [#cancelAllCommandFactory]
    ///   and dispatches it on the broadcast path (the same path used
    ///   by cancel-on-disconnect). The `35=r` summary reports the
    ///   pre-dispatch open-order count as `TotalAffectedOrders`.
    ///
    /// Other scope values produce a `35=r` reject with
    /// `MassCancelRejectReason=0 (MassCancelNotSupported)`.
    /// Unknown symbols on `MassCancelRequestType=1` produce a `35=r`
    /// reject with `MassCancelRejectReason=1
    /// (InvalidOrUnknownSecurity)`.
    private void handleMassCancel(final Message msg) {
        FIXTranslator.MassCancelRequestDescriptor descriptor =
                translator.translateMassCancelRequest(msg, new FIXTranslator.RejectionCallback() {
                    @Override
                    public void rejectOrder(final Message original, final long oid, final String reason) {
                        // unused for 35=q
                    }
                    @Override
                    public void rejectCancel(final Message original, final String reason) {
                        sendOrderCancelReject(original, reason);
                    }
                });
        if (descriptor == null) {
            return;
        }

        char scope = descriptor.massCancelRequestType();

        if (scope == '1') {
            handleMassCancelPerSecurity(descriptor);
            return;
        }

        if (scope == '7') {
            handleMassCancelAll(descriptor);
            return;
        }

        // Unsupported scope value
        Message reject = massCancelReportBuilder.buildReject(
                descriptor.clOrdId(), scope,
                OrderMassCancelReportBuilder.REJECT_NOT_SUPPORTED,
                "MassCancelRequestType=" + scope + " is not supported at this venue",
                descriptor.symbol());
        sendToTarget(reject);
    }

    private void handleMassCancelPerSecurity(final FIXTranslator.MassCancelRequestDescriptor descriptor) {
        Integer instrumentId = descriptor.instrumentId();
        String symbol = descriptor.symbol();
        if (instrumentId == null || symbol == null) {
            // Unknown symbol — InvalidOrUnknownSecurity
            Message reject = massCancelReportBuilder.buildReject(
                    descriptor.clOrdId(), '1',
                    OrderMassCancelReportBuilder.REJECT_INVALID_OR_UNKNOWN_SEC,
                    "Unknown symbol: " + symbol, symbol);
            sendToTarget(reject);
            return;
        }

        // Snapshot the matching orderIds first so we don't mutate the
        // store while iterating (enumerateOpenOrders gives live refs;
        // dispatching individual Cancels is the matching layer's job
        // and won't touch the session-thread map).
        List<Long> matchedOrderIds = new ArrayList<>();
        orderContextStore.enumerateOpenOrders(sessionId, ctx -> {
            if (symbol.equals(ctx.symbol())) {
                matchedOrderIds.add(ctx.orderId());
            }
        });

        List<Long> dispatchedOrderIds = new ArrayList<>();
        for (long orderId : matchedOrderIds) {
            MatchingCommand cancelCmd = translator.buildCancel(sessionId, instrumentId, orderId);
            if (sessionDispatcher.dispatch(cancelCmd)) {
                dispatchedOrderIds.add(orderId);
            }
        }

        // T-0041: pick the count to report on tag 533 per the active
        // semantics policy. CONFIRMED defers the 35=r summary until
        // per-order ER=4 confirmations arrive (or timeout).
        if (massCancelSemantics == MassCancelTotalAffectedSemantics.CONFIRMED
                && !dispatchedOrderIds.isEmpty()) {
            registerPendingMassCancelAndScheduleTimeout(
                    descriptor.clOrdId(),
                    OrderMassCancelReportBuilder.RESPONSE_CANCEL_ORDERS_FOR_SECURITY,
                    symbol,
                    dispatchedOrderIds);
            return;
        }

        int reportedCount = switch (massCancelSemantics) {
            case REQUESTED -> matchedOrderIds.size();
            // CONFIRMED with no dispatched orders falls through to
            // immediate emission with reportedCount = 0 (nothing to
            // wait for).
            case DISPATCHED, CONFIRMED -> dispatchedOrderIds.size();
        };

        Message ack = massCancelReportBuilder.buildAck(
                descriptor.clOrdId(),
                OrderMassCancelReportBuilder.RESPONSE_CANCEL_ORDERS_FOR_SECURITY,
                reportedCount, symbol);
        sendToTarget(ack);
    }

    /// Handles `OrderMassStatusRequest (35=AF)` per FIX 4.4.
    ///
    /// Streams one `ExecutionReport (35=8)` `ExecType=I (OrderStatus)`
    /// per non-terminal order owned by this session, plus a final
    /// summary report with `OrderID="NONE"` and `LeavesQty=0` carrying
    /// the `MassStatusReqID` echo so the client knows the stream is
    /// complete. Symbol filter (tag 55) is honoured when present.
    ///
    /// The matching engine is not contacted — the session-side
    /// [OrderContextStore] holds last-known qty / price / state for
    /// every open order, and [ExecutionReportBuilder#buildOrderStatus]
    /// is a pure read of that state. FIX clients explicitly tolerate
    /// that the streamed snapshot reflects state during the iteration
    /// window (see Feature 034 design.md and T-0029 BOARD note).
    private void handleMassStatusRequest(final Message msg) {
        if (execReportBuilder == null) {
            // Status path requires the builder. In the unlikely case
            // it's null (test wiring without the response path), drop
            // the request silently — there is no canonical reject for
            // 35=AF in FIX 4.4 §6.5b, and a missing response path is
            // a wiring bug not visible to the participant.
            return;
        }

        String massStatusReqId;
        try {
            massStatusReqId = msg.getString(584);
        } catch (Exception e) {
            log.warn("OrderMassStatusRequest missing MassStatusReqID (584); ignoring");
            return;
        }
        // Optional Symbol filter (FIX 4.4 §6.5b — when present, restrict to that symbol).
        @Nullable String symbolFilter = null;
        try {
            if (msg.isSetField(Symbol.FIELD)) {
                symbolFilter = msg.getString(Symbol.FIELD);
            }
        } catch (Exception e) {
            // ignore — treat as no filter
        }
        final String symbolFilterFinal = symbolFilter;

        orderContextStore.enumerateOpenOrders(sessionId, ctx -> {
            if (symbolFilterFinal != null && !symbolFilterFinal.equals(ctx.symbol())) {
                return;
            }
            Message status = execReportBuilder.buildOrderStatus(ctx, massStatusReqId);
            sendToTarget(status);
        });
        // No FIX 4.4 mandated end-of-stream marker for 35=AF; clients
        // identify completion by the last ER's MassStatusReqID + the
        // session's heartbeat. Some venues emit a final ER with
        // `LeavesQty=0` and `OrderID="NONE"` as a signal — that is
        // venue-specific and not in the FIX 4.4 spec, so we omit it
        // for v1.
    }

    private void handleMassCancelAll(final FIXTranslator.MassCancelRequestDescriptor descriptor) {
        if (cancelAllCommandFactory == null) {
            // Per-all scope requires the factory; reject with Other.
            Message reject = massCancelReportBuilder.buildReject(
                    descriptor.clOrdId(), '7',
                    OrderMassCancelReportBuilder.REJECT_OTHER,
                    "Mass cancel all-orders not configured at this venue",
                    null);
            sendToTarget(reject);
            return;
        }

        // Snapshot the open-order list once so DISPATCHED / REQUESTED
        // can report the same count and CONFIRMED can register the
        // exact orderIds it expects to see ER=4 for.
        List<Long> openOrderIds = new ArrayList<>();
        orderContextStore.enumerateOpenOrders(sessionId, ctx -> openOrderIds.add(ctx.orderId()));
        int affected = openOrderIds.size();

        if (affected == 0) {
            // Nothing to cancel — still emit a successful 35=r per FIX
            // 4.4 §6.5; TotalAffectedOrders=0.
            Message ack = massCancelReportBuilder.buildAck(
                    descriptor.clOrdId(),
                    OrderMassCancelReportBuilder.RESPONSE_CANCEL_ALL_ORDERS,
                    0, null);
            sendToTarget(ack);
            return;
        }

        MatchingCommand cancelAll = cancelAllCommandFactory.buildCancelAll(sessionId);
        sessionDispatcher.dispatch(stampParticipantId(cancelAll));

        // T-0041: under CONFIRMED, defer the 35=r summary until each
        // open order's ER=4 arrives (or timeout). Under DISPATCHED /
        // REQUESTED, emit immediately with the pre-dispatch open
        // count — there is no separate "dispatched count" for the
        // single CancelAll command, so REQUESTED collapses onto
        // DISPATCHED for the per-all scope (T-0041 BOARD note).
        if (massCancelSemantics == MassCancelTotalAffectedSemantics.CONFIRMED) {
            registerPendingMassCancelAndScheduleTimeout(
                    descriptor.clOrdId(),
                    OrderMassCancelReportBuilder.RESPONSE_CANCEL_ALL_ORDERS,
                    null,
                    openOrderIds);
            return;
        }

        Message ack = massCancelReportBuilder.buildAck(
                descriptor.clOrdId(),
                OrderMassCancelReportBuilder.RESPONSE_CANCEL_ALL_ORDERS,
                affected, null);
        sendToTarget(ack);
    }

    /// T-0041: registers a pending mass-cancel and schedules the
    /// timeout fallback. Called from `handleMassCancelPerSecurity`
    /// and `handleMassCancelAll` when `massCancelSemantics == CONFIRMED`
    /// and at least one Cancel was dispatched. The deferred 35=r
    /// summary is emitted from either [#processExecReport] (on
    /// receipt of the last expected ER=4) or the scheduled timeout
    /// task — the per-entry `emitted` guard ensures exactly-once
    /// emission.
    private void registerPendingMassCancelAndScheduleTimeout(
            final String clOrdId, final char massCancelResponse,
            final @Nullable String symbol,
            final List<Long> dispatchedOrderIds) {
        PendingMassCancelRegistry.PendingEntry entry =
                pendingMassCancelRegistry.register(
                        clOrdId, massCancelResponse, symbol,
                        dispatchedOrderIds, dispatchedOrderIds.size());
        ScheduledExecutorService exec = massCancelTimeoutExecutor;
        if (exec != null) {
            entry.timeoutFuture = exec.schedule(
                    () -> emitDeferredMassCancelReport(clOrdId, /* timedOut */ true),
                    massCancelConfirmationTimeoutSeconds,
                    TimeUnit.SECONDS);
        }
    }

    /// T-0041: emits the deferred 35=r summary for `clOrdId` exactly
    /// once. Called from [#processExecReport] on the last expected
    /// ER=4 (with `timedOut=false`) or from the scheduled timeout
    /// task (with `timedOut=true`).
    private void emitDeferredMassCancelReport(final String clOrdId, final boolean timedOut) {
        PendingMassCancelRegistry.PendingEntry entry =
                pendingMassCancelRegistry.get(clOrdId);
        if (entry == null) {
            return;
        }
        if (!entry.emitted.compareAndSet(false, true)) {
            return;
        }
        if (!timedOut && entry.timeoutFuture != null) {
            entry.timeoutFuture.cancel(false);
        }
        String text = timedOut
                ? "TotalAffectedOrders may be incomplete (timeout after "
                        + massCancelConfirmationTimeoutSeconds + "s)"
                : null;
        Message ack = massCancelReportBuilder.buildAck(
                entry.clOrdId,
                entry.massCancelResponse,
                entry.confirmedCount,
                entry.symbol,
                text);
        sendToTarget(ack);
        pendingMassCancelRegistry.clear(clOrdId);
    }

    /// Test-only accessor for the per-handler pending mass-cancel
    /// registry. Lets unit tests verify that CONFIRMED semantics
    /// register a pending entry and that confirmation / timeout
    /// drains it.
    PendingMassCancelRegistry pendingMassCancelRegistry() {
        return pendingMassCancelRegistry;
    }

    void processExecReport(final MatchingEvent event) {
        MutableOrderContext ctx = orderContextStore.get(event.orderId());
        if (ctx == null) {
            log.warn("No context for orderId={} — dropping event", event.orderId());
            return;
        }

        // T-0041: under CONFIRMED semantics, an ER=4 (matching wire
        // execType=3, "Cancelled") for an order that belongs to a
        // pending mass-cancel decrements that mass-cancel's expected
        // count. We RECORD the confirmation here (above the
        // `execReportBuilder == null` short-circuit so the registry
        // drains even in lightweight test wiring) but DEFER the
        // 35=r emission until after the per-order ER has been sent —
        // otherwise the deferred summary would race ahead of the ER
        // that triggered it.
        PendingMassCancelRegistry.@Nullable PendingEntry confirmedEntry = null;
        if (massCancelSemantics == MassCancelTotalAffectedSemantics.CONFIRMED
                && event.execType() == 3) {
            confirmedEntry = pendingMassCancelRegistry.recordConfirmation(event.orderId());
        }

        Message execReport = null;
        if (execReportBuilder != null) {
            // Shard 0 used here; real impl passes actual shard id from transport
            execReport = execReportBuilder.build(event, ctx, 0);
            if (execReport != null) {
                // T-0037: t5 — just before Session.sendToTarget. The ctx
                // carries the up-to-date clOrdId (replaces' tag 11 is
                // already stamped at this point).
                LatencyTaps.record(
                        LatencyTaps.T5_SEND_TO_TARGET,
                        ctx.clOrdId());
                sendToTarget(execReport);
            }
        }

        // Now safe to emit the deferred 35=r summary — the per-order
        // ER for this event has already been written to the wire.
        if (confirmedEntry != null
                && confirmedEntry.confirmedCount >= confirmedEntry.expectedCount) {
            emitDeferredMassCancelReport(confirmedEntry.clOrdId, /* timedOut */ false);
        }

        // Mirror the pre-T-0041 early-return on duplicates: the ER
        // builder returns null for events whose seqNo has already
        // been processed; the resting-count update must not run for
        // those.
        if (execReportBuilder != null && execReport == null) {
            return;
        }

        // Update resting count on terminal events
        if (event.leavesQuantity()
                == 0) {
            restingOrderCount = Math.max(0, restingOrderCount - 1);
        }

        // Drop-copy aggressor/passive pairing was previously inlined here using
        // per-SessionHandler instance fields. That only worked for self-trades
        // within a single FIX session — for the typical cross-session fill
        // (CLIENT1 buys, CLIENT2 sells) the two legs land on different
        // SessionHandler instances and the first leg was stranded indefinitely,
        // so no TradeCaptureReport was ever produced. Phase A.2 of
        // docs/implementation-gap-plan.md moved the pairing to
        // TradePairingCoordinator, invoked from SessionResponsePoller (which is
        // single-threaded and sees both legs in matching-engine emission order).
    }

    private void sendToTarget(final Message message) {
        try {
            Session.sendToTarget(message, fixSessionId);
        } catch (SessionNotFound e) {
            log.warn("Session not found for send sessionId={}", sessionId);
        }
    }

    private void sendExecutionReportReject(final Message original, final long orderId, final String reason) {
        sendExecutionReportReject(original, orderId, /* default */ 0, reason);
    }

    private void sendExecutionReportReject(final Message original, final long orderId,
                                            final int ordRejReason, final String reason) {
        try {
            ExecutionReport er = new ExecutionReport();
            er.set(new OrderID(Long.toString(orderId)));
            er.set(new ExecID("0"));
            er.set(new ExecType('8'));
            er.set(new OrdStatus('8'));
            if (original.isSetField(ClOrdID.FIELD)) {
                er.set(new ClOrdID(original.getString(ClOrdID.FIELD)));
            }
            if (original.isSetField(Symbol.FIELD)) {
                er.set(new Symbol(original.getString(Symbol.FIELD)));
            }
            char sideChar = original.isSetField(Side.FIELD) ? original.getChar(Side.FIELD) : '1';
            er.set(new Side(sideChar));
            if (original.isSetField(HandlInst.FIELD)) {
                er.set(new HandlInst(original.getChar(HandlInst.FIELD)));
            }
            if (original.isSetField(OrdType.FIELD)) {
                er.set(new OrdType(original.getChar(OrdType.FIELD)));
            }
            if (original.isSetField(OrderQty.FIELD)) {
                er.set(new OrderQty(original.getDouble(OrderQty.FIELD)));
            }
            if (original.isSetField(Price.FIELD)) {
                er.set(new Price(original.getDouble(Price.FIELD)));
            }
            if (original.isSetField(TimeInForce.FIELD)) {
                er.set(new TimeInForce(original.getChar(TimeInForce.FIELD)));
            }
            if (original.isSetField(StopPx.FIELD)) {
                er.set(new StopPx(original.getDouble(StopPx.FIELD)));
            }
            er.set(new TransactTime(LocalDateTime.now(ZoneOffset.UTC)));
            er.set(new LeavesQty(0.0));
            er.set(new CumQty(0.0));
            er.set(new AvgPx(0.0));
            er.set(new Text(reason));
            er.set(new OrdRejReason(ordRejReason));
            sendToTarget(er);
        } catch (Exception e) {
            log.error("Failed to build rejection report for orderId={}", orderId, e);
        }
    }

    private void sendOrderCancelReject(final Message original, final String reason) {
        try {
            OrderCancelReject ocr = new OrderCancelReject();
            ocr.set(new OrderID("NONE"));
            ocr.set(new OrdStatus('8'));
            ocr.set(new CxlRejResponseTo('1'));
            // T-0054 / ADR 021 Phase 2c: emit CxlRejReason=99 (Other)
            // per the F-035 design. Per-venue mapping for CxlRejReason
            // is intentionally out of scope (ADR 021 §Out of scope) —
            // differentiation is by Text only. Hardcoded `99` matches
            // the F-035 design choice.
            ocr.set(new CxlRejReason(CxlRejReason.OTHER));
            ocr.set(new Text(reason));
            if (original.isSetField(ClOrdID.FIELD)) {
                ocr.set(new ClOrdID(original.getString(ClOrdID.FIELD)));
            }
            if (original.isSetField(OrigClOrdID.FIELD)) {
                ocr.set(new OrigClOrdID(original.getString(OrigClOrdID.FIELD)));
            }
            sendToTarget(ocr);
        } catch (Exception e) {
            log.error("Failed to build OrderCancelReject", e);
        }
    }
}
