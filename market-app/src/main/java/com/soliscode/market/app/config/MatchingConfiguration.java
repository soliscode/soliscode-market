package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MatchingEventBroker;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.ArrayDequePool;
import com.soliscode.market.matching.AuctionManager;
import com.soliscode.market.matching.BookChangedBuffer;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.BookChangedLogWriter;
import com.soliscode.market.matching.BookDeltaBufferPool;
import com.soliscode.market.matching.BookDeltaEmission;
import com.soliscode.market.matching.CancelReplacePriority;
import com.soliscode.market.matching.CircuitBreakerMonitor;
import com.soliscode.market.matching.ClobMatchingEngine;
import com.soliscode.market.matching.ClosingPriceStore;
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
import com.soliscode.market.matching.MutableBookDelta;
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
import com.soliscode.market.transport.inprocess.SpscQueueTransport;

import io.micrometer.core.instrument.MeterRegistry;

/// Wires the matching layer beans.
///
/// Creates one `InstrumentProcessor` per matching shard. Each processor owns its
/// [com.soliscode.market.matching.OrderBook], `StopList`,
/// `InstrumentStateStore`, `AuctionManager`, and `CircuitBreakerMonitor`
/// for its assigned instruments.
@Configuration
@Profile({"matching-primary", "matching-standby"})
public class MatchingConfiguration {

    private static final int DEFAULT_MAX_PRICE_LEVELS = 500;
    private static final int DEFAULT_MAX_ORDERS_PER_LEVEL = 100;
    private static final int DEFAULT_STOP_MAX_LEVELS = 200;
    private static final int DEFAULT_STOP_MAX_ORDERS = 2000;
    private static final int DEFAULT_POOL_SIZE = 10_000;
    private static final int DEFAULT_BOOK_CHANGED_POOL_SIZE = 256;
    private static final int DEFAULT_MAX_DEPTH = 10;

    /// Creates matching configuration.
    public MatchingConfiguration() {}

    /// Creates the BookChanged buffer pool.
    ///
    /// @return buffer pool
    @Bean
    public BookChangedBufferPool bookChangedBufferPool() {
        return new BookChangedBufferPool(DEFAULT_BOOK_CHANGED_POOL_SIZE, DEFAULT_MAX_DEPTH);
    }

