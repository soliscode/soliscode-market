package com.soliscode.market.app.config;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.MarketDataFIXAcceptor;
import com.soliscode.market.session.BestPriceCache;
import com.soliscode.market.session.CancelOnDisconnectHandler;
import com.soliscode.market.session.CinbBestPriceMonitor;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.DropCopyDispatcher;
import com.soliscode.market.session.DuplicateEventFilter;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.ExecutionReportBuilder;
import com.soliscode.market.session.ExposureReleaseHandler;
import com.soliscode.market.session.FIXTranslator;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.KillSwitchNotifier;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.MarketAcceptor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.MassCancelTotalAffectedSemantics;
import com.soliscode.market.session.OpenOrderTracker;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.OrderEntryFIXAcceptor;
import com.soliscode.market.session.OrderIdAllocator;
import com.soliscode.market.session.ParticipantIdAllocator;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.PresetRejectCodeMapper;
import com.soliscode.market.session.ReferencePriceStore;
import com.soliscode.market.session.RejectCodeMapper;
import com.soliscode.market.session.RejectCodePreset;
import com.soliscode.market.session.SecurityStatusBroadcaster;
import com.soliscode.market.session.SecurityStatusRequestHandler;
import com.soliscode.market.session.SessionAdminCommandHandler;
import com.soliscode.market.session.SessionDispatcher;
import com.soliscode.market.session.SessionEventLogWatermark;
import com.soliscode.market.session.SessionRateLimitContextFactory;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionResponsePoller;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.session.TradeCaptureReportBuilder;
import com.soliscode.market.session.TradePairingCoordinator;
import com.soliscode.market.transport.inprocess.InProcessTransport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import quickfix.SessionID;

/// Wires the FIX session layer beans.
///
/// `PreTradeValidator` is provided by `PreTradeConfiguration` — not duplicated
/// here. [com.soliscode.market.session.PasswordAuthenticator],
/// [com.soliscode.market.session.CertificateCompIdValidator], and
/// [com.soliscode.market.session.AuthFailureThrottler] are provided by
/// `SecurityConfiguration` — not duplicated here.
@Configuration
@Profile("session-active")
public class SessionConfiguration {

    /// Creates session configuration.
    public SessionConfiguration() {}

    /// Creates the order context store.
    ///
    /// @return order context store
    @Bean
    public OrderContextStore orderContextStore() {
        return new OrderContextStore();
    }

    /// Shared map from dealer TargetCompID to stable dealer ID.
    /// Created here (no dependencies) to break the circular chain
    /// marketAcceptor → DealerListLoader → membershipBootstrap → marketAcceptor.
    /// Both `marketAcceptor` and `DealerListLoader` (via RfqConfiguration) inject
    /// this map; DealerListLoader populates it at bean-creation time and
    /// MarketAcceptor reads it at logon/logoff time.
    ///
    /// @return shared dealer-ID map
    @Bean
    public ConcurrentHashMap<String, Integer> dealerIdMap() {
        return new ConcurrentHashMap<>();
    }

    /// Creates the last trade price cache, pre-loaded from reference prices.
    ///
    /// @param referencePriceStore reference price store
    /// @return last trade price cache
    @Bean
    public LastTradePriceCache lastTradePriceCache(final ReferencePriceStore referencePriceStore) {
        var cache = new LastTradePriceCache(128);
        referencePriceStore.loadInto(cache);
        return cache;
    }

    /// Creates the best price cache.
    ///
    /// @return best price cache
    @Bean
    public BestPriceCache bestPriceCache() {
        return new BestPriceCache(128);
    }

    /// Creates the market state manager.
    ///
    /// @return market state manager
    @Bean
    public MarketStateManager marketStateManager() {
        return new MarketStateManager();
    }

    /// Creates the session trading state cache, initialized to CONTINUOUS.
    ///
    /// @param props market properties
    /// @return session trading state cache
    @Bean
    public SessionTradingStateCache sessionTradingStateCache(final MarketProperties props) {
        var cache = new SessionTradingStateCache();
        if (props.instruments()
            != null) {
            props.instruments().forEach(i -> cache.setState(i.id(), TradingState.CONTINUOUS));
        }
        return cache;
    }

    /// Creates the kill switch registry.
    ///
    /// @return kill switch registry
    @Bean
    public KillSwitchRegistry killSwitchRegistry() {
        return new KillSwitchRegistry();
    }

    /// Creates the kill switch notifier.
    ///
    /// @return kill switch notifier
    @Bean
    public KillSwitchNotifier killSwitchNotifier() {
        // null sessionId — notifier defers until a session is attached
        return new KillSwitchNotifier(null);
    }

    /// Creates the pending cancel-all registry.
    ///
    /// @return pending cancel-all registry
    @Bean
    public PendingCancelAllRegistry pendingCancelAllRegistry() {
        return new PendingCancelAllRegistry();
    }

