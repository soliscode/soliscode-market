/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.List;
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

    /// T-0533 (ADR 041, "Filling a gap"): a recipe that builds a shard's instruments exactly as this
    /// one does, for the second venue of a matching cluster member, which makes again the output
    /// records that the member's recording lacks. It has no meters, so that what the second venue
    /// does is not counted with the venue's own.
    ///
    /// @return the recipe; `null` if this recipe's processors write to an event log, a book-change
    ///         log or an event journal, which a second venue would write to as well
    public @Nullable MatchingInstrumentsRecipe replica() {
        if (eventLogWriter != null || bookChangedLogWriter != null || eventJournal != null) {
            return null;
        }
        return new MatchingInstrumentsRecipe(matching, marketData, instrumentsProps, mdEventChannel, leaseManager,
                null, null, bookDeltaPool, null, systemConfigService, collarKeys, cancelReplaceStateGating,
                clusterMember);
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
    public MatchingInstruments build(final Transport<MatchingCommand, MatchingEvent> side,
            final IntPredicate createAtStart, final BookChangedBufferPool pool,
            final @Nullable ClusterMarketData clusterMarketData) {
        ShardFactory factory = new ShardFactory(side, pool, clusterMarketData);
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
            CollarConfigReloader reloader = new CollarConfigReloader(systemConfigService, collarKeys, instruments);
            factory.collarReloader = reloader;
            reloader.register();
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

    /// T-0202: the order capacity each instrument's structures (order index, event pool, peg index,
    /// dormant list) are pre-sized to: a share of the venue-wide order pool, not the whole pool —
    /// sizing each instrument at order-state-pool-size multiplied memory by the instrument count.
    /// They grow (logged) if one instrument outgrows its share; live orders stay capped by the
    /// shared OrderStatePool.
    ///
    /// @param poolSize the venue-wide order-state pool size
    /// @param configuredInstruments the configured instruments, or `null`
    /// @return the capacity
    static int instrumentCapacity(final int poolSize,
            final @Nullable List<InstrumentsProperties.InstrumentConfig> configuredInstruments) {
        int instruments = configuredInstruments == null ? 1 : Math.max(1, configuredInstruments.size());
        return Math.min(poolSize, Math.max(MIN_INSTRUMENT_ORDER_CAPACITY, poolSize / instruments));
    }

    /// Whether the market data counts the orders at each level.
    private boolean orderCount() {
        return marketData.fields() != null && marketData.fields().contains(FieldGroup.ORDER_COUNT);
    }

    /// The incremental market-data settings, or the disabled ones when there are none.
    private MarketDataProperties.Incremental incrementalOrDisabled() {
        MarketDataProperties.Incremental incremental = marketData.incremental();
        return incremental != null ? incremental : MarketDataProperties.Incremental.disabled();
    }

    /// Builds one shard's processors (T-0202): the engine settings and the pools the shard's
    /// instruments share (single matching thread), and where their events go.
    private final class ShardFactory implements InstrumentProcessorFactory {

        /// Session transports for routeEvent(): 256 concurrent sessions. Index = sessionId (upper 16
        /// bits of orderId).
        private static final int MAX_SESSIONS = 256;

        private final Transport<MatchingCommand, MatchingEvent> side;
        private final BookChangedBufferPool pool;
        private final int maxPriceLevels;
        private final int cascadeDepth;
        private final CancelReplacePriority crPriority;
        private final SelfMatchPrevention smp;
        private final MarketOrderNoLiquidity noLiquidity;
        private final MarketOrderPriceProtection priceProtection;
        private final int collarWidthBps;
        private final CollarReference collarRef;
        private final IcebergPriorityMode icebergMode;
        private final long newOrderFreezeNanos;
        private final long cancelFreezeNanos;
        private final EntryPolicy entryPolicy;
        private final int pendingQueueCapacity;
        private final int instrumentCapacity;
        private final ClosingPriceStore closingPriceStore;
        private final OrderStatePool statePool;
        private final StopEntryPool stopEntryPool;
        private final ArrayDequePool<StopEntry> stopDequePool;
        private final OrderEntryPool orderEntryPool;
        private final @Nullable DormantEntryPool dormantEntryPool;
        private final Transport<MatchingCommand, MatchingEvent>[] sessionTransports;
        private final Transport<?, BookChanged> marketDataTransport;
        private final Transport<BookDelta, BookDelta> deltaTransport;
        private final @Nullable BookDeltaBufferPool deltaPool;
        private final boolean deltasEnabled;
        private final int maxDeltaEntries;
        private final boolean orderCount;
        /// T-0161: set after the instruments are made, outside a cluster member.
        private @Nullable CollarConfigReloader collarReloader;

        @SuppressWarnings("unchecked")
        ShardFactory(final Transport<MatchingCommand, MatchingEvent> sideArg, final BookChangedBufferPool poolArg,
                     final @Nullable ClusterMarketData clusterMarketData) {
            this.side = sideArg;
            this.pool = poolArg;
            int poolSize = matching.orderStatePoolSize();
            this.maxPriceLevels = matching.maxPriceLevelsPerInstrument();
            this.cascadeDepth = matching.stopCascadeDepthLimit();

            // Shared engine config
            this.crPriority = MatchingPolicyResolver.resolveCancelReplacePriority(matching);
            this.smp = MatchingPolicyResolver.resolveSelfMatchPrevention(matching);
            this.noLiquidity = MatchingPolicyResolver.resolveMarketOrderNoLiquidity(matching);
            this.priceProtection = MatchingPolicyResolver.resolveMarketOrderPriceProtection(matching);
            this.collarWidthBps = matching.marketOrderCollar() != null ? matching.marketOrderCollar().widthBps() : 0;
            this.collarRef = MatchingPolicyResolver.resolveCollarReference(matching);
            this.icebergMode = MatchingPolicyResolver.resolveIcebergPriorityMode(matching);
            MatchingProperties.Auction auction = matching.auction();
            this.newOrderFreezeNanos = auction.newOrderFreezeMillis() * 1_000_000L;
            this.cancelFreezeNanos = auction.cancelFreezeMillis() * 1_000_000L;
            this.entryPolicy = auction.resolvedEntryPolicy();
            this.pendingQueueCapacity = auction.pendingQueueCapacity();
            this.instrumentCapacity = instrumentCapacity(poolSize, instrumentsProps.instruments());

            // Pools shared by the shard's instruments (single matching thread)
            this.closingPriceStore = new ClosingPriceStore(1024);
            this.statePool = new OrderStatePool(poolSize);
            this.stopEntryPool = new StopEntryPool(1000);
            this.stopDequePool = new ArrayDequePool<>(200, 8);
            this.orderEntryPool = new OrderEntryPool(poolSize);
            this.dormantEntryPool = matching.peg() != null ? new DormantEntryPool(poolSize) : null;

            // All slots point to the same adapter since in Topology A all sessions share one transport.
            this.sessionTransports = new Transport[MAX_SESSIONS];
            Arrays.fill(sessionTransports, sideArg);

            // T-0143 / ADR-033: book events cross to the MD event pump via the channel's Transport
            // facades. A null channel (context without a market-data pipeline) gets a small
            // disconnected channel so emission sites stay null-free.
            MdEventChannel channel = mdEventChannel != null ? mdEventChannel : new MdEventChannel(16);
            if (clusterMarketData != null) {
                this.marketDataTransport = clusterMarketData.bookChangedTransport();
                this.deltaTransport = clusterMarketData.bookDeltaTransport();
                this.deltaPool = clusterMarketData.deltaPool();
            } else {
                this.marketDataTransport = channel.bookChangedTransport();
                this.deltaTransport = channel.bookDeltaTransport();
                this.deltaPool = bookDeltaPool;
            }
            MarketDataProperties.Incremental incremental = incrementalOrDisabled();
            this.deltasEnabled = incremental.enabled() && deltaPool != null;
            this.maxDeltaEntries = incremental.maxDeltaEntries();
            this.orderCount = orderCount();
        }

        @Override
        public InstrumentProcessor create(final int instrumentId) {
            StopList stopList = new StopList(
                    matching.stopMaxLevels(), matching.stopMaxOrders(),
                    stopEntryPool, stopDequePool, cascadeDepth);
            OrderManager orderManager = new OrderManager(instrumentCapacity, statePool, stopList);
            InstrumentStateStore stateStore = new InstrumentStateStore(instrumentId,
                    TradingState.CONTINUOUS, newOrderFreezeNanos, cancelFreezeNanos,
                    cancelReplaceStateGating);
            AuctionManager auctionManager = new AuctionManager(
                    MaxVolumeAuctionStrategy.INSTANCE, closingPriceStore, instrumentId);
            PostCloseManager postCloseManager = new PostCloseManager(
                    PostCloseMode.NO_ENTRY, closingPriceStore);
            InstrumentProcessor processor = new InstrumentProcessor(
                    instrumentId,
                    orderManager,
                    newEngine(),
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
                    deltasEnabled
                            ? new BookDeltaEmission(Objects.requireNonNull(deltaPool),
                                    deltaTransport, maxDeltaEntries, orderCount)
                            : null,
                    entryPolicy,
                    pendingQueueCapacity);
            // ADR 045: the session layer reads the journal; nothing is pushed to it.
            processor.setEventJournal(eventJournal);
            // T-0524 (ADR 063, section 4): a member has no event log; its reference prices go to the output.
            processor.setVenueEventsRouted(clusterMember);
            // Feature 035 T1-6b — defence-in-depth phase-rejection observability.
            if (meterRegistry != null) {
                processor.setMeterRegistry(meterRegistry);
            }
            initPegSupport(processor, instrumentId);
            return processor;
        }

        private ClobMatchingEngine newEngine() {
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
            if (collarReloader != null) {
                // T-0161: seed with the current runtime collar values, not the boot defaults.
                collarReloader.apply(engine);
            }
            return engine;
        }

        /// Feature 025: peg support when configured.
        private void initPegSupport(final InstrumentProcessor processor, final int instrumentId) {
            MatchingProperties.Peg pegProps = matching.peg();
            if (pegProps == null) {
                return;
            }
            PegConfig pegConfig = MatchingPolicyResolver.buildPegConfig(pegProps);
            DormantPegList dormantPegList = new DormantPegList(instrumentCapacity,
                    Objects.requireNonNull(dormantEntryPool));
            long tickSize = MatchingPolicyResolver.resolveInstrumentTickSize(
                    instrumentsProps.instruments(), instrumentId, pegProps);
            processor.initPegSupport(pegConfig, dormantPegList, instrumentCapacity, tickSize);
        }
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
                incremental.maxDeltaEntries(), orderCount());
    }

    /// T-0266: a matching cluster member shard's market data, written to its output stream.
    ///
    /// @param bookPool the shard's BookChanged buffer pool
    /// @param deltaPool the shard's BookDelta buffer pool, or `null`
    /// @return the shard's market data
    public ClusterMarketData clusterMarketData(final BookChangedBufferPool bookPool,
            final @Nullable BookDeltaBufferPool deltaPool) {
        return new ClusterMarketData(bookPool, deltaPool, matching.bookChangedMaxDepth(),
                incrementalOrDisabled().maxDeltaEntries());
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