    /// Creates per-shard instrument state stores.
    ///
    /// @param props market properties
    /// @return list of state stores
    @Bean
    public List<InstrumentStateStore> instrumentStateStores(final MarketProperties props) {
        int shardCount = (props.matching() != null) ? props.matching().threadCount() : 1;
        long newOrderFreezeNanos = 0L;
        long cancelFreezeNanos   = 0L;
        if (props.matching() != null && props.matching().auction() != null) {
            MarketProperties.Matching.Auction auction = props.matching().auction();
            newOrderFreezeNanos = auction.newOrderFreezeMillis() * 1_000_000L;
            cancelFreezeNanos   = auction.cancelFreezeMillis()   * 1_000_000L;
        }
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
    /// @param props market properties
    /// @param matchingSideTransport matching-side transport
    /// @param bookChangedQueue BookChanged event queue
    /// @param bookChangedPool buffer pool
    /// @param leaseManager matching lease manager
    /// @param instrumentStateStores per-shard state stores
    /// @param eventLogWriter event log writer (null in Topology A)
    /// @param bookChangedLogWriter book-changed log writer
    ///     (null in Topology A)
    /// @param snapshotWriter snapshot writer (null in Topology A)
    /// @param watermarkStore watermark store (null in Topology A)
    /// @param bookDeltaQueue BookDelta event queue (Feature 026)
    /// @param bookDeltaPool BookDelta buffer pool (Feature 026)
    /// @return list of instrument processors
    @Bean
    @SuppressWarnings("unchecked")
    public List<InstrumentProcessor> instrumentProcessors(
            final MarketProperties props,
            final @Qualifier("matchingSideTransport")
            Transport<MatchingCommand, MatchingEvent> matchingSideTransport,
            final @Autowired(required = false)
            SpscArrayQueue<BookChangedBuffer> bookChangedQueue,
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
            SpscArrayQueue<MutableBookDelta> bookDeltaQueue,
            final @Autowired(required = false)
            BookDeltaBufferPool bookDeltaPool,
            final @Autowired(required = false)
            MatchingCommandLogger commandLogger,
            final @Autowired(required = false)
            MeterRegistry meterRegistry) {

        int shardCount = (props.matching() != null) ? props.matching().threadCount() : 1;
        int maxPriceLevels = (props.matching() != null)
                ? props.matching().maxPriceLevelsPerInstrument()
                : DEFAULT_MAX_PRICE_LEVELS;
        int poolSize = (props.matching() != null)
                ? props.matching().orderStatePoolSize()
                : DEFAULT_POOL_SIZE;
        int cascadeDepth = (props.matching() != null)
                ? props.matching().stopCascadeDepthLimit()
                : 8;

        // Shared engine config
        CancelReplacePriority crPriority = resolveCancelReplacePriority(props);
        SelfMatchPrevention smp = resolveSelfMatchPrevention(props);
        MarketOrderNoLiquidity noLiquidity = resolveMarketOrderNoLiquidity(props);
        MarketOrderPriceProtection priceProtection = resolveMarketOrderPriceProtection(props);
        int collarWidthBps = (props.matching() != null && props.matching().marketOrderCollar() != null)
                ? props.matching().marketOrderCollar().widthBps()
                : 0;
        CollarReference collarRef = resolveCollarReference(props);
        IcebergPriorityMode icebergMode = resolveIcebergPriorityMode(props);

        // Shared pools per shard
        ClosingPriceStore closingPriceStore = new ClosingPriceStore(1024);

        List<InstrumentProcessor> processors = new ArrayList<>(shardCount);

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
                    DEFAULT_STOP_MAX_LEVELS, DEFAULT_STOP_MAX_ORDERS,
                    stopEntryPool, stopDequePool, cascadeDepth);

            OrderManager orderManager = new OrderManager(poolSize, statePool, stopList);

            ClobMatchingEngine engine = new ClobMatchingEngine(
                    maxPriceLevels, DEFAULT_MAX_ORDERS_PER_LEVEL,
                    crPriority, icebergMode,
                    IcebergDisplayChangePriority.RESET,
                    IcebergHiddenChangePriority.PRESERVE,
                    smp, SelfMatchPreventionKey.ACCOUNT,
                    noLiquidity, priceProtection, collarWidthBps, collarRef,
                    orderEntryPool, orderDequePool);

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

            // Market data transport: wrap the SpscArrayQueue as a Transport.
            // BookChangedBuffer implements BookChanged; cast is safe.
            Transport<?, BookChanged> marketDataTransport =
                    (Transport<?, BookChanged>) (Transport<?, ?>)
                    new SpscQueueTransport<>(bookChangedQueue);

            // Feature 026: wire delta emission when incremental is enabled in
            // config AND the topology provides both a delta queue and a pool.
            MarketProperties.MarketData mdProps = props.marketData();
            MarketProperties.MarketData.Incremental incrementalProps =
                    mdProps != null && mdProps.incremental() != null
                            ? mdProps.incremental()
                            : null;
            BookDeltaEmission deltaEmission = null;
            if (incrementalProps != null && incrementalProps.enabled()
                    && bookDeltaQueue != null && bookDeltaPool != null) {
                Transport<?, BookDelta> deltaTransport =
                        (Transport<?, BookDelta>) (Transport<?, ?>)
                        new SpscQueueTransport<>(bookDeltaQueue);
                boolean orderCount = mdProps.fields() != null
                        && mdProps.fields().contains(FieldGroup.ORDER_COUNT);
                deltaEmission = new BookDeltaEmission(
                        bookDeltaPool, deltaTransport,
                        incrementalProps.maxDeltaEntries(),
                        orderCount);
            }

            SyntheticMatchingCommand syntheticCommand = new MutableSyntheticMatchingCommand();

            // Feature 035 — auction entry policy + pending-queue capacity.
            EntryPolicy entryPolicy =
                    EntryPolicy.STRICT;
            int pendingQueueCapacity = 4096;
            if (props.matching() != null && props.matching().auction() != null) {
                MarketProperties.Matching.Auction auction = props.matching().auction();
                entryPolicy = auction.resolvedEntryPolicy();
                pendingQueueCapacity = auction.pendingQueueCapacity();
            }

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
            if (props.matching() != null && props.matching().peg() != null) {
                MarketProperties.Matching.Peg pegProps = props.matching().peg();
                PegConfig pegConfig = buildPegConfig(pegProps);
                DormantEntryPool dormantPool = new DormantEntryPool(poolSize);
                DormantPegList dormantPegList = new DormantPegList(poolSize, dormantPool);
                long tickSize = resolveTickSize(props, shard, pegProps);
                processor.initPegSupport(pegConfig, dormantPegList, poolSize, tickSize);
            }

            processors.add(processor);
        }