    /// Creates the execution ID generator.
    ///
    /// @param props market properties
    /// @return exec ID generator
    @Bean
    public ExecIdGenerator execIdGenerator(final MarketProperties props) {
        // Topology A: in-memory counter starting at 1.
        // Topology B/C: ExecIdGenerator reads initial value from persistence (handled in
        // PersistenceConfiguration recovery flow).
        return new ExecIdGenerator(1L);
    }

    /// Creates the duplicate event filter.
    ///
    /// @param props market properties
    /// @return duplicate event filter
    @Bean
    public DuplicateEventFilter duplicateEventFilter(final MarketProperties props) {
        int shardCount = (props.matching() != null) ? props.matching().threadCount() : 1;
        return new DuplicateEventFilter(shardCount);
    }

    /// Creates the execution report builder.
    ///
    /// @param execIdGenerator exec ID generator
    /// @param duplicateEventFilter duplicate event filter
    /// @param instrumentService instrument service
    /// @param lastTradePriceCache last trade price cache
    /// @return execution report builder
    @Bean
    public ExecutionReportBuilder executionReportBuilder(
            final ExecIdGenerator execIdGenerator,
            final DuplicateEventFilter duplicateEventFilter,
            final InstrumentService instrumentService,
            final LastTradePriceCache lastTradePriceCache) {
        return new ExecutionReportBuilder(
                execIdGenerator, duplicateEventFilter,
                instrumentService, lastTradePriceCache);
    }

    /// Creates the FIX message translator.
    ///
    /// @param instrumentService instrument service
    /// @param membershipService membership service
    /// @param sessionRegistry participant registry
    /// @param orderContextStore order context store
    /// @param preTradeValidator pre-trade validator
    /// @return FIX translator
    @Bean
    public FIXTranslator fixTranslator(
            final InstrumentService instrumentService,
            final MembershipService membershipService,
            final SessionRegistry sessionRegistry,
            final OrderContextStore orderContextStore,
            final PreTradeValidator preTradeValidator,
            final MarketFeatureSet featureSet,
            final RejectCodeMapper rejectCodeMapper,
            final MarketProperties props) {

        // MatchingCommandFactory: wraps MutableMatchingCommand for Topology A.
        // In Topology B/C the same factory works since the transport handles encoding.
        FIXTranslator.MatchingCommandFactory commandFactory =
                new FIXTranslator.MatchingCommandFactory() {
                    @Override
                    public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                            final int side, final int orderType, final int accountId, final int firmId,
                            final long price, final long stopPrice, final long qty, final long displayQty,
                            final long minQty, final int timeInForce,
                            final long receiptTimestampNs, final String clOrdId,
                            final byte pegType, final int pegOffset, final long pegLimitPrice,
                            final int execInstFlags) {
                        return new MutableMatchingCommand()
                                .commandType(1) // NEW_ORDER
                                .sessionId(sessionId)
                                .instrumentId(instrumentId)
                                .orderId(orderId)
                                .side(side)
                                .orderType(orderType)
                                .accountId(accountId)
                                .firmId(firmId)
                                .price(price)
                                .stopPrice(stopPrice)
                                .quantity(qty)
                                .displayQuantity(displayQty)
                                .minQuantity(minQty)
                                .timeInForce(timeInForce)
                                .receiptTimestampNs(receiptTimestampNs)
                                .clOrdId(clOrdId)
                                .pegType(pegType)
                                .pegOffset(pegOffset)
                                .pegLimitPrice(pegLimitPrice)
                                .execInstFlags(execInstFlags);
                    }

                    @Override
                    public MatchingCommand cancel(final int sessionId, final int instrumentId, final long orderId) {
                        return new MutableMatchingCommand()
                                .commandType(2) // CANCEL
                                .sessionId(sessionId)
                                .instrumentId(instrumentId)
                                .orderId(orderId);
                    }

                    @Override
                    public MatchingCommand cancelReplace(final int sessionId, final int instrumentId,
                            final long orderId, final int side, final int orderType, final int accountId,
                            final int firmId,
                            final long price, final long stopPrice, final long qty, final long displayQty,
                            final long minQty, final int timeInForce,
                            final long receiptTimestampNs, final String clOrdId,
                            final byte pegType, final int pegOffset, final long pegLimitPrice,
                            final int execInstFlags) {
                        return new MutableMatchingCommand()
                                .commandType(3) // CANCEL_REPLACE
                                .sessionId(sessionId)
                                .instrumentId(instrumentId)
                                .orderId(orderId)
                                .side(side)
                                .orderType(orderType)
                                .accountId(accountId)
                                .firmId(firmId)
                                .price(price)
                                .stopPrice(stopPrice)
                                .quantity(qty)
                                .displayQuantity(displayQty)
                                .minQuantity(minQty)
                                .timeInForce(timeInForce)
                                .receiptTimestampNs(receiptTimestampNs)
                                .clOrdId(clOrdId)
                                .pegType(pegType)
                                .pegOffset(pegOffset)
                                .pegLimitPrice(pegLimitPrice)
                                .execInstFlags(execInstFlags);
                    }
                };

