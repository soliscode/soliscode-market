package com.soliscode.market.session;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.LatencyTaps;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.QuoteFeature;

import quickfix.Application;
import quickfix.DoNotSend;
import quickfix.FieldNotFound;
import quickfix.IncorrectDataFormat;
import quickfix.IncorrectTagValue;
import quickfix.Message;
import quickfix.RejectLogon;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.UnsupportedMessageType;
import quickfix.field.ClOrdID;
import quickfix.field.MsgType;

/// QuickFIX/J `Application` implementation. Entry point for the session layer.
///
/// Manages FIX session lifecycle: creates `SessionHandler` instances on Logon, enforces
/// recovery-complete gate, handles cancel-on-disconnect, drop copy session registration.
///
/// Thread safety: QFJ acceptor thread calls lifecycle methods; session threads call
/// `.fromApp`. The active sessions map is `ConcurrentHashMap` to allow safe
/// concurrent reads from session threads while the acceptor thread writes.
public final class MarketAcceptor implements Application {

    private static final Logger log = LoggerFactory.getLogger(MarketAcceptor.class);

    private final SessionRegistry sessionRegistry;
    @SuppressWarnings("UnusedVariable") // wired for future symbol-based instrument lookup
    private final InstrumentService instrumentService;
    private final OrderContextStore orderContextStore;
    private final SessionDispatcher sessionDispatcher;
    private final Transport<RfqCommand, RfqEvent> rfqTransport;
    @SuppressWarnings("UnusedVariable") // wired for future trading-state guards on inbound orders
    private final MarketStateManager marketStateManager;
    @SuppressWarnings("UnusedVariable") // wired for future last-price tagging on outbound reports
    private final LastTradePriceCache lastTradePriceCache;
    private final BestPriceCache bestPriceCache;
    @SuppressWarnings("UnusedVariable") // wired for future GTD/GTT expiry registration
    private final GtdExpiryMonitor gtdExpiryMonitor;
    private final PendingCancelAllRegistry pendingCancelAllRegistry;
    @SuppressWarnings("UnusedVariable") // T-0129 4c2g — DC branch is dead; field retained for ctor surface
    private final DropCopyDispatcher dropCopyDispatcher;
    @SuppressWarnings("UnusedVariable") // wired for future ExecID generation on outbound reports
    private final ExecIdGenerator execIdGenerator;
    private final CancelOnDisconnectHandler cancelOnDisconnectHandler;
    private final FIXTranslator fixTranslator;
    private final ExecutionReportBuilder execReportBuilder;
    @SuppressWarnings("UnusedVariable") // wired for Feature 017 trade capture report dispatch
    private final TradeCaptureReportBuilder tradeCaptureReportBuilder;
    private final Map<SessionID, Transport<MatchingCommand, MatchingEvent>> perSessionTransports;
    /// Shared transport used when no per-session transport is configured (Topology A).
    private final Transport<MatchingCommand, MatchingEvent> defaultTransport;
    /// Per-session rate-limit context factory; nullable when rate limiting is disabled.
    private final SessionRateLimitContextFactory rateLimitContextFactory;

    /// Set to true when event-log catch-up (Topology B/C) is complete. Always true in Topology A.
    private final AtomicBoolean recoveryComplete;

    /// When true, new FIX logons are refused with a Logout. Set by the planned-handoff
    /// path (e.g. rolling update) to drain existing sessions before the primary releases
    /// its lease. Does NOT disconnect sessions that are already logged on.
    private volatile boolean quiescenceWaiting;

    /// Wrapping counter for sessionId allocation (lower 16 bits).
    private final AtomicInteger sessionIdCounter = new AtomicInteger(1);

    /// Active sessions: integer sessionId -> SessionHandler.
    private final ConcurrentHashMap<Integer, SessionHandler> activeSessions = new ConcurrentHashMap<>();

    /// Reverse lookup: QFJ SessionID -> integer sessionId.
    private final ConcurrentHashMap<SessionID, Integer> fixSessionToId = new ConcurrentHashMap<>();

    /// Forward lookup: integer sessionId -> QFJ SessionID. For RFQ response delivery.
    private final ConcurrentHashMap<Integer, SessionID> idToFixSession = new ConcurrentHashMap<>();

