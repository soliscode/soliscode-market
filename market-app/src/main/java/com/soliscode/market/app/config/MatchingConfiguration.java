package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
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
import com.soliscode.market.matching.CircuitBreakerMonitor;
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
import com.soliscode.market.matching.InstrumentRouter;
import com.soliscode.market.matching.InstrumentStateStore;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingRecoveryCoordinator;
import com.soliscode.market.matching.MatchingThreadPool;
import com.soliscode.market.matching.MaxVolumeAuctionStrategy;
import com.soliscode.market.matching.OrderEntry;
import com.soliscode.market.matching.OrderEntryPool;
import com.soliscode.market.matching.OrderManager;
import com.soliscode.market.matching.OrderStatePool;
import com.soliscode.market.matching.PostCloseManager;
import com.soliscode.market.matching.SelfMatchPrevention;
import com.soliscode.market.matching.SelfMatchPreventionKey;
import com.soliscode.market.matching.SnapshotWriter;
import com.soliscode.market.matching.StopEntry;
import com.soliscode.market.matching.StopEntryPool;
import com.soliscode.market.matching.StopList;
import com.soliscode.market.matching.SyntheticMatchingCommand;
import com.soliscode.market.matching.WatermarkStore;

import io.micrometer.core.instrument.MeterRegistry;

/// Wires the matching layer beans.
///
/// Creates one `InstrumentProcessor` per matching shard. Each processor owns its
/// [com.soliscode.market.matching.OrderBook], `StopList`,
/// `InstrumentStateStore`, `AuctionManager`, and `CircuitBreakerMonitor`
/// for its assigned instruments.
///
/// T-0145: subsystem defaults live in [MatchingProperties]'s canonical
/// constructor and config-enum → engine-enum translation lives in
/// [MatchingPolicyResolver]; this class only constructs the bean graph.
@Configuration
@Profile({"matching-primary", "matching-standby"})
public class MatchingConfiguration {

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

    /// Creates per-shard instrument state stores.
    ///
    /// @param matching matching properties
    /// @return list of state stores
    @Bean
    public List<InstrumentStateStore> instrumentStateStores(final MatchingProperties matching) {
        int shardCount = matching.threadCount();
        MatchingProperties.Auction auction = matching.auction();
        long newOrderFreezeNanos = auction.newOrderFreezeMillis() * 1_000_000L;
        long cancelFreezeNanos   = auction.cancelFreezeMillis()   * 1_000_000L;
        List<InstrumentStateStore> stores = new ArrayList<>(shardCount);
        for (int shard = 0; shard < shardCount; shard++) {
            stores.add(new InstrumentStateStore(shard,
                    TradingState.CONTINUOUS,
                    newOrderFreezeNanos, cancelFreezeNanos));
        }
        return stores;
    }

