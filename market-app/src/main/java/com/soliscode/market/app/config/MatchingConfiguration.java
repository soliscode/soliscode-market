package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MdEventChannel;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.ArrayDequePool;
import com.soliscode.market.matching.AuctionManager;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookChangedLogWriter;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.BookDeltaEmission;
import com.soliscode.market.matching.CancelReplacePriority;
import com.soliscode.market.matching.ClobMatchingEngine;
import com.soliscode.market.matching.ClosingPriceStore;
import com.soliscode.market.matching.CollarConfigReloader;
import com.soliscode.market.matching.CollarKeys;
import com.soliscode.market.matching.CollarKeysRegistrar;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.DormantEntryPool;
import com.soliscode.market.matching.DormantPegList;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.matching.FillEntryPool;
import com.soliscode.market.matching.IcebergDisplayChangePriority;
import com.soliscode.market.matching.IcebergHiddenChangePriority;
import com.soliscode.market.matching.IcebergPriorityMode;
import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.InstrumentProcessorFactory;
import com.soliscode.market.matching.InstrumentRouter;
import com.soliscode.market.matching.InstrumentStateStore;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.matching.MatchingRecoveryCoordinator;
import com.soliscode.market.matching.MatchingShard;
import com.soliscode.market.matching.MatchingThreadPool;
import com.soliscode.market.matching.MaxVolumeAuctionStrategy;
import com.soliscode.market.matching.OrderEntry;
import com.soliscode.market.matching.OrderEntryPool;
import com.soliscode.market.matching.OrderManager;
import com.soliscode.market.matching.OrderStatePool;
import com.soliscode.market.matching.PostCloseManager;
import com.soliscode.market.matching.SelfMatchPrevention;
import com.soliscode.market.matching.SelfMatchPreventionKey;
import com.soliscode.market.matching.StopEntry;
import com.soliscode.market.matching.StopEntryPool;
import com.soliscode.market.matching.StopList;
import com.soliscode.market.matching.VenueSnapshotter;

import io.micrometer.core.instrument.MeterRegistry;

/// Wires the matching layer beans.
///
/// Creates one `InstrumentProcessor` per instrument (T-0202), each owning its
/// [com.soliscode.market.matching.OrderBook], `StopList`, `InstrumentStateStore`,
/// `AuctionManager` and peg state, and one `MatchingShard` loop that dispatches
/// sequenced commands to them.
///
/// T-0145: subsystem defaults live in [MatchingProperties]'s canonical
/// constructor and config-enum → engine-enum translation lives in
/// [MatchingPolicyResolver]; this class only constructs the bean graph.
@Configuration
@Profile({"matching-primary", "matching-standby"})
public class MatchingConfiguration {

    /// T-0202: floor of the per-instrument order capacity (see `matchingInstruments`).
    private static final int MIN_INSTRUMENT_ORDER_CAPACITY = 1_024;

    /// Creates matching configuration.
    public MatchingConfiguration() {}

    /// Creates the BookChanged buffer pool.
    ///
    /// @param matching matching properties
    /// @return buffer pool
    @Bean
    public BookChangedBufferPool bookChangedBufferPool(final MatchingProperties matching) {
        return new BookChangedBufferPool(
                matching.bookChangedPoolSize(), matching.bookChangedMaxDepth());
    }