    /// Map maintained for SessionAdminCommandHandler.
    private final ConcurrentHashMap<Integer, SessionRateLimitContext> sessionRateLimitContexts
            = new ConcurrentHashMap<>();

    /// SessionIDs whose next `onLogout` should skip cancel-on-disconnect because
    /// the session is being displaced by a new authenticated logon from the same CompID.
    /// Written by `ForceLogoutIoFilter`, drained by `.onLogout`.
    private final Set<SessionID> displacedSessions =
            ConcurrentHashMap.newKeySet();

    /// Maps dealer TargetCompID → stable dealer ID (from `DealerListLoader`).
    /// Empty when RFQ is not enabled. Used to add/remove dealer entries in
    /// `idToFixSession` at logon/logoff so `RfqResponsePoller` can route
    /// RFQ broadcasts to the correct individual dealer session.
    private final Map<String, Integer> dealerCompIdToId;

    private final MarketFeatureSet featureSet;

    /// T-0041: per-`SessionHandler` `TotalAffectedOrders` semantics on
    /// the 35=r summary. Defaults to `DISPATCHED` when null.
    private final @Nullable
            MassCancelTotalAffectedSemantics massCancelSemantics;

    /// T-0041: upper bound on how long the deferred 35=r summary
    /// waits for per-order ER=4 confirmations under `CONFIRMED`
    /// semantics. Ignored otherwise.
    private final int massCancelConfirmationTimeoutSeconds;

    /// T-0041: scheduler used by `SessionHandler` to fire timeout
    /// fallbacks under `CONFIRMED` semantics. Required when
    /// `massCancelSemantics == CONFIRMED`; nullable otherwise.
    private final @Nullable ScheduledExecutorService massCancelTimeoutExecutor;

    /// T-0035 — optional handler for inbound `SecurityStatusRequest (35=e)`.
    /// Wired post-construction by Spring (`SessionConfiguration` /
    /// `MarketAcceptorPostProcessor`) once `SecurityStatusBroadcaster` is
    /// in the context. When `null`, 35=e falls through to `SessionHandler`
    /// (which today throws `UnsupportedMessageType` → 35=j).
    private volatile @Nullable SecurityStatusRequestHandler securityStatusRequestHandler;

    /// ADR 022 / T-0057: venue-wide `OrderIdAllocator` shared across all
    /// `SessionHandler` instances. Wired via [`setOrderIdAllocator`][void]
    /// from `SessionConfiguration` when `market.persistence.enabled=true`.
    /// Null in Topology A and in tests that do not exercise persistence;
    /// `SessionHandler` then falls back to its per-handler counter.
    private @Nullable OrderIdAllocator orderIdAllocator;

    /// ADR 023 / T-0062: venue-wide `ParticipantIdAllocator` mapping
    /// senderCompID → stable `participantId` (used by the matching
    /// layer's `participantOrders` index). Wired via
    /// [`setParticipantIdAllocator`][void] from `SessionConfiguration`
    /// when `market.persistence.enabled=true`. Null in Topology A and
    /// in tests that do not exercise persistence; new handlers then
    /// receive `participantId=0` and the matching layer skips per-
    /// participant indexing.
    private @Nullable ParticipantIdAllocator participantIdAllocator;

