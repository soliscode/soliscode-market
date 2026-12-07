/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.EventLogTailerSupplier;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.RejectCause;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.SessionProtocol;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.MarketDataArtioAcceptor;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.session.ArtioExecutionReportBuilder;
import com.soliscode.market.session.ArtioFixTranslator;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ArtioRfqResponsePoller;
import com.soliscode.market.session.ArtioSecurityStatusBroadcaster;
import com.soliscode.market.session.ArtioSecurityStatusRequestHandler;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.BestPriceCache;
import com.soliscode.market.session.BlockSweep;
import com.soliscode.market.session.CancelOnDisconnectHandler;
import com.soliscode.market.session.CinbBestPriceMonitor;
import com.soliscode.market.session.DailySequenceReset;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.DropCopyService;
import com.soliscode.market.session.DuplicateEventFilter;
import com.soliscode.market.session.EventLogCatchUpReader;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.ExecInstCancelReplacePolicy;
import com.soliscode.market.session.ExposureReleaseHandler;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.InstrumentDiscovery;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.LogBlocks;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.MassCancelTotalAffectedSemantics;
import com.soliscode.market.session.MassCancelUnknownInstrument;
import com.soliscode.market.session.OeOutboundSender;
import com.soliscode.market.session.OfflineSessions;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.OrderContextLogWriter;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.OrderIdAllocator;
import com.soliscode.market.session.ParticipantIdAllocator;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.PositionFillHandler;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.PresetRejectCodeMapper;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.ReferencePriceStore;
import com.soliscode.market.session.RejectCodeMapper;
import com.soliscode.market.session.RejectCodePreset;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.RfqIds;
import com.soliscode.market.session.SessionAdminCommandHandler;
import com.soliscode.market.session.SessionDispatcher;
import com.soliscode.market.session.SessionIds;
import com.soliscode.market.session.SessionJournalPosition;
import com.soliscode.market.session.SessionRateLimitContextFactory;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.session.fixp.FixpOrderEntry;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.inprocess.InMemoryEventJournal;
import com.soliscode.market.transport.inprocess.InProcessTransport;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.engine.SessionInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;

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

    /// Creates the order context store. T-0271: a closed order's context is kept for
    /// `market.session.closed-orders.context-retention` (default 60 s, at most
    /// `context-max`, default 200 000 orders), its `ClOrdID` for `clordid-retention` (default
    /// 10 min, at most `clordid-max`, default 1 000 000); see [OrderContextStore#retention].
    ///
    /// @param contextRetention how long a closed order's context is kept
    /// @param contextMax the most closed orders' contexts kept
    /// @param clOrdIdRetention how long a closed order's `ClOrdID` is kept
    /// @param clOrdIdMax the most closed orders' `ClOrdID`s kept
    /// @return order context store
    @Bean
    public OrderContextStore orderContextStore(
            final @Value("${market.session.closed-orders.context-retention:60s}") Duration contextRetention,
            final @Value("${market.session.closed-orders.context-max:200000}") int contextMax,
            final @Value("${market.session.closed-orders.clordid-retention:10m}") Duration clOrdIdRetention,
            final @Value("${market.session.closed-orders.clordid-max:1000000}") int clOrdIdMax) {
        OrderContextStore store = new OrderContextStore();
        store.retention(contextRetention.toMillis(), contextMax, clOrdIdRetention.toMillis(), clOrdIdMax);
        return store;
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
    /// @param instrumentsProps instrument definitions to seed the cache
    /// @return session trading state cache
    @Bean
    public SessionTradingStateCache sessionTradingStateCache(final InstrumentsProperties instrumentsProps) {
        var cache = new SessionTradingStateCache();
        if (instrumentsProps.instruments() != null) {
            instrumentsProps.instruments().forEach(i -> cache.setState(i.id(), TradingState.CONTINUOUS));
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

    /// Creates the pending cancel-all registry.
    ///
    /// @return pending cancel-all registry
    @Bean
    public PendingCancelAllRegistry pendingCancelAllRegistry() {
        return new PendingCancelAllRegistry();
    }

    /// Creates the execution ID generator.
    ///
    /// @return exec ID generator
    @Bean
    public ExecIdGenerator execIdGenerator() {
        // Topology A: in-memory counter starting at 1.
        // Topology B/C: ExecIdGenerator reads initial value from persistence (handled in
        // PersistenceConfiguration recovery flow).
        // T-0513 (ADR 056): with the matching cluster, the gateway's read-back puts the ids under
        // the identity of its fence record before it serves (GatewayReadBack).
        return new ExecIdGenerator(1L);
    }

    /// Creates the duplicate event filter.
    ///
    /// @param matching matching properties (shard count)
    /// @return duplicate event filter
    @Bean
    public DuplicateEventFilter duplicateEventFilter(final MatchingProperties matching) {
        int shardCount = matching.threadCount();
        return new DuplicateEventFilter(shardCount);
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
    /// @param sessionStore session-store properties (reject-codes block)
    /// @return the configured reject-code mapper
    @Bean
    public RejectCodeMapper rejectCodeMapper(final SessionStoreProperties sessionStore) {
        return buildRejectCodeMapper(sessionStore.rejectCodes());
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
            final SessionStoreProperties.@Nullable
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
    /// @param matching matching properties (shard count)
    /// @param instrumentsProps instrument definitions for shard routing
    /// @param matchingTransport matching transport
    /// @return session dispatcher
    @Bean
    @SuppressWarnings("unchecked")
    public SessionDispatcher sessionDispatcher(
            final MatchingProperties matching,
            final InstrumentsProperties instrumentsProps,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport) {

        int shardCount = matching.threadCount();
        // In Topology A all instruments route to shard 0 via the single InProcessTransport.
        Transport<MatchingCommand, MatchingEvent>[] shards =
                (Transport<MatchingCommand, MatchingEvent>[]) new Transport[shardCount];
        for (int i = 0; i < shardCount; i++) {
            shards[i] = matchingTransport;
        }

        int maxInstrumentId = 0;
        if (instrumentsProps.instruments() != null) {
            for (final var instr : instrumentsProps.instruments()) {
                maxInstrumentId = Math.max(maxInstrumentId, instr.id());
            }
        }
        int[] instrumentToShardMap = new int[maxInstrumentId + 1];
        if (instrumentsProps.instruments() != null) {
            for (final var instr : instrumentsProps.instruments()) {
                instrumentToShardMap[instr.id()] = instr.shard() % shardCount;
            }
        }

        return new SessionDispatcher(shards, instrumentToShardMap);
    }

    /// T-0046 — Wires the CINB monitor and registers it as the
    /// [BestPriceCache] change listener. The monitor runs on the
    /// outbound event poller's thread inside [BestPriceCache#update] (T-0323); on every
    /// best-bid or best-ask change for an instrument it scans
    /// [OrderContextStore] for resting CINB orders that are no
    /// longer at the best and dispatches a session-originated Cancel
    /// via the shared [SessionDispatcher].
    ///
    /// @param bestPriceCache   the singleton best-price cache
    /// @param orderContextStore shared order context store
    /// @param sessionDispatcher singleton dispatcher to the matching layer
    /// @param artioFixTranslator Artio FIX translator (used for `buildCancel`)
    /// @return the wired monitor
    @Bean
    public CinbBestPriceMonitor cinbBestPriceMonitor(
            final BestPriceCache bestPriceCache,
            final OrderContextStore orderContextStore,
            final SessionDispatcher sessionDispatcher,
            final ArtioFixTranslator artioFixTranslator) {
        var monitor = new CinbBestPriceMonitor(
                orderContextStore,
                (sessionId, instrumentId, orderId) -> sessionDispatcher.dispatch(
                        artioFixTranslator.buildCancel(sessionId, instrumentId, orderId)));
        bestPriceCache.setListener(monitor);
        return monitor;
    }

    /// Creates the cancel-on-disconnect handler.
    ///
    /// @param sessionRegistry participant registry
    /// @param orderContextStore order context store
    /// @param sessionDispatcher session dispatcher
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @param participantIdAllocator participant-id allocator (null in Topology A)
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

    /// T-0543 (ADR 056, section 2): the expiry monitor follows the translator's suspended orders: one
    /// that is accepted is tracked to its expiry, and one that its client ends is dropped.
    ///
    /// @param translator the order-entry translator
    /// @param monitor the expiry monitor
    static void followSuspended(final ArtioFixTranslator translator, final GtdExpiryMonitor monitor) {
        translator.blocks().suspendedExpiry(monitor::track, monitor::suspendedEnded);
    }

    /// T-0587 review (ADR 059, section 5): the sweep checks each suspended order once its entry is
    /// dispatched, so that a `cancel-all` or `halt` read while the order was being admitted still
    /// ends it ([BlockSweep#onSuspendedSent]).
    ///
    /// @param translator the order-entry translator
    /// @param sweep the block sweep
    static void followSuspendedEnds(final ArtioFixTranslator translator, final BlockSweep sweep) {
        translator.blocks().afterSuspendedSent(sweep::onSuspendedSent);
    }

    /// Creates the GTD order expiry monitor.
    ///
    /// After a session-layer restart `sessionContextRecoveryHook` registers the recovered
    /// good-till-date orders with it and expires the overdue ones before logons (T-0236).
    ///
    /// @param sessionDispatcher session dispatcher
    /// @param venueClock the venue clock orders expire by (T-0218)
    /// @param tradingSessions the schedules and the calendar: when an instrument next opens
    /// @param translator the order-entry translator, whose suspended orders the monitor follows
    /// @return GTD expiry monitor
    @Bean(initMethod = "start", destroyMethod = "stop")
    public GtdExpiryMonitor gtdExpiryMonitor(
            final SessionDispatcher sessionDispatcher,
            final VenueClock venueClock,
            final TradingSessions tradingSessions,
            final ObjectProvider<ArtioFixTranslator> translator) {

        // Per-order Cancel command factory: each expired GTD order produces a
        // single-target Cancel (commandType=2) addressed to that orderId.
        GtdExpiryMonitor.GtdCancelCommandFactory cancelFactory =
                (sessionId, instrumentId, orderId) ->
                        new MutableMatchingCommand()
                                .commandType(2) // CANCEL
                                .sessionId(sessionId)
                                .instrumentId(instrumentId)
                                .orderId(orderId);

        GtdExpiryMonitor monitor = new GtdExpiryMonitor(sessionDispatcher, cancelFactory, venueClock);
        // T-0543 (ADR 056, section 2): a suspended good-till-date order is followed to its expiry from
        // its acceptance, and its expiry is the end entry of its record, not a cancel.
        translator.ifAvailable(t -> followSuspended(t, monitor));
        // T-0242: when an instrument closes, its orders due before its next open expire.
        // T-0256: an instrument that trades continuously has no close: closed by an operator, none
        // of its orders is due "before the next open" (Long.MIN_VALUE: nothing is earlier).
        monitor.setNextOpen(instrumentId -> tradingSessions.isContinuous(instrumentId) ? Long.MIN_VALUE
                : tradingSessions.nextOpenMillis(instrumentId, Instant.ofEpochMilli(venueClock.millis())));
        return monitor;
    }

    /// The instruments' schedules and the trading calendar, as the session layer asks about them
    /// (ADR-040): when an instrument next opens, and whether it is closed now. Built from the
    /// same configuration as the trading scheduler's, which may run in another process.
    ///
    /// @param instrumentsProps instrument definitions (per-instrument schedules)
    /// @param tradingSchedule trading schedule properties (the venue's time zone)
    /// @param tradingCalendar the trading calendar
    /// @return the sessions view
    /// @throws IllegalStateException if a schedule mode (T-0256) is neither `DAILY` nor `CONTINUOUS`
    @Bean
    public TradingSessions tradingSessions(
            final InstrumentsProperties instrumentsProps,
            final TradingScheduleProperties tradingSchedule,
            final TradingCalendar tradingCalendar) {
        return tradingSessionsOf(instrumentsProps, tradingSchedule, tradingCalendar);
    }

    /// T-0606: the sessions view, for a process with no session layer (the drop-copy role).
    ///
    /// @param instrumentsProps instrument definitions (per-instrument schedules)
    /// @param tradingSchedule trading schedule properties (the venue's time zone)
    /// @param tradingCalendar the trading calendar
    /// @return the sessions view
    static TradingSessions tradingSessionsOf(final InstrumentsProperties instrumentsProps,
            final TradingScheduleProperties tradingSchedule, final TradingCalendar tradingCalendar) {
        Map<Integer, InstrumentsProperties.InstrumentConfig.Schedule> schedules = new HashMap<>();
        if (instrumentsProps.instruments() != null) {
            for (final InstrumentsProperties.InstrumentConfig cfg : instrumentsProps.instruments()) {
                schedules.put(cfg.id(), cfg.scheduleWith(tradingSchedule));
            }
        }
        Set<Integer> continuous = ScheduleMode.continuousInstruments(tradingSchedule, instrumentsProps);
        return new TradingSessions(
                instrumentId -> schedules.getOrDefault(instrumentId,
                        InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults()),
                tradingSchedule.zoneId(), () -> tradingCalendar, continuous::contains);
    }

    /// Creates the session admin command handler.
    ///
    /// @param membershipService firm / account entity registry (firm-level
    ///                          suspension replaces the Phase-1
    ///                          `ParticipantSuspensionRegistry`)
    /// @param sessionRegistry session registry
    /// @param orderContextStore order context store
    /// @return session admin command handler
    @Bean
    public SessionAdminCommandHandler sessionAdminCommandHandler(
            final MembershipService membershipService,
            final SessionRegistry sessionRegistry,
            final OrderContextStore orderContextStore) {
        return new SessionAdminCommandHandler(
                membershipService,
                sessionRegistry,
                orderContextStore,
                Collections.synchronizedMap(new HashMap<>()));
    }

    // sessionLayerAdminCommandHandler bean is defined in AdminConfiguration
    // (canonical location) — do not duplicate here.

    /// T-0301: the RFQ ids, the clients' own and the venue's, shared by the translator (which
    /// claims them) and the RFQ response poller (which puts each client's own ids on its messages).
    ///
    /// ADR 048 (T-0306): with persistence, a participant's id is the venue's (ADR 023), the same for a
    /// CompID in every run, so the RFQ engine's records of it survive a restart.
    ///
    /// @param participantIdAllocator the venue's participant ids (absent without persistence)
    /// @return the RFQ id store
    @Bean
    public RfqIds rfqIds(final @Autowired(required = false) @Nullable ParticipantIdAllocator participantIdAllocator) {
        RfqIds ids = new RfqIds(RfqIds.REMEMBERED_RFQS);
        if (participantIdAllocator != null) {
            ids.setParticipantIds(participantIdAllocator::allocateOrGet, participantIdAllocator::compIdOf);
        }
        return ids;
    }

    /// T-0129 slice 4b — Artio FIX translator used by [ArtioMarketAcceptor]
    /// to decode inbound participant orders / cancels / replaces / quotes
    /// into [MatchingCommand] / [RfqCommand] values.
    ///
    /// Mirrors the legacy QFJ `fixTranslator` bean ctor surface (same
    /// upstream beans). Slice 4c deletes the legacy bean.
    ///
    /// @param instrumentService instrument lookup service
    /// @param membershipService firm/membership lookup service
    /// @param sessionRegistry participant registry
    /// @param orderContextStore order context store
    /// @param preTradeValidator pre-trade validation checks
    /// @param featureSet enabled-feature holder
    /// @param rejectCodeMapper venue reject-code mapper
    /// @param sessionStore session-store properties (ExecInst policy)
    /// @param defaultOeFixPlugin the order-entry dialect plugin that decodes inbound orders (F-040)
    /// @param tradingSchedule supplies the venue time zone an `ExpireDate` ends in (T-0230)
    /// @param tradingSessions T-0291: the instruments' trading dates, for GTD expiry
    /// @param rfqIds the RFQ ids shared with the RFQ response poller (T-0301)
    /// @param rfqMaxDealers `market.rfq.max-dealers`, the most dealer firms a QuoteRequest may name (T-0311)
    /// @param environment T-0355: the list settings (`market.rfq.list.*`)
    /// @return the Artio FIX translator
    @Bean
    public ArtioFixTranslator artioFixTranslator(
            final InstrumentService instrumentService,
            final MembershipService membershipService,
            final SessionRegistry sessionRegistry,
            final OrderContextStore orderContextStore,
            final PreTradeValidator preTradeValidator,
            final FeatureSetHolder featureSet,
            final RejectCodeMapper rejectCodeMapper,
            final SessionStoreProperties sessionStore,
            final OeFixFormatPlugin defaultOeFixPlugin,
            final TradingScheduleProperties tradingSchedule,
            final TradingSessions tradingSessions,
            final RfqIds rfqIds,
            final @Value("${market.rfq.max-dealers:64}") int rfqMaxDealers,
            final Environment environment) {

        ArtioFixTranslator.MatchingCommandFactory commandFactory =
                new ArtioFixTranslator.MatchingCommandFactory() {
                    @Override
                    public MatchingCommand newOrder(final int sessionId, final int instrumentId, final long orderId,
                            final int side, final int orderType, final int accountId, final int firmId,
                            final long price, final long stopPrice, final long qty, final long displayQty,
                            final long minQty, final int timeInForce,
                            final long receiptTimestampNs, final String clOrdId,
                            final byte pegType, final int pegOffset, final long pegLimitPrice,
                            final int execInstFlags) {
                        return new MutableMatchingCommand()
                                .commandType(1)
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
                                .commandType(2)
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
                                .commandType(3)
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

        ExecInstCancelReplacePolicy policy = ExecInstCancelReplacePolicy.REJECT_ON_CHANGE;
        if (sessionStore.execInst() != null
                && sessionStore.execInst().cancelReplacePolicy() != null) {
            policy = sessionStore.execInst().cancelReplacePolicy();
        }

        ArtioFixTranslator translator = new ArtioFixTranslator(
                instrumentService, membershipService, sessionRegistry,
                orderContextStore, preTradeValidator, commandFactory, featureSet,
                policy, rejectCodeMapper, defaultOeFixPlugin);
        // T-0301: the RFQ ids are shared with the RFQ response poller.
        translator.setRfqIds(rfqIds);
        // T-0311 (RQ-11): a QuoteRequest names at most market.rfq.max-dealers dealer firms (0 means 64).
        translator.setMaxNamedDealers(rfqMaxDealers > 0 ? rfqMaxDealers : 64);
        // T-0357 (Feature 011 Rule NEG-0): a counter is refused, by BusinessMessageReject, with negotiation off.
        translator.setAllowNegotiation(environment.getProperty("market.rfq.allow-negotiation", Boolean.class, false));
        // T-0355 (Rule RF-LS): the most lines of a list, its reject mode and its invitation mode.
        RfqListConfig lists = RfqListConfig.from(environment);
        translator.setListSettings(lists.maxLines(), lists.rejectWholeList(), lists.wholeListInvitation());
        // T-0230: an ExpireDate ends at the end of that day in the venue's time zone.
        translator.setVenueZone(tradingSchedule.zoneId());
        // T-0291: a GTD order given only its ExpireDate expires at that trading day's session end.
        translator.setTradingDates(tradingSessions);
        return translator;
    }

    /// T-0129 slice 4b — Artio execution-report builder. Mirrors the
    /// legacy QFJ `executionReportBuilder` bean; slice 4c deletes the
    /// QFJ-side builder once `EventLogCatchUpReader` migrates.
    ///
    /// @param execIdGenerator execution-id generator
    /// @param duplicateEventFilter duplicate-event filter
    /// @param instrumentService instrument lookup service
    /// @param lastTradePriceCache last-trade price cache
    /// @return the Artio execution-report builder
    @Bean
    public ArtioExecutionReportBuilder artioExecutionReportBuilder(
            final ExecIdGenerator execIdGenerator,
            final DuplicateEventFilter duplicateEventFilter,
            final InstrumentService instrumentService,
            final LastTradePriceCache lastTradePriceCache) {
        return new ArtioExecutionReportBuilder(execIdGenerator, duplicateEventFilter,
                instrumentService, lastTradePriceCache);
    }

    /// T-0129 slice 4b — Artio market acceptor (replaces the QFJ
    /// `MarketAcceptor` bean). Implements Artio's
    /// [SessionAcquireHandler] + per-session `SessionHandler` in one
    /// singleton.
    ///
    /// Per-session-transport map, drop-copy dispatch, and per-session
    /// rate-limit context wiring carry over from the QFJ bean shape;
    /// some are slice-3-deferred behaviour that slice 4c finalises.
    ///
    /// @param sessionRegistry participant registry
    /// @param instrumentService instrument lookup service
    /// @param orderContextStore order context store
    /// @param sessionDispatcher session dispatcher
    /// @param rfqTransport RFQ transport (null when RFQ disabled)
    /// @param dropCopyService drop copy (T-0606; null when drop copy is off)
    /// @param cancelOnDisconnectHandler cancel-on-disconnect handler
    /// @param artioFixTranslator inbound FIX → command translator
    /// @param artioExecutionReportBuilder outbound execution-report builder
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @param featureSet enabled-feature holder
    /// @param matchingTransport matching transport
    /// @param rateLimitContextFactory per-session rate-limit context factory (nullable)
    /// @param dealerIdMap shared CompID → dealer-id map
    /// @param sessionStore session-store properties (mass-cancel semantics)
    /// @param massCancelTimeoutExecutor scheduler for mass-cancel timeout fallback
    /// @param participantIdAllocator participant-id allocator (null in Topology A)
    /// @param orderIdAllocator order-id allocator (null in Topology A)
    /// @param oeOutboundSender order-entry dialect sender (F-040)
    /// @param matchingCluster ADR 041: the matching cluster's channel, when the matching channel is CLUSTER
    /// @param persistent whether the venue has persistence, and so something to recover at start-up
    /// @return the Artio market acceptor
    @Bean
    @Primary
    public ArtioMarketAcceptor artioMarketAcceptor(
            final SessionRegistry sessionRegistry,
            final InstrumentService instrumentService,
            final OrderContextStore orderContextStore,
            final SessionDispatcher sessionDispatcher,
            final @Autowired(required = false) Transport<RfqCommand, RfqEvent> rfqTransport,
            final @Autowired(required = false) DropCopyService dropCopyService,
            final CancelOnDisconnectHandler cancelOnDisconnectHandler,
            final ArtioFixTranslator artioFixTranslator,
            final ArtioExecutionReportBuilder artioExecutionReportBuilder,
            final PendingCancelAllRegistry pendingCancelAllRegistry,
            final FeatureSetHolder featureSet,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final @Autowired(required = false) SessionRateLimitContextFactory rateLimitContextFactory,
            final ConcurrentHashMap<String, Integer> dealerIdMap,
            final SessionStoreProperties sessionStore,
            final ScheduledExecutorService massCancelTimeoutExecutor,
            final @Autowired(required = false) ParticipantIdAllocator participantIdAllocator,
            final @Autowired(required = false) OrderIdAllocator orderIdAllocator,
            final OeOutboundSender oeOutboundSender,
            final ObjectProvider<MatchingChannelCluster> matchingCluster,
            final @Value("${market.persistence.enabled:false}") boolean persistent) {
        // Topology A: single shared transport. Per-session map kept as empty
        // placeholder; ArtioMarketAcceptor's dispatchMatching ignores it
        // and routes through sessionDispatcher directly (slice-4b cleanup
        // of the slice-3 placeholder).
        Map<String, Transport<MatchingCommand, MatchingEvent>> perSessionTransports = new HashMap<>();
        // SessionContextRecoveryHook opens the Logon gate. It starts open only where there is nothing to
        // recover. Topologies B and C have an in-process transport too, and with persistence (T-0182) a
        // Logon taken before the hook is done could trade without the rebuilt last-trade prices, or change
        // an order whose fill state is not recorded. Topology A cannot have persistence.
        boolean recovered = matchingTransport instanceof InProcessTransport && !persistent;
        // T-0041 mass-cancel TotalAffectedOrders semantics. Nested-record
        // binding can yield null under mixed config sources, so default
        // defensively to DISPATCHED / 5s.
        SessionStoreProperties.@Nullable MassCancel massCancel = sessionStore.massCancel();
        MassCancelTotalAffectedSemantics massCancelSemantics = massCancelSemantics(massCancel);
        int massCancelTimeoutSeconds = massCancelTimeoutSeconds(massCancel);
        ArtioMarketAcceptor acceptor = new ArtioMarketAcceptor(
                sessionRegistry,
                instrumentService,
                orderContextStore,
                sessionDispatcher,
                rfqTransport,
                dropCopyService,
                cancelOnDisconnectHandler,
                artioFixTranslator,
                artioExecutionReportBuilder,
                pendingCancelAllRegistry,
                // T-0149 / ADR-022: restart-unique order-id counters when
                // persistence is enabled; null only in Topology A.
                orderIdAllocator,
                featureSet,
                perSessionTransports,
                matchingTransport,
                rateLimitContextFactory,
                recovered,
                dealerIdMap,
                massCancelSemantics,
                massCancelTimeoutSeconds,
                massCancelTimeoutExecutor,
                participantIdAllocator,
                oeOutboundSender);
        acceptor.setMassCancelUnknownInstrument(massCancelUnknownInstrument(massCancel));
        // T-0513 (ADR 056, section 1): with the matching cluster, the order ids' count starts above
        // the highest count of this producer in the shards' logs, which the gateway's read-back gives
        // (GatewayReadBack), and no longer above the start time.
        // T-0522 (ADR 057, sections 2 and 3): and its sessions and order ids carry the producer.
        acceptor.setSessionIds(sessionIds(matchingCluster.getIfAvailable()));
        return acceptor;
    }

    /// T-0522 (ADR 057, sections 1 to 3): how a gateway numbers its sessions and orders: by its
    /// producer on a matching cluster, as before outside one.
    ///
    /// @param cluster the matching cluster's channel, or `null`
    /// @return the layout
    static SessionIds sessionIds(final @Nullable MatchingChannelCluster cluster) {
        return cluster == null ? SessionIds.SINGLE : SessionIds.cluster(cluster.settings().producerId());
    }

    /// T-0041: the mass-cancel `TotalAffectedOrders` semantics, `DISPATCHED` when not set.
    ///
    /// @param massCancel the mass-cancel settings, if bound
    /// @return the semantics
    static MassCancelTotalAffectedSemantics massCancelSemantics(
            final SessionStoreProperties.@Nullable MassCancel massCancel) {
        MassCancelTotalAffectedSemantics semantics = massCancel == null ? null : massCancel.totalAffectedSemantics();
        return semantics != null ? semantics : MassCancelTotalAffectedSemantics.DISPATCHED;
    }

    /// T-0487: the answer to a mass cancel that names no known instrument, `REJECT` when not set.
    ///
    /// @param massCancel the mass-cancel settings, if bound
    /// @return the answer
    static MassCancelUnknownInstrument massCancelUnknownInstrument(
            final SessionStoreProperties.@Nullable MassCancel massCancel) {
        MassCancelUnknownInstrument answer = massCancel == null ? null : massCancel.unknownInstrument();
        return answer != null ? answer : MassCancelUnknownInstrument.REJECT;
    }

    /// T-0041: the mass-cancel confirmation timeout, 5 s when not set.
    ///
    /// @param massCancel the mass-cancel settings, if bound
    /// @return the timeout in seconds
    static int massCancelTimeoutSeconds(final SessionStoreProperties.@Nullable MassCancel massCancel) {
        Integer timeout = massCancel == null ? null : massCancel.confirmationTimeoutSeconds();
        return timeout != null ? timeout : 5;
    }

    /// T-0041 — single daemon scheduler that fires the `CONFIRMED`
    /// mass-cancel timeout fallback (emits a partial 35=r when not every
    /// per-order ER=4 arrives in time). Shared by [ArtioMarketAcceptor];
    /// idle under `DISPATCHED`.
    ///
    /// @return the single-thread mass-cancel timeout scheduler
    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService massCancelTimeoutExecutor() {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mass-cancel-timeout");
            t.setDaemon(true);
            return t;
        });
    }

    /// T-0439 (Feature 042): the outbound poller's day end, and, where binary order entry is enabled,
    /// the FIXP sessions' sinks (their reports stored offline while a session has no connection
    /// established) and the FIXP end-of-day cut, made on the acceptor's thread (design §3.5).
    ///
    /// @param poller the outbound poller, not yet started
    /// @param dailySequenceReset the FIX sessions' day end
    /// @param fixpOrderEntry the FIXP sessions' sinks, or `null`
    /// @param fixpAcceptor the FIXP acceptor, or `null`
    static void wireFixp(final ArtioOutboundEventPoller poller, final DailySequenceReset dailySequenceReset,
            final @Nullable FixpOrderEntry fixpOrderEntry, final @Nullable FixpAcceptor fixpAcceptor) {
        if (fixpOrderEntry != null) {
            poller.addOrderEntrySinks(fixpOrderEntry::sink, fixpOrderEntry::sink);
        }
        if (fixpAcceptor != null) {
            poller.setDayEndListener(day -> {
                dailySequenceReset.onDayEnd(day);
                fixpAcceptor.requestEndOfDay();
            });
        } else {
            poller.setDayEndListener(dailySequenceReset::onDayEnd);
        }
    }

    /// T-0129 slice 4b — OE authentication strategy bean (replaces the
    /// QFJ `ForceLogoutIoFilter` MINA filter). Wires the
    /// [PasswordAuthenticator] into Artio's engine-side auth callback so
    /// every inbound Logon is authenticated before the library acquires
    /// the session.
    ///
    /// T-0280: with the [AuthFailureThrottler], which locks a SenderCompID out after repeated
    /// failures.
    ///
    /// T-0439 (Feature 042 Rule SET-1): a session configured for FIXP is refused on the FIX ports.
    ///
    /// @param passwordAuthenticator the credential authenticator
    /// @param authFailureThrottler  the auth-failure lockout
    /// @param sessionRegistry       the configured sessions and their protocols
    /// @return the OE authentication strategy
    @Bean
    public OrderEntryAuthenticationStrategy orderEntryAuthenticationStrategy(
            final PasswordAuthenticator passwordAuthenticator, final AuthFailureThrottler authFailureThrottler,
            final SessionRegistry sessionRegistry) {
        OrderEntryAuthenticationStrategy strategy =
                new OrderEntryAuthenticationStrategy(passwordAuthenticator, authFailureThrottler);
        strategy.setOtherProtocol(fixpCompIds(sessionRegistry));
        return strategy;
    }

    /// T-0439: whether a client CompID names a session the registry holds as FIXP.
    ///
    /// @param sessionRegistry the configured sessions
    /// @return the test
    static Predicate<String> fixpCompIds(final SessionRegistry sessionRegistry) {
        return compId -> {
            SessionRegistry.SessionInfo info = sessionRegistry.findByTargetCompId(compId);
            return info != null && info.protocol() == SessionProtocol.FIXP;
        };
    }

    /// T-0129 slice 4c2b — qualifier bean for the OE library's
    /// [SessionAcquireHandler]. Returns the [ArtioMarketAcceptor]
    /// singleton directly (it implements [SessionAcquireHandler] +
    /// [uk.co.real_logic.artio.library.SessionHandler]). The acceptor
    /// bean above is `@Primary` so downstream beans that request
    /// `ArtioMarketAcceptor` by type resolve to it deterministically.
    ///
    /// @param acceptor the Artio market acceptor singleton
    /// @return the session-acquire handler (the acceptor itself)
    @Bean
    @Qualifier("artioOeSessionAcquireHandler")
    public SessionAcquireHandler artioOeSessionAcquireHandler(final ArtioMarketAcceptor acceptor) {
        return acceptor;
    }

    /// T-0129 slice 4b — Artio `35=f SecurityStatus` broadcaster. Fans
    /// SecurityStatus to every logged-in FIX session on each
    /// [SessionTradingStateCache] transition. Registers itself as a
    /// transition listener at construction. Silent-when-disabled per the
    /// feature catalog (Rule R-05).
    ///
    /// @param cache               trading-state cache
    /// @param instrumentService   instrument lookup for symbol resolution
    /// @param acceptor            live source of logged-in session ids
    /// @param featureSet          venue feature catalog
    /// @param oeOutboundSender    sends each message in its session's dialect
    /// @return the broadcaster bean
    @Bean
    public ArtioSecurityStatusBroadcaster artioSecurityStatusBroadcaster(
            final SessionTradingStateCache cache,
            final InstrumentService instrumentService,
            final ArtioMarketAcceptor acceptor,
            final MarketFeatureSet featureSet,
            final OeOutboundSender oeOutboundSender) {
        return new ArtioSecurityStatusBroadcaster(
                cache, instrumentService,
                acceptor::loggedInSessionIds,
                featureSet,
                (encoder, sessionId) -> {
                    // T-0129 slice 4c1 — resolve the live Session by composite
                    // key and send via Artio's typed encoder path. Returns false
                    // when the session has disconnected between the broadcast
                    // decision and the send call.
                    var session = acceptor.sessionFor(sessionId);
                    if (session == null) {
                        return false;
                    }
                    // T-0182: in the session's dialect.
                    return oeOutboundSender.sendEncoded(session, encoder) >= 0L;
                });
    }

    /// T-0129 slice 4b — handler for participant
    /// `SecurityStatusRequest (35=e)`. Wired into the
    /// [ArtioMarketAcceptor] post-construction so the acceptor's
    /// `onMessage` 35=e branch can dispatch.
    ///
    /// @param broadcaster        broadcaster (opt-out registry + snapshot send)
    /// @param cache              trading-state source for snapshot replies
    /// @param instrumentService  symbol → instrumentId resolver
    /// @param acceptor           acceptor to install the handler on
    /// @return the handler bean
    @Bean
    public ArtioSecurityStatusRequestHandler artioSecurityStatusRequestHandler(
            final ArtioSecurityStatusBroadcaster broadcaster,
            final SessionTradingStateCache cache,
            final InstrumentService instrumentService,
            final ArtioMarketAcceptor acceptor) {
        ArtioSecurityStatusRequestHandler handler =
                new ArtioSecurityStatusRequestHandler(broadcaster, cache, instrumentService);
        acceptor.setSecurityStatusRequestHandler(handler);
        return handler;
    }

    /// Feature 041 (T-0294): instrument discovery, answering `SecurityListRequest (35=x)` and
    /// `SecurityDefinitionRequest (35=c)` on the order-entry port (each gated by the feature
    /// catalog) and, through the same bean, on the market-data port.
    ///
    /// @param instrumentService the venue's instruments
    /// @param acceptor          the order-entry acceptor to install it on
    /// @param sessionBufferSize T-0355: `market.artio.engine.session-buffer-size`
    /// @return the discovery service
    @Bean
    public InstrumentDiscovery instrumentDiscovery(final InstrumentService instrumentService,
                                                   final ArtioMarketAcceptor acceptor,
                                                   final @Value("${market.artio.engine.session-buffer-size:16384}")
                                                   int sessionBufferSize) {
        // T-0355: SecurityList fragments fit the order-entry session's buffer, less room for the header.
        InstrumentDiscovery discovery = new InstrumentDiscovery(instrumentService,
                sessionBufferSize - RfqListConfig.HEADER_ROOM_BYTES);
        acceptor.setInstrumentDiscovery(discovery);
        return discovery;
    }

    /// Creates the exposure release handler for fill processing.
    ///
    /// @param openOrderTracker the per-session exposure trackers
    /// @param firmOpenOrderTracker firm open order tracker
    /// @param restingOrderCounts the resting-order counts (T-0260)
    /// @return exposure release handler
    @Bean
    public ExposureReleaseHandler exposureReleaseHandler(
            final OpenOrderTrackers openOrderTracker,
            final FirmOpenOrderTracker firmOpenOrderTracker,
            final RestingOrderCounts restingOrderCounts) {
        return new ExposureReleaseHandler(openOrderTracker, firmOpenOrderTracker, restingOrderCounts);
    }

    /// Creates the position fill handler.
    ///
    /// @param positionStore position store
    /// @param dailyVolumeStore daily volume store
    /// @param orderContextStore order context store
    /// @param effectiveConfig T-0289: each instrument's price basis and contract multiplier, when wired
    /// @return position fill handler
    @Bean
    public PositionFillHandler positionFillHandler(
            final PositionStore positionStore,
            final DailyVolumeStore dailyVolumeStore,
            final OrderContextStore orderContextStore,
            final ObjectProvider<InstrumentEffectiveConfigResolver> effectiveConfig) {
        PositionFillHandler handler = new PositionFillHandler(positionStore, dailyVolumeStore, orderContextStore);
        // T-0289: a fill's daily notional on its instrument's basis.
        InstrumentEffectiveConfigResolver resolver = effectiveConfig.getIfAvailable();
        if (resolver != null) {
            handler.setNotionalBasisLookup(resolver);
        }
        return handler;
    }

    /// T-0129 slice 4c2b — Artio outbound event poller (replaces the
    /// deleted QFJ `sessionResponsePoller`). Drains the shared outbound
    /// [com.soliscode.market.api.MatchingEvent] queue from the matching
    /// engine, builds an `ExecutionReport` via
    /// [ArtioExecutionReportBuilder], and sends it through the Artio
    /// [uk.co.real_logic.artio.session.Session] resolved via
    /// [ArtioMarketAcceptor#idToSessionMap].
    ///
    /// @param matchingTransport matching transport (outbound event source)
    /// @param orderContextStore order context store
    /// @param artioExecutionReportBuilder execution-report builder
    /// @param acceptor Artio market acceptor (session resolution)
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @param dropCopyService drop copy (T-0606; nullable), whose pairer the poller feeds
    /// @param exposureReleaseHandler exposure release handler
    /// @param positionFillHandler position fill handler
    /// @param sessionTradingStateCache trading-state cache
    /// @param oeOutboundSender order-entry dialect sender (F-040)
    /// @param gtdExpiryMonitor the good-till-date expiry monitor the poller keeps informed (T-0230)
    /// @param offlineSessions where a logged-off participant's reports go (T-0237)
    /// @param dailySequenceReset the sessions' numbers start again at each end of day (T-0237)
    /// @param bestPriceCache the best bid and ask the poller keeps from matching's events (T-0323)
    /// @param inMemoryEventJournal ADR 045: the in-memory event journal, where there is no event log
    /// @param tailerSupplier ADR 045: opens a reader of the event log, where persistence is on
    /// @param journalPositions ADR 045: the session's positions in the event log
    /// @param journalRebuild ADR 045: the start-up rebuild, which the poller waits for
    /// @param meterRegistry the meter registry, where there is one
    /// @param journalLagAlert ADR 045: past how long behind the journal the poller warns
    ///     (`market.session.journal.lag-alert`)
    /// @param environment the venue's configuration
    /// @param fixpOrderEntry T-0439 (Feature 042): the FIXP sessions' sinks, where binary order entry is
    ///     enabled
    /// @param fixpAcceptor T-0439: the FIXP acceptor, told of each end-of-day cut, where it is enabled
    /// @param killSwitchRegistry T-0587: the kill switches, whose shards' records the poller keeps
    /// @param sessionDispatcher T-0587: where the second sweep's cancels go
    /// @param translator T-0587 review: the order-entry translator, whose suspended orders the sweep checks once
    ///        their entries are dispatched
    /// @return the Artio outbound event poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    @DependsOn("orderContextRecovery") // T-0182: nothing is reported before the check of moved participants
    public ArtioOutboundEventPoller artioOutboundEventPoller(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final OrderContextStore orderContextStore,
            final ArtioExecutionReportBuilder artioExecutionReportBuilder,
            final @Qualifier("artioMarketAcceptor") ArtioMarketAcceptor acceptor,
            final PendingCancelAllRegistry pendingCancelAllRegistry,
            final @Autowired(required = false) DropCopyService dropCopyService,
            final ExposureReleaseHandler exposureReleaseHandler,
            final PositionFillHandler positionFillHandler,
            final SessionTradingStateCache sessionTradingStateCache,
            final OeOutboundSender oeOutboundSender,
            final GtdExpiryMonitor gtdExpiryMonitor,
            final OfflineSessions offlineSessions,
            final DailySequenceReset dailySequenceReset,
            final BestPriceCache bestPriceCache,
            final ObjectProvider<InMemoryEventJournal> inMemoryEventJournal,
            final ObjectProvider<EventLogTailerSupplier> tailerSupplier,
            final ObjectProvider<SessionJournalPosition> journalPositions,
            final ObjectProvider<EventLogCatchUpReader> journalRebuild,
            final ObjectProvider<MeterRegistry> meterRegistry,
            final @Value("${market.session.journal.lag-alert:5s}") Duration journalLagAlert,
            final Environment environment,
            final @Autowired(required = false) FixpOrderEntry fixpOrderEntry,
            final @Autowired(required = false) FixpAcceptor fixpAcceptor,
            final KillSwitchRegistry killSwitchRegistry,
            final SessionDispatcher sessionDispatcher,
            final ObjectProvider<ArtioFixTranslator> translator) {
        // T-0219: a cancel/replace that cannot be queued gives back its exposure too.
        acceptor.setExposureReleaseHandler(exposureReleaseHandler);
        final ArtioOutboundEventPoller poller = new ArtioOutboundEventPoller(
                matchingTransport,
                orderContextStore,
                artioExecutionReportBuilder,
                acceptor.idToSessionMap(),
                pendingCancelAllRegistry,
                dropCopyService != null ? dropCopyService.pairer() : null,
                exposureReleaseHandler,
                positionFillHandler,
                sessionTradingStateCache,
                acceptor,
                // T-0148 / ADR-020: restart-stable routing fallback.
                acceptor::sessionForParticipant,
                oeOutboundSender);
        // T-0522 (ADR 057, section 4): it reads an event's session as the acceptor numbers them, and
        // keeps only its own producer's.
        poller.setSessionIds(acceptor.sessionIds());
        // T-0230: the poller tells the monitor of each order's events and reports its expiries.
        poller.setGtdExpiryMonitor(gtdExpiryMonitor);
        // T-0237 (the exchange model): a logged-off participant's reports are kept for its resend
        // request, and the sessions' numbers start again at each end of day.
        poller.setOfflineSessions(offlineSessions::sessionFor);
        wireFixp(poller, dailySequenceReset, fixpOrderEntry, fixpAcceptor);
        // T-0323: the best bid and ask matching reports, for the pre-trade checks and CINB.
        poller.setBestPriceCache(bestPriceCache);
        wireEventJournal(poller, inMemoryEventJournal.getIfAvailable(), tailerSupplier.getIfAvailable(),
                journalPositions.getIfAvailable(), journalRebuild.getIfAvailable(), environment);
        poller.setJournalLagAlertMillis(journalLagAlert.toMillis());
        MeterRegistry registry = meterRegistry.getIfAvailable();
        BlockSweep sweep = blockSweep(killSwitchRegistry, orderContextStore, sessionDispatcher, gtdExpiryMonitor,
                acceptor.sessionIds().onCluster(), registry);
        // T-0587 review: a suspended order the sweep ends releases its counts, as no engine event will.
        sweep.setSuspendedReleased(exposureReleaseHandler::releaseOrder);
        poller.setBlockSweep(sweep);
        translator.ifAvailable(t -> followSuspendedEnds(t, sweep));
        if (registry != null) {
            Gauge.builder("session.journal.lag.events", poller, ArtioOutboundEventPoller::journalLagEvents)
                    .description("How many events the session layer is behind matching's event journal (ADR 045)")
                    .register(registry);
            Gauge.builder("session.journal.lag.millis", poller, ArtioOutboundEventPoller::journalLagMillis)
                    .description("How long since the session layer was at the event journal's tail (ADR 045)")
                    .register(registry);
        }
        return poller;
    }

    /// T-0587 (ADR 059, sections 3 and 5): the second sweep over the kill switches' store of the
    /// shards' records. Its cancels are venue cancels, as the expiry monitor's; a suspended order's end
    /// is the end entry of its record, with no client `ClOrdID`. On a matching cluster a shard's release
    /// record also ends a local block. Registers the gauge `session.breach-levels.firms` (the firms at
    /// each action) and the counter `session.breach-levels.refused` (the requests refused under each
    /// action), tagged `action`.
    ///
    /// @param killSwitchRegistry the kill switches, which hold the store
    /// @param orderContextStore the gateway's own orders
    /// @param sessionDispatcher where the cancels and ends go
    /// @param gtdExpiryMonitor told of each suspended order ended
    /// @param onCluster whether the gateway serves a matching cluster
    /// @param registry where the meters go, or `null`
    /// @return the sweep
    static BlockSweep blockSweep(final KillSwitchRegistry killSwitchRegistry, final OrderContextStore orderContextStore,
            final SessionDispatcher sessionDispatcher, final GtdExpiryMonitor gtdExpiryMonitor, final boolean onCluster,
            final @Nullable MeterRegistry registry) {
        LogBlocks blocks = killSwitchRegistry.logBlocks();
        BlockSweep sweep = new BlockSweep(blocks, orderContextStore,
                (sessionId, instrumentId, orderId) -> sessionDispatcher.dispatch(new MutableMatchingCommand()
                        .commandType(CommandType.CANCEL.wireValue())
                        .sessionId(sessionId)
                        .instrumentId(instrumentId)
                        .orderId(orderId)),
                (instrumentId, orderId) -> sessionDispatcher.dispatchSuspendedEnd(instrumentId, orderId,
                        Transport.END_CANCELLED, "", 0L),
                System::nanoTime);
        sweep.setSuspendedEnded(gtdExpiryMonitor::suspendedEnded);
        if (onCluster) {
            killSwitchRegistry.followReleases();
        }
        if (registry != null) {
            for (final BreachAction action : BreachAction.values()) {
                if (action == BreachAction.NONE) {
                    continue;
                }
                String tag = action.name().toLowerCase(Locale.ROOT).replace('_', '-');
                Gauge.builder("session.breach-levels.firms", blocks, b -> b.firmsAt(action))
                        .description("The firms at each breach-level action (ADR 059)")
                        .tag("action", tag).register(registry);
                FunctionCounter.builder("session.breach-levels.refused", blocks, b -> b.refusedCount(action))
                        .description("The requests refused under each breach-level action (ADR 059)")
                        .tag("action", tag).register(registry);
            }
        }
        return sweep;
    }

    /// ADR 045 — The poller reads matching's event journal: the event log (from the session's
    /// reported position, once the start-up rebuild is done) where persistence is on, else the
    /// in-memory journal. `ROLE_DRIVEN` processes, and the cluster topology, poll their matching
    /// channel as before.
    static void wireEventJournal(final ArtioOutboundEventPoller poller,
            final @Nullable InMemoryEventJournal inMemory, final @Nullable EventLogTailerSupplier supplier,
            final @Nullable SessionJournalPosition positions, final @Nullable EventLogCatchUpReader rebuild,
            final Environment environment) {
        if ("ROLE_DRIVEN".equalsIgnoreCase(environment.getProperty("market.topology", ""))) {
            return;
        }
        if (supplier != null && positions != null && rebuild != null) {
            poller.setEventJournal(() -> supplier.openAt(positions.reported()), rebuild::rebuilt, positions);
        } else if (inMemory != null) {
            poller.setEventJournal(() -> inMemory.reader(0L), () -> true, null);
        }
    }

    /// Creates the test reset service for integration test isolation.
    ///
    /// T-0129 slice 4b — the per-session-handler reset loop receives an
    /// empty map for now; Artio's session lifecycle is engine-managed
    /// (no per-session SessionHandler in the QFJ sense). Slice 4c rewires
    /// per-session reset via [ArtioMarketAcceptor]'s string-keyed map.
    ///
    /// @param orderContextStore order context store
    /// @param pendingCancelAllRegistry pending cancel-all registry
    /// @param matchingTransport matching transport
    /// @param depthCacheStore depth cache store
    /// @param marketDataAcceptor market-data acceptor (nullable)
    /// @param positionStore position store
    /// @param dailyVolumeStore daily volume store
    /// @param dropCopyService drop copy (T-0606; nullable)
    /// @param killSwitchRegistry kill-switch registry
    /// @param tradingScheduler trading scheduler (nullable)
    /// @param membershipService membership service
    /// @param artioOutboundEventPoller outbound event poller (nullable)
    /// @param systemConfigService runtime system-config service (nullable)
    /// @param rateLimitKeys rate-limit config keys (nullable)
    /// @param collarKeys price-collar config keys (nullable)
    /// @param venueResetBroadcast venue-reset broadcast channel (nullable)
    /// @param featureCatalogKeys feature-catalog config keys (nullable)
    /// @param openOrderTrackers the per-session exposure trackers (T-0260)
    /// @param restingOrderCounts the resting-order counts (T-0260)
    /// @param rateLimitSettings the throttle's venue settings (T-0375; nullable)
    /// @return the test reset service
    @Bean
    @ConditionalOnProperty(
            name = "market.testing.reset-enabled",
            havingValue = "true")
    public TestResetService testResetService(
            final OrderContextStore orderContextStore,
            final PendingCancelAllRegistry pendingCancelAllRegistry,
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final DepthCacheStore depthCacheStore,
            final @Autowired(required = false) MarketDataArtioAcceptor marketDataAcceptor,
            final PositionStore positionStore,
            final DailyVolumeStore dailyVolumeStore,
            final @Autowired(required = false) DropCopyService dropCopyService,
            final KillSwitchRegistry killSwitchRegistry,
            final @Autowired(required = false) TradingScheduler tradingScheduler,
            final MembershipService membershipService,
            final @Autowired(required = false) ArtioOutboundEventPoller artioOutboundEventPoller,
            final @Autowired(required = false) SystemConfigService systemConfigService,
            final @Autowired(required = false) RateLimitKeys rateLimitKeys,
            final @Autowired(required = false) CollarKeys collarKeys,
            final @Autowired(required = false) AdminBroadcastChannel venueResetBroadcast,
            final @Autowired(required = false) FeatureCatalogKeys featureCatalogKeys,
            final OpenOrderTrackers openOrderTrackers,
            final RestingOrderCounts restingOrderCounts,
            final @Autowired(required = false) RateLimitSettings rateLimitSettings) {
        TestResetService service = new TestResetService(
                orderContextStore,
                pendingCancelAllRegistry,
                matchingTransport,
                depthCacheStore, marketDataAcceptor,
                positionStore, dailyVolumeStore,
                dropCopyService,
                artioOutboundEventPoller,
                killSwitchRegistry,
                tradingScheduler,
                membershipService,
                systemConfigService,
                rateLimitKeys,
                collarKeys,
                venueResetBroadcast,
                featureCatalogKeys);
        service.setRateLimitSettings(rateLimitSettings);
        // T-0260: the orders of earlier tests no longer count toward a session's, a firm's or the
        // venue's open orders.
        service.setOpenOrderReset(() -> {
            openOrderTrackers.reset();
            restingOrderCounts.reset();
        });
        return service;
    }

    // -------------------------------------------------------------------------
    // Session-layer crash recovery (Topology B/C)
    // -------------------------------------------------------------------------

    /// ADR 045 — The session layer's positions in matching's event journal, when persistence is
    /// on: `<event-log-path>-session-position`. A new file (the first start, or the first after
    /// ADR 045) starts *reported* at the journal's tail, so nothing reported before is reported
    /// again, and *rebuild-from* at the old watermark (`<event-log-path>-session-watermark`), if
    /// there is one.
    ///
    /// @param persistence persistence properties (event-log path)
    /// @param tailerSupplier opens a reader of the event log
    /// @return the positions
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public SessionJournalPosition sessionJournalPosition(final PersistenceProperties persistence,
            final ObjectProvider<EventLogTailerSupplier> tailerSupplier) {
        SessionJournalPosition positions = SessionJournalPosition.open(
                Path.of(persistence.eventLogPath() + "-session-position"));
        if (positions.fresh()) {
            long tail = 0L;
            EventLogTailerSupplier supplier = tailerSupplier.getIfAvailable();
            if (supplier != null) {
                EventLogTailer reader = supplier.openAt(0L);
                tail = Math.max(0L, reader.tailPosition());
                reader.close();
            }
            positions.initialise(oldWatermark(Path.of(persistence.eventLogPath() + "-session-watermark")), tail);
        }
        return positions;
    }

    /// The watermark the session layer kept before ADR 045, or 0.
    private static long oldWatermark(final Path file) {
        try {
            if (Files.size(file) >= Long.BYTES) {
                return ByteBuffer.wrap(Files.readAllBytes(file)).getLong();
            }
        } catch (final IOException e) {
            // no watermark: rebuild from the start
        }
        return 0L;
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
    /// @param persistence persistence properties (event-log path)
    /// @return opened allocator
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    @Conditional(NotMatchingCluster.class)
    public OrderIdAllocator orderIdAllocator(final PersistenceProperties persistence) {
        String path = persistence.eventLogPath() + "-orderid-watermark";
        var allocator = new OrderIdAllocator(path);
        try {
            allocator.open();
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to open orderId allocator at " + path, e);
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
    /// @param persistence persistence properties (event-log path)
    /// @return opened allocator
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public ParticipantIdAllocator participantIdAllocator(final PersistenceProperties persistence) {
        String path = persistence.eventLogPath() + "-participant-id-map";
        var allocator = new ParticipantIdAllocator(path);
        try {
            allocator.open();
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to open participantId allocator at " + path, e);
        }
        return allocator;
    }


    /// The first step of the recovery ([OrderContextRecovery]), and the check of moved participants
    /// (T-0182). Every configured session is in the registry first, from the settings and from JDBC
    /// (`membershipBootstrap`, `firmConfigLoader`). The check needs the order-entry engine launched,
    /// and not bound: the binder, and the pollers, wait for this bean. A cold spare skips only the check.
    ///
    /// @param store order context store (its writer is attached before this)
    /// @param writer durable writer (null when persistence is disabled)
    /// @param catchUp event-log catch-up reader (null when persistence is disabled)
    /// @param engine the order-entry engine, for the sessions it knows
    /// @param dialects the participants' current dialects
    /// @param sessions the session settings (the venue's CompID)
    /// @param sessionRegistry the configured sessions (which are FIXP's)
    /// @param sessionMode `ACTIVE` (the default) or `COLD_SPARE`
    /// @return the recovery, its first step done
    @Bean
    @DependsOn({"membershipBootstrap", "firmConfigLoader"})
    public OrderContextRecovery orderContextRecovery(
            final OrderContextStore store,
            final @Autowired(required = false) OrderContextLogWriter writer,
            final @Autowired(required = false) EventLogCatchUpReader catchUp,
            final @Qualifier("artioOeEngine") ObjectProvider<FixEngine> engine,
            final ObjectProvider<OeSessionDialects> dialects,
            final SessionsProperties sessions,
            final SessionRegistry sessionRegistry,
            final @Value("${market.session.mode:ACTIVE}") String sessionMode) {
        Runnable movedParticipants = () -> MovedParticipantCheck.require(store.openOrdersByParticipant(),
                engine.getObject().allSessions().stream().map(SessionInfo::sessionKey).toList(),
                SessionArtioLibraryConfiguration.acceptorCompId(sessions), dialects.getObject(),
                fixpCompIds(sessionRegistry));
        return new OrderContextRecovery(store, writer, catchUp,
                "COLD_SPARE".equalsIgnoreCase(sessionMode) ? () -> { } : movedParticipants);
    }

    /// The second step of the recovery ([SessionContextRecoveryHook]), which ends with the Logon gate
    /// open. Always created; without persistence there was nothing to recover.
    ///
    /// @param recovery the first step, done
    /// @param store order context store
    /// @param marketAcceptor Artio market acceptor (null in relay processes)
    /// @param gtdExpiryMonitor the good-till-date expiry monitor: recovered orders are registered
    ///        with it, and overdue ones expired before logons (T-0236)
    /// @param tradingSessions the schedules and the calendar: which instruments are closed now (T-0242)
    /// @param venueClock the venue clock
    /// @param rfqResponsePoller ADR 048: the RFQ response poller, created first, so that what the last
    ///        run's RFQ engine journaled and did not send (the restart's notices among it) is sent
    ///        before logons, and its last prices come before the rebuilt fills' (T-0182)
    /// @return marker bean indicating recovery is complete
    @Bean
    public SessionContextRecoveryHook sessionContextRecoveryHook(
            final OrderContextRecovery recovery,
            final OrderContextStore store,
            final @Autowired(required = false) ArtioMarketAcceptor marketAcceptor,
            final @Autowired(required = false) GtdExpiryMonitor gtdExpiryMonitor,
            final @Autowired(required = false) TradingSessions tradingSessions,
            final VenueClock venueClock,
            final ObjectProvider<ArtioRfqResponsePoller> rfqResponsePoller) {
        rfqResponsePoller.getIfAvailable();
        return new SessionContextRecoveryHook(recovery, store, marketAcceptor, gtdExpiryMonitor, tradingSessions,
                venueClock);
    }

    /// Creates the event-log catch-up reader when persistence is enabled.
    /// Called programmatically by test harnesses (and optionally by an
    /// `ApplicationRunner` in production) to replay session state from the
    /// matching-layer event log before the FIX acceptor begins accepting logons.
    ///
    /// @param positions the session's positions in the event journal (ADR 045)
    /// @param orderContextStore order context store
    /// @param artioExecutionReportBuilder execution report builder (Artio)
    /// @param duplicateEventFilter duplicate event filter
    /// @param tailerSupplier Chronicle Queue tailer supplier
    /// @param matching matching properties (shard count)
    /// @return event-log catch-up reader
    @Bean
    @ConditionalOnProperty(name = "market.persistence.enabled", havingValue = "true")
    public EventLogCatchUpReader eventLogCatchUpReader(
            final SessionJournalPosition positions,
            final OrderContextStore orderContextStore,
            final ArtioExecutionReportBuilder artioExecutionReportBuilder,
            final DuplicateEventFilter duplicateEventFilter,
            final @Autowired(required = false) EventLogTailerSupplier tailerSupplier,
            final MatchingProperties matching) {
        if (tailerSupplier == null) {
            throw new IllegalStateException(
                    "EventLogTailerSupplier bean is required when persistence.enabled=true");
        }
        int shardCount = matching.threadCount();
        return new EventLogCatchUpReader(
                positions, orderContextStore, artioExecutionReportBuilder,
                duplicateEventFilter, shardCount, tailerSupplier);
    }
}