        return processors;
    }

    /// Creates the instrument router that dispatches commands to shard processors.
    ///
    /// @param instrumentProcessors per-shard processors
    /// @param adminCommandProcessor admin command processor
    /// @return instrument router
    @Bean
    public InstrumentRouter instrumentRouter(
            final List<InstrumentProcessor> instrumentProcessors,
            final AdminCommandProcessor adminCommandProcessor,
            @Autowired(required = false) final MatchingEventBroker matchingEventBroker) {
        InstrumentProcessor[] arr = instrumentProcessors.toArray(new InstrumentProcessor[0]);
        // T-0111: wire the unified matching-event broker into each
        // processor's listener slot. The broker fans synchronously to
        // every registered listener (DepthCacheUpdater, MdFixAcceptorBridge,
        // MdSbeEventDispatcher, RelayMatchingEventPublisher). When no
        // broker bean is present (test contexts without the market-data
        // pipeline), the slot stays at the default no-op listener.
        MatchingEventListener listener = matchingEventBroker != null
                ? matchingEventBroker.asListener()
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
    /// @param instrumentProcessors per-shard processors
    /// @param instrumentStateStores per-shard state stores
    /// @param configProvider shared config provider for UPDATE_CONFIG commands
    /// @return admin command processor
    @Bean
    public AdminCommandProcessor adminCommandProcessor(
            final MarketProperties props,
            final List<InstrumentProcessor> instrumentProcessors,
            final List<InstrumentStateStore> instrumentStateStores,
            final ConfigProvider configProvider) {
        InstrumentProcessor[] arr = instrumentProcessors.toArray(new InstrumentProcessor[0]);
        InstrumentStateStore[] stores = instrumentStateStores.toArray(new InstrumentStateStore[0]);
        int fillPoolSize = (props.matching() != null) ? props.matching().orderStatePoolSize() : DEFAULT_POOL_SIZE;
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

    // -------------------------------------------------------------------------
    // Config resolution helpers
    // -------------------------------------------------------------------------

    private CancelReplacePriority resolveCancelReplacePriority(final MarketProperties props) {
        if (props.matching() == null || props.matching().cancelReplacePriority()
            == null) {
            return CancelReplacePriority.PRESERVE_ON_DECREASE;
        }
        return switch (props.matching().cancelReplacePriority()) {
            case RESET_ON_ANY_CHANGE       -> CancelReplacePriority.ALWAYS_RESET;
            case PRESERVE_ON_DECREASE_ONLY -> CancelReplacePriority.PRESERVE_ON_DECREASE;
        };
    }

    private SelfMatchPrevention resolveSelfMatchPrevention(final MarketProperties props) {
        if (props.matching() == null || props.matching().selfMatchPrevention()
            == null) {
            return SelfMatchPrevention.NONE;
        }
        return switch (props.matching().selfMatchPrevention()) {
            case NONE              -> SelfMatchPrevention.NONE;
            case CANCEL_AGGRESSIVE -> SelfMatchPrevention.CANCEL_AGGRESSIVE;
            case CANCEL_RESTING    -> SelfMatchPrevention.CANCEL_RESTING;
            case CANCEL_BOTH       -> SelfMatchPrevention.CANCEL_BOTH;
        };
    }

    private MarketOrderNoLiquidity resolveMarketOrderNoLiquidity(final MarketProperties props) {
        if (props.matching() == null || props.matching().marketOrderNoLiquidity()
            == null) {
            return MarketOrderNoLiquidity.CANCEL;
        }
        return switch (props.matching().marketOrderNoLiquidity()) {
            case CANCEL        -> MarketOrderNoLiquidity.CANCEL;
            case HOLD          -> MarketOrderNoLiquidity.REJECT;   // map HOLD -> REJECT (closest)
            case REJECT_IF_EMPTY -> MarketOrderNoLiquidity.REJECT;
        };
    }

    private MarketOrderPriceProtection resolveMarketOrderPriceProtection(final MarketProperties props) {
        if (props.matching() == null || props.matching().marketOrderPriceProtection()
            == null) {
            return MarketOrderPriceProtection.NONE;
        }
        return switch (props.matching().marketOrderPriceProtection()) {
            case NONE   -> MarketOrderPriceProtection.NONE;
            case COLLAR -> MarketOrderPriceProtection.COLLAR;
        };
    }

    private CollarReference resolveCollarReference(final MarketProperties props) {
        if (props.matching() == null || props.matching().marketOrderCollar() == null
                || props.matching().marketOrderCollar().reference() == null) {
            return CollarReference.LAST_TRADE;
        }
        return switch (props.matching().marketOrderCollar().reference()) {
            case LAST_TRADE    -> CollarReference.LAST_TRADE;
            case BEST_OPPOSITE -> CollarReference.BEST_OPPOSITE;
        };
    }

    private IcebergPriorityMode resolveIcebergPriorityMode(final MarketProperties props) {
        if (props.matching() == null || props.matching().iceberg()
            == null
                || props.matching().iceberg().displayPriorityRule() == null) {
            return IcebergPriorityMode.SAME_PRIORITY;
        }
        return switch (props.matching().iceberg().displayPriorityRule()) {
            case SAME_PRIORITY -> IcebergPriorityMode.SAME_PRIORITY;
            case DISPLAY_FIRST -> IcebergPriorityMode.DISPLAY_FIRST;
        };
    }

    private static long resolveTickSize(final MarketProperties props, final int shard,
                                         final MarketProperties.Matching.Peg peg) {
        if (props.instruments() != null) {
            for (MarketProperties.InstrumentConfig cfg : props.instruments()) {
                if (cfg.shard() == shard && cfg.tickSize() > 0) {
                    return (long) cfg.tickSize();
                }
            }
        }
        long defaultTick = peg.defaultTickSize();
        return defaultTick > 0 ? defaultTick : 1L;
    }

    private static PegConfig buildPegConfig(final MarketProperties.Matching.Peg peg) {
        Set<Byte> enabledTypes = resolveEnabledPegTypes(peg.enabledTypes());
        OffsetMode offsetMode = peg.offsetMode() != null
                ? mapOffsetMode(peg.offsetMode()) : OffsetMode.NO_OFFSET;
        UnavailableRefAction unavailableRefAction = peg.unavailableReferenceAction() != null
                ? mapUnavailableRefAction(peg.unavailableReferenceAction())
                : UnavailableRefAction.ACCEPT_AND_HOLD;
        NonContPhaseAction nonContPhaseAction = peg.nonContinuousPhaseAction() != null
                ? mapNonContPhaseAction(peg.nonContinuousPhaseAction())
                : NonContPhaseAction.HOLD_DORMANT;
        int cascadeDepth = peg.repriceCascadeDepthLimit() > 0 ? peg.repriceCascadeDepthLimit() : 8;
        return new PegConfig(peg.enabled(), enabledTypes, offsetMode, unavailableRefAction,
                nonContPhaseAction, cascadeDepth);
    }

    private static Set<Byte> resolveEnabledPegTypes(final @Nullable List<String> names) {
        if (names == null || names.isEmpty()) {
            return Set.of(PegType.BID_PEG.wireValue(), PegType.ASK_PEG.wireValue(),
                    PegType.MID_PEG.wireValue(), PegType.MARKET_PEG.wireValue());
        }
        Set<Byte> result = new HashSet<>();
        for (String name : names) {
            switch (name.trim().toUpperCase(Locale.ROOT)) {
                case "BID_PEG"    -> result.add(PegType.BID_PEG.wireValue());
                case "ASK_PEG"    -> result.add(PegType.ASK_PEG.wireValue());
                case "MID_PEG"    -> result.add(PegType.MID_PEG.wireValue());
                case "MARKET_PEG" -> result.add(PegType.MARKET_PEG.wireValue());
                default -> { /* unknown type ignored */ }
            }
        }
        return result;
    }

    private static OffsetMode mapOffsetMode(final MarketProperties.Matching.Peg.OffsetMode mode) {
        return switch (mode) {
            case NO_OFFSET     -> OffsetMode.NO_OFFSET;
            case POSITIVE_ONLY -> OffsetMode.POSITIVE_ONLY;
            case ANY_OFFSET    -> OffsetMode.ANY_OFFSET;
        };
    }

    private static UnavailableRefAction mapUnavailableRefAction(
            final MarketProperties.Matching.Peg.UnavailableReferenceAction action) {
        return switch (action) {
            case ACCEPT_AND_HOLD -> UnavailableRefAction.ACCEPT_AND_HOLD;
            case REJECT          -> UnavailableRefAction.REJECT;
        };
    }

    private static NonContPhaseAction mapNonContPhaseAction(
            final MarketProperties.Matching.Peg.NonContinuousPhaseAction action) {
        return switch (action) {
            case HOLD_DORMANT -> NonContPhaseAction.HOLD_DORMANT;
            case REJECT       -> NonContPhaseAction.REJECT;
        };
    }
}