    /// Creates the matching layer's per-instrument processors (T-0202).
    ///
    /// Every instrument gets its own `InstrumentProcessor`, and so its own order book, trading
    /// state, stop list, auctions and pegs. Processors for the configured instruments are built
    /// here; an instrument first seen at runtime (e.g. created through the admin API) gets one on
    /// first sight, from the same factory. Order-state, order-entry and stop-entry pools are
    /// shared by the shard's instruments (one matching thread), so the configured pool sizes stay
    /// venue-wide totals as before.
    ///
    /// @param matching matching properties
    /// @param marketData market data properties
    /// @param instrumentsProps instrument catalog properties
    /// @param matchingSideTransport matching-side transport
    /// @param mdEventChannel MD event channel (T-0143 / ADR-033); null in
    ///     contexts without a market-data pipeline
    /// @param bookChangedPool buffer pool
    /// @param leaseManager matching lease manager
    /// @param eventLogWriter event log writer (null in Topology A)
    /// @param bookChangedLogWriter book-changed log writer
    ///     (null in Topology A)
    /// @param bookDeltaPool BookDelta buffer pool (Feature 026)
    /// @param meterRegistry metrics registry (null when metrics disabled)
    /// @param systemConfigService runtime system-config service
    /// @param collarKeys typed config keys for price-collar settings
    /// @param cancelReplaceStateGating T-0219: whether a cancel/replace is refused in the
    ///     states that gate a new order (halted, suspended, uncrossing, the auction freeze
    ///     windows); `market.matching.cancel-replace-state-gating`, one setting for every
    ///     instrument, default `true`
    /// @return the per-instrument processors
    @Bean
    @SuppressWarnings("unchecked")
    public MatchingInstruments matchingInstruments(
            final MatchingProperties matching,
            final MarketDataProperties marketData,
            final InstrumentsProperties instrumentsProps,
            final @Qualifier("matchingSideTransport")
            Transport<MatchingCommand, MatchingEvent> matchingSideTransport,
            final @Autowired(required = false)
            MdEventChannel mdEventChannel,
            final BookChangedBufferPool bookChangedPool,
            final @Qualifier("matchingLeaseManager") LeaseManager leaseManager,
            final @Autowired(required = false)
            EventLogWriter eventLogWriter,
            final @Autowired(required = false)
            BookChangedLogWriter bookChangedLogWriter,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool,
            final @Autowired(required = false)
            MeterRegistry meterRegistry,
            final SystemConfigService systemConfigService,
            final CollarKeys collarKeys,
            final @Value("${market.matching.cancel-replace-state-gating:true}")
            boolean cancelReplaceStateGating) {

        int maxPriceLevels = matching.maxPriceLevelsPerInstrument();
        int poolSize = matching.orderStatePoolSize();
        int cascadeDepth = matching.stopCascadeDepthLimit();

        // Shared engine config
        CancelReplacePriority crPriority = MatchingPolicyResolver.resolveCancelReplacePriority(matching);
        SelfMatchPrevention smp = MatchingPolicyResolver.resolveSelfMatchPrevention(matching);
        MarketOrderNoLiquidity noLiquidity = MatchingPolicyResolver.resolveMarketOrderNoLiquidity(matching);
        MarketOrderPriceProtection priceProtection =
                MatchingPolicyResolver.resolveMarketOrderPriceProtection(matching);
        int collarWidthBps = (matching.marketOrderCollar() != null)
                ? matching.marketOrderCollar().widthBps()
                : 0;
        CollarReference collarRef = MatchingPolicyResolver.resolveCollarReference(matching);
        IcebergPriorityMode icebergMode = MatchingPolicyResolver.resolveIcebergPriorityMode(matching);
        MatchingProperties.Auction auction = matching.auction();
        long newOrderFreezeNanos = auction.newOrderFreezeMillis() * 1_000_000L;
        long cancelFreezeNanos   = auction.cancelFreezeMillis()   * 1_000_000L;
        EntryPolicy entryPolicy = auction.resolvedEntryPolicy();
        int pendingQueueCapacity = auction.pendingQueueCapacity();

        // T-0202: per-instrument structures (order index, event pool, peg index, dormant list) are
        // pre-sized to a share of the venue-wide order pool, not the whole pool — sizing each
        // instrument at order-state-pool-size multiplied memory by the instrument count. They
        // grow (logged) if one instrument outgrows its share; live orders stay capped by the
        // shared OrderStatePool.
        int configuredInstruments = instrumentsProps.instruments() == null
                ? 1 : Math.max(1, instrumentsProps.instruments().size());
        int instrumentCapacity = Math.min(poolSize, Math.max(MIN_INSTRUMENT_ORDER_CAPACITY,
                poolSize / configuredInstruments));

        // Pools shared by the shard's instruments (single matching thread)
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(1024);
        OrderStatePool statePool = new OrderStatePool(poolSize);
        StopEntryPool stopEntryPool = new StopEntryPool(1000);
        ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(200, 8);
        OrderEntryPool orderEntryPool = new OrderEntryPool(poolSize);
        DormantEntryPool dormantEntryPool = matching.peg() != null ? new DormantEntryPool(poolSize) : null;

        // Session transports for routeEvent(). Index = sessionId (upper 16 bits of orderId).
        // All slots point to the same adapter since in Topology A all sessions share one transport.
        int maxSessions = 256; // supports up to 256 concurrent sessions
        Transport<MatchingCommand, MatchingEvent>[] sessionTransports = new Transport[maxSessions];
        Arrays.fill(sessionTransports, matchingSideTransport);

        // T-0143 / ADR-033: book events cross to the MD event pump via the channel's Transport
        // facades. A null channel (context without a market-data pipeline) gets a small
        // disconnected channel so emission sites stay null-free.
        MdEventChannel channel = mdEventChannel != null ? mdEventChannel : new MdEventChannel(16);
        Transport<?, BookChanged> marketDataTransport = channel.bookChangedTransport();
        MarketDataProperties.Incremental incrementalProps = marketData.incremental();
        boolean deltasEnabled = incrementalProps != null && incrementalProps.enabled() && bookDeltaPool != null;
        int maxDeltaEntries = incrementalProps != null ? incrementalProps.maxDeltaEntries() : 0;
        boolean orderCount = marketData.fields() != null
                && marketData.fields().contains(FieldGroup.ORDER_COUNT);

        CollarConfigReloader[] collarReloader = new CollarConfigReloader[1];
        InstrumentProcessorFactory factory = instrumentId -> {
            StopList stopList = new StopList(
                    matching.stopMaxLevels(), matching.stopMaxOrders(),
                    stopEntryPool, stopDequePool, cascadeDepth);
            OrderManager orderManager = new OrderManager(instrumentCapacity, statePool, stopList);
            ArrayDequePool<OrderEntry> orderDequePool = new ArrayDequePool<>(maxPriceLevels, 8);
            ClobMatchingEngine engine = new ClobMatchingEngine(
                    maxPriceLevels, matching.maxOrdersPerLevel(),
                    crPriority, icebergMode,
                    IcebergDisplayChangePriority.RESET,
                    IcebergHiddenChangePriority.PRESERVE,
                    smp, SelfMatchPreventionKey.ACCOUNT,
                    noLiquidity, priceProtection, collarWidthBps, collarRef,
                    orderEntryPool, orderDequePool);
            // T-0142: pre-size the engine's per-command result pool from config so steady-state
            // growth (matching-thread allocation) is impossible; growth past it is surfaced via WARN.
            engine.preSizeResultPool(matching.engineResultPoolSize());
            if (collarReloader[0] != null) {
                // T-0161: seed with the current runtime collar values, not the boot defaults.
                collarReloader[0].apply(engine);
            }
            InstrumentStateStore stateStore = new InstrumentStateStore(instrumentId,
                    TradingState.CONTINUOUS, newOrderFreezeNanos, cancelFreezeNanos,
                    cancelReplaceStateGating);
            AuctionManager auctionManager = new AuctionManager(
                    MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId);
            PostCloseManager postCloseManager = new PostCloseManager(
                    PostCloseMode.NO_ENTRY, closingPriceStore);
            BookDeltaEmission deltaEmission = deltasEnabled
                    ? new BookDeltaEmission(Objects.requireNonNull(bookDeltaPool),
                            channel.bookDeltaTransport(), maxDeltaEntries, orderCount)
                    : null;
            InstrumentProcessor processor = new InstrumentProcessor(
                    instrumentId,
                    orderManager,
                    engine,
                    stopList,
                    bookChangedPool,
                    stateStore,
                    auctionManager,
                    /*cbMonitor=*/ null, // circuit breaker disabled by default
                    postCloseManager,
                    closingPriceStore,
                    PostCloseMode.NO_ENTRY,
                    matchingSideTransport,
                    sessionTransports,
                    marketDataTransport,
                    leaseManager,
                    new MutableSyntheticMatchingCommand(),
                    eventLogWriter,
                    bookChangedLogWriter,
                    deltaEmission,
                    entryPolicy,
                    pendingQueueCapacity);
            // Feature 035 T1-6b — defence-in-depth phase-rejection observability.
            if (meterRegistry != null) {
                processor.setMeterRegistry(meterRegistry);
            }
            // Feature 025: peg support when configured
            if (matching.peg() != null) {
                MatchingProperties.Peg pegProps = matching.peg();
                PegConfig pegConfig = MatchingPolicyResolver.buildPegConfig(pegProps);
                DormantPegList dormantPegList = new DormantPegList(instrumentCapacity,
                        Objects.requireNonNull(dormantEntryPool));
                long tickSize = MatchingPolicyResolver.resolveInstrumentTickSize(
                        instrumentsProps.instruments(), instrumentId, pegProps);
                processor.initPegSupport(pegConfig, dormantPegList, instrumentCapacity, tickSize);
            }
            return processor;
        };

        MatchingInstruments instruments = new MatchingInstruments(factory);
        // T-0161 (Feature 039): runtime collar reconfiguration reaches every instrument's engine,
        // including ones created later.
        collarReloader[0] = new CollarConfigReloader(systemConfigService, collarKeys, instruments);
        collarReloader[0].register();
        if (instrumentsProps.instruments() != null) {
            for (InstrumentsProperties.InstrumentConfig cfg : instrumentsProps.instruments()) {
                instruments.getOrCreate(cfg.id());
            }
        }
        return instruments;
    }

