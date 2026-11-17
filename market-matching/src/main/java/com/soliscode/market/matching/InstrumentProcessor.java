package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AuctionResult;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.EventJournal;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingCommandLogger;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PollIdle;
import com.soliscode.market.api.PostCloseMode;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.UpdateAction;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/// Single-threaded owner of all mutable matching state for **one instrument**: its order book
/// (`ClobMatchingEngine`), `OrderManager`, `StopList`, trading state, auctions and pegs.
///
/// T-0202: a shard thread (`MatchingShard`) owns several processors and dispatches each
/// sequenced command to the processor of its instrument through `MatchingInstruments`; fan-out
/// commands reach every processor. Before T-0202 one processor served a whole shard, so every
/// instrument on it shared one book and one trading state. Routes resulting events to
/// per-session transports.
///
/// Thread safety: NOT thread-safe. All access must come from the owning matching thread.
public final class InstrumentProcessor implements Runnable {

    static final int PEG_IDX_BID        = 0;
    static final int PEG_IDX_ASK        = 1;
    static final int PEG_IDX_MID        = 2;
    static final int PEG_IDX_MARKET_BUY = 3;
    static final int PEG_IDX_MARKET_SEL = 4;
    /// T-0065 — pegged-to-last orders. Repriced on `lastTradePx`
    /// changes rather than on BBO changes.
    static final int PEG_IDX_LAST       = 5;

    /// T-0190 `PRICE_REFERENCE` source: the last trade price, reported with a phase change.
    static final int PRICE_REFERENCE_PHASE_CHANGE = 1;
    /// T-0190 `PRICE_REFERENCE` source: an auction's execution (uncross) price.
    static final int PRICE_REFERENCE_AUCTION_UNCROSS = 2;

    private static final Logger LOG = LoggerFactory.getLogger(InstrumentProcessor.class);

    private static final int MAX_DEPTH = 10;
    /// T-0210: marks the end of an instrument's snapshot section, to catch a misaligned restore.
    private static final int SNAPSHOT_SECTION_END = 0x5EC7_10E5;
    /// Stop-trigger cascade depth limit.
    private static final int MAX_STOP_CASCADE_DEPTH = 8;


    // Core per-instrument state. Package-private so `PegSupport` (the lifted
    // Feature-025 helper) can access them without indirection.
    final int instrumentId;
    final OrderManager orderManager;
    final ClobMatchingEngine matchingEngine;

    /// Peg-order state, accessed by both `processCommand` and the
    /// `PegSupport` helper. Package-private for cross-file access within
    /// `com.soliscode.market.matching`.
    /// `[subIdx][slot] = orderId`; resting pegs in book.
    long[][] pegIndex;
    int[]    pegIndexSizes;
    DormantPegList dormantPegList;
    PegConfig pegConfig = PegConfig.DISABLED;
    /// tick size used to round midpoint prices; set via initPegSupport
    long pegTickSize = 1L;
    /// Holds the OrderEntry for each dormant peg order (keyed by orderId).
    /// Entries are stored here when moved to dormant so they can be re-inserted
    /// on activation without losing minQty or other fields not held in OrderState.
    Long2ObjectHashMap<OrderEntry> dormantEntries;

    private final StopList stopList;
    private final BookChangedBufferPool bookChangedPool;

    // Feature 016 state
    private final InstrumentStateStore stateStore;
    private final AuctionManager auctionManager;
    /// null if CB disabled
    private final @Nullable CircuitBreakerMonitor cbMonitor;
    /// null if POST_CLOSE disabled
    private final @Nullable PostCloseManager postCloseManager;
    @SuppressWarnings("UnusedVariable") // Feature 016 state, not yet consumed
    private final ClosingPriceStore closingPriceStore;
    @SuppressWarnings("UnusedVariable") // Feature 016 state, not yet consumed
    private final PostCloseMode postCloseMode;
    @SuppressWarnings("UnusedVariable") // Feature 016 state, not yet consumed
    private boolean circuitBreakerPendingTransition;
    @SuppressWarnings("UnusedVariable") // Feature 016 state, not yet consumed
    private long collectionTimerDeadlineNanos;

    // Outbound transports (injected by market-app)
    /// Where routed events go: the event journal, or the event log and the session transports (ADR 045).
    private final EventRouter router;
    private final Transport<?, BookChanged> marketDataTransport;
    /// Feature 026: optional delta-emission config; null disables delta emission.
    private final @Nullable BookDeltaEmission deltaEmission;

    /// T-0111: matching-event listener invoked synchronously on the
    /// matching-dispatch thread for every event the matching layer
    /// produces (`BookDelta`, `BookChanged`, `Trade`, `SecurityState`).
    /// Spring's `MatchingConfiguration` injects the `MatchingEventBroker`
    /// (as `broker.asListener()`) so the matching thread fans out
    /// directly to every registered listener (`DepthCacheUpdater`,
    /// `MdFixAcceptorBridge`, `MdSbeEventDispatcher`,
    /// `RelayMatchingEventPublisher` in primaries). Set-once at Spring
    /// init; subsequent reads on the matching thread see the published
    /// value via the `volatile` keyword. Never null.
    private volatile MatchingEventListener matchingEventListener =
            new MatchingEventListener() { };

    // Lease holder (Topology B/C; null in Topology A)
    private final LeaseManager leaseManager;

    // Persistence hooks (Topology B/C; null in Topology A)
    private final @Nullable EventLogWriter eventLogWriter;
    private final @Nullable BookChangedLogWriter bookChangedLogWriter;
    private @Nullable MatchingCommandLogger commandLogger;

    // Pre-allocated event instances (reused per command — no allocation per order)
    private final ClobMatchingEngine.MutableMatchingEventImpl syntheticEvent;

    /// Pre-allocated event sink for AON facility re-evaluation (T-0044).
    /// Reused across `processCommand` invocations; cleared before each scan.
    private final ArrayList<MatchingEvent> aonResults =
            new ArrayList<>(8);
    private final long[] bidPrices    = new long[MAX_DEPTH];
    private final long[] bidQtys      = new long[MAX_DEPTH];
    private final long[] askPrices    = new long[MAX_DEPTH];
    private final long[] askQtys      = new long[MAX_DEPTH];

    /// Sequence tracking
    /// volatile for StandbyLagMonitor reads
    private volatile long lastAppliedSeqNo;
    private long previousBestBid = Long.MIN_VALUE;
    private long previousBestAsk = Long.MIN_VALUE;
    private int previousBidDepth = -1;
    private int previousAskDepth = -1;
    private long previousBidDepthHash;
    private long previousAskDepthHash;

    /// Per-instrument market-data sequence counter (Feature 026, Rule IMD-01).
    /// Shared by `BookChanged` and `BookDelta` events — incremented exactly once
    /// per emitted event. Not reset within a session. Starts at 1.
    private long bookSeqNo;

    /// Previous-state snapshot used to compute the per-level delta.
    private final long[] previousBidPrices = new long[MAX_DEPTH];
    private final long[] previousBidQtys   = new long[MAX_DEPTH];
    private final long[] previousAskPrices = new long[MAX_DEPTH];
    private final long[] previousAskQtys   = new long[MAX_DEPTH];

    // Deferred state transition during book-frozen phases
    private @Nullable TradingState pendingStateTransition;

    // Set true during recovery replay so routeEvent() skips event-log writes and
    // session delivery. Commands replayed on the main thread must not stamp the
    // Chronicle Queue StoreAppender to the main thread (it belongs to matching-0).
    private volatile boolean recoveryMode;

    // Running flag
    private volatile boolean running = true;

    // Promotion flag — set by LeaseHolder thread, consumed by matching thread
    private volatile boolean promotionPending;

    // --- Auction-only TIF support (Feature 035) ---
    private final AuctionPendingQueue auctionPendingQueue;
    private final EntryPolicy entryPolicy;
    private final AuctionTifSupport tifSupport;
    private final Consumer<OrderEntry> insertOpeningIntoBookSink;
    private final Consumer<OrderEntry> insertClosingIntoBookSink;
    private final Consumer<OrderEntry> expireStagedOrderSink;
    /// #374: the test-only RESET discards the staged orders, back to the engine's pool.
    private final Consumer<OrderEntry> releaseStagedOrderSink;

    /// F-035 T1-6b — defence-in-depth observability. When non-null,
    /// matching-layer phase rejections (STAGED-policy rejections from
    /// `AuctionPendingQueue.route()` and STRICT defence-in-depth phase
    /// rejections) increment a `market.matching.auction.stale_cache_rejections`
    /// counter tagged with `instrumentId`, `orderType`, and `entryPolicy`.
    /// Wired by `market-app` after construction; null in unit tests
    /// (counter increments become no-ops).
    private @Nullable MeterRegistry meterRegistry;

    /// Pre-allocated PHASE_CHANGE event flyweight (Feature 035 / TD-20,
    /// reuses the existing `MutableMatchingEventImpl` envelope).
    /// Always allocated; `phaseChangeEvent` is reset and refilled per
    /// transition so PHASE_CHANGE emission is allocation-free.
    private final ClobMatchingEngine.MutableMatchingEventImpl phaseChangeEvent;

    /// T-0190: reusable envelope for event-log-only venue events (`PRICE_REFERENCE`,
    /// `KILL_SWITCH_ACK`), so their emission is allocation-free.
    private final ClobMatchingEngine.MutableMatchingEventImpl venueEvent =
            new ClobMatchingEngine.MutableMatchingEventImpl();

    /// T-0323: reusable envelope for `BEST_PRICES`, and the best bid and ask last sent in one
    /// (`-1` = none sent yet, so the next check sends whatever the book holds).
    private final ClobMatchingEngine.MutableMatchingEventImpl bestPricesEvent =
            new ClobMatchingEngine.MutableMatchingEventImpl();
    private long sentBestBid = -1L;
    private long sentBestAsk = -1L;

    /// T-0190: the admin transition token of the `STATE_TRANSITION` being applied (0 if none),
    /// echoed in `leavesQuantity` of the `PHASE_CHANGE`s it emits.
    private long transitionToken;

    /// T-0206: whether this processor has announced its current state (see [#announceState]).
    private boolean stateAnnounced;

    // Inbound command queue (in Topology A: InProcessTransport's internal queue drain)
    private final Transport<MatchingCommand, MatchingEvent> inboundTransport;

    // Stop trigger — pre-allocated synthetic command for stop conversion (injected by market-app)
    private final SyntheticMatchingCommand syntheticCommand;

    /// T-0210: one reusable batch per stop-cascade depth (see `processTriggers`).
    @SuppressWarnings("unchecked")
    private final List<StopEntry>[] triggerBatches = new List[MAX_STOP_CASCADE_DEPTH];
    {
        for (int i = 0; i < MAX_STOP_CASCADE_DEPTH; i++) {
            triggerBatches[i] = new ArrayList<>(16);
        }
    }

    /// T-0234: the price of an uncross applied during the transition in progress; 0 for none.
    private long auctionPriceForStops;

