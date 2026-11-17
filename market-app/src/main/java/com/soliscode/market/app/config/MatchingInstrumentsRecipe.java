package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.IntPredicate;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.EventJournal;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.MdEventChannel;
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
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.DormantEntryPool;
import com.soliscode.market.matching.DormantPegList;
import com.soliscode.market.matching.EventLogWriter;
import com.soliscode.market.matching.IcebergDisplayChangePriority;
import com.soliscode.market.matching.IcebergHiddenChangePriority;
import com.soliscode.market.matching.IcebergPriorityMode;
import com.soliscode.market.matching.InstrumentProcessor;
import com.soliscode.market.matching.InstrumentProcessorFactory;
import com.soliscode.market.matching.InstrumentStateStore;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.MatchingInstruments;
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

import io.micrometer.core.instrument.MeterRegistry;

/// The recipe of a shard's matching layer: its per-instrument processors (T-0202), each with its
/// own order book, trading state, stops, auctions and pegs, and the pools the shard's instruments
/// share. [MatchingConfiguration] builds the venue's from it; ADR 041 (T-0092): a matching cluster
/// member builds one per shard it is a member of, each on its own service thread, so nothing a
/// recipe builds is shared between two of them.
///
/// Thread safety: [#build] on one thread at a time; what it builds belongs to one matching thread.
public final class MatchingInstrumentsRecipe {

    /// T-0202: floor of the per-instrument order capacity.
    private static final int MIN_INSTRUMENT_ORDER_CAPACITY = 1_024;

    private final MatchingProperties matching;
    private final MarketDataProperties marketData;
    private final InstrumentsProperties instrumentsProps;
    private final @Nullable MdEventChannel mdEventChannel;
    private final LeaseManager leaseManager;
    private final @Nullable EventLogWriter eventLogWriter;
    /// ADR 045: the event journal the session layer reads; `null` to push events instead.
    private volatile @Nullable EventJournal eventJournal;
    private final @Nullable BookChangedLogWriter bookChangedLogWriter;
    private final @Nullable BookDeltaBufferPool bookDeltaPool;
    private final @Nullable MeterRegistry meterRegistry;
    private final SystemConfigService systemConfigService;
    private final CollarKeys collarKeys;
    private final boolean cancelReplaceStateGating;
    private final boolean clusterMember;

    /// Creates the recipe.
    ///
    /// @param matchingArg matching properties
    /// @param marketDataArg market data properties
    /// @param instrumentsPropsArg instrument catalog properties
    /// @param mdEventChannelArg MD event channel (T-0143 / ADR-033), or `null`
    /// @param leaseManagerArg matching lease manager
    /// @param eventLogWriterArg event log writer, or `null`
    /// @param bookChangedLogWriterArg book-changed log writer, or `null`
    /// @param bookDeltaPoolArg BookDelta buffer pool (Feature 026), or `null`
    /// @param meterRegistryArg metrics registry, or `null`
    /// @param systemConfigServiceArg runtime system-config service
    /// @param collarKeysArg typed config keys for price-collar settings
    /// @param cancelReplaceStateGatingArg T-0219: whether a cancel/replace is refused in the states
    ///     that gate a new order
    /// @param clusterMemberArg ADR 041: whether this is a matching cluster member, where
    ///     configuration changes come through the cluster log, not the config thread
    @SuppressWarnings("checkstyle:ParameterNumber")
    public MatchingInstrumentsRecipe(final MatchingProperties matchingArg, final MarketDataProperties marketDataArg,
            final InstrumentsProperties instrumentsPropsArg, final @Nullable MdEventChannel mdEventChannelArg,
            final LeaseManager leaseManagerArg, final @Nullable EventLogWriter eventLogWriterArg,
            final @Nullable BookChangedLogWriter bookChangedLogWriterArg,
            final @Nullable BookDeltaBufferPool bookDeltaPoolArg, final @Nullable MeterRegistry meterRegistryArg,
            final SystemConfigService systemConfigServiceArg, final CollarKeys collarKeysArg,
            final boolean cancelReplaceStateGatingArg, final boolean clusterMemberArg) {
        this.matching = matchingArg;
        this.marketData = marketDataArg;
        this.instrumentsProps = instrumentsPropsArg;
        this.mdEventChannel = mdEventChannelArg;
        this.leaseManager = leaseManagerArg;
        this.eventLogWriter = eventLogWriterArg;
        this.bookChangedLogWriter = bookChangedLogWriterArg;
        this.bookDeltaPool = bookDeltaPoolArg;
        this.meterRegistry = meterRegistryArg;
        this.systemConfigService = systemConfigServiceArg;
        this.collarKeys = collarKeysArg;
        this.cancelReplaceStateGating = cancelReplaceStateGatingArg;
        this.clusterMember = clusterMemberArg;
    }

    /// Builds a shard's instruments: a processor for each configured instrument whose shard
    /// `createAtStart` accepts, and for any other instrument on first sight.
    ///
    /// @param side the transport the processors send their events to
    /// @param createAtStart which configured shards' instruments to create now
    /// @param pool the shard's BookChanged buffer pool
    /// @return the instruments
    public MatchingInstruments build(final Transport<MatchingCommand, MatchingEvent> side,
            final IntPredicate createAtStart, final BookChangedBufferPool pool) {
        return build(side, createAtStart, pool, null);
    }