    /// Boot-seeded typed keys for the runtime-adjustable market-order collar
    /// (T-0161). `defaultValue` = the booted matching config so a RESET
    /// restores it.
    ///
    /// @param matching matching properties
    /// @return the collar keys
    @Bean
    public CollarKeys collarKeys(final MatchingProperties matching) {
        MarketOrderPriceProtection priceProtection =
                MatchingPolicyResolver.resolveMarketOrderPriceProtection(matching);
        int widthBps = (matching.marketOrderCollar() != null)
                ? matching.marketOrderCollar().widthBps()
                : 0;
        CollarReference collarRef = MatchingPolicyResolver.resolveCollarReference(matching);
        return new CollarKeys(priceProtection, widthBps, collarRef);
    }

    /// Registers the collar keys with the typed-key catalog. Declared as a
    /// `@Bean` (not `@Component`) because `market-matching` stays
    /// annotation-free per the constitution.
    ///
    /// @param collarKeys the boot-seeded collar keys
    /// @return the collar keys registrar
    @Bean
    public ConfigKeyRegistrar collarKeysRegistrar(final CollarKeys collarKeys) {
        return new CollarKeysRegistrar(collarKeys);
    }

    /// Creates the instrument router used by recovery replay.
    ///
    /// @param matchingInstruments the per-instrument processors
    /// @param adminCommandProcessor admin command processor
    /// @param mdEventChannel MD event channel producer wired into each
    ///     processor (T-0143 / ADR-033); null in contexts without a
    ///     market-data pipeline
    /// @return instrument router
    @Bean
    public InstrumentRouter instrumentRouter(
            final MatchingInstruments matchingInstruments,
            final AdminCommandProcessor adminCommandProcessor,
            @Autowired(required = false) final MdEventChannel mdEventChannel) {
        // T-0143 / ADR-033: wire the MD event channel's producer into each processor's listener
        // slot so trade / security-state events are enqueued for the MD event pump — no listener
        // fan-out runs on the matching thread. T-0202: applied to processors created later too.
        MatchingEventListener listener = mdEventChannel != null
                ? mdEventChannel.producer()
                : null;
        matchingInstruments.setInitializer(processor -> {
            processor.setAdminCommandProcessor(adminCommandProcessor);
            if (listener != null) {
                processor.setMatchingEventListener(listener);
            }
        });
        return new InstrumentRouter(matchingInstruments, adminCommandProcessor);
    }