        // T-0043: resolve `market.session.exec-inst.cancel-replace-policy`,
        // defaulting to REJECT_ON_CHANGE when absent.
        ExecInstCancelReplacePolicy policy =
                ExecInstCancelReplacePolicy.REJECT_ON_CHANGE;
        if (props.session() != null && props.session().execInst() != null
                && props.session().execInst().cancelReplacePolicy() != null) {
            policy = props.session().execInst().cancelReplacePolicy();
        }

        return new FIXTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, commandFactory, featureSet,
                policy, rejectCodeMapper);
    }

    /// Per-venue `OrdRejReason` mapper (T-0054 / ADR 021). The
    /// preset comes from `market.session.reject-codes.preset` (one
    /// of `FIX_SPEC`, `NYSE_STYLE`, `NASDAQ_STYLE`, `CME_STYLE`;
    /// defaults to `FIX_SPEC`); per-cause overrides come from
    /// `market.session.reject-codes.overrides` (a map keyed by
    /// `RejectCause` enum name to integer wire value). When the
    /// `reject-codes` block is absent, the FIX-spec default mapping
    /// applies — preserving pre-T-0054 wire behaviour.
    ///
    /// @param props market properties
    /// @return the configured reject-code mapper
    @Bean
    public RejectCodeMapper rejectCodeMapper(final MarketProperties props) {
        return buildRejectCodeMapper(
                props.session() != null ? props.session().rejectCodes() : null);
    }

    /// Static helper extracted for direct unit testing; the
    /// `@Bean` factory above thin-wraps this. Reads the preset
    /// (default `FIX_SPEC`) and per-cause overrides (default
    /// empty) from the optional `RejectCodes` block.
    ///
    /// @param cfg the parsed reject-codes config block; null
    ///            permitted (= FIX-spec defaults)
    /// @return the configured reject-code mapper
    static RejectCodeMapper buildRejectCodeMapper(
            final MarketProperties.SessionStore.@Nullable
            RejectCodes cfg) {
        RejectCodePreset preset =
                RejectCodePreset.FIX_SPEC;
        Map<RejectCause, Integer> overrides = Map.of();
        if (cfg != null) {
            if (cfg.preset() != null) {
                preset = cfg.preset();
            }
            if (cfg.overrides() != null) {
                overrides = cfg.overrides();
            }
        }
        return new PresetRejectCodeMapper(preset, overrides);
    }

    /// Creates the session dispatcher that routes commands to shard transports.
    ///
    /// @param props market properties
    /// @param matchingTransport matching transport
    /// @return session dispatcher
    @Bean
    @SuppressWarnings("unchecked")
    public SessionDispatcher sessionDispatcher(
            final MarketProperties props,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport) {

        int shardCount = (props.matching() != null) ? props.matching().threadCount() : 1;
        // In Topology A all instruments route to shard 0 via the single InProcessTransport.
        Transport<MatchingCommand, MatchingEvent>[] shards =
                (Transport<MatchingCommand, MatchingEvent>[]) new Transport[shardCount];
        for (int i = 0; i < shardCount; i++) {
            shards[i] = matchingTransport;
        }

        int maxInstrumentId = 0;
        if (props.instruments()
            != null) {
            for (var instr : props.instruments()) {
                maxInstrumentId = Math.max(maxInstrumentId, instr.id());
            }
        }
        int[] instrumentToShardMap = new int[maxInstrumentId + 1];
        if (props.instruments()
            != null) {
            for (var instr : props.instruments()) {
                instrumentToShardMap[instr.id()] = instr.shard() % shardCount;
            }
        }

        return new SessionDispatcher(shards, instrumentToShardMap);
    }

    /// T-0046 — Wires the CINB monitor and registers it as the
    /// [BestPriceCache] change listener. The monitor runs on the
    /// session thread (T1) inside [BestPriceCache#update]; on every
    /// best-bid or best-ask change for an instrument it scans
    /// [OrderContextStore] for resting CINB orders that are no
    /// longer at the best and dispatches a session-originated Cancel
    /// via the shared [SessionDispatcher].
    ///
    /// @param bestPriceCache   the singleton best-price cache
    /// @param orderContextStore shared order context store
    /// @param sessionDispatcher singleton dispatcher to the matching layer
    /// @param fixTranslator     FIX translator (used for `buildCancel`)
    /// @return the wired monitor
    @Bean
    public CinbBestPriceMonitor cinbBestPriceMonitor(
            final BestPriceCache bestPriceCache,
            final OrderContextStore orderContextStore,
            final SessionDispatcher sessionDispatcher,
            final FIXTranslator fixTranslator) {
        var monitor = new CinbBestPriceMonitor(
                orderContextStore,
                (sessionId, instrumentId, orderId) -> sessionDispatcher.dispatch(
                        fixTranslator.buildCancel(sessionId, instrumentId, orderId)));
        bestPriceCache.setListener(monitor);
        return monitor;
    }

    /// Creates the cancel-on-disconnect handler.
    ///
    /// @param sessionRegistry participant registry
    /// @param orderContextStore order context store
    /// @param sessionDispatcher session dispatcher
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @return cancel-on-disconnect handler
    @Bean
    public CancelOnDisconnectHandler cancelOnDisconnectHandler(
            final SessionRegistry sessionRegistry,
            final OrderContextStore orderContextStore,
            final SessionDispatcher sessionDispatcher,
            final PendingCancelAllRegistry pendingCancelAllRegistry,
            final @Autowired(required = false) ParticipantIdAllocator participantIdAllocator) {

        CancelOnDisconnectHandler.CancelAllCommandFactory cancelFactory = sessionId ->
                new MutableMatchingCommand()
                        .commandType(4) // CANCEL_ALL
                        .sessionId(sessionId);

        CancelOnDisconnectHandler handler = new CancelOnDisconnectHandler(
                sessionRegistry, orderContextStore,
                sessionDispatcher, pendingCancelAllRegistry, cancelFactory);
        if (participantIdAllocator != null) {
            handler.setParticipantIdAllocator(participantIdAllocator);
        }
        return handler;
    }

    /// Creates the GTD order expiry monitor.
    ///
    /// @param sessionDispatcher session dispatcher
    /// @param cancelOnDisconnectHandler cancel-on-disconnect handler
    /// @return GTD expiry monitor
    @Bean
    public GtdExpiryMonitor gtdExpiryMonitor(
            final SessionDispatcher sessionDispatcher,
            final CancelOnDisconnectHandler cancelOnDisconnectHandler) {

        // Per-order Cancel command factory: each expired GTD order produces a
        // single-target Cancel (commandType=2) addressed to that orderId.
        GtdExpiryMonitor.GtdCancelCommandFactory cancelFactory =
                (sessionId, instrumentId, orderId) ->
                        new MutableMatchingCommand()
                                .commandType(2) // CANCEL
                                .sessionId(sessionId)
                                .instrumentId(instrumentId)
                                .orderId(orderId);

        return new GtdExpiryMonitor(sessionDispatcher, cancelFactory);
    }

    /// Creates the session admin command handler.
    ///
    /// @param membershipService firm / account entity registry (firm-level
    ///                          suspension replaces the Phase-1
    ///                          `ParticipantSuspensionRegistry`)
    /// @param sessionRegistry session registry
    /// @param orderContextStore order context store
    /// @param killSwitchNotifier kill switch notifier
    /// @return session admin command handler
    @Bean
    public SessionAdminCommandHandler sessionAdminCommandHandler(
            final MembershipService membershipService,
            final SessionRegistry sessionRegistry,
            final OrderContextStore orderContextStore,
            final KillSwitchNotifier killSwitchNotifier) {
        return new SessionAdminCommandHandler(
                membershipService,
                sessionRegistry,
                orderContextStore,
                killSwitchNotifier,
                Collections.synchronizedMap(new HashMap<>()));
    }

    /// sessionLayerAdminCommandHandler bean is defined in AdminConfiguration
    /// (canonical location) — do not duplicate here.

    /// Creates the market acceptor that handles FIX session lifecycle.
    ///
    /// @param sessionRegistry participant registry
    /// @param instrumentService instrument service
    /// @param orderContextStore order context store
    /// @param sessionDispatcher session dispatcher
    /// @param rfqTransport RFQ transport (optional)
    /// @param marketStateManager market state manager
    /// @param lastTradePriceCache last trade price cache
    /// @param bestPriceCache best price cache
    /// @param gtdExpiryMonitor GTD expiry monitor
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @param dropCopyDispatcher drop copy dispatcher (optional)
    /// @param execIdGenerator exec ID generator
    /// @param cancelOnDisconnectHandler cancel-on-disconnect handler
    /// @param fixTranslator FIX translator
    /// @param executionReportBuilder execution report builder
    /// @param tradeCaptureReportBuilder trade capture report builder (optional)
    /// @param matchingTransport matching transport
    /// @param rateLimitContextFactory rate limit context factory (optional)
    /// @return market acceptor
    @Bean
    public MarketAcceptor marketAcceptor(
            final SessionRegistry sessionRegistry,
            final InstrumentService instrumentService,
            final OrderContextStore orderContextStore,
            final SessionDispatcher sessionDispatcher,
            final @Autowired(required = false) Transport<RfqCommand, RfqEvent> rfqTransport,
            final MarketStateManager marketStateManager,
            final LastTradePriceCache lastTradePriceCache,
            final BestPriceCache bestPriceCache,
            final GtdExpiryMonitor gtdExpiryMonitor,
            final PendingCancelAllRegistry pendingCancelAllRegistry,
            final @Autowired(required = false) DropCopyDispatcher dropCopyDispatcher,
            final ExecIdGenerator execIdGenerator,
            final CancelOnDisconnectHandler cancelOnDisconnectHandler,
            final FIXTranslator fixTranslator,
            final ExecutionReportBuilder executionReportBuilder,
            final @Autowired(required = false) TradeCaptureReportBuilder tradeCaptureReportBuilder,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final @Autowired(required = false)
            SessionRateLimitContextFactory rateLimitContextFactory,
            final ConcurrentHashMap<String, Integer> dealerIdMap,
            final MarketFeatureSet featureSet,
            final @Autowired(required = false) OrderIdAllocator orderIdAllocator,
            final @Autowired(required = false) ParticipantIdAllocator participantIdAllocator,
            final MarketProperties props) {

        // Per-session transport map: in Topology A all sessions share one transport.
        // In Topology B/C each session has its own SpscArrayQueue return path;
        // for now wire single shared transport.
        Map<SessionID, Transport<MatchingCommand, MatchingEvent>> perSessionTransports =
                new HashMap<>();

        // topologyA = true when InProcessTransport is on the classpath and active
        boolean topologyA = matchingTransport instanceof
                InProcessTransport;

        // T-0041: resolve `market.session.mass-cancel.total-affected-semantics`
        // (default DISPATCHED) and `confirmation-timeout-seconds` (default 5).
        MassCancelTotalAffectedSemantics massCancelSemantics =
                MassCancelTotalAffectedSemantics.DISPATCHED;
        int massCancelTimeoutSeconds = 5;
        if (props.session() != null && props.session().massCancel() != null) {
            MarketProperties.SessionStore.MassCancel mc = props.session().massCancel();
            if (mc.totalAffectedSemantics() != null) {
                massCancelSemantics = mc.totalAffectedSemantics();
            }
            if (mc.confirmationTimeoutSeconds() != null
                    && mc.confirmationTimeoutSeconds() > 0) {
                massCancelTimeoutSeconds = mc.confirmationTimeoutSeconds();
            }
        }

        ScheduledExecutorService massCancelTimeoutExecutor = null;
        if (massCancelSemantics
                == MassCancelTotalAffectedSemantics.CONFIRMED) {
            massCancelTimeoutExecutor = Executors
                    .newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "mass-cancel-timeout");
                        t.setDaemon(true);
                        return t;
                    });
        }

        MarketAcceptor acceptor = new MarketAcceptor(
                sessionRegistry,
                instrumentService,
                orderContextStore,
                sessionDispatcher,
                rfqTransport,
                marketStateManager,
                lastTradePriceCache,
                bestPriceCache,
                gtdExpiryMonitor,
                pendingCancelAllRegistry,
                dropCopyDispatcher,
                execIdGenerator,
                cancelOnDisconnectHandler,
                fixTranslator,
                executionReportBuilder,
                tradeCaptureReportBuilder,
                perSessionTransports,
                matchingTransport,
                rateLimitContextFactory,
                topologyA,
                dealerIdMap,
                featureSet,
                massCancelSemantics,
                massCancelTimeoutSeconds,
                massCancelTimeoutExecutor);
        // ADR 022 / T-0057: install the venue-wide orderId allocator
        // when persistence is enabled. Absent in Topology A and any
        // deployment with `market.persistence.enabled=false`, in which
        // case `SessionHandler` falls back to its per-handler counter.
        if (orderIdAllocator != null) {
            acceptor.setOrderIdAllocator(orderIdAllocator);
        }
        // ADR 023 / T-0062: install the venue-wide participantId
        // allocator when persistence is enabled. Absent in Topology A,
        // in which case `MarketAcceptor` falls through to
        // `participantId=0` for new sessions.
        if (participantIdAllocator != null) {
            acceptor.setParticipantIdAllocator(participantIdAllocator);
        }
        return acceptor;
    }

    /// T-0035 — broadcaster that fans `35=f SecurityStatus` to every
    /// logged-in FIX session on each
    /// `SessionTradingStateCache` transition. Registers itself as a
    /// transition listener at construction. Silent-when-disabled per the
    /// feature catalog (Rule R-05).
    ///
    /// @param cache               trading-state cache
    /// @param instrumentService   instrument lookup for symbol resolution
    /// @param marketAcceptor      live source of logged-in session ids
    /// @param featureSet          venue feature catalog
    /// @return the broadcaster bean
    @Bean
    public SecurityStatusBroadcaster securityStatusBroadcaster(
            final SessionTradingStateCache cache,
            final InstrumentService instrumentService,
            final MarketAcceptor marketAcceptor,
            final MarketFeatureSet featureSet) {
        return new SecurityStatusBroadcaster(
                cache, instrumentService,
                marketAcceptor::loggedInSessionIds,
                featureSet,
                SecurityStatusBroadcaster.MessageSender.qfjDefault());
    }

    /// T-0035 — handler for participant `SecurityStatusRequest (35=e)`
    /// messages. Wired into `MarketAcceptor` post-construction so the
    /// acceptor's `fromApp` intercepts 35=e before SessionHandler routes.
    ///
    /// @param broadcaster        broadcaster (opt-out registry + snapshot send)
    /// @param cache              trading-state source for snapshot replies
    /// @param instrumentService  symbol → instrumentId resolver
    /// @param marketAcceptor     acceptor to install the handler on
    /// @return the handler bean
    @Bean
    public SecurityStatusRequestHandler securityStatusRequestHandler(
            final SecurityStatusBroadcaster broadcaster,
            final SessionTradingStateCache cache,
            final InstrumentService instrumentService,
            final MarketAcceptor marketAcceptor) {
        SecurityStatusRequestHandler handler =
                new SecurityStatusRequestHandler(broadcaster, cache, instrumentService);
        marketAcceptor.setSecurityStatusRequestHandler(handler);
        return handler;
    }

    /// Creates and starts the order entry FIX acceptor.
    ///
    /// @param marketAcceptor market acceptor
    /// @param properties market properties
    /// @param passwordAuthenticator password authenticator
    /// @param forceLogoutOldEnabled whether to force-logout old sessions
    /// @return order entry FIX acceptor
    @Bean(initMethod = "start", destroyMethod = "stop")
    @DependsOn("sessionContextRecoveryHook")
    public OrderEntryFIXAcceptor orderEntryFIXAcceptor(
            final MarketAcceptor marketAcceptor,
            final MarketProperties properties,
            final PasswordAuthenticator passwordAuthenticator,
            final @Value(
                    "${market.session.force-logout-old.enabled:true}")
            boolean forceLogoutOldEnabled,
            final MembershipService membershipService) {
        // Only register order entry sessions (exclude market data and drop copy
        // sessions) on the order entry acceptor. Drop copy sessions are served
        // by DropCopyFIXAcceptor on a dedicated port (Phase E). The legacy
        // `!targetCompId.startsWith("MD")` filter was removed alongside its
        // counterpart in MarketDataConfiguration — a session is treated as
        // ORDER_ENTRY iff its explicit `session-type` is neither MARKET_DATA
        // nor DROP_COPY (null sessionType ⇒ ORDER_ENTRY).
        List<OrderEntryFIXAcceptor.SessionConfig> sessions =
                properties.allSessions().stream()
                        .filter(s -> !"MARKET_DATA".equalsIgnoreCase(s.sessionType()))
                        .filter(s -> !"DROP_COPY".equalsIgnoreCase(s.sessionType()))
                        .map(s -> new OrderEntryFIXAcceptor.SessionConfig(
                                Objects.requireNonNull(s.senderCompId()),
                                s.targetCompId(),
                                s.heartbeatInterval()))
                        .toList();
        return new OrderEntryFIXAcceptor(
                marketAcceptor,
                Objects.requireNonNull(properties.orderEntry()).port(),
                sessions,
                passwordAuthenticator,
                forceLogoutOldEnabled,
                membershipService);
    }

    /// Creates the exposure release handler for fill processing.
    ///
    /// @param openOrderTracker open order tracker
    /// @param firmOpenOrderTracker firm open order tracker
    /// @param orderContextStore order context store
    /// @return exposure release handler
    @Bean
    public ExposureReleaseHandler exposureReleaseHandler(
            final OpenOrderTracker openOrderTracker,
            final FirmOpenOrderTracker firmOpenOrderTracker,
            final OrderContextStore orderContextStore) {
        return new ExposureReleaseHandler(openOrderTracker, firmOpenOrderTracker, orderContextStore);
    }

    /// Creates the position fill handler.
    ///
    /// @param positionStore position store
    /// @param dailyVolumeStore daily volume store
    /// @param orderContextStore order context store
    /// @return position fill handler
    @Bean
    public PositionFillHandler positionFillHandler(
            final PositionStore positionStore,
            final DailyVolumeStore dailyVolumeStore,
            final OrderContextStore orderContextStore) {
        return new PositionFillHandler(positionStore, dailyVolumeStore, orderContextStore);
    }

    /// Creates and starts the session response poller.
    ///
    /// @param marketAcceptor market acceptor
    /// @param matchingTransport matching transport
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @param tradePairingCoordinator trade pairing coordinator (optional)
    /// @param exposureReleaseHandler exposure release handler
    /// @param positionFillHandler position fill handler
    /// @return session response poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    public SessionResponsePoller sessionResponsePoller(
            final MarketAcceptor marketAcceptor,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final PendingCancelAllRegistry pendingCancelAllRegistry,
            final @Autowired(required = false)
            TradePairingCoordinator tradePairingCoordinator,
            final ExposureReleaseHandler exposureReleaseHandler,
            final PositionFillHandler positionFillHandler,
            final SessionTradingStateCache sessionTradingStateCache,
            final OrderContextStore orderContextStore,
            final SessionRegistry sessionRegistry) {
        // Per ADR 020, the poller's cross-process restart fallback
        // resolves a participant's live sessionId via the
        // senderCompID carried on `OrderContext` when the orderId-
        // encoded sessionId is stale.
        return new SessionResponsePoller(
                marketAcceptor.activeSessions(),
                matchingTransport,
                pendingCancelAllRegistry,
                tradePairingCoordinator,
                exposureReleaseHandler,
                positionFillHandler,
                sessionTradingStateCache,
                orderContextStore,
                sessionRegistry);
    }

    /// Creates the test reset service for integration test
    /// isolation.
    ///
    /// @param orderContextStore order context store
    /// @param pendingCancelAllRegistry pending cancel-all
    ///     registry
    /// @param matchingTransport matching transport
    /// @param marketAcceptor market acceptor
    /// @param depthCacheStore depth cache store
    /// @param marketDataFIXAcceptor market data FIX acceptor
    /// @param positionStore position store
    /// @param dailyVolumeStore daily volume store
    /// @param tradePairingCoordinator drop-copy pairing
    ///     coordinator; null when drop copy is disabled
    /// @param sessionResponsePoller session response poller
    /// @return test reset service
    @Bean
    @ConditionalOnProperty(
            name = "market.testing.reset-enabled",
            havingValue = "true")
    public TestResetService testResetService(
            final OrderContextStore orderContextStore,
            final PendingCancelAllRegistry
                    pendingCancelAllRegistry,
            final Transport<MatchingCommand, MatchingEvent>
                    matchingTransport,
            final MarketAcceptor marketAcceptor,
            final DepthCacheStore
                    depthCacheStore,
            final @Autowired(required = false)
            MarketDataFIXAcceptor
                    marketDataFIXAcceptor,
            final PositionStore
                    positionStore,
            final DailyVolumeStore
                    dailyVolumeStore,
            final @Autowired(required = false)
            TradePairingCoordinator
                    tradePairingCoordinator,
            final @Autowired(required = false)
            SessionResponsePoller
                    sessionResponsePoller,
            final KillSwitchRegistry
                    killSwitchRegistry,
            final @Autowired(required = false)
            TradingScheduler
                    tradingScheduler,
            final MembershipService
                    membershipService) {
        return new TestResetService(
                orderContextStore,
                pendingCancelAllRegistry,
                matchingTransport,
                marketAcceptor.activeSessions(),
                depthCacheStore, marketDataFIXAcceptor,
                positionStore, dailyVolumeStore,
                tradePairingCoordinator,
                sessionResponsePoller,
                killSwitchRegistry,
                tradingScheduler,
                membershipService);
    }

    // -------------------------------------------------------------------------
    // Session-layer crash recovery (Topology B/C)
    // -------------------------------------------------------------------------

    /// Creates the session event-log watermark when persistence is enabled.
    /// The watermark tracks the Chronicle Queue position last consumed by the
    /// session layer so catch-up reads can resume from the correct offset.
    ///
    /// @param props market properties
    /// @return opened watermark
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public SessionEventLogWatermark sessionEventLogWatermark(final MarketProperties props) {
        String path = props.persistence().eventLogPath() + "-session-watermark";
        var watermark = new SessionEventLogWatermark(path);
        try {
            watermark.open();
        } catch (IOException e) {
            throw new RuntimeException("Failed to open session event-log watermark at " + path, e);
        }
        return watermark;
    }

    /// Creates the venue-wide `OrderIdAllocator` (ADR 022).
    ///
    /// Backed by a small file at `${event-log-path}-orderid-watermark`
    /// (one little-endian int64: the next-allocation-and-buffer upper
    /// bound). Every `SessionHandler.nextOrderId()` call delegates to
    /// this allocator for the lower-48-bit counter portion of the
    /// `orderId`, eliminating cross-process orderId collision at the
    /// counter dimension. The allocator's forward-buffered persistence
    /// (default `N = 10 000` allocations per fsync) keeps the order
    /// hot path effectively allocation-free and I/O-free.
    ///
    /// Absent in Topology A (`market.persistence.enabled=false`); the
    /// session layer falls back to per-handler counters (no restart
    /// scenario in single-process Topology A).
    ///
    /// @param props market properties
    /// @return opened allocator
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public OrderIdAllocator orderIdAllocator(final MarketProperties props) {
        String path = props.persistence().eventLogPath() + "-orderid-watermark";
        var allocator = new OrderIdAllocator(path);
        try {
            allocator.open();
        } catch (IOException e) {
            throw new RuntimeException("Failed to open orderId allocator at " + path, e);
        }
        return allocator;
    }

    /// Creates the venue-wide `ParticipantIdAllocator` (ADR 023 / T-0062).
    ///
    /// Backed by an append-only text file at
    /// `${event-log-path}-participant-id-map` (lines:
    /// `<senderCompID>\t<participantId>\n`). Resolves a stable
    /// `participantId` for each participant senderCompID; the value is
    /// embedded on every outbound `MatchingCommand` so the matching
    /// layer's `participantOrders` index is keyed on a venue-monotonic
    /// identity rather than the volatile 16-bit `sessionId`.
    ///
    /// Absent in Topology A (`market.persistence.enabled=false`); the
    /// session layer falls back to `participantId=0` for all sessions
    /// and the matching layer skips per-participant indexing.
    ///
    /// @param props market properties
    /// @return opened allocator
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public ParticipantIdAllocator participantIdAllocator(final MarketProperties props) {
        String path = props.persistence().eventLogPath() + "-participant-id-map";
        var allocator = new ParticipantIdAllocator(path);
        try {
            allocator.open();
        } catch (IOException e) {
            throw new RuntimeException("Failed to open participantId allocator at " + path, e);
        }
        return allocator;
    }


    /// Drives the cross-process restart recovery sequence — replays
    /// the durable `OrderContextStore` log (the writer is attached
    /// in `PersistenceConfiguration.orderContextLogWriter`), then
    /// runs `EventLogCatchUpReader.catchUp()` to bring fill state
    /// forward from the watermark. The hook is always created; when
    /// persistence is disabled both the writer and the catch-up
    /// reader are absent and the hook is a no-op.
    ///
    /// `OrderEntryFIXAcceptor` declares `@DependsOn("sessionContextRecoveryHook")`
    /// so the recovery sequence completes before the FIX listener
    /// begins accepting logons. See ADR 020
    /// (`docs/system-design/system/decisions/020-ownership-identity-across-restart.md`).
    ///
    /// @param store        order context store (`PersistenceConfiguration`
    ///                     attaches a writer to it before this hook fires)
    /// @param writer       durable writer (null when persistence disabled —
    ///                     used here as a presence signal, no setLogWriter call)
    /// @param catchUp      event-log catch-up reader (null when persistence disabled)
    /// @return marker bean indicating recovery is complete
    @Bean
    public SessionContextRecoveryHook sessionContextRecoveryHook(
            final OrderContextStore store,
            final @Autowired(required = false) OrderContextLogWriter writer,
            final @Autowired(required = false) EventLogCatchUpReader catchUp,
            final @Autowired(required = false) MarketAcceptor marketAcceptor) {
        return new SessionContextRecoveryHook(store, writer, catchUp, marketAcceptor);
    }

    /// Creates the event-log catch-up reader when persistence is enabled.
    /// Called programmatically by test harnesses (and optionally by an
    /// `ApplicationRunner` in production) to replay session state from the
    /// matching-layer event log before the FIX acceptor begins accepting logons.
    ///
    /// @param watermark session event-log watermark
    /// @param orderContextStore order context store
    /// @param executionReportBuilder execution report builder
    /// @param duplicateEventFilter duplicate event filter
    /// @param tailerSupplier Chronicle Queue tailer supplier
    /// @param props market properties
    /// @return event-log catch-up reader
    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public EventLogCatchUpReader eventLogCatchUpReader(
            final SessionEventLogWatermark watermark,
            final OrderContextStore orderContextStore,
            final ExecutionReportBuilder executionReportBuilder,
            final DuplicateEventFilter duplicateEventFilter,
            final @Autowired(required = false) EventLogTailerSupplier tailerSupplier,
            final MarketProperties props) {
        if (tailerSupplier == null) {
            throw new IllegalStateException(
                    "EventLogTailerSupplier bean is required when persistence.enabled=true");
        }
        int shardCount = props.matching() != null ? props.matching().threadCount() : 1;
        return new EventLogCatchUpReader(
                watermark, orderContextStore, executionReportBuilder,
                duplicateEventFilter, shardCount, tailerSupplier);
    }
}