    /// Builds a shard's instruments, as [#build(Transport, IntPredicate, BookChangedBufferPool)]
    /// does; T-0266: in a matching cluster member, their market data goes to `clusterMarketData`
    /// (the shard's output stream), with its BookDelta pool, in place of the MD event channel. The
    /// caller sets the processors' listener to [ClusterMarketData#producer].
    ///
    /// @param side the transport the processors send their events to
    /// @param createAtStart which configured shards' instruments to create now
    /// @param pool the shard's BookChanged buffer pool
    /// @param clusterMarketData the shard's market data in a cluster member, or `null`
    /// @return the instruments
    @SuppressWarnings("unchecked")
    public MatchingInstruments build(final Transport<MatchingCommand, MatchingEvent> side,
            final IntPredicate createAtStart, final BookChangedBufferPool pool,
            final @Nullable ClusterMarketData clusterMarketData) {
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
        Arrays.fill(sessionTransports, side);

        // T-0143 / ADR-033: book events cross to the MD event pump via the channel's Transport
        // facades. A null channel (context without a market-data pipeline) gets a small
        // disconnected channel so emission sites stay null-free.
        MdEventChannel channel = mdEventChannel != null ? mdEventChannel : new MdEventChannel(16);
        Transport<?, BookChanged> marketDataTransport = clusterMarketData != null
                ? clusterMarketData.bookChangedTransport() : channel.bookChangedTransport();
        Transport<BookDelta, BookDelta> deltaTransport = clusterMarketData != null
                ? clusterMarketData.bookDeltaTransport() : channel.bookDeltaTransport();
        BookDeltaBufferPool deltaPool = clusterMarketData != null ? clusterMarketData.deltaPool() : bookDeltaPool;
        MarketDataProperties.Incremental incrementalProps = marketData.incremental();
        boolean deltasEnabled = incrementalProps != null && incrementalProps.enabled() && deltaPool != null;
        int maxDeltaEntries = (incrementalProps != null
                ? incrementalProps : MarketDataProperties.Incremental.disabled()).maxDeltaEntries();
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
                    ? new BookDeltaEmission(Objects.requireNonNull(deltaPool),
                            deltaTransport, maxDeltaEntries, orderCount)
                    : null;
            InstrumentProcessor processor = new InstrumentProcessor(
                    instrumentId,
                    orderManager,
                    engine,
                    stopList,
                    pool,
                    stateStore,
                    auctionManager,
                    /*cbMonitorArg=*/ null, // circuit breaker disabled by default
                    postCloseManager,
                    closingPriceStore,
                    PostCloseMode.NO_ENTRY,
                    side,
                    sessionTransports,
                    marketDataTransport,
                    leaseManager,
                    new MutableSyntheticMatchingCommand(),
                    eventLogWriter,
                    bookChangedLogWriter,
                    deltaEmission,
                    entryPolicy,
                    pendingQueueCapacity);
            // ADR 045: the session layer reads the journal; nothing is pushed to it.
            processor.setEventJournal(eventJournal);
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
        if (eventLogWriter != null && eventJournal == eventLogWriter) {
            // T-0404: the event log is the journal: each record says which command wrote it, so that
            // recovery can write what a command logged before a stop did not.
            instruments.setCommandEventStamp(eventLogWriter);
        }
        if (!clusterMember) {
            // T-0161 (Feature 039): runtime collar reconfiguration reaches every instrument's engine,
            // including ones created later. ADR 041: not in a cluster member, where a collar change is
            // a command in the log, applied on the service thread at the same command on every member.
            collarReloader[0] = new CollarConfigReloader(systemConfigService, collarKeys, instruments);
            collarReloader[0].register();
        }
        if (instrumentsProps.instruments() != null) {
            for (final InstrumentsProperties.InstrumentConfig cfg : instrumentsProps.instruments()) {
                if (createAtStart.test(cfg.shard())) {
                    instruments.getOrCreate(cfg.id());
                }
            }
        }
        return instruments;
    }

    /// T-0266: a BookDelta buffer pool for one shard of a matching cluster member, or `null` when
    /// incremental market data is off.
    ///
    /// @return a new pool, or `null`
    public @Nullable BookDeltaBufferPool newBookDeltaPool() {
        MarketDataProperties.Incremental incremental = marketData.incremental();
        if (incremental == null || !incremental.enabled()) {
            return null;
        }
        // As TopologyBCConfiguration's pool. The buffers go back at once (ClusterMarketData), so
        // the pool never runs dry.
        return new BookDeltaBufferPool(marketData.poolSize() > 0 ? marketData.poolSize() : 256,
                incremental.maxDeltaEntries(),
                marketData.fields() != null && marketData.fields().contains(FieldGroup.ORDER_COUNT));
    }

    /// T-0266: a matching cluster member shard's market data, written to its output stream.
    ///
    /// @param bookPool the shard's BookChanged buffer pool
    /// @param deltaPool the shard's BookDelta buffer pool, or `null`
    /// @return the shard's market data
    public ClusterMarketData clusterMarketData(final BookChangedBufferPool bookPool,
            final @Nullable BookDeltaBufferPool deltaPool) {
        MarketDataProperties.Incremental incremental = marketData.incremental();
        return new ClusterMarketData(bookPool, deltaPool, matching.bookChangedMaxDepth(),
                (incremental != null ? incremental : MarketDataProperties.Incremental.disabled()).maxDeltaEntries());
    }

    /// A BookChanged buffer pool sized from the matching properties.
    ///
    /// @return a new pool
    public BookChangedBufferPool newBookChangedPool() {
        return new BookChangedBufferPool(matching.bookChangedPoolSize(), matching.bookChangedMaxDepth());
    }

    /// ADR 045 — The event journal every processor writes to and the session layer reads: the
    /// event log where persistence is on, the in-memory journal otherwise. `null` (the cluster
    /// topology, and `ROLE_DRIVEN` for now) pushes events to the session transports instead. Set
    /// before the instruments are built.
    ///
    /// @param journal the journal, or `null`
    void eventJournal(final @Nullable EventJournal journal) {
        this.eventJournal = journal;
    }
}