    /// Creates the admin command processor for matching-layer state mutations.
    ///
    /// @param matching matching properties
    /// @param matchingInstruments the per-instrument processors
    /// @param configProvider shared config provider for UPDATE_CONFIG commands
    /// @return admin command processor
    @Bean
    public AdminCommandProcessor adminCommandProcessor(
            final MatchingProperties matching,
            final MatchingInstruments matchingInstruments,
            final ConfigProvider configProvider) {
        int fillPoolSize = matching.orderStatePoolSize();
        FillEntryPool fillPool = new FillEntryPool(fillPoolSize);
        return new AdminCommandProcessor(matchingInstruments, fillPool, fillPoolSize, configProvider);
    }

    /// Creates and starts the matching thread pool: one `MatchingShard` loop, which sequences,
    /// logs and dispatches commands to the per-instrument processors (T-0202). Only one shard is
    /// supported until multi-shard inbound routing exists (T-0203); `MarketConfigValidator`
    /// rejects `thread-count` > 1.
    ///
    /// `instrumentRouter` is listed as a parameter to guarantee the fill-pair
    /// listener is wired (via `setAdminCommandProcessor`) before matching
    /// threads start processing orders. When persistence is enabled, the
    /// `recoveryCoordinator` parameter forces Spring to create (and run
    /// recovery on) the `MatchingRecoveryCoordinator` bean first.
    ///
    /// @param matchingInstruments the per-instrument processors
    /// @param matchingSideTransport matching-side transport the shard drains
    /// @param commandLogger matching command logger (null when disabled)
    /// @param instrumentRouter router (ensures fill listener wired before start)
    /// @param recoveryCoordinator recovery coordinator (null in
    ///     Topology A when persistence is disabled)
    /// @param venueSnapshotter takes venue snapshots between command batches (null when
    ///     persistence is disabled)
    /// @return matching thread pool
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MatchingThreadPool matchingThreadPool(
            final MatchingInstruments matchingInstruments,
            final @Qualifier("matchingSideTransport")
            Transport<MatchingCommand, MatchingEvent> matchingSideTransport,
            final @Autowired(required = false)
            MatchingCommandLogger commandLogger,
            final InstrumentRouter instrumentRouter,
            final @Autowired(required = false)
            MatchingRecoveryCoordinator
                    recoveryCoordinator,
            final @Autowired(required = false)
            VenueSnapshotter venueSnapshotter) {
        MatchingShard shard = new MatchingShard(0, matchingInstruments, matchingSideTransport, commandLogger);
        shard.setSnapshotter(venueSnapshotter); // T-0210: null without persistence
        return new MatchingThreadPool(1, new MatchingShard[] {shard});
    }
}