    /// Creates the market acceptor wired to all session-layer components.
    ///
    /// @param sessionRegistryArg participant registry for session lookup
    /// @param instrumentServiceArg instrument registry for symbol resolution
    /// @param orderContextStoreArg store for order context tracking
    /// @param sessionDispatcherArg dispatcher for routing commands to matching shards
    /// @param rfqTransportArg transport for RFQ commands and events
    /// @param marketStateManagerArg shared market open/close state
    /// @param lastTradePriceCacheArg cache for last trade prices
    /// @param bestPriceCacheArg cache for best bid/ask prices
    /// @param gtdExpiryMonitorArg monitor for GTD order expiry
    /// @param pendingCancelAllRegistryArg registry for pending CancelAll operations
    /// @param dropCopyDispatcherArg dispatcher for drop copy message routing
    /// @param execIdGeneratorArg generator for ExecID values
    /// @param cancelOnDisconnectHandlerArg handler for cancel-on-disconnect logic
    /// @param fixTranslatorArg translator for FIX to domain command conversion
    /// @param execReportBuilderArg builder for FIX execution reports
    /// @param tradeCaptureReportBuilderArg builder for FIX trade capture reports
    /// @param perSessionTransportsArg per-session transport overrides
    /// @param defaultTransportArg default transport for sessions without overrides
    /// @param rateLimitContextFactoryArg factory for per-session rate-limit contexts
    /// @param topologyA `true` for Topology A (no event-log recovery needed)
    /// @param dealerCompIdToIdArg dealer TargetCompID to dealer ID map from
    ///     `DealerListLoader`; empty when RFQ is disabled
    /// @param featureSetArg resolved venue feature catalog
    /// @param massCancelSemanticsArg T-0041: tag-533 semantics on the
    ///     35=r summary; defaults to `DISPATCHED` when null
    /// @param massCancelConfirmationTimeoutSecondsArg T-0041: timeout
    ///     bound for `CONFIRMED` semantics; defaults to 5 when `<=0`
    /// @param massCancelTimeoutExecutorArg T-0041: required scheduler
    ///     when `massCancelSemantics == CONFIRMED`; nullable otherwise
    public MarketAcceptor(
            final SessionRegistry sessionRegistryArg,
            final InstrumentService instrumentServiceArg,
            final OrderContextStore orderContextStoreArg,
            final SessionDispatcher sessionDispatcherArg,
            final Transport<RfqCommand, RfqEvent> rfqTransportArg,
            final MarketStateManager marketStateManagerArg,
            final LastTradePriceCache lastTradePriceCacheArg,
            final BestPriceCache bestPriceCacheArg,
            final GtdExpiryMonitor gtdExpiryMonitorArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final DropCopyDispatcher dropCopyDispatcherArg,
            final ExecIdGenerator execIdGeneratorArg,
            final CancelOnDisconnectHandler cancelOnDisconnectHandlerArg,
            final FIXTranslator fixTranslatorArg,
            final ExecutionReportBuilder execReportBuilderArg,
            final TradeCaptureReportBuilder tradeCaptureReportBuilderArg,
            final Map<SessionID, Transport<MatchingCommand, MatchingEvent>> perSessionTransportsArg,
            final Transport<MatchingCommand, MatchingEvent> defaultTransportArg,
            final SessionRateLimitContextFactory rateLimitContextFactoryArg,
            final boolean topologyA,
            final Map<String, Integer> dealerCompIdToIdArg,
            final MarketFeatureSet featureSetArg,
            final @Nullable
                    MassCancelTotalAffectedSemantics massCancelSemanticsArg,
            final int massCancelConfirmationTimeoutSecondsArg,
            final @Nullable ScheduledExecutorService massCancelTimeoutExecutorArg) {
        this.sessionRegistry = sessionRegistryArg;
        this.instrumentService = instrumentServiceArg;
        this.orderContextStore = orderContextStoreArg;
        this.sessionDispatcher = sessionDispatcherArg;
        this.rfqTransport = rfqTransportArg;
        this.marketStateManager = marketStateManagerArg;
        this.lastTradePriceCache = lastTradePriceCacheArg;
        this.bestPriceCache = bestPriceCacheArg;
        this.gtdExpiryMonitor = gtdExpiryMonitorArg;
        this.pendingCancelAllRegistry = pendingCancelAllRegistryArg;
        this.dropCopyDispatcher = dropCopyDispatcherArg;
        this.execIdGenerator = execIdGeneratorArg;
        this.cancelOnDisconnectHandler = cancelOnDisconnectHandlerArg;
        this.fixTranslator = fixTranslatorArg;
        this.execReportBuilder = execReportBuilderArg;
        this.tradeCaptureReportBuilder = tradeCaptureReportBuilderArg;
        this.perSessionTransports = perSessionTransportsArg;
        this.defaultTransport = defaultTransportArg;
        this.rateLimitContextFactory = rateLimitContextFactoryArg;
        this.dealerCompIdToId = dealerCompIdToIdArg;
        this.featureSet = featureSetArg;
        this.massCancelSemantics = massCancelSemanticsArg;
        this.massCancelConfirmationTimeoutSeconds = massCancelConfirmationTimeoutSecondsArg;
        this.massCancelTimeoutExecutor = massCancelTimeoutExecutorArg;
        // Topology A: always true
        this.recoveryComplete = new AtomicBoolean(topologyA);
    }