    /// Creates an `InstrumentProcessor` for the given instrument.
    ///
    /// @param instrumentIdArg the instrument shard ID
    /// @param orderManagerArg manages order lifecycle state
    /// @param matchingEngineArg the CLOB matching engine
    /// @param stopListArg stop/stop-limit order list
    /// @param bookChangedPoolArg pool for market data buffers
    /// @param stateStoreArg per-instrument trading state
    /// @param auctionManagerArg auction lifecycle orchestrator
    /// @param cbMonitorArg circuit breaker monitor (null if disabled)
    /// @param postCloseManagerArg post-close validator (null if disabled)
    /// @param closingPriceStoreArg closing price store
    /// @param postCloseModeArg post-close order acceptance policy
    /// @param inboundTransportArg inbound command transport
    /// @param sessionTransportsArg per-session outbound transports
    /// @param marketDataTransportArg market data broadcast transport
    /// @param leaseManagerArg lease manager for HA
    /// @param syntheticCommandArg pre-allocated synthetic command
    /// @param eventLogWriterArg event log writer (null in Topology A)
    /// @param bookChangedLogWriterArg book-changed log writer
    ///     (null in Topology A)
    public InstrumentProcessor(
            final int instrumentIdArg,
            final OrderManager orderManagerArg,
            final ClobMatchingEngine matchingEngineArg,
            final StopList stopListArg,
            final BookChangedBufferPool bookChangedPoolArg,
            final InstrumentStateStore stateStoreArg,
            final AuctionManager auctionManagerArg,
            final @Nullable CircuitBreakerMonitor cbMonitorArg,
            final @Nullable PostCloseManager postCloseManagerArg,
            final ClosingPriceStore closingPriceStoreArg,
            final PostCloseMode postCloseModeArg,
            final Transport<MatchingCommand, MatchingEvent> inboundTransportArg,
            final Transport<MatchingCommand, MatchingEvent>[] sessionTransportsArg,
            final Transport<?, BookChanged> marketDataTransportArg,
            final LeaseManager leaseManagerArg,
            final SyntheticMatchingCommand syntheticCommandArg,
            final @Nullable EventLogWriter eventLogWriterArg,
            final @Nullable BookChangedLogWriter bookChangedLogWriterArg) {
        this(instrumentIdArg, orderManagerArg, matchingEngineArg, stopListArg, bookChangedPoolArg,
             stateStoreArg, auctionManagerArg, cbMonitorArg, postCloseManagerArg, closingPriceStoreArg,
             postCloseModeArg, inboundTransportArg, sessionTransportsArg, marketDataTransportArg,
             leaseManagerArg, syntheticCommandArg, eventLogWriterArg, bookChangedLogWriterArg,
             null, EntryPolicy.STRICT, 4096);
    }

    /// Feature 026 constructor variant accepting a `BookDeltaEmission` configuration.
    /// Pass `null` for `deltaEmission` to disable delta emission (behavior matches the
    /// legacy constructor — all book changes emit `BookChanged`).
    ///
    /// @param instrumentIdArg the instrument shard ID
    /// @param orderManagerArg manages order lifecycle state
    /// @param matchingEngineArg the CLOB matching engine
    /// @param stopListArg stop/stop-limit order list
    /// @param bookChangedPoolArg pool for market data buffers
    /// @param stateStoreArg per-instrument trading state
    /// @param auctionManagerArg auction lifecycle orchestrator
    /// @param cbMonitorArg circuit breaker monitor (null if disabled)
    /// @param postCloseManagerArg post-close validator (null if disabled)
    /// @param closingPriceStoreArg closing price store
    /// @param postCloseModeArg post-close order acceptance policy
    /// @param inboundTransportArg inbound command transport
    /// @param sessionTransportsArg per-session outbound transports
    /// @param marketDataTransportArg market data broadcast transport
    /// @param leaseManagerArg lease manager for HA
    /// @param syntheticCommandArg pre-allocated synthetic command
    /// @param eventLogWriterArg event log writer (null in Topology A)
    /// @param bookChangedLogWriterArg book-changed log writer
    /// @param deltaEmissionArg delta emission config (null to disable deltas)
    public InstrumentProcessor(
            final int instrumentIdArg,
            final OrderManager orderManagerArg,
            final ClobMatchingEngine matchingEngineArg,
            final StopList stopListArg,
            final BookChangedBufferPool bookChangedPoolArg,
            final InstrumentStateStore stateStoreArg,
            final AuctionManager auctionManagerArg,
            final @Nullable CircuitBreakerMonitor cbMonitorArg,
            final @Nullable PostCloseManager postCloseManagerArg,
            final ClosingPriceStore closingPriceStoreArg,
            final PostCloseMode postCloseModeArg,
            final Transport<MatchingCommand, MatchingEvent> inboundTransportArg,
            final Transport<MatchingCommand, MatchingEvent>[] sessionTransportsArg,
            final Transport<?, BookChanged> marketDataTransportArg,
            final LeaseManager leaseManagerArg,
            final SyntheticMatchingCommand syntheticCommandArg,
            final @Nullable EventLogWriter eventLogWriterArg,
            final @Nullable BookChangedLogWriter bookChangedLogWriterArg,
            final @Nullable BookDeltaEmission deltaEmissionArg) {
        this(instrumentIdArg, orderManagerArg, matchingEngineArg, stopListArg, bookChangedPoolArg,
             stateStoreArg, auctionManagerArg, cbMonitorArg, postCloseManagerArg, closingPriceStoreArg,
             postCloseModeArg, inboundTransportArg, sessionTransportsArg, marketDataTransportArg,
             leaseManagerArg, syntheticCommandArg, eventLogWriterArg, bookChangedLogWriterArg,
             deltaEmissionArg, EntryPolicy.STRICT, 4096);
    }

    /// F-035 constructor variant adding `entryPolicy` and `pendingQueueCapacity`.
    /// Pre-existing constructors delegate here with `EntryPolicy.STRICT`
    /// and capacity `4096` so existing call sites stay source-compatible.
    ///
    /// @param instrumentIdArg the instrument shard ID
    /// @param orderManagerArg manages order lifecycle state
    /// @param matchingEngineArg the CLOB matching engine
    /// @param stopListArg stop/stop-limit order list
    /// @param bookChangedPoolArg pool for market data buffers
    /// @param stateStoreArg per-instrument trading state
    /// @param auctionManagerArg auction lifecycle orchestrator
    /// @param cbMonitorArg circuit breaker monitor (null if disabled)
    /// @param postCloseManagerArg post-close validator (null if disabled)
    /// @param closingPriceStoreArg closing price store
    /// @param postCloseModeArg post-close order acceptance policy
    /// @param inboundTransportArg inbound command transport
    /// @param sessionTransportsArg per-session outbound transports
    /// @param marketDataTransportArg market data broadcast transport
    /// @param leaseManagerArg lease manager for HA
    /// @param syntheticCommandArg pre-allocated synthetic command
    /// @param eventLogWriterArg event log writer (null in Topology A)
    /// @param bookChangedLogWriterArg book-changed log writer
    /// @param deltaEmissionArg delta emission config (null to disable deltas)
    /// @param entryPolicyArg policy governing acceptance of auction-only orders
    /// @param pendingQueueCapacity capacity of the auction pending-order queue
    public InstrumentProcessor(
            final int instrumentIdArg,
            final OrderManager orderManagerArg,
            final ClobMatchingEngine matchingEngineArg,
            final StopList stopListArg,
            final BookChangedBufferPool bookChangedPoolArg,
            final InstrumentStateStore stateStoreArg,
            final AuctionManager auctionManagerArg,
            final @Nullable CircuitBreakerMonitor cbMonitorArg,
            final @Nullable PostCloseManager postCloseManagerArg,
            final ClosingPriceStore closingPriceStoreArg,
            final PostCloseMode postCloseModeArg,
            final Transport<MatchingCommand, MatchingEvent> inboundTransportArg,
            final Transport<MatchingCommand, MatchingEvent>[] sessionTransportsArg,
            final Transport<?, BookChanged> marketDataTransportArg,
            final LeaseManager leaseManagerArg,
            final SyntheticMatchingCommand syntheticCommandArg,
            final @Nullable EventLogWriter eventLogWriterArg,
            final @Nullable BookChangedLogWriter bookChangedLogWriterArg,
            final @Nullable BookDeltaEmission deltaEmissionArg,
            final EntryPolicy entryPolicyArg,
            final int pendingQueueCapacity) {

        this.instrumentId = instrumentIdArg;
        this.orderManager = orderManagerArg;
        this.matchingEngine = matchingEngineArg;
        this.stopList = stopListArg;
        this.bookChangedPool = bookChangedPoolArg;
        this.stateStore = stateStoreArg;
        this.auctionManager = auctionManagerArg;
        this.cbMonitor = cbMonitorArg;
        this.postCloseManager = postCloseManagerArg;
        this.closingPriceStore = closingPriceStoreArg;
        this.postCloseMode = postCloseModeArg;
        this.inboundTransport = inboundTransportArg;
        this.marketDataTransport = marketDataTransportArg;
        this.leaseManager = leaseManagerArg;
        this.syntheticEvent = new ClobMatchingEngine.MutableMatchingEventImpl();
        this.syntheticCommand = syntheticCommandArg;
        this.eventLogWriter = eventLogWriterArg;
        this.router = new EventRouter(instrumentIdArg, eventLogWriterArg, sessionTransportsArg);
        this.bookChangedLogWriter = bookChangedLogWriterArg;
        this.deltaEmission = deltaEmissionArg;

        // Wire circular dependency: engine needs OrderManager for iceberg refill
        matchingEngineArg.setOrderManager(orderManagerArg);

        // Peg fields default to disabled / empty until initPegSupport() is called
        this.pegIndex       = new long[PegSupport.PEG_INDEX_COUNT][0];
        this.pegIndexSizes  = new int[PegSupport.PEG_INDEX_COUNT];
        this.dormantPegList  = new DormantPegList(0, new DormantEntryPool(1));
        this.dormantEntries  = new Long2ObjectHashMap<>(16, 0.6f);

        // Feature 035 — auction-only TIF support
        this.entryPolicy = entryPolicyArg;
        this.auctionPendingQueue = new AuctionPendingQueue(pendingQueueCapacity);
        this.tifSupport = new AuctionTifSupport(auctionPendingQueue, matchingEngineArg,
                orderManagerArg, stateStoreArg, entryPolicyArg, this::routeEvent,
                this::recordStaleCacheRejection);
        this.insertOpeningIntoBookSink = tifSupport::insertOpeningIntoBook;
        this.insertClosingIntoBookSink = tifSupport::insertClosingIntoBook;
        this.expireStagedOrderSink     = tifSupport::expireStagedOrder;
        this.releaseStagedOrderSink    = matchingEngineArg.orderEntryPool()::release;
        this.phaseChangeEvent          = new ClobMatchingEngine.MutableMatchingEventImpl();
        // T-0213: matching is on or off as the initial state says, not as the engine defaults.
        updateMatchingGate(stateStoreArg.getState());
    }
    /// T-0202: the per-instrument trading state this processor owns.
    ///
    /// @return the state store
    InstrumentStateStore stateStore() {
        return stateStore;
    }

    /// The instrument's auction manager (T-0213: used by [CrossedBookGuard]).
    ///
    /// @return the auction manager
    AuctionManager auctionManager() {
        return auctionManager;
    }