    /// Creates per-shard instrument processors with their order books and engines.
    ///
    /// @param matching matching properties
    /// @param marketData market data properties
    /// @param instrumentsProps instrument catalog properties
    /// @param matchingSideTransport matching-side transport
    /// @param mdEventChannel MD event channel (T-0143 / ADR-033); null in
    ///     contexts without a market-data pipeline
    /// @param bookChangedPool buffer pool
    /// @param leaseManager matching lease manager
    /// @param instrumentStateStores per-shard state stores
    /// @param eventLogWriter event log writer (null in Topology A)
    /// @param bookChangedLogWriter book-changed log writer
    ///     (null in Topology A)
    /// @param snapshotWriter snapshot writer (null in Topology A)
    /// @param watermarkStore watermark store (null in Topology A)
    /// @param bookDeltaPool BookDelta buffer pool (Feature 026)
    /// @param commandLogger matching command logger (null when disabled)
    /// @param meterRegistry metrics registry (null when metrics disabled)
    /// @param systemConfigService runtime system-config service
    /// @param collarKeys typed config keys for price-collar settings
    /// @return list of instrument processors
    @Bean
    @SuppressWarnings("unchecked")
    public List<InstrumentProcessor> instrumentProcessors(
            final MatchingProperties matching,
            final MarketDataProperties marketData,
            final InstrumentsProperties instrumentsProps,
            final @Qualifier("matchingSideTransport")
            Transport<MatchingCommand, MatchingEvent> matchingSideTransport,
            final @Autowired(required = false)
            MdEventChannel mdEventChannel,
            final BookChangedBufferPool bookChangedPool,
            final @Qualifier("matchingLeaseManager") LeaseManager leaseManager,
            final List<InstrumentStateStore> instrumentStateStores,
            final @Autowired(required = false)
            EventLogWriter eventLogWriter,
            final @Autowired(required = false)
            BookChangedLogWriter bookChangedLogWriter,
            final @Autowired(required = false)
            SnapshotWriter snapshotWriter,
            final @Autowired(required = false)
            WatermarkStore watermarkStore,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool,
            final @Autowired(required = false)
            MatchingCommandLogger commandLogger,
            final @Autowired(required = false)
            MeterRegistry meterRegistry,
            final SystemConfigService systemConfigService,
            final CollarKeys collarKeys) {

        int shardCount = matching.threadCount();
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

        // Shared pools per shard
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(1024);

        List<InstrumentProcessor> processors = new ArrayList<>(shardCount);
        // T-0161: collect the per-shard engines so a CollarConfigReloader can
        // push runtime collar reconfigurations to all of them.
        List<ClobMatchingEngine> collarEngines = new ArrayList<>(shardCount);

        for (int shard = 0; shard < shardCount; shard++) {
            // Per-shard order pools
            OrderStatePool statePool = new OrderStatePool(poolSize);
            StopEntryPool stopEntryPool = new StopEntryPool(1000);
            @SuppressWarnings("unchecked")
            ArrayDequePool<StopEntry> stopDequePool = new ArrayDequePool<>(200, 8);
            @SuppressWarnings("unchecked")
            ArrayDequePool<OrderEntry> orderDequePool =
                    new ArrayDequePool<>(maxPriceLevels, 8);
            OrderEntryPool orderEntryPool = new OrderEntryPool(poolSize);

            StopList stopList = new StopList(
                    matching.stopMaxLevels(), matching.stopMaxOrders(),
                    stopEntryPool, stopDequePool, cascadeDepth);

            OrderManager orderManager = new OrderManager(poolSize, statePool, stopList);

            ClobMatchingEngine engine = new ClobMatchingEngine(
                    maxPriceLevels, matching.maxOrdersPerLevel(),
                    crPriority, icebergMode,
                    IcebergDisplayChangePriority.RESET,
                    IcebergHiddenChangePriority.PRESERVE,
                    smp, SelfMatchPreventionKey.ACCOUNT,
                    noLiquidity, priceProtection, collarWidthBps, collarRef,
                    orderEntryPool, orderDequePool);
            // T-0142: pre-size the engine's per-command result pool from
            // config so steady-state growth (matching-thread allocation)
            // is impossible; growth past it is surfaced via WARN.
            engine.preSizeResultPool(matching.engineResultPoolSize());
            collarEngines.add(engine);

            InstrumentStateStore stateStore = instrumentStateStores.get(shard);

            AuctionStrategy auctionStrategy = MaxVolumeAuctionStrategy.INSTANCE;
            AuctionManager auctionManager = new AuctionManager(
                    auctionStrategy, closingPriceStore, shard);

            CircuitBreakerMonitor cbMonitor = null; // disabled by default
            PostCloseManager postCloseManager = new PostCloseManager(
                    PostCloseMode.NO_ENTRY, closingPriceStore);

            // The injected matchingSideTransport bean is the matching-engine view of
            // the underlying transport (drain() reads commands, send() writes events).
            // In single-JVM mode it wraps an InProcessTransport; in multi-process mode
            // (T-0091 Phase B continuation) it will be a ChronicleQueueTransportMatchingSide.

            // Session transports for routeEvent(). Index = sessionId (upper 16 bits of orderId).
            // SessionIds start at 1, so we need at least 65536 slots. In practice, a smaller
            // array suffices -- sessionIds wrap at 0xFFFF. All slots point to the same adapter
            // since in Topology A all sessions share one transport.
            int maxSessions = 256; // supports up to 256 concurrent sessions
            Transport<MatchingCommand, MatchingEvent>[] sessionTransports =
                    new Transport[maxSessions];
            Arrays.fill(sessionTransports, matchingSideTransport);

            // T-0143 / ADR-033: book events cross to the MD event pump via
            // the channel's Transport facades — claim + populate + enqueue
            // is all the matching thread does. A null channel (context
            // without a market-data pipeline) gets a small disconnected
            // channel so emission sites stay null-free; nothing drains it
            // and book emission stops at pool exhaustion, matching the
            // pre-T-0143 no-consumer behaviour in such contexts.
            MdEventChannel channel = mdEventChannel != null
                    ? mdEventChannel
                    : new MdEventChannel(16);
            Transport<?, BookChanged> marketDataTransport = channel.bookChangedTransport();

            // Feature 026: wire delta emission when incremental is enabled
            // in config AND the topology provides a delta pool.
            MarketDataProperties.Incremental incrementalProps = marketData.incremental();
            BookDeltaEmission deltaEmission = null;
            if (incrementalProps != null && incrementalProps.enabled()
                    && bookDeltaPool != null) {
                Transport<?, BookDelta> deltaTransport = channel.bookDeltaTransport();
                boolean orderCount = marketData.fields() != null
                        && marketData.fields().contains(FieldGroup.ORDER_COUNT);
                deltaEmission = new BookDeltaEmission(
                        bookDeltaPool, deltaTransport,
                        incrementalProps.maxDeltaEntries(),
                        orderCount);
            }

            SyntheticMatchingCommand syntheticCommand = new MutableSyntheticMatchingCommand();

            // Feature 035 — auction entry policy + pending-queue capacity.
            MatchingProperties.Auction auction = matching.auction();
            EntryPolicy entryPolicy = auction.resolvedEntryPolicy();
            int pendingQueueCapacity = auction.pendingQueueCapacity();

            InstrumentProcessor processor = new InstrumentProcessor(
                    shard,
                    orderManager,
                    engine,
                    stopList,
                    bookChangedPool,
                    stateStore,
                    auctionManager,
                    cbMonitor,
                    postCloseManager,
                    closingPriceStore,
                    PostCloseMode.NO_ENTRY,
                    matchingSideTransport,
                    sessionTransports,
                    marketDataTransport,
                    leaseManager,
                    syntheticCommand,
                    eventLogWriter,
                    bookChangedLogWriter,
                    snapshotWriter,
                    watermarkStore,
                    deltaEmission,
                    entryPolicy,
                    pendingQueueCapacity);

            if (commandLogger != null) {
                processor.setCommandLogger(commandLogger);
            }

            // Feature 035 T1-6b — wire defence-in-depth phase-rejection
            // observability when a `MeterRegistry` bean is present.
            if (meterRegistry != null) {
                processor.setMeterRegistry(meterRegistry);
            }

            // Feature 025: wire peg support when configured
            if (matching.peg() != null) {
                MatchingProperties.Peg pegProps = matching.peg();
                PegConfig pegConfig = MatchingPolicyResolver.buildPegConfig(pegProps);
                DormantEntryPool dormantPool = new DormantEntryPool(poolSize);
                DormantPegList dormantPegList = new DormantPegList(poolSize, dormantPool);
                long tickSize = MatchingPolicyResolver.resolveTickSize(
                        instrumentsProps.instruments(), shard, pegProps);
                processor.initPegSupport(pegConfig, dormantPegList, poolSize, tickSize);
            }

            processors.add(processor);
        }

        // T-0161 (Feature 039): subscribe the matching engines to runtime
        // collar reconfiguration through the typed-config admin pipeline.
        new CollarConfigReloader(systemConfigService, collarKeys, collarEngines).register();

        return processors;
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

    /// Creates the instrument router that dispatches commands to shard processors.
    ///
    /// @param instrumentProcessors per-shard processors
    /// @param adminCommandProcessor admin command processor
    /// @param mdEventChannel MD event channel producer wired into each
    ///     processor (T-0143 / ADR-033); null in contexts without a
    ///     market-data pipeline
    /// @return instrument router
    @Bean
    public InstrumentRouter instrumentRouter(
            final List<InstrumentProcessor> instrumentProcessors,
            final AdminCommandProcessor adminCommandProcessor,
            @Autowired(required = false) final MdEventChannel mdEventChannel) {
        InstrumentProcessor[] arr = instrumentProcessors.toArray(new InstrumentProcessor[0]);
        // T-0143 / ADR-033: wire the MD event channel's producer into each
        // processor's listener slot so trade / security-state events are
        // enqueued for the MD event pump — no listener fan-out runs on the
        // matching thread. When no channel bean is present (test contexts
        // without the market-data pipeline), the slot stays at the default
        // no-op listener.
        MatchingEventListener listener = mdEventChannel != null
                ? mdEventChannel.producer()
                : null;
        for (InstrumentProcessor processor : arr) {
            processor.setAdminCommandProcessor(adminCommandProcessor);
            if (listener != null) {
                processor.setMatchingEventListener(listener);
            }
        }
        return new InstrumentRouter(arr, adminCommandProcessor);
    }

    /// Creates the admin command processor for matching-layer state mutations.
    ///
    /// @param matching matching properties
    /// @param instrumentProcessors per-shard processors
    /// @param instrumentStateStores per-shard state stores
    /// @param configProvider shared config provider for UPDATE_CONFIG commands
    /// @return admin command processor
    @Bean
    public AdminCommandProcessor adminCommandProcessor(
            final MatchingProperties matching,
            final List<InstrumentProcessor> instrumentProcessors,
            final List<InstrumentStateStore> instrumentStateStores,
            final ConfigProvider configProvider) {
        InstrumentProcessor[] arr = instrumentProcessors.toArray(new InstrumentProcessor[0]);
        InstrumentStateStore[] stores = instrumentStateStores.toArray(new InstrumentStateStore[0]);
        int fillPoolSize = matching.orderStatePoolSize();
        FillEntryPool fillPool = new FillEntryPool(fillPoolSize);
        return new AdminCommandProcessor(stores, arr, fillPool, fillPoolSize, configProvider);
    }

    /// Creates and starts the matching thread pool.
    ///
    /// `instrumentRouter` is listed as a parameter to guarantee the fill-pair
    /// listener is wired (via `setAdminCommandProcessor`) before matching
    /// threads start processing orders. When persistence is enabled, the
    /// `recoveryCoordinator` parameter forces Spring to create (and run
    /// recovery on) the `MatchingRecoveryCoordinator` bean first.
    ///
    /// @param instrumentProcessors per-shard processors
    /// @param instrumentRouter router (ensures fill listener wired before start)
    /// @param recoveryCoordinator recovery coordinator (null in
    ///     Topology A when persistence is disabled)
    /// @return matching thread pool
    @Bean(initMethod = "start", destroyMethod = "stop")
    public MatchingThreadPool matchingThreadPool(
            final List<InstrumentProcessor> instrumentProcessors,
            final InstrumentRouter instrumentRouter,
            final @Autowired(required = false)
            MatchingRecoveryCoordinator
                    recoveryCoordinator) {
        InstrumentProcessor[] arr =
                instrumentProcessors.toArray(
                        new InstrumentProcessor[0]);
        return new MatchingThreadPool(arr.length, arr);
    }
}