    /// Convenience constructor preserving the pre-T-0041 signature.
    /// Defaults the mass-cancel semantics block to `null` (interpreted
    /// as `DISPATCHED` by `SessionHandler`).
    public MarketAcceptor(
            final SessionRegistry sessionRegistryArg,
            final InstrumentService instrumentServiceArg,
            final OrderContextStore orderContextStoreArg,
            final SessionDispatcher sessionDispatcherArg,
            final Transport<RfqCommand, RfqEvent> rfqTransportArg,
            final MarketStateManager marketStateManagerArg,
            final LastTradePriceCache lastTradePriceCacheArg,
            final BestPriceCache bestPriceCacheArg,
            final GtdExpiryMonitor gtdExpiryMonitorArg,
            final PendingCancelAllRegistry pendingCancelAllRegistryArg,
            final DropCopyDispatcher dropCopyDispatcherArg,
            final ExecIdGenerator execIdGeneratorArg,
            final CancelOnDisconnectHandler cancelOnDisconnectHandlerArg,
            final FIXTranslator fixTranslatorArg,
            final ExecutionReportBuilder execReportBuilderArg,
            final TradeCaptureReportBuilder tradeCaptureReportBuilderArg,
            final Map<SessionID, Transport<MatchingCommand, MatchingEvent>> perSessionTransportsArg,
            final Transport<MatchingCommand, MatchingEvent> defaultTransportArg,
            final SessionRateLimitContextFactory rateLimitContextFactoryArg,
            final boolean topologyA,
            final Map<String, Integer> dealerCompIdToIdArg,
            final MarketFeatureSet featureSetArg) {
        this(sessionRegistryArg, instrumentServiceArg, orderContextStoreArg, sessionDispatcherArg,
                rfqTransportArg, marketStateManagerArg, lastTradePriceCacheArg, bestPriceCacheArg,
                gtdExpiryMonitorArg, pendingCancelAllRegistryArg, dropCopyDispatcherArg,
                execIdGeneratorArg, cancelOnDisconnectHandlerArg, fixTranslatorArg,
                execReportBuilderArg, tradeCaptureReportBuilderArg, perSessionTransportsArg,
                defaultTransportArg, rateLimitContextFactoryArg, topologyA,
                dealerCompIdToIdArg, featureSetArg,
                /* massCancelSemantics */ null,
                /* massCancelConfirmationTimeoutSeconds */ 0,
                /* massCancelTimeoutExecutor */ null);
    }

    /// Marks the given session as about to be displaced by a new authenticated logon.
    /// The next `.onLogout` for this session will skip cancel-on-disconnect so
    /// resting orders survive the reconnect. Called by `ForceLogoutIoFilter`.
    /// @param sessionId the QFJ session identity being displaced
    public void markDisplacement(final SessionID sessionId) {
        displacedSessions.add(sessionId);
    }

    /// T-0035 — returns a live view of the currently logged-in QFJ
    /// `SessionID`s. `SecurityStatusBroadcaster` iterates this on each
    /// `SessionTradingStateCache` transition to fan-out `35=f`. Returned
    /// iterable is the underlying `ConcurrentHashMap.keySet()` view; safe
    /// to iterate concurrently with logon/logout updates.
    ///
    /// @return iterable view of logged-in session IDs
    public Iterable<SessionID> loggedInSessionIds() {
        return fixSessionToId.keySet();
    }

    /// T-0035 — wires the participant `SecurityStatusRequest (35=e)`
    /// handler. Called once at Spring `ApplicationContext` refresh.
    ///
    /// @param handler the request handler, or `null` to disable
    public void setSecurityStatusRequestHandler(final @Nullable SecurityStatusRequestHandler handler) {
        this.securityStatusRequestHandler = handler;
    }