    /// T-0210: writes this instrument's complete matching state to a venue snapshot: the last
    /// applied sequence number, trading state, market-data sequence and delta caches, the book, the
    /// live order states and their indexes, stops, peg slots, dormant pegs (with their book entries),
    /// staged auction orders, the closing price and circuit-breaker state. Restoring it
    /// ([#restoreSnapshot]) into a fresh processor gives the state a full command-log replay to the
    /// same sequence number would.
    ///
    /// Matching thread only, between commands.
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        out.putLong(lastAppliedSeqNo);
        stateStore.writeSnapshot(out);
        out.putInt(pendingStateTransition == null ? -1 : pendingStateTransition.wireValue());
        out.putLong(bookSeqNo)
                .putLong(previousBestBid).putLong(previousBestAsk)
                .putInt(previousBidDepth).putInt(previousAskDepth)
                .putLong(previousBidDepthHash).putLong(previousAskDepthHash);
        for (int i = 0; i < MAX_DEPTH; i++) {
            out.putLong(previousBidPrices[i]).putLong(previousBidQtys[i])
                    .putLong(previousAskPrices[i]).putLong(previousAskQtys[i]);
        }
        matchingEngine.writeSnapshot(out);
        orderManager.writeSnapshot(out);
        stopList.writeSnapshot(out);
        for (int sub = 0; sub < PegSupport.PEG_INDEX_COUNT; sub++) {
            out.putInt(pegIndexSizes[sub]);
            for (int slot = 0; slot < pegIndexSizes[sub]; slot++) {
                out.putLong(pegIndex[sub][slot]);
            }
        }
        dormantPegList.writeSnapshot(out);
        long[] dormantIds = new long[dormantEntries.size()];
        int n = 0;
        for (Long2ObjectHashMap<OrderEntry>.KeyIterator it = dormantEntries.keySet().iterator(); it.hasNext();) {
            dormantIds[n++] = it.nextLong();
        }
        Arrays.sort(dormantIds, 0, n);
        out.putInt(n);
        for (int i = 0; i < n; i++) {
            SnapshotSections.writeEntry(out, dormantEntries.get(dormantIds[i]));
        }
        auctionPendingQueue.writeSnapshot(out);
        out.putLong(closingPriceStore.get(instrumentId));
        out.putBoolean(cbMonitor != null);
        if (cbMonitor != null) {
            cbMonitor.writeSnapshot(out);
        }
        out.putInt(SNAPSHOT_SECTION_END);
    }

    /// T-0210: restores the section written by [#writeSnapshot] into this fresh (empty) processor.
    /// Replaying the command log from the snapshot's sequence number onwards then continues exactly
    /// where the snapshotted venue left off; commands at or below it are skipped by the idempotency
    /// guard.
    ///
    /// @param in the snapshot
    void restoreSnapshot(final SnapshotBuffer in) {
        if (orderManager.liveOrderCount() != 0 || !matchingEngine.bids().isEmpty()
                || !matchingEngine.asks().isEmpty()) {
            throw new IllegalStateException("Snapshot restore into a non-empty processor, instrument "
                    + instrumentId);
        }
        lastAppliedSeqNo = in.getLong();
        stateStore.restoreSnapshot(in);
        int pending = in.getInt();
        pendingStateTransition = pending < 0 ? null : TradingState.fromWireValue(pending);
        bookSeqNo = in.getLong();
        previousBestBid = in.getLong();
        previousBestAsk = in.getLong();
        previousBidDepth = in.getInt();
        previousAskDepth = in.getInt();
        previousBidDepthHash = in.getLong();
        previousAskDepthHash = in.getLong();
        for (int i = 0; i < MAX_DEPTH; i++) {
            previousBidPrices[i] = in.getLong();
            previousBidQtys[i] = in.getLong();
            previousAskPrices[i] = in.getLong();
            previousAskQtys[i] = in.getLong();
        }
        matchingEngine.restoreSnapshot(in);
        orderManager.restoreSnapshot(in, matchingEngine.orderEntryPool());
        stopList.restoreSnapshot(in);
        for (int sub = 0; sub < PegSupport.PEG_INDEX_COUNT; sub++) {
            int size = in.getInt();
            if (size > pegIndex[sub].length) {
                pegIndex[sub] = Arrays.copyOf(pegIndex[sub], size);
            }
            for (int slot = 0; slot < size; slot++) {
                pegIndex[sub][slot] = in.getLong();
            }
            pegIndexSizes[sub] = size;
        }
        dormantPegList.restoreSnapshot(in);
        int dormant = in.getInt();
        for (int i = 0; i < dormant; i++) {
            OrderEntry entry = SnapshotSections.readEntry(in, matchingEngine.orderEntryPool());
            dormantEntries.put(entry.orderId(), entry);
        }
        auctionPendingQueue.restoreSnapshot(in, matchingEngine.orderEntryPool());
        closingPriceStore.set(instrumentId, in.getLong());
        boolean hasBreaker = in.getBoolean();
        if (hasBreaker) {
            if (cbMonitor == null) {
                throw new IllegalStateException("Snapshot has circuit-breaker state but instrument "
                        + instrumentId + " has no circuit breaker");
            }
            cbMonitor.restoreSnapshot(in);
        }
        int end = in.getInt();
        if (end != SNAPSHOT_SECTION_END) {
            throw new IllegalStateException("Snapshot section for instrument " + instrumentId
                    + " is misaligned (end marker " + Integer.toHexString(end) + ")");
        }
        updateMatchingGate(stateStore.getState());
    }

    /// T-0209: sets the fill-id allocator shared by the registry's instruments.
    ///
    /// @param allocator the allocator
    void setFillIdAllocator(final FillIdAllocator allocator) {
        matchingEngine.setFillIdAllocator(allocator);
    }

    /// T-0202: applies a pending lease promotion. Called by the owning `MatchingShard` loop, which
    /// replaces this processor's own `run()` loop in production.
    void pollPromotion() {
        if (promotionPending) {
            onLeaseAcquired();
            promotionPending = false;
        }
    }

    /// Returns the last applied sequence number (volatile read).
    ///
    /// @return the last applied sequence number
    public long lastAppliedSeqNo() { return lastAppliedSeqNo; }

    /// Sets the last applied sequence number (package-private for test support).
    void lastAppliedSeqNo(final long v) { this.lastAppliedSeqNo = v; }

    /// Wires the fill-pair listener so that each continuous-trading fill is recorded
    /// in the admin command processor's fill index (Feature 022). Called from
    /// `MatchingConfiguration.instrumentRouter()` after both beans are created.
    ///
    /// @param adminProc the admin command processor; must not be null
    public void setAdminCommandProcessor(final AdminCommandProcessor adminProc) {
        // T-0271: with the instrument and the two accounts, so that a bust or correction is attributable.
        matchingEngine.setFillPairListener((fillId, buyId, sellId, px, qty) -> adminProc.recordFill(fillId, buyId,
                sellId, px, qty, instrumentId, accountOf(buyId), accountOf(sellId)));
    }

    private int accountOf(final long orderId) {
        OrderState state = orderManager.getState(orderId);
        return state != null ? state.accountId() : 0;
    }

    /// Enables or disables recovery mode. While `true`, `routeEvent()` skips
    /// event-log writes and session delivery so that recovery replay on the main
    /// thread does not stamp the event-log appender to the wrong thread.
    ///
    /// @param enabled `true` before recovery replay; `false` after
    public void setRecoveryMode(final boolean enabled) {
        this.recoveryMode = enabled;
    }

    /// Wires the command logger for Topology B/C persistence.
    /// Called from `MatchingConfiguration` after construction when
    /// `market.persistence.enabled=true`. The logger writes each command
    /// to the sequencer log before `processCommand` executes it, enabling
    /// `MatchingRecoveryCoordinator` to replay the log on restart.
    ///
    /// @param logger command logger; `null` disables logging (Topology A)
    public void setCommandLogger(final @Nullable MatchingCommandLogger logger) {
        this.commandLogger = logger;
    }

    /// Listener slot for the trade / security-state bridges (T-0143 /
    /// ADR-033). Default is a no-op listener; Spring's
    /// `MatchingConfiguration` sets this to the `MdEventChannel`
    /// producer, which enqueues each event for the MD event pump — the
    /// matching thread performs no listener fan-out. Book events do not
    /// pass through this slot at all; they travel via the
    /// `marketDataTransport` / delta-emission transports (which the
    /// same channel backs in production wiring). Passing `null` resets
    /// to a no-op listener. Volatile write; safe to call once at Spring
    /// init before the matching thread starts.
    ///
    /// Also registers a `TradePrintListener` on the matching engine and
    /// a `TransitionListener` on the instrument-state store so
    /// continuous-trading fills become `onTrade` callbacks and state
    /// transitions (admin- and scheduler-driven) become
    /// `onSecurityState` callbacks. Both bridges read the volatile
    /// `matchingEventListener` field freshly on each fire, so a re-wire
    /// propagates without re-registration.
    ///
    /// @param listener the listener; null resets to a no-op listener
    public void setMatchingEventListener(final @Nullable MatchingEventListener listener) {
        this.matchingEventListener = listener != null ? listener : new MatchingEventListener() { };
        matchingEngine.setTradePrintListener(
                (tradeId, price, qty, aggressorIsBuy) ->
                        matchingEventListener.onTrade(instrumentId, tradeId,
                                price, qty, aggressorIsBuy, matchingEngine.clock().nanos()));
        this.stateStore.setTransitionListener(
                (newState) -> matchingEventListener.onSecurityState(
                        instrumentId, newState, /*reasonCode=*/0,
                        matchingEngine.clock().nanos()));
    }

    /// Called by `LeaseHolder` when lease is acquired.
    /// Sets the promotion-pending flag; the matching thread
    /// will handle the actual promotion on its next command
    /// processing cycle or idle poll.
    public void setPromotionPending() {
        this.promotionPending = true;
    }

    /// Returns true if promotion is pending (for test polling).
    ///
    /// @return true if promotion pending
    public boolean isPromotionPending() {
        return promotionPending;
    }

    /// Wires the Micrometer `MeterRegistry` for defence-in-depth
    /// observability (Feature 035 T1-6b). Called by `market-app` after
    /// construction; null disables the counter (counter increments
    /// become no-ops).
    ///
    /// @param registry the meter registry; may be null
    public void setMeterRegistry(final @Nullable MeterRegistry registry) {
        this.meterRegistry = registry;
    }

    /// Package-private accessor for the auction-only TIF pending queue,
    /// for unit-test introspection (TT-5, TT-6, TT-7).
    AuctionPendingQueue auctionPendingQueueForTest() {
        return auctionPendingQueue;
    }

    /// Records a defence-in-depth matching-layer phase rejection.
    /// Increments `market.matching.auction.stale_cache_rejections` and
    /// emits a WARN log with session/matching state and (when
    /// available) the inbound-command lag in nanoseconds. Called from
    /// `AuctionTifSupport`-facing rejection paths via the package-private
    /// hook below.
    void recordStaleCacheRejection(final MatchingCommand command, final String reason) {
        if (meterRegistry != null) {
            Counter counter = Counter.builder("market.matching.auction.stale_cache_rejections")
                    .description("Matching-layer phase rejections (session-cache lag)")
                    .tag("instrumentId", Integer.toString(command.instrumentId()))
                    .tag("orderType", Integer.toString(command.orderType()))
                    .tag("entryPolicy", entryPolicy.name())
                    .register(meterRegistry);
            counter.increment();
        }
        long receiptNs = command.receiptTimestampNs();
        long lagNs = receiptNs > 0 ? (System.nanoTime() - receiptNs) : -1L;
        LOG.warn("matching-layer phase rejection (session cache lag): orderId={}, "
                + "instrumentId={}, sessionState=unknown, matchingState={}, "
                + "lagNanos={}, reason={}",
                command.orderId(), command.instrumentId(),
                stateStore.getState(),
                lagNs >= 0 ? Long.toString(lagNs) : "unknown",
                reason);
    }

    /// Injects peg support dependencies (Feature 025). Call once after construction
    /// before any peg orders are submitted. Thread safety: must be called on the
    /// matching thread or before the matching thread starts.
    ///
    /// @param config peg configuration
    /// @param dormantList dormant peg order list
    /// @param orderCapacity maximum concurrent live orders (sizes pegIndex arrays)
    /// @param tickSize instrument tick size for midpoint rounding
    public void initPegSupport(final PegConfig config, final DormantPegList dormantList,
                               final int orderCapacity, final long tickSize) {
        this.pegConfig       = config;
        this.dormantPegList  = dormantList;
        this.pegIndex        = new long[PegSupport.PEG_INDEX_COUNT][orderCapacity];
        this.pegIndexSizes   = new int[PegSupport.PEG_INDEX_COUNT];
        this.dormantEntries  = new Long2ObjectHashMap<>(orderCapacity * 2, 0.6f);
        this.pegTickSize     = tickSize > 0 ? tickSize : 1L;
    }

    // --- Runnable: main event loop (called by MatchingThreadPool) ---

    @Override
    @SuppressWarnings("unchecked")
    public void run() {
        // The inbound transport may be an adapter (InProcessTransportMatchingSide)
        // where drain() returns MatchingCommand objects despite being typed as
        // Consumer<MatchingEvent>. Use a raw consumer to avoid CCE from the
        // lambda bootstrap checkcast.
        Consumer rawHandler = cmd -> {
            try {
                onCommand((MatchingCommand) cmd);
            } catch (final Exception e) {
                LOG.error("Error processing command for instrument {}", instrumentId, e);
            }
        };
        final PollIdle.Idler idler = PollIdle.newIdler();
        while (running) {
            if (promotionPending) {
                onLeaseAcquired();
                promotionPending = false;
            }
            int drained = inboundTransport.drain(rawHandler, 256);
            idler.idle(drained);
        }
        inboundTransport.drain(rawHandler, Integer.MAX_VALUE);
    }

    /// Signals the event loop to stop after draining remaining commands.
    public void stop() {
        running = false;
    }

    /// ADR 045: the event journal the session layer reads; `null` to push events to the session
    /// transports (the cluster topology). Set before the processor runs.
    ///
    /// @param journal the journal
    public void setEventJournal(final @Nullable EventJournal journal) {
        router.journal(journal);
    }

    // --- Kill-switch callbacks (called from AdminCommandProcessor on thread 0) ---

    /// Cancels all orders for the given session (kill-switch).
    ///
    /// @param sessionId the session to cancel
    public void onKillSwitchSession(final int sessionId) {
        orderManager.cancelAllForSession(sessionId, this::routeEvent, matchingEngine);
    }

    /// Cancels all orders for the given firm (kill-switch).
    ///
    /// @param firmId the firm to cancel
    public void onKillSwitchFirm(final int firmId) {
        orderManager.cancelAllForFirm(firmId, this::routeEvent, matchingEngine);
    }

    /// Cancels all orders for the given account (kill-switch).
    ///
    /// @param accountId the account to cancel
    public void onKillSwitchAccount(final int accountId) {
        orderManager.cancelAllForAccount(accountId, this::routeEvent, matchingEngine);
    }

    // --- Command processing ---

    /// Processes a single sequenced command. Called from the event loop
    /// and from `InstrumentRouter` for fan-out commands.
    ///
    /// @param seqNo the assigned sequence number
    /// @param command the decoded matching command
    public void processCommand(final long seqNo, final MatchingCommand command) {
        applyCommand(seqNo, command);
        publishBestPricesIfChanged();
    }

    /// T-0323: sends the instrument's best bid and ask to the session layer
    /// ([EventType#BEST_PRICES]) when either differs from the last sent. Called after every
    /// command, and when matching starts or takes over. Does nothing during recovery replay or on
    /// a standby; what they skip is sent by the next call once this process is primary.
    void publishBestPricesIfChanged() {
        if (recoveryMode || (leaseManager != null && !leaseManager.isHeld())) {
            return;
        }
        long bid = matchingEngine.bids().isEmpty() ? 0L : matchingEngine.bids().bestPrice();
        long ask = matchingEngine.asks().isEmpty() ? 0L : matchingEngine.asks().bestPrice();
        if (bid == sentBestBid && ask == sentBestAsk) {
            return;
        }
        sentBestBid = bid;
        sentBestAsk = ask;
        CommandEventStamp.pauseIfAny(eventLogWriter); // T-0404: a replay of the command need not make it again
        bestPricesEvent.reset();
        bestPricesEvent.eventType(EventType.BEST_PRICES.wireValue())
                .orderId(instrumentId & 0xFFFF_FFFFL)
                .fillPrice(bid)
                .fillQuantity(ask)
                .executionTimestampNs(matchingEngine.clock().nanos())
                .clOrdId("");
        routeEvent(bestPricesEvent);
        CommandEventStamp.resumeIfAny(eventLogWriter);
    }

    private void applyCommand(final long seqNo, final MatchingCommand command) {
        // 1. Idempotency guard
        if (seqNo <= lastAppliedSeqNo) {
            return;
        }

        // 1b. Promotion check (set by LeaseHolder from background thread)
        if (promotionPending) {
            onLeaseAcquired();
            promotionPending = false;
        }

        int commandType = command.commandType();

        // 2. State transition
        if (commandType == CommandType.STATE_TRANSITION.wireValue()) {
            // quantity encodes target TradingState ordinal;
            // displayQuantity encodes AuctionSubPhase ordinal + 1 (sentinel
            // encoding so that 0 = "not set / NONE" regardless of the
            // underlying enum order). Wire mapping: 0 = NONE (default /
            // not-set), 1 = COLLECTING (ordinal 0 + 1),
            // 2 = UNCROSSING (ordinal 1 + 1), 3 = NONE (ordinal 2 + 1,
            // also lands as NONE).
            // price encodes the auction-uncross deadline in nanoseconds
            // (Feature 035 / TD-22). Zero when not entering an auction
            // COLLECTING sub-phase.
            TradingState target = TradingState.fromWireValue((int) command.quantity());
            if (target == null) {
                return;
            }
            int subPhaseWire = (int) command.displayQuantity();
            AuctionSubPhase subPhase = subPhaseWire <= 0
                    ? AuctionSubPhase.NONE
                    : AuctionSubPhase.fromWireValue(subPhaseWire - 1);
            if (subPhase == null) {
                subPhase = AuctionSubPhase.NONE;
            }
            long deadlineNanos = command.price();
            // T-0190: an admin transition's token (stopPrice) is echoed on its PHASE_CHANGEs.
            transitionToken = Math.max(0L, command.stopPrice());
            try {
                if (ScheduleReconcile.admit(this, command.minQuantity(), target, subPhase, deadlineNanos)) {
                    handleStateTransition(target, subPhase, deadlineNanos);
                }
            } finally {
                transitionToken = 0L;
            }
            lastAppliedSeqNo = seqNo;
            return;
        }

        // 3a. Test-only RESET command — clears all matching state.
        //     Set lastAppliedSeqNo to the RESET's own seqNo so that
        //     stale commands queued before the RESET are rejected
        //     (their seqNo < RESET seqNo) while new commands after
        //     RESET pass (seqNo > RESET seqNo).
        if (commandType == CommandType.RESET.wireValue()) {
            // #374: the staged auction orders too, or one test's staged MOC is drained into the
            // next test's book at its PRE_CLOSE and takes the fill meant for that test's order.
            auctionPendingQueue.drainOpening(releaseStagedOrderSink);
            auctionPendingQueue.drainClosing(releaseStagedOrderSink);
            orderManager.reset(matchingEngine);
            stateStore.resetToDefault();
            lastAppliedSeqNo = seqNo;
            previousBestBid = Long.MIN_VALUE;
            previousBestAsk = Long.MIN_VALUE;
            previousBidDepth = -1;
            previousAskDepth = -1;
            previousBidDepthHash = 0L;
            previousAskDepthHash = 0L;
            LOG.info("Matching engine reset for instrument {}", instrumentId);
            return;
        }

        // 3b. CANCEL_ALL_DAY — cancel all DAY orders, preserve GTC/GTD (Feature 029)
        if (commandType == CommandType.CANCEL_ALL_DAY.wireValue()) {
            orderManager.cancelAllByTimeInForce(
                    TimeInForce.DAY.wireValue(),
                    this::routeEvent, matchingEngine);
            // Feature 026 Rule IMD-09: EOD / CANCEL_ALL_DAY publishes a
            // snapshot of the post-cancel book state (typically empty depth
            // if only DAY orders were resting) to every subscriber, skipping
            // the delta path. A series of DELETE deltas is functionally
            // equivalent but Rule IMD-09 specifies a single empty/full 35=W
            // as the canonical clearing signal. Skipped when the book
            // didn't actually change (no resting DAY orders).
            emitBookSnapshot(/*onlyIfChanged=*/true);
            lastAppliedSeqNo = seqNo;
            return;
        }

        // 3c. T-0190: sequenced kill switch — cancel this instrument's orders for the target.
        //     MatchingInstruments fans the command out to every instrument and emits the single
        //     KILL_SWITCH_ACK. A release has no order effect here (the block lives in the
        //     session layer); it is sequenced so it reaches the command and event logs.
        if (commandType == CommandType.KILL_SWITCH_SESSION.wireValue()) {
            onKillSwitchSession(command.sessionId());
            lastAppliedSeqNo = seqNo;
            return;
        }
        if (commandType == CommandType.KILL_SWITCH_FIRM.wireValue()) {
            onKillSwitchFirm(command.firmId());
            lastAppliedSeqNo = seqNo;
            return;
        }
        if (commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            onKillSwitchAccount(command.accountId());
            lastAppliedSeqNo = seqNo;
            return;
        }
        if (commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()) {
            lastAppliedSeqNo = seqNo;
            return;
        }

        // 4. Pre-order state guard
        if (commandType == CommandType.NEW_ORDER.wireValue()) {
            // F-035 Rule FRZ-1 — new-order freeze gate (allocation-free).
            if (stateStore.isNewOrderFrozen(matchingEngine.clock().nanos())) {
                emitRejectedEvent(command);
                lastAppliedSeqNo = seqNo;
                return;
            }
            if (stateStore.isBookFrozen()) {
                emitRejectedEvent(command);
                lastAppliedSeqNo = seqNo;
                return;
            }
            if (stateStore.getState()
                    == TradingState.POST_CLOSE && postCloseManager != null) {
                if (!postCloseManager.validateOrder(command, instrumentId)) {
                    emitRejectedEvent(command);
                    lastAppliedSeqNo = seqNo;
                    return;
                }
            }
            // F-035 Rules POL-1 / POL-2: route auction-only orderTypes
            // (MOO/LOO/MOC/LOC) through the EntryPolicy table before the
            // generic non-matching guard below.
            int auctionTifResult = tifSupport.tryNewOrder(command);
            if (auctionTifResult == AuctionTifSupport.HANDLED) {
                lastAppliedSeqNo = seqNo;
                return;
            }
            // Feature 016: during non-matching phases (auction COLLECTING, PRE_OPEN, etc.)
            // only LIMIT orders (and the auction-only TIFs handled above) may rest.
            // Market/IOC/FOK are meaningless without matching; STOP/STOP_LIMIT must
            // not enter the stop list — block them all here before OrderManager can
            // add stops to the stop list.
            if (!matchingEngine.isMatchingEnabled()
                    && command.orderType() != OrderType.LIMIT.wireValue()
                    && auctionTifResult != AuctionTifSupport.BOOK) {
                emitRejectedEvent(command);
                lastAppliedSeqNo = seqNo;
                return;
            }
        }

        // F-035 Rule FRZ-2 — cancel freeze gate + queued-cancel short-circuit.
        if (commandType == CommandType.CANCEL.wireValue()) {
            RefusalReason cancelRefusal = stateStore.cancelRefusal(matchingEngine.clock().nanos());
            if (cancelRefusal != RefusalReason.NONE) {
                // T-0219: a refusal, not a rejected order: the order stays as it is.
                emitRefusedEvent(command, cancelRefusal);
                lastAppliedSeqNo = seqNo;
                return;
            }
            if (tifSupport.tryCancelFromQueue(command)) {
                lastAppliedSeqNo = seqNo;
                return;
            }
        }

        // T-0219 — cancel/replace state gate (venue-wide setting): refuse a replace wherever a
        // new order is refused, before anything in the book changes.
        if (commandType == CommandType.CANCEL_REPLACE.wireValue()) {
            RefusalReason replaceRefusal = stateStore.cancelReplaceRefusal(matchingEngine.clock().nanos());
            if (replaceRefusal == RefusalReason.NONE && stateStore.isCancelReplaceGated()
                    && !matchingEngine.isMatchingEnabled()
                    && command.orderType() != OrderType.LIMIT.wireValue()) {
                // Only limit orders may rest while matching is off (auction collecting, pre-open).
                replaceRefusal = RefusalReason.TRADING_STATE;
            }
            if (replaceRefusal != RefusalReason.NONE) {
                emitRefusedEvent(command, replaceRefusal);
                lastAppliedSeqNo = seqNo;
                return;
            }
        }

        // 4b. Peg pre-cancel hook: capture peg state before OrderManager removes it
        int  preCancelSubIdx  = -1;
        boolean preCancelDormant = false;
        long preCancelOrderId = 0;
        if (pegConfig.enabled() && commandType == CommandType.CANCEL.wireValue()) {
            OrderState cancelState = orderManager.getState(command.orderId());
            if (cancelState != null && cancelState.pegType() != 0) {
                preCancelOrderId  = command.orderId();
                preCancelDormant  = cancelState.isDormant();
                preCancelSubIdx   = PegSupport.resolveSubArrayIndex(cancelState.pegType(),
                                        (byte) cancelState.side());
                if (preCancelDormant) {
                    // Remove from dormant list before OrderManager tries to remove from book
                    DormantEntry dormantEntry = dormantPegList.remove(preCancelOrderId);
                    if (dormantEntry != null) {
                        dormantPegList.releaseEntry(dormantEntry);
                    }
                    // Also release the stored OrderEntry for this dormant order
                    OrderEntry dormantOe = dormantEntries.remove(preCancelOrderId);
                    if (dormantOe != null) {
                        matchingEngine.orderEntryPool().release(dormantOe);
                    }
                    cancelState.isDormant(false);
                }
            }
        }

        // 4c. Peg pre-CANCEL_REPLACE hook: capture existing peg state; de-dormant if needed
        int     preCrSubIdx   = -1;
        byte    preCrPegType  = 0;
        boolean preCrDormant  = false;
        if (pegConfig.enabled() && commandType == CommandType.CANCEL_REPLACE.wireValue()) {
            OrderState crState = orderManager.getState(command.orderId());
            if (crState != null && crState.pegType() != 0) {
                preCrPegType = crState.pegType();
                preCrSubIdx  = PegSupport.resolveSubArrayIndex(crState.pegType(), (byte) crState.side());
                preCrDormant = crState.isDormant();
                if (preCrDormant) {
                    // Release dormant tracking; OrderManager will re-submit to book via engine.submit()
                    DormantEntry dormantCrEntry = dormantPegList.remove(command.orderId());
                    if (dormantCrEntry != null) {
                        dormantPegList.releaseEntry(dormantCrEntry);
                    }
                    OrderEntry dormantCrOe = dormantEntries.remove(command.orderId());
                    if (dormantCrOe != null) {
                        matchingEngine.orderEntryPool().release(dormantCrOe);
                    }
                    crState.isDormant(false);
                }
            }
        }

        // 4d. Capture pre-command best prices for peg reprice
        long preBestBid = matchingEngine.bids().bestPrice();
        long preBestAsk = matchingEngine.asks().bestPrice();
        // T-0065: capture the engine's last trade price so we can fire a
        // LAST-peg reprice pass whenever a fill prints during this command.
        long preLastTradePx = matchingEngine.lastTradePx();

        // T-0037: t3, before order-manager dispatch (T-0266: the ClOrdID is built only when tapping).
        if (LatencyTaps.enabled()) {
            LatencyTaps.record(LatencyTaps.T3_PROCESS_ENTRY, command.clOrdId());
        }

        // 5. Dispatch to OrderManager
        List<MatchingEvent> events =
                orderManager.process(command, matchingEngine);

        // T-0037: t4 — order-manager has produced its events; routing back to the session layer is
        // about to begin.
        if (LatencyTaps.enabled()) {
            LatencyTaps.record(LatencyTaps.T4_PROCESS_POST, command.clOrdId());
        }

        // 5b. Peg post-cancel cleanup: remove from pegIndex after cancel
        if (pegConfig.enabled() && preCancelOrderId != 0 && preCancelSubIdx >= 0
                && !preCancelDormant) {
            // The order was resting in the book — remove from pegIndex.
            // OrderState is already freed by OrderManager, so we drive the swap-remove
            // via the slot stored in pegIndex. We do a linear search here because
            // the order was just cancelled (rare, non-hot path).
            PegSupport.pegIndexRemoveById(this, preCancelSubIdx, preCancelOrderId);
        }

        // 5b-cr. Peg CANCEL_REPLACE hook: propagate new peg params and reprice
        if (pegConfig.enabled() && preCrSubIdx >= 0) {
            PegSupport.onCancelReplacePegOrder(this, command, preCrPegType, preCrSubIdx, preCrDormant);
        }

        // 5c. Peg new-order hook: register new peg orders in index or dormant list
        if (pegConfig.enabled() && commandType == CommandType.NEW_ORDER.wireValue()
                && command.pegType() != 0) {
            PegSupport.onNewPegOrder(this, command, preBestBid, preBestAsk);
        }

        // 5d. Passive peg fill cleanup: remove fully-filled passive peg orders from pegIndex
        if (pegConfig.enabled()) {
            PegSupport.removeFilledPegOrders(this, events, command.orderId());
        }

        // 6. Route events (indexed — the list is the OrderManager's reused
        // RandomAccess buffer; an enhanced-for would allocate an iterator
        // per command, T-0142)
        for (int i = 0; i < events.size(); i++) {
            routeEvent(events.get(i));
        }

        // 7. Stop trigger check after fills
        long sweepHigh = matchingEngine.sweepHighPx();
        long sweepLow  = matchingEngine.sweepLowPx();
        if (sweepHigh > 0 && !stopList.isEmpty()) {
            processTriggers(sweepHigh, sweepLow, 0);
        }

        // 7a. T-0044 — All-Or-None facility re-evaluation. Resting AONs may now
        // be fully fillable against the post-command book. Stop triggers fire
        // first so any prints they generate are visible to the AON predicate
        // via the standard `computeFillableQty` path. AON fills emit prints
        // that can in turn trigger stops on the next inbound command — out
        // of scope for this pass to avoid unbounded cycles within a single
        // matching cycle.
        if (orderManager.aonRestingCount() > 0) {
            aonResults.clear();
            orderManager.reEvaluateAonFacility(syntheticCommand, matchingEngine, aonResults);
            for (int i = 0; i < aonResults.size(); i++) {
                routeEvent(aonResults.get(i));
            }
        }

        // 7b. Peg reprice passes after book mutation
        if (pegConfig.enabled()) {
            long postBestBid = matchingEngine.bids().bestPrice();
            long postBestAsk = matchingEngine.asks().bestPrice();
            if (preBestBid != postBestBid || preBestAsk != postBestAsk) {
                PegSupport.runRepricePasses(this, preBestBid, preBestAsk, postBestBid, postBestAsk, 0);
            }
            // T-0065: LAST-peg reprice fires on print events (lastTradePx
            // change), independently of BBO movement. A fill that doesn't
            // shift the top of book (e.g., consuming the full level)
            // still moves the LAST reference; without this branch LAST
            // pegs would stay stale until the next BBO change.
            long postLastTradePx = matchingEngine.lastTradePx();
            if (preLastTradePx != postLastTradePx
                    && pegIndexSizes[PEG_IDX_LAST] > 0) {
                PegSupport.runLastPegPass(this, postBestBid, postBestAsk);
            }
        }

        // 8. Circuit breaker check
        if (cbMonitor != null && sweepHigh > 0
                && stateStore.getState() == TradingState.CONTINUOUS) {
            cbMonitor.checkFill(matchingEngine.lastTradePx(),
                    matchingEngine.lastTradePx(), matchingEngine.clock().nanos());
        }

        // 9. Emit BookChanged if book changed
        emitBookChangedIfNeeded();

        // 9b. T-0213: a crossed-book breach in this command (or a stop, AON or peg pass it set off)
        if (matchingEngine.takeBookInvariantBreach()) {
            CrossedBookGuard.onBreach(this, command);
        }

        // 10. Update sequence (T-0210: venue snapshots are taken between commands by the
        // registry; recovery no longer uses a watermark)
        lastAppliedSeqNo = seqNo;
    }

    private void onCommand(final MatchingCommand command) {
        // In Topology A (in-process), commands arrive without sequencer-assigned
        // sequence numbers. Use a local counter that stays ahead of lastAppliedSeqNo
        // so the idempotency guard in processCommand does not reject the command.
        long nextSeqNo = lastAppliedSeqNo + 1;
        if (commandLogger != null) {
            commandLogger.log(nextSeqNo, command);
        }
        processCommand(nextSeqNo, command);
    }

    // --- Internal helpers ---

    /// Handles promotion from standby to primary after lease acquisition.
    ///
    /// Collects any stops in `TRIGGERED_PENDING` state (triggered while
    /// this instance was standby) and submits synthetic `NEW_ORDER`
    /// commands so they enter the book. Runs on the matching thread
    /// only — no synchronization needed.
    private void onLeaseAcquired() {
        CommandEventStamp.pauseIfAny(eventLogWriter); // T-0404: no replay of a command makes these
        LOG.info("Lease acquired — promoting to primary for "
                + "shard {}", instrumentId);

        // 1. Collect any TRIGGERED_PENDING stops
        List<StopEntry> pending = new ArrayList<>();
        stopList.collectTriggeredPending(pending);

        // 2. Submit synthetic commands for each
        for (final StopEntry entry : pending) {
            syntheticCommand.reset();
            syntheticCommand
                .commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(entry.sessionId())
                .instrumentId(instrumentId)
                .orderId(entry.orderId())
                .side(entry.side())
                .quantity(entry.quantity())
                .accountId(entry.accountId())
                .firmId(entry.firmId())
                .displayQuantity(entry.displayQty())
                .minQuantity(entry.minQty());

            if (entry.orderType()
                    == OrderType.STOP.wireValue()) {
                syntheticCommand
                    .orderType(OrderType.MARKET.wireValue())
                    .price(0)
                    .stopPrice(0);
            } else {
                // STOP_LIMIT → LIMIT with the stored limit price
                syntheticCommand
                    .orderType(OrderType.LIMIT.wireValue())
                    .price(entry.limitPrice())
                    .stopPrice(0);
            }

            // Process through OrderManager (idempotent — if the
            // stop was already converted, the re-submission is a
            // no-op because OrderState already exists for this
            // orderId)
            List<MatchingEvent> events =
                    orderManager.process(
                            syntheticCommand, matchingEngine);
            for (int i = 0; i < events.size(); i++) {
                routeEvent(events.get(i));
            }
        }

        LOG.info("Promotion complete: {} triggered-pending "
                + "stops submitted", pending.size());

        // T-0206: a promoted standby has announced nothing yet (it discards events while it
        // does not hold the lease).
        announceState();
        CommandEventStamp.resumeIfAny(eventLogWriter);
    }

    /// T-0206: publishes this instrument's current state — `PHASE_CHANGE(state, sub-phase, uncross
    /// deadline)` and, once it has traded, `PRICE_REFERENCE(last trade)` — so the event log and the
    /// session layer describe every instrument from the start, not from its first transition.
    ///
    /// Called on the matching thread once recovery has finished: by `MatchingInstruments` when the
    /// matching thread starts or creates the processor later, and on lease promotion. Emits once;
    /// does nothing in recovery mode or while this process does not hold the lease (a standby
    /// announces when promoted).
    void announceState() {
        if (stateAnnounced || recoveryMode || (leaseManager != null && !leaseManager.isHeld())) {
            return;
        }
        CommandEventStamp.pauseIfAny(eventLogWriter); // T-0404: made in a command creating the instrument; not replayed
        stateAnnounced = true;
        emitPhaseChange(stateStore.getState(), stateStore.getSubPhase(),
                stateStore.getAuctionUncrossDeadlineNanos(), 0L);
        emitPriceReference(matchingEngine.lastTradePx(), PRICE_REFERENCE_PHASE_CHANGE);
        // T-0323: the session layer's best prices, as the book stands now.
        sentBestBid = -1L;
        sentBestAsk = -1L;
        publishBestPricesIfChanged();
        CommandEventStamp.resumeIfAny(eventLogWriter);
    }

    void handleStateTransition(final TradingState target, final AuctionSubPhase subPhase) {
        handleStateTransition(target, subPhase, 0L);
    }

    private void handleStateTransition(final TradingState target, final AuctionSubPhase subPhase,
                                       final long auctionUncrossDeadlineNanos) {
        // Defer non-emergency transitions only while an auction is uncrossing.
        // HALTED/SUSPENDED also "freeze" the book but resuming from them is an
        // operator action that must take effect immediately — it must not be
        // deferred behind an auction barrier that does not exist.
        boolean inAuctionUncrossing = stateStore.isAuctionState()
                && stateStore.getSubPhase() == AuctionSubPhase.UNCROSSING;
        if (inAuctionUncrossing
                && target != TradingState.HALTED
                && target != TradingState.SUSPENDED) {
            pendingStateTransition = target;
            return;
        }

        // T-0244: a transition the table does not allow changes nothing. The state the instrument is
        // in is announced again (with an admin transition's token), which corrects whoever assumed
        // the move and tells an operator that it was refused.
        if (!stateStore.isLegalTransitionTo(target)) {
            ScheduleReconcile.refused(this, target);
            emitPhaseChange(stateStore.getState(), stateStore.getSubPhase(), 0L, 0L);
            return;
        }

        // F-035 TD-9 — drain queue partitions BEFORE the transition flips
        // matchingEnabled. STAGED policy only; STRICT keeps queue empty.
        TradingState fromState = stateStore.getState();
        if (entryPolicy == EntryPolicy.STAGED) {
            if (fromState == TradingState.CLOSED && target == TradingState.PRE_OPEN
                    && auctionPendingQueue.sizeOpening() > 0) {
                auctionPendingQueue.drainOpening(insertOpeningIntoBookSink);
            } else if (fromState == TradingState.CONTINUOUS && target == TradingState.PRE_CLOSE
                    && auctionPendingQueue.sizeClosing() > 0) {
                auctionPendingQueue.drainClosing(insertClosingIntoBookSink);
            }
        }

        // F-035 TD-11 — flush residual staged orders at CLOSED transition.
        if (target == TradingState.CLOSED) {
            if (auctionPendingQueue.sizeOpening() > 0) {
                auctionPendingQueue.drainOpening(expireStagedOrderSink);
            }
            if (auctionPendingQueue.sizeClosing() > 0) {
                auctionPendingQueue.drainClosing(expireStagedOrderSink);
            }
        }

        // T-0213: orders that cross may rest while matching is off (an auction call, pre-open, a
        // halt taken during a call). Matching is not switched on over a crossed book: the book is
        // uncrossed first, as an auction would, and the transition is refused if it still crosses.
        if (isMatchingState(target) && !isMatchingState(fromState)
                && !CrossedBookGuard.uncrossBeforeMatching(this, target)) {
            emitPhaseChange(stateStore.getState(), stateStore.getSubPhase(), 0L, 0L); // refused: as above
            return;
        }

        stateStore.transition(target, subPhase);
        updateMatchingGate(target);

        // F-035 — clear deadline on exit from auction COLLECTING (chunk 3
        // wires deadline injection from the scheduler). When entering an
        // auction COLLECTING sub-phase the scheduler supplies the
        // pre-computed deadline via the third constructor arg.
        if (subPhase == AuctionSubPhase.NONE && fromState != target) {
            stateStore.setAuctionUncrossDeadlineNanos(0L);
        } else if (subPhase == AuctionSubPhase.COLLECTING
                && auctionUncrossDeadlineNanos > 0L) {
            stateStore.setAuctionUncrossDeadlineNanos(auctionUncrossDeadlineNanos);
        }

        // Feature 025: move resting peg orders to dormant (or re-activate) on phase change
        if (pegConfig.enabled()) {
            PegSupport.applyPhaseToDormant(this, target);
        }

        // Feature 026 Rule IMD-10: entering HALTED or SUSPENDED broadcasts
        // the current (frozen) book state as a `BookChanged` event so the
        // market-data layer delivers a `35=W` to every subscriber (both
        // snapshot and incremental — the `MarketDataFIXAcceptor` snapshot
        // path has no incremental filter, so incremental subscribers receive
        // the 35=W as a re-baseline per Rule IMD-09). Always emits as
        // `BookChanged` regardless of `BookDeltaEmission` wiring — the rule
        // is explicit about broadcasting a snapshot, not a delta.
        if (target == TradingState.HALTED || target == TradingState.SUSPENDED) {
            emitBookSnapshot(/*onlyIfChanged=*/false);
        }

        boolean isAuctionTarget = target == TradingState.OPENING_AUCTION
                || target == TradingState.INTRADAY_AUCTION
                || target == TradingState.CLOSING_AUCTION;
        if (isAuctionTarget && subPhase == AuctionSubPhase.UNCROSSING) {
            AuctionResult result = auctionManager.runAuction(
                    matchingEngine.bids(), matchingEngine.asks(),
                    matchingEngine.lastTradePx(),
                    target == TradingState.CLOSING_AUCTION, pegTickSize);

            // T-0190: the auction/UNCROSSING transition happened first, so it is reported first.
            // Emitted after it, the auto-transition below is the state a consumer applying
            // PHASE_CHANGE events in order ends in (previously the order was reversed).
            emitPhaseChange(target, subPhase, 0L, 0L);
            if (result.hasCrossing()) {
                applyAuctionFills(result);
                emitPriceReference(result.executionPrice(), PRICE_REFERENCE_AUCTION_UNCROSS);
                // Feature 026 Rule IMD-10 (auction uncross clause): emit
                // one BookDelta reflecting all affected level changes
                // after the uncross completes. The STATE_TRANSITION path
                // returns early without calling the normal step-9 emit,
                // so without this call the post-uncross book-state
                // changes would be silent to the market-data layer.
                emitBookChangedIfNeeded();
            }

            // F-035 TD-11 — expire residual auction-only orders post-uncross.
            if (target == TradingState.OPENING_AUCTION) {
                tifSupport.expireResidualAuctionOrders(EnumSet.of(OrderType.MOO, OrderType.LOO));
            } else if (target == TradingState.CLOSING_AUCTION) {
                tifSupport.expireResidualAuctionOrders(EnumSet.of(OrderType.MOC, OrderType.LOC));
            }

            // Auto-transition after uncrossing completes:
            // OPENING_AUCTION/INTRADAY_AUCTION → CONTINUOUS
            // CLOSING_AUCTION → CLOSED
            TradingState autoNext;
            if (pendingStateTransition != null) {
                autoNext = pendingStateTransition;
                pendingStateTransition = null;
            } else if (target == TradingState.CLOSING_AUCTION) {
                autoNext = TradingState.CLOSED;
            } else {
                autoNext = TradingState.CONTINUOUS;
            }
            // T-0213: an uncross that could not clear every crossing order (self-match
            // prevention, MinQty) must not hand a crossed book to continuous matching.
            if (isMatchingState(autoNext) && matchingEngine.isCrossed()) {
                LOG.error("Instrument {}: book still crossed after the {} uncross (bestBid={} bestAsk={});"
                        + " halting instead of entering {}", instrumentId, target,
                        matchingEngine.bids().bestPrice(), matchingEngine.asks().bestPrice(), autoNext);
                autoNext = TradingState.HALTED;
            }
            stateStore.transition(autoNext, AuctionSubPhase.NONE);
            updateMatchingGate(autoNext);
            stateStore.setAuctionUncrossDeadlineNanos(0L);

            // F-035 / TD-20: emit a PHASE_CHANGE event for the
            // auto-transition so the session-side cache observes the
            // exit from UNCROSSING.
            emitPhaseChange(autoNext, AuctionSubPhase.NONE, 0L, 0L);
            emitPriceReference(matchingEngine.lastTradePx(), PRICE_REFERENCE_PHASE_CHANGE);
            triggerStopsAfterAuction();
            return;
        }

        // F-035 / TD-20: emit PHASE_CHANGE for the primary transition.
        // The session layer (`SessionResponsePoller` → SessionTradingStateCache)
        // consumes this to keep `PhaseSnapshot` aligned with the
        // matching layer's authoritative state.
        emitPhaseChange(target, subPhase,
                subPhase == AuctionSubPhase.COLLECTING ? auctionUncrossDeadlineNanos : 0L, 0L);
        emitPriceReference(matchingEngine.lastTradePx(), PRICE_REFERENCE_PHASE_CHANGE);
        triggerStopsAfterAuction();
    }

    /// T-0190: emits a [EventType#PRICE_REFERENCE] event to the event log only (no session
    /// delivery). Encoded in the `MatchingEvent` envelope:
    ///
    ///   - `orderId` = `instrumentId`
    ///   - `execType` = the source: [#PRICE_REFERENCE_PHASE_CHANGE] (the instrument's last trade
    ///     price, reported with every phase change) or [#PRICE_REFERENCE_AUCTION_UNCROSS] (the
    ///     auction's execution price)
    ///   - `fillPrice` = the reference price (fixed-point); skipped when no price exists yet (0)
    ///
    /// @param price the reference price
    /// @param source the source code
    void emitPriceReference(final long price, final int source) {
        if (price <= 0L) {
            return;
        }
        venueEvent.reset();
        venueEvent.eventType(EventType.PRICE_REFERENCE.wireValue())
                .orderId(instrumentId & 0xFFFF_FFFFL)
                .execType(source)
                .fillPrice(price)
                .executionTimestampNs(matchingEngine.clock().nanos())
                .clOrdId("");
        appendToEventLogOnly(venueEvent);
    }

    /// T-0190: emits a [EventType#KILL_SWITCH_ACK] event to the event log only, confirming that a
    /// sequenced kill switch or release has been applied by the matching layer. Called once per
    /// command by `MatchingInstruments`, after the fan-out. Encoded in the envelope:
    ///
    ///   - `orderId` = the target id (session, firm or account)
    ///   - `execType` = the `KillSwitchScope` wire value
    ///   - `fillPrice` = 1 for a block (kill switch), 0 for a release
    ///   - `leavesQuantity` = the command's sequence number
    ///
    /// @param scopeWire the `KillSwitchScope` wire value
    /// @param targetId the session, firm or account id
    /// @param blocked `true` for a kill switch, `false` for a release
    /// @param seqNo the command's sequence number
    void emitKillSwitchAck(final int scopeWire, final int targetId, final boolean blocked, final long seqNo) {
        venueEvent.reset();
        venueEvent.eventType(EventType.KILL_SWITCH_ACK.wireValue())
                .orderId(targetId & 0xFFFF_FFFFL)
                .execType(scopeWire)
                .fillPrice(blocked ? 1L : 0L)
                .leavesQuantity(seqNo)
                .executionTimestampNs(matchingEngine.clock().nanos())
                .clOrdId("");
        appendToEventLogOnly(venueEvent);
    }

    /// Writes a venue-state event to the event log without delivering it to any session: these
    /// events carry no order, and the session outbound path would treat them as execution reports.
    /// Skipped on a standby and during recovery replay, like [#routeEvent].
    private void appendToEventLogOnly(final MatchingEvent event) {
        if (leaseManager != null && !leaseManager.isHeld()) {
            return;
        }
        if (recoveryMode) {
            return;
        }
        if (eventLogWriter != null) {
            eventLogWriter.append(event);
        }
    }

    /// Emits a [EventType#PHASE_CHANGE] event via the existing per-session
    /// SPSC pipeline. Encoded into the reused `MatchingEvent` envelope:
    ///
    ///   - `eventType` = `PHASE_CHANGE.wireValue()` (5)
    ///   - `orderId` = `instrumentId` (low bits; sessionId upper bits = 0,
    ///                 routed via the broadcast slot `sessionTransports[0]`)
    ///   - `execType` = `TradingState` ordinal
    ///   - `fillPrice` = `AuctionSubPhase` ordinal
    ///   - `fillQuantity` = `auctionUncrossDeadlineNanos`
    ///   - `executionTimestampNs` = the transition moment, from the [MatchingClock]
    ///
    /// Allocation discipline: reuses pre-allocated `phaseChangeEvent`.
    /// T-0250 — announces the state the instrument stays in after a held or refused transition
    /// (see `ScheduleReconcile`), with [MatchingEvent#PHASE_CHANGE_TRADING_DAY_ENDED] if requested.
    /// T-0266: writes the book (a full snapshot) and the trading state as market data.
    void refreshMarketData() {
        emitBookSnapshot(false);
        matchingEventListener.onSecurityState(instrumentId, stateStore.getState(), 0, matchingEngine.clock().nanos());
    }

    void announceStateHeld(final boolean tradingDayEnded) {
        emitPhaseChange(stateStore.getState(), stateStore.getSubPhase(), 0L,
                tradingDayEnded ? MatchingEvent.PHASE_CHANGE_TRADING_DAY_ENDED : 0L);
    }

    private void emitPhaseChange(final TradingState state, final AuctionSubPhase subPhase,
                                  final long auctionUncrossDeadlineNanos, final long flags) {
        phaseChangeEvent.reset();
        phaseChangeEvent
                .eventType(EventType.PHASE_CHANGE.wireValue())
                .orderId(instrumentId & 0xFFFF_FFFFL)
                .execType(state.wireValue())
                .fillPrice(subPhase.wireValue())
                .fillQuantity(auctionUncrossDeadlineNanos)
                .leavesQuantity(transitionToken)
                .cumulativeQuantity(flags)
                .eventSeqNo(0)
                .receiptTimestampNs(0)
                .executionTimestampNs(matchingEngine.clock().nanos())
                .clOrdId("");
        routeEvent(phaseChangeEvent);
    }

    /// Whether orders match as they arrive in `state`.
    static boolean isMatchingState(final TradingState state) {
        return state == TradingState.CONTINUOUS || state == TradingState.POST_CLOSE;
    }

    /// Enables or disables the matching engine sweep gate based on trading state.
    /// Matching is only active in CONTINUOUS and POST_CLOSE; all other states
    /// (including auction COLLECTING, PRE_OPEN, HALTED, SUSPENDED, CLOSED) hold
    /// incoming limit orders without sweeping the opposite book.
    private void updateMatchingGate(final TradingState state) {
        matchingEngine.setMatchingEnabled(
                state == TradingState.CONTINUOUS || state == TradingState.POST_CLOSE);
    }

    /// Applies an uncross's fills ([AuctionFills]) and remembers the auction price for the stops it
    /// may trigger once the transition is complete (T-0234).
    void applyAuctionFills(final AuctionResult result) {
        AuctionFills.apply(this, result);
        auctionPriceForStops = result.executionPrice();
    }

    /// T-0234 (F-016 PH-3 / PH-5): after an uncross that ends in continuous trading, stops whose
    /// trigger the auction price crossed are triggered, as the first orders of the new phase.
    /// After a closing uncross (which ends `CLOSED`) nothing is triggered.
    private void triggerStopsAfterAuction() {
        long price = auctionPriceForStops;
        auctionPriceForStops = 0L;
        if (price > 0L && stateStore.getState() == TradingState.CONTINUOUS && !stopList.isEmpty()) {
            processTriggers(price, price, 0);
            emitBookChangedIfNeeded();
        }
    }

    private void processTriggers(final long highPx, final long lowPx, final int depth) {
        if (depth >= MAX_STOP_CASCADE_DEPTH) {
            // cascade depth limit
            return;
        }

        List<StopEntry> triggered =
                stopList.checkTriggers(highPx, lowPx);
        if (triggered.isEmpty()) {
            return;
        }

        stopList.removeTriggered(triggered);

        // T-0210: `checkTriggers` returns one shared list, which a cascade (the recursive call below)
        // clears and refills; iterate this depth's own copy (pre-allocated, no per-order allocation).
        List<StopEntry> batch = triggerBatches[depth];
        batch.clear();
        for (int i = 0; i < triggered.size(); i++) {
            batch.add(triggered.get(i));
        }
        for (int b = 0; b < batch.size(); b++) {
            StopEntry stop = batch.get(b);
            // Build synthetic command from stop entry
            syntheticCommand.reset();
            syntheticCommand
                .commandType(CommandType.NEW_ORDER.wireValue())
                .orderId(stop.orderId())
                .sessionId(stop.sessionId())
                .instrumentId(instrumentId)
                .side(stop.side())
                .accountId(stop.accountId())
                .firmId(stop.firmId())
                .quantity(stop.quantity())
                .displayQuantity(stop.displayQty())
                .receiptTimestampNs(0)
                .clOrdId("");

            if (stop.orderType()
                    == OrderType.STOP.wireValue()) {
                syntheticCommand.orderType(OrderType.MARKET.wireValue()).price(0).stopPrice(0);
                // Rule MQ-9: MinQty not applicable for market
                syntheticCommand.minQuantity(0);
            } else {
                // STOP_LIMIT
                syntheticCommand.orderType(OrderType.LIMIT.wireValue())
                        .price(stop.limitPrice()).stopPrice(0);
                // preserve MinQty for limit
                syntheticCommand.minQuantity(stop.minQty());
            }

            List<MatchingEvent> stopEvents = orderManager.process(syntheticCommand, matchingEngine);
            for (int i = 0; i < stopEvents.size(); i++) {
                routeEvent(stopEvents.get(i));
            }

            long newHigh = matchingEngine.sweepHighPx();
            long newLow  = matchingEngine.sweepLowPx();
            if (newHigh > 0 && !stopList.isEmpty()) {
                processTriggers(newHigh, newLow, depth + 1);
            }
        }
    }

    @SuppressWarnings("unchecked")
    void emitBookChangedIfNeeded() {
        if (marketDataTransport == null) {
            return;
        }

        int bidCount = matchingEngine.bids().depthSnapshot(MAX_DEPTH, bidPrices, bidQtys);
        int askCount = matchingEngine.asks().depthSnapshot(MAX_DEPTH, askPrices, askQtys);

        long bidHash = depthHash(bidPrices, bidQtys, bidCount);
        long askHash = depthHash(askPrices, askQtys, askCount);
        long bestBid = bidCount > 0 ? bidPrices[0] : Long.MIN_VALUE;
        long bestAsk = askCount > 0 ? askPrices[0] : Long.MIN_VALUE;

        if (bestBid == previousBestBid && bestAsk == previousBestAsk
                && bidCount == previousBidDepth && askCount == previousAskDepth
                && bidHash == previousBidDepthHash && askHash == previousAskDepthHash) {
            return;
        }

        // Feature 026: attempt BookDelta emission when enabled and the change fits.
        boolean deltaEmitted = false;
        if (deltaEmission != null) {
            deltaEmitted = tryEmitBookDelta(bidCount, askCount);
        }
        if (!deltaEmitted) {
            emitBookChangedFallback(bidCount, askCount);
        }

        // Update previous-state snapshot AFTER emission so the delta diff sees
        // the prior state. Always refresh (whether delta or snapshot was emitted).
        previousBestBid = bestBid;
        previousBestAsk = bestAsk;
        previousBidDepth = bidCount;
        previousAskDepth = askCount;
        previousBidDepthHash = bidHash;
        previousAskDepthHash = askHash;
        System.arraycopy(bidPrices, 0, previousBidPrices, 0, bidCount);
        System.arraycopy(bidQtys,   0, previousBidQtys,   0, bidCount);
        System.arraycopy(askPrices, 0, previousAskPrices, 0, askCount);
        System.arraycopy(askQtys,   0, previousAskQtys,   0, askCount);
    }

    /// Emits a `BookChanged` full snapshot reflecting the current book state,
    /// bypassing the delta-emission path (Feature 026 Rules IMD-09 / IMD-10).
    /// Used for book-clearing events and HALTED/SUSPENDED transitions where
    /// Rule IMD-09 explicitly prescribes a snapshot rather than a delta.
    ///
    /// When `onlyIfChanged` is true, the emit is skipped if the current depth
    /// matches the previous-emit state (avoids seq-number inflation on no-op
    /// EOD cancels — e.g., when no DAY orders were resting). HALTED callers
    /// pass false because Rule IMD-10 requires an unconditional broadcast on
    /// entry to the frozen state.
    ///
    /// Refreshes previous-state tracking so any delta emitted after resume
    /// diffs from this baseline.
    ///
    /// @param onlyIfChanged skip emission if the book has not changed vs. the
    ///        previously-emitted state
    private void emitBookSnapshot(final boolean onlyIfChanged) {
        if (marketDataTransport == null) {
            return;
        }
        int bidCount = matchingEngine.bids().depthSnapshot(MAX_DEPTH, bidPrices, bidQtys);
        int askCount = matchingEngine.asks().depthSnapshot(MAX_DEPTH, askPrices, askQtys);
        long bidHash = depthHash(bidPrices, bidQtys, bidCount);
        long askHash = depthHash(askPrices, askQtys, askCount);

        if (onlyIfChanged
                && bidCount == previousBidDepth
                && askCount == previousAskDepth
                && bidHash == previousBidDepthHash
                && askHash == previousAskDepthHash) {
            return;
        }

        emitBookChangedFallback(bidCount, askCount);

        // Refresh previous-state tracking so any delta emitted after the
        // next book-changing operation diffs from this baseline.
        previousBestBid = bidCount > 0 ? bidPrices[0] : Long.MIN_VALUE;
        previousBestAsk = askCount > 0 ? askPrices[0] : Long.MIN_VALUE;
        previousBidDepth = bidCount;
        previousAskDepth = askCount;
        previousBidDepthHash = bidHash;
        previousAskDepthHash = askHash;
        System.arraycopy(bidPrices, 0, previousBidPrices, 0, bidCount);
        System.arraycopy(bidQtys,   0, previousBidQtys,   0, bidCount);
        System.arraycopy(askPrices, 0, previousAskPrices, 0, askCount);
        System.arraycopy(askQtys,   0, previousAskQtys,   0, askCount);
    }

    /// Emits a `BookChanged` full snapshot via `marketDataTransport`. Used either
    /// as the default path (no delta emission configured) or as a Feature 026
    /// fallback when more than `maxDeltaEntries` levels changed.
    @SuppressWarnings("unchecked")
    private void emitBookChangedFallback(final int bidCount, final int askCount) {
        BookChangedBuffer buf = bookChangedPool.claim();
        if (buf == null) {
            // pool exhausted — skip this update
            return;
        }
        buf.populate(instrumentId,
                bidPrices, bidQtys, bidCount,
                askPrices, askQtys, askCount);
        buf.sequenceNumber(++bookSeqNo);
        LatencyTaps.recordBookChanged(instrumentId, bookSeqNo);

        if (bookChangedLogWriter != null) {
            bookChangedLogWriter.append(buf);
        }

        Transport<BookChangedBuffer, BookChanged> mdTransport =
                (Transport<BookChangedBuffer, BookChanged>) marketDataTransport;
        if (!mdTransport.send(buf)) {
            // Queue full — return buffer to pool and roll back the seq counter
            // so the next successful emission does not skip a number.
            bookChangedPool.release(buf);
            bookSeqNo--;
            return;
        }
        // T-0143 / ADR-033: a successful send transfers buffer ownership into the MD event channel
        // (T-0266: or a cluster member's ClusterMarketData), which returns it to the pool.
    }

    /// Attempts to emit a `BookDelta` describing per-level changes between the
    /// previous and current depth state. Returns `false` if the change exceeds
    /// `maxDeltaEntries` or the pool is exhausted; callers should fall back to a
    /// full `BookChanged` snapshot.
    @SuppressWarnings("unchecked")
    private boolean tryEmitBookDelta(final int bidCount, final int askCount) {
        BookDeltaEmission emission = this.deltaEmission;
        if (emission == null) {
            return false;
        }

        // First pass: count levels changed to decide fallback vs delta.
        int changed = countChangedLevels(
                previousBidPrices, previousBidQtys, previousBidDepth < 0 ? 0 : previousBidDepth,
                bidPrices, bidQtys, bidCount, /*side=*/0)
              + countChangedLevels(
                previousAskPrices, previousAskQtys, previousAskDepth < 0 ? 0 : previousAskDepth,
                askPrices, askQtys, askCount, /*side=*/1);

        if (changed == 0) {
            // No per-level diff (best-bid/ask or depth changed but no level ops).
            // Fall through to snapshot emission.
            return false;
        }
        if (changed > emission.maxDeltaEntries()) {
            return false;
        }

        MutableBookDelta delta = emission.pool().claim();
        if (delta == null) {
            // pool exhausted — fall back to snapshot
            return false;
        }

        delta.setInstrumentId(instrumentId);
        delta.setSequenceNumber(++bookSeqNo);
        LatencyTaps.recordBookChanged(instrumentId, bookSeqNo);

        appendDeltaEntries(delta, /*side=*/0,
                previousBidPrices, previousBidQtys, previousBidDepth < 0 ? 0 : previousBidDepth,
                bidPrices, bidQtys, bidCount);
        appendDeltaEntries(delta, /*side=*/1,
                previousAskPrices, previousAskQtys, previousAskDepth < 0 ? 0 : previousAskDepth,
                askPrices, askQtys, askCount);

        Transport<MutableBookDelta, BookDelta> dTransport =
                (Transport<MutableBookDelta, BookDelta>) emission.transport();
        if (!dTransport.send(delta)) {
            emission.pool().release(delta);
            bookSeqNo--;
            return false;
        }
        // T-0143 / ADR-033: ownership of the delta buffer transferred to
        // the MD event channel on successful send; fan-out happens on the
        // MD event pump thread.
        return true;
    }

    /// Counts per-level changes between two sorted depth arrays. `side` 0 = bid
    /// (descending price), 1 = ask (ascending price).
    private static int countChangedLevels(final long[] prevPrices, final long[] prevQtys, final int prevCount,
                                          final long[] currPrices, final long[] currQtys, final int currCount,
                                          final int side) {
        int i = 0;
        int j = 0;
        int changes = 0;
        while (i < prevCount && j < currCount) {
            long pp = prevPrices[i];
            long cp = currPrices[j];
            if (pp == cp) {
                if (prevQtys[i] != currQtys[j]) {
                    changes++;
                }
                i++;
                j++;
            } else if (priceIsBefore(pp, cp, side)) {
                // prev level not present in curr → DELETE
                changes++;
                i++;
            } else {
                // curr level not present in prev → ADD
                changes++;
                j++;
            }
        }
        changes += (prevCount - i) + (currCount - j);
        return changes;
    }

    /// Appends per-level delta entries for one side to `delta`.
    private static void appendDeltaEntries(final MutableBookDelta delta, final int side,
                                           final long[] prevPrices, final long[] prevQtys, final int prevCount,
                                           final long[] currPrices, final long[] currQtys, final int currCount) {
        int i = 0;
        int j = 0;
        while (i < prevCount && j < currCount) {
            long pp = prevPrices[i];
            long cp = currPrices[j];
            if (pp == cp) {
                if (prevQtys[i] != currQtys[j]) {
                    delta.appendEntry(side, UpdateAction.MODIFY, cp, currQtys[j], 0);
                }
                i++;
                j++;
            } else if (priceIsBefore(pp, cp, side)) {
                delta.appendEntry(side, UpdateAction.DELETE, pp, 0L, 0);
                i++;
            } else {
                delta.appendEntry(side, UpdateAction.ADD, cp, currQtys[j], 0);
                j++;
            }
        }
        while (i < prevCount) {
            delta.appendEntry(side, UpdateAction.DELETE, prevPrices[i], 0L, 0);
            i++;
        }
        while (j < currCount) {
            delta.appendEntry(side, UpdateAction.ADD, currPrices[j], currQtys[j], 0);
            j++;
        }
    }

    /// Returns true when `a` sorts earlier than `b` given a side's ordering
    /// (bid descending, ask ascending).
    private static boolean priceIsBefore(final long a, final long b, final int side) {
        return side == 0 ? a > b : a < b;
    }

    private static long depthHash(final long[] prices, final long[] qtys, final int count) {
        long h = 1L;
        for (int i = 0; i < count; i++) {
            h = h * 31 + prices[i];
            h = h * 31 + qtys[i];
        }
        return h;
    }

    void routeEvent(final MatchingEvent event) {
        if (leaseManager != null && !leaseManager.isHeld()) {
            // standby — discard
            return;
        }

        // During recovery replay on the main thread, skip event-log writes and
        // session delivery. The appender must be first used on the matching thread.
        if (recoveryMode) {
            return;
        }

        router.route(event);
    }

    /// T-0219 — Reports that a cancel or cancel/replace request was refused. The order the
    /// request named is untouched; the event carries the request's type and the reason so the
    /// session answers with a cancel reject instead of treating the order as rejected.
    private void emitRefusedEvent(final MatchingCommand command, final RefusalReason reason) {
        syntheticEvent.reset();
        syntheticEvent.eventType(1)
                      .orderId(command.orderId())
                      .execType(ExecType.REJECTED.wireValue())
                      .fillPrice(0).fillQuantity(0)
                      .leavesQuantity(0).cumulativeQuantity(0)
                      .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0)
                      .clOrdId(command.clOrdId())
                      .refusal(command.commandType(), reason.wireValue());
        routeEvent(syntheticEvent);
    }

    private void emitRejectedEvent(final MatchingCommand command) {
        syntheticEvent.reset();
        syntheticEvent.eventType(1)
                      .orderId(command.orderId())
                      .execType(ExecType.REJECTED.wireValue())
                      .fillPrice(0).fillQuantity(0)
                      .leavesQuantity(command.quantity()).cumulativeQuantity(0)
                      .eventSeqNo(0).receiptTimestampNs(0).executionTimestampNs(0)
                      .clOrdId(command.clOrdId());
        routeEvent(syntheticEvent);
    }

    /// Routes a bust/correction event to the appropriate session transport.
    /// Called by `AdminCommandProcessor` after processing a bust or correction command.
    void routeBustCorrectionEvent(final MatchingEvent event) {
        routeEvent(event);
    }

    /// Test-facing delegate for `PegSupport.computeEffectivePrice`. Kept on
    /// `InstrumentProcessor` so existing peg unit tests (`PegEffectivePriceTest`,
    /// `PegCancelReplaceTest`, `PegRepricePassTest`) continue to call
    /// `processor.computeEffectivePrice(...)`. Package-private — production
    /// callers go through `PegSupport` directly.
    long computeEffectivePrice(final OrderState state, final long bestBid, final long bestAsk) {
        return PegSupport.computeEffectivePrice(this, state, bestBid, bestAsk);
    }
}