    /// Disconnects the active FIX session identified by the given CompID pair, if
    /// one is currently logged in. Marks the session as displaced so
    /// cancel-on-disconnect is suppressed — operator-initiated removal is an
    /// administrative action, not an unexpected network disconnect.
    ///
    /// @param senderCompId acceptor CompID (server side)
    /// @param targetCompId client CompID
    /// @param reason human-readable reason written to the QFJ log
    /// @return {@code true} if an active session was found and disconnected
    public boolean disconnectSession(final String senderCompId, final String targetCompId, final String reason) {
        for (SessionID sid : fixSessionToId.keySet()) {
            if (sid.getSenderCompID().equals(senderCompId)
                    && sid.getTargetCompID().equals(targetCompId)) {
                markDisplacement(sid);
                Session qfjSession = Session.lookupSession(sid);
                if (qfjSession != null) {
                    try {
                        qfjSession.disconnect(reason, false);
                        log.info("Disconnected removed session {} reason='{}'", sid, reason);
                    } catch (IOException e) {
                        log.warn("Error disconnecting removed session {}: {}", sid, e.getMessage());
                    }
                }
                return true;
            }
        }
        return false;
    }

    // --- QFJ Application callbacks ---

    @Override
    public void onCreate(final SessionID sessionId) {
        log.info("FIX session created: {}", sessionId);
    }

    @Override
    public void onLogon(final SessionID sessionId) {
        String senderCompId = sessionId.getSenderCompID();
        String targetCompId = sessionId.getTargetCompID();

        // Recovery gate
        if (!recoveryComplete.get()) {
            log.warn("Rejecting logon — recovery not complete: {}", sessionId);
            try {
                Session.lookupSession(sessionId).logout("Recovery in progress — try again");
            } catch (Exception e) {
                log.error("Failed to send logout during recovery", e);
            }
            return;
        }

        // Quiescence gate — new logons refused during planned handoff
        if (quiescenceWaiting) {
            log.warn("Rejecting logon — planned maintenance in progress: {}", sessionId);
            try {
                Session.lookupSession(sessionId).logout(
                        "Planned maintenance — new logons disabled");
            } catch (Exception e) {
                log.error("Failed to send logout during quiescence", e);
            }
            return;
        }

        // Pending CancelAll gate
        if (pendingCancelAllRegistry.contains(senderCompId, targetCompId)) {
            log.warn("Rejecting logon — pending CancelAll: {}", sessionId);
            try {
                Session.lookupSession(sessionId).logout("Pending cancel-all from previous session");
            } catch (Exception e) {
                log.error("Failed to send logout for pending CancelAll", e);
            }
            return;
        }

        SessionRegistry.SessionInfo info = sessionRegistry.get(senderCompId, targetCompId);
        if (info == null) {
            log.warn("Unknown participant on logon: {}", sessionId);
            return;
        }

        if (info.sessionType()
                == SessionRegistry.SessionType.DROP_COPY) {
            // T-0129 slice 4c2g — DropCopyDispatcher now takes Artio
            // Session refs; this QFJ acceptor is no longer the live
            // path (ArtioMarketAcceptor handles all OE + DC logons).
            // Class kept on the classpath only because legacy tests
            // import its static helpers; the DC branch is dead.
            log.warn("QFJ MarketAcceptor.onLogon DC branch is dead — Artio acceptor handles drop-copy: {}",
                    sessionId);
            return;
        }

        // Allocate integer session id
        int intSessionId = allocateSessionId();
        sessionRegistry.bindSessionId(intSessionId, info);

        // ADR 023 / T-0062: resolve the stable participantId from the
        // participant's CompID. Per `SessionRegistry`'s convention,
        // `info.targetCompId()` is the client (participant) CompID;
        // `info.senderCompId()` is the venue's acceptor CompID.
        // Persistence-disabled deployments leave the allocator
        // unwired and fall through to participantId=0.
        ParticipantIdAllocator participantAllocator = participantIdAllocator;
        int participantId = participantAllocator != null
                ? participantAllocator.allocateOrGet(info.targetCompId())
                : 0;

        /// Create rate-limit context from the factory if present; null when
        /// rate limiting is disabled (market.rate-limit.enabled=false).
        SessionRateLimitContext rateLimitCtx = rateLimitContextFactory != null
                ? rateLimitContextFactory.create(intSessionId, info.firmId())
                : null;

        // Create SessionHandler
        Transport<MatchingCommand, MatchingEvent> transport = perSessionTransports.get(sessionId);
        if (transport == null) {
            transport = defaultTransport;
        }
        // Share the CancelAll command factory with the per-session
        // handler so 35=q MassCancelRequestType=7 builds identical
        // commands to the CoD path.
        SessionHandler handler = SessionHandler.builder()
                .sessionId(intSessionId)
                .participantId(participantId)
                .fixSessionId(sessionId)
                .translator(fixTranslator)
                .sessionDispatcher(sessionDispatcher)
                .orderContextStore(orderContextStore)
                .execReportBuilder(execReportBuilder)
                .bestPriceCache(bestPriceCache)
                .sessionTransport(transport != null ? transport : nullTransport())
                .rateLimitCtx(rateLimitCtx)
                .featureSet(featureSet)
                .cancelAllCommandFactory(cancelOnDisconnectHandler.cancelAllCommandFactory())
                .massCancelSemantics(massCancelSemantics)
                .massCancelConfirmationTimeoutSeconds(massCancelConfirmationTimeoutSeconds)
                .massCancelTimeoutExecutor(massCancelTimeoutExecutor)
                .orderIdAllocator(orderIdAllocator)
                .build();

        activeSessions.put(intSessionId, handler);
        fixSessionToId.put(sessionId, intSessionId);
        idToFixSession.put(intSessionId, sessionId);
        sessionRateLimitContexts.put(intSessionId, rateLimitCtx != null
                ? rateLimitCtx : new SessionRateLimitContext(null, null));

        // Publish dealer entry so RfqResponsePoller can route broadcasts to
        // this specific session rather than any session of the same firm.
        Integer dealerId = dealerCompIdToId.get(targetCompId);
        if (dealerId != null) {
            idToFixSession.put(dealerId, sessionId);
        }

        log.info("Session logged on: {} sessionId={}", sessionId, intSessionId);
    }

    @Override
    public void onLogout(final SessionID sessionId) {
        String senderCompId = sessionId.getSenderCompID();
        String targetCompId = sessionId.getTargetCompID();

        SessionRegistry.SessionInfo info = sessionRegistry.get(senderCompId, targetCompId);
        if (info == null) {
            return;
        }

        if (info.sessionType()
                == SessionRegistry.SessionType.DROP_COPY) {
            // Drop-copy subscriptions intentionally persist across FIX
            // disconnect/reconnect so TCRs generated while the client is
            // offline are still funneled to Session.sendToTarget and
            // persisted by QFJ's FileStore — on reconnect they are replayed
            // via standard ResendRequest / GapFill (AC-DC-06). Explicit
            // subscription teardown (e.g. admin remove-firm) would need a
            // separate dispatcher.unregister call.
            return;
        }

        // Find the integer sessionId from reverse map
        Integer intSessionId = fixSessionToId.remove(sessionId);
        if (intSessionId == null) {
            return;
        }
        idToFixSession.remove(intSessionId);

        // Cancel-on-disconnect — skipped when the session is being displaced by a
        // new authenticated logon. Industry convention: displacement preserves the
        // trader's resting book; COD fires only on genuine disconnects.
        if (displacedSessions.remove(sessionId)) {
            log.info("Skipping cancel-on-disconnect for displaced session {}", sessionId);
        } else {
            cancelOnDisconnectHandler.onDisconnect(intSessionId, sessionId);
        }

        activeSessions.remove(intSessionId);
        sessionRateLimitContexts.remove(intSessionId);
        sessionRegistry.unbindSessionId(intSessionId);

        // Remove dealer entry from idToFixSession so stale dealer IDs don't
        // route to a disconnected session.
        Integer dealerId = dealerCompIdToId.get(targetCompId);
        if (dealerId != null) {
            idToFixSession.remove(dealerId);
        }

        log.info("Session logged out: {} sessionId={}", sessionId, intSessionId);
    }

    @Override
    public void toAdmin(final Message message, final SessionID sessionId) {
        // No-op; QFJ fills admin message fields
    }

    @Override
    public void fromAdmin(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, RejectLogon {
        // Admin messages (Logon, Heartbeat, etc.) handled by QFJ
    }

    @Override
    public void toApp(final Message message, final SessionID sessionId) throws DoNotSend {
        // No-op
    }

    @Override
    public void fromApp(final Message message, final SessionID sessionId)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, UnsupportedMessageType {
        // T-0037: t1 — inbound at the QFJ acceptor boundary. Cheap no-op
        // unless `-Dmarket.perf.latency-taps=true` is set.
        if (LatencyTaps.enabled()
                && message.isSetField(ClOrdID.FIELD)) {
            try {
                LatencyTaps.record(
                        LatencyTaps.T1_FROM_APP,
                        message.getString(ClOrdID.FIELD));
            } catch (Exception ignored) {
                // never let instrumentation interfere with message flow
            }
        }
        /// CompID convention on the acceptor side: QFJ inverts sender/target relative to
        /// the wire perspective, so sessionId.getSenderCompID() returns the SERVER's
        /// CompID (e.g. "MARKET") and sessionId.getTargetCompID() returns the CLIENT's
        /// CompID (e.g. "CLIENT1"). The participant identifier the validator needs is
        /// the client's CompID, which on the acceptor side is the *target*. Storing the
        /// wrong value here previously made participant suspension match every session
        /// in one shot — see Phase A.1 of docs/implementation-gap-plan.md.
        String acceptorCompId    = sessionId.getSenderCompID();
        String participantCompId = sessionId.getTargetCompID();

        // Drop copy sessions reject all application messages
        SessionRegistry.SessionInfo info =
                sessionRegistry.get(acceptorCompId, participantCompId);
        if (info != null && info.sessionType()
                == SessionRegistry.SessionType.DROP_COPY) {
            throw new UnsupportedMessageType();
        }

        /// Check if this is an RFQ message — route to RFQ transport if so.
        String msgType;
        try {
            msgType = message.getHeader().getString(MsgType.FIELD);
        } catch (Exception e) {
            msgType = "";
        }
        // T-0035 — participant SecurityStatusRequest (35=e) handled before
        // SessionHandler so it doesn't generate BusinessMessageReject.
        if ("e".equals(msgType)) {
            SecurityStatusRequestHandler handler = securityStatusRequestHandler;
            if (handler != null) {
                handler.onSecurityStatusRequest(message, sessionId);
                return;
            }
        }
        if (isRfqMessage(msgType)) {
            // Feature 034 catalog gate: if the venue has RFQ disabled
            // in `market.features.quote-management`, route the message
            // through SessionHandler so the catalog gate can emit
            // BusinessRejectReason=3 with the canonical
            // FeatureRejectText vocabulary. RFQ-enabled venues route
            // straight to the RFQ transport.
            if (!featureSet.supports(QuoteFeature.RFQ)) {
                Integer routeSid = fixSessionToId.get(sessionId);
                if (routeSid != null) {
                    SessionHandler handler = activeSessions.get(routeSid);
                    if (handler != null) {
                        try {
                            handler.onMessage(message,
                                    info != null ? info.firmId() : 0,
                                    participantCompId);
                        } catch (UnsupportedMessageType e) {
                            throw e;
                        }
                    }
                }
                return;
            }
            routeRfqMessage(message, msgType, sessionId, info);
            return;
        }

        // Route to session handler by QFJ SessionID
        Integer intSessionId = fixSessionToId.get(sessionId);
        if (intSessionId != null) {
            SessionHandler handler = activeSessions.get(intSessionId);
            if (handler != null) {
                try {
                    handler.onMessage(message,
                            info != null ? info.firmId() : 0,
                            participantCompId);
                } catch (UnsupportedMessageType e) {
                    // Re-throw so QFJ generates a BusinessMessageReject (35=j)
                    throw e;
                }
            }
        }
    }

    private static boolean isRfqMessage(final String msgType) {
        return "R".equals(msgType) || "S".equals(msgType)
                || "Z".equals(msgType) || "AJ".equals(msgType);
    }

    private void routeRfqMessage(final Message message, final String msgType, final SessionID sessionId,
            final SessionRegistry.@Nullable SessionInfo info) {
        if (rfqTransport == null) {
            log.warn("RFQ message {} received but RFQ transport is not configured", msgType);
            return;
        }
        Integer intSessionId = fixSessionToId.get(sessionId);
        if (intSessionId == null) {
            log.warn("RFQ message from unknown session: {}", sessionId);
            return;
        }

        FIXTranslator.RejectionCallback rejectCallback = new FIXTranslator.RejectionCallback() {
            @Override
            public void rejectOrder(final Message original, final long orderId, final String reason) {
                log.warn("RFQ reject: {}", reason);
            }
            @Override
            public void rejectCancel(final Message original, final String reason) {
                log.warn("RFQ cancel reject: {}", reason);
            }
        };

        int firmId = info != null ? info.firmId() : 0;
        String participantCompId = info != null ? info.targetCompId() : "";

        RfqCommand rfqCommand = switch (msgType) {
            case "R"  -> fixTranslator.translateQuoteRequest(message, intSessionId,
                    firmId, participantCompId, rejectCallback);
            case "S"  -> fixTranslator.translateQuote(message, intSessionId, rejectCallback);
            case "Z"  -> fixTranslator.translateQuoteCancel(message, intSessionId, rejectCallback);
            case "AJ" -> fixTranslator.translateQuoteResponse(message, intSessionId, rejectCallback);
            default   -> null;
        };

        if (rfqCommand != null) {
            if (!rfqTransport.send(rfqCommand)) {
                log.warn("RFQ command dropped (queue full) for sessionId={}", intSessionId);
            }
        }
    }

    /// Sets the recovery-complete flag. Called by `EventLogCatchUpReader` after catch-up
    /// is complete (Topology B/C).
    public void setRecoveryComplete() {
        recoveryComplete.set(true);
        log.info("Recovery complete — accepting new logons");
    }

    /// Enables or disables the quiescence gate. When enabled, new FIX logon
    /// attempts are refused. Existing sessions are unaffected.
    ///
    /// Set to `true` during a planned primary handoff to block new connections
    /// while in-flight orders drain. Set back to `false` if the handoff is
    /// aborted before lease release.
    ///
    /// @param waiting `true` to refuse new logons, `false` to allow them
    public void setQuiescenceWaiting(final boolean waiting) {
        this.quiescenceWaiting = waiting;
        log.info("Quiescence gate {}", waiting ? "enabled — new logons refused" : "disabled");
    }

    /// Returns the active sessions map (for admin queries).
    ///
    /// @return map of integer sessionId to session handler
    public Map<Integer, SessionHandler> activeSessions() {
        return activeSessions;
    }

    /// Returns the session rate-limit contexts map.
    ///
    /// @return map of integer sessionId to rate-limit context
    public Map<Integer, SessionRateLimitContext> sessionRateLimitContexts() {
        return sessionRateLimitContexts;
    }

    /// Returns the integer sessionId to QFJ SessionID map (for RFQ response delivery).
    ///
    /// @return map of integer sessionId to QFJ SessionID
    public Map<Integer, SessionID> idToFixSessionMap() {
        return idToFixSession;
    }

    /// ADR 022 / T-0057: install the venue-wide `OrderIdAllocator`.
    /// Called once at Spring context refresh from `SessionConfiguration`
    /// when `market.persistence.enabled=true`. Must be called before any
    /// FIX session can log on; ordering is enforced via the bean
    /// dependency graph (`OrderEntryFIXAcceptor.start()` runs after the
    /// wiring bean that calls this setter).
    ///
    /// @param allocator the venue-wide allocator (may be `null` to clear)
    public void setOrderIdAllocator(final @Nullable OrderIdAllocator allocator) {
        this.orderIdAllocator = allocator;
    }

    /// ADR 023 / T-0062: install the venue-wide `ParticipantIdAllocator`.
    /// Same lifecycle constraints as `setOrderIdAllocator`.
    ///
    /// @param allocator the venue-wide allocator (may be `null` to clear)
    public void setParticipantIdAllocator(
            final @Nullable ParticipantIdAllocator allocator) {
        this.participantIdAllocator = allocator;
    }

    // --- private helpers ---

    int allocateSessionId() {
        while (true) {
            int candidate = sessionIdCounter.getAndIncrement() & 0xFFFF;
            if (candidate == 0) {
                continue;
            }
            if (activeSessions.containsKey(candidate)) {
                continue;
            }
            if (pendingCancelAllRegistry.containsSessionId(candidate)) {
                continue;
            }
            return candidate;
        }
    }

    @SuppressWarnings("unchecked")
    private static Transport<MatchingCommand, MatchingEvent> nullTransport() {
        return new Transport<>() {
            @Override public boolean send(final MatchingCommand c) { return false; }
            @Override public @Nullable MatchingEvent poll() { return null; }
            @Override public int drain(final Consumer<MatchingEvent> h, final int limit) { return 0; }
            @Override public void close() {}
        };
    }
}
