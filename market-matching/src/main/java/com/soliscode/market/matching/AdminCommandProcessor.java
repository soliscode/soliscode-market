/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.BustEventListener;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.Side;
import com.soliscode.market.api.TradingState;

/// Applies sequenced admin commands arriving via `InstrumentRouter`.
///
/// Handles instrument state transitions (`InstrumentStateStore.transition()`) and
/// kill-switch commands (`OrderManager.cancelAllForSession/Firm/Account()`).
/// Runs on thread 0 by convention (the admin-routing matching thread).
///
/// Thread safety: NOT thread-safe. Called exclusively from the matching thread (thread 0).
public final class AdminCommandProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(AdminCommandProcessor.class);

    // T-0202: per-instrument processors and their state. Null when built from the legacy arrays.
    private final @Nullable MatchingInstruments instruments;
    // Legacy lookup (tests): indexed by instrumentId
    private final InstrumentStateStore[] stateStores;
    // Legacy lookup (tests): all processors for kill-switch fan-out
    private final InstrumentProcessor[]  processors;

    // Feature 022: fill index and pool for bust/correction
    private final Long2ObjectHashMap<FillEntry> fillIndex;
    private final @Nullable FillEntryPool fillEntryPool;
    /// T-0271: the indexed fills' ids, oldest first (stale ids of fills since busted are skipped).
    private final long[] fillOrder;
    private int fillOrderHead;
    private int fillOrderSize;
    /// T-0271: fills that left the index for newer ones, never to be bustable.
    private long evicted;

    // Runtime config provider for UPDATE_CONFIG commands
    private final @Nullable ConfigProvider configProvider;

    // ADR 041 (T-0092): off while a shard applies another shard's commands to an instrument moving
    // here: those fills belong to the other shard, where they stay bustable.
    private boolean recording = true;

    // Feature 022 × 029: listener fired after post-settlement busts (set by market-app)
    private @Nullable BustEventListener bustEventListener;

    // Pre-allocated event for bust/correction emission
    private final ClobMatchingEngine.MutableMatchingEventImpl bustEvent;

    /// Creates an admin command processor with all dependencies.
    ///
    /// @param stateStoresArg per-instrument state stores; index == instrumentId
    /// @param processorsArg all instrument processors (for kill-switch fan-out)
    /// @param fillEntryPoolArg pool for fill entries; null if disabled
    /// @param fillIndexCapacity capacity for the fill index; 0 to disable
    /// @param configProviderArg runtime config provider; null if config updates disabled
    public AdminCommandProcessor(final InstrumentStateStore[] stateStoresArg,
                                  final InstrumentProcessor[] processorsArg,
                                  final @Nullable FillEntryPool fillEntryPoolArg,
                                  final int fillIndexCapacity,
                                  final @Nullable ConfigProvider configProviderArg) {
        this(null, stateStoresArg, processorsArg, fillEntryPoolArg, fillIndexCapacity, configProviderArg);
    }

    /// T-0202 production constructor: instrument state is looked up per instrument in `instrumentsArg`.
    ///
    /// @param instrumentsArg the per-instrument processors
    /// @param fillEntryPoolArg pool for fill entries; null if disabled
    /// @param fillIndexCapacity capacity for the fill index; 0 to disable
    /// @param configProviderArg runtime config provider; null if config updates disabled
    public AdminCommandProcessor(final MatchingInstruments instrumentsArg,
                                  final @Nullable FillEntryPool fillEntryPoolArg,
                                  final int fillIndexCapacity,
                                  final @Nullable ConfigProvider configProviderArg) {
        this(instrumentsArg, new InstrumentStateStore[0], new InstrumentProcessor[0],
             fillEntryPoolArg, fillIndexCapacity, configProviderArg);
    }

    private AdminCommandProcessor(final @Nullable MatchingInstruments instrumentsArg,
                                  final InstrumentStateStore[] stateStoresArg,
                                  final InstrumentProcessor[] processorsArg,
                                  final @Nullable FillEntryPool fillEntryPoolArg,
                                  final int fillIndexCapacity,
                                  final @Nullable ConfigProvider configProviderArg) {
        this.instruments    = instrumentsArg;
        this.stateStores    = stateStoresArg;
        this.processors     = processorsArg;
        this.fillEntryPool  = fillEntryPoolArg;
        this.fillIndex      = new Long2ObjectHashMap<>(Math.max(fillIndexCapacity, 16), 0.6f);
        this.fillOrder      = new long[fillEntryPoolArg != null ? 2 * fillEntryPoolArg.capacity() : 1];
        this.configProvider = configProviderArg;
        this.bustEvent      = new ClobMatchingEngine.MutableMatchingEventImpl();
    }

    /// Backward-compatible constructor for bust/correction without config updates.
    ///
    /// @param stateStoresArg per-instrument state stores; index == instrumentId
    /// @param processorsArg all instrument processors (for kill-switch fan-out)
    /// @param fillEntryPoolArg pool for fill entries; null if disabled
    /// @param fillIndexCapacity capacity for the fill index; 0 to disable
    public AdminCommandProcessor(final InstrumentStateStore[] stateStoresArg,
                                  final InstrumentProcessor[] processorsArg,
                                  final @Nullable FillEntryPool fillEntryPoolArg,
                                  final int fillIndexCapacity) {
        this(stateStoresArg, processorsArg, fillEntryPoolArg, fillIndexCapacity, null);
    }

    /// Backward-compatible constructor for code that does not use
    /// bust/correction or config updates.
    ///
    /// @param stateStoresArg per-instrument state stores; index == instrumentId
    /// @param processorsArg all instrument processors (for kill-switch fan-out)
    public AdminCommandProcessor(final InstrumentStateStore[] stateStoresArg,
                                  final InstrumentProcessor[] processorsArg) {
        this(stateStoresArg, processorsArg, null, 0, null);
    }

    /// Processes a sequenced admin command. Called by `InstrumentRouter` after the
    /// command has been read from the sequencer log.
    ///
    /// @param seqNo the sequence number assigned to this command
    /// @param command the decoded admin command
    public void onCommand(final long seqNo, final AdminCommand command) {
        int type = command.commandType();
        AdminCommandType cmdType;
        try {
            cmdType = resolveType(type);
        } catch (final IllegalArgumentException e) {
            LOG.warn("AdminCommandProcessor: unknown command type {}", type);
            return;
        }

        if (cmdType.isKillSwitch()) {
            handleKillSwitch(command, cmdType);
            return;
        }

        // Runtime config update
        if (cmdType == AdminCommandType.UPDATE_CONFIG) {
            handleUpdateConfig(command);
            return;
        }

        // Feature 022: bust/correction
        if (cmdType == AdminCommandType.BUST_TRADE) {
            handleBust(command, seqNo);
            return;
        }
        if (cmdType == AdminCommandType.CORRECT_TRADE) {
            handleCorrect(command, seqNo);
            return;
        }

        // Instrument state transitions (types 1–6)
        int instrumentId = command.instrumentId();
        TradingState targetState = resolveTargetState(command, cmdType);
        if (targetState == null) {
            LOG.warn("AdminCommandProcessor: cannot resolve target state for type {}", type);
            return;
        }

        if (instrumentId == -1) {
            transitionAll(targetState);
            return;
        }
        transitionOne(instrumentId, targetState);
    }

    /// Applies an admin state transition to every instrument.
    private void transitionAll(final TradingState targetState) {
        MatchingInstruments registry = instruments;
        if (registry != null) {
            for (final InstrumentProcessor processor : registry.all()) {
                processor.handleStateTransition(targetState, AuctionSubPhase.NONE);
            }
            return;
        }
        for (int i = 0; i < stateStores.length; i++) {
            InstrumentStateStore store = stateStores[i];
            if (store != null) {
                store.transition(i, targetState);
            }
        }
    }

    /// Applies an admin state transition to one instrument.
    private void transitionOne(final int instrumentId, final TradingState targetState) {
        // T-0213: with a processor to hand, the transition goes through it, so the matching gate
        // follows the state and a crossed book is uncrossed before matching is switched on.
        MatchingInstruments registry = instruments;
        InstrumentProcessor processor = registry == null ? null : registry.processor(instrumentId);
        if (processor != null) {
            processor.handleStateTransition(targetState, AuctionSubPhase.NONE);
            return;
        }
        InstrumentStateStore store = stateStore(instrumentId);
        if (store != null) {
            store.transition(instrumentId, targetState);
        } else {
            LOG.warn("AdminCommandProcessor: no matching state for instrumentId {}", instrumentId);
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void handleUpdateConfig(final AdminCommand command) {
        if (configProvider == null) {
            LOG.warn("UPDATE_CONFIG received but no ConfigProvider is configured");
            return;
        }
        String key = command.configKey();
        if (key == null || key.isEmpty()) {
            LOG.warn("UPDATE_CONFIG received with empty config key");
            return;
        }
        long value = command.parameter();
        configProvider.set(key, value);
        LOG.info("Config updated via admin command: {} = {}", key, value);
    }

    private @Nullable InstrumentStateStore stateStore(final int instrumentId) {
        MatchingInstruments registry = instruments;
        if (registry != null) {
            return registry.stateStore(instrumentId);
        }
        return instrumentId >= 0 && instrumentId < stateStores.length ? stateStores[instrumentId] : null;
    }

    private InstrumentProcessor[] processors() {
        MatchingInstruments registry = instruments;
        return registry != null ? registry.all() : processors;
    }

    private void handleKillSwitch(final AdminCommand command, final AdminCommandType cmdType) {
        for (final InstrumentProcessor processor : processors()) {
            if (processor == null) {
                continue;
            }
            if (cmdType == AdminCommandType.KILL_SWITCH_SESSION) {
                processor.onKillSwitchSession(command.sessionId());
            } else if (cmdType == AdminCommandType.KILL_SWITCH_FIRM) {
                processor.onKillSwitchFirm(command.firmId());
            } else if (cmdType == AdminCommandType.KILL_SWITCH_ACCOUNT) {
                processor.onKillSwitchAccount(command.accountId());
            }
        }
    }

    @SuppressWarnings("UnusedVariable") // command kept for future per-command state lookup
    private @Nullable TradingState resolveTargetState(final AdminCommand command, final AdminCommandType cmdType) {
        return switch (cmdType) {
            case HALT_INSTRUMENT          -> TradingState.HALTED;
            case RESUME_INSTRUMENT        -> TradingState.CONTINUOUS;
            case RESUME_INSTRUMENT_AUCTION -> TradingState.OPENING_AUCTION;
            case SUSPEND_INSTRUMENT       -> TradingState.SUSPENDED;
            case UNSUSPEND_INSTRUMENT     -> TradingState.CONTINUOUS;
            case TRIGGER_INTRADAY_AUCTION -> TradingState.INTRADAY_AUCTION;
            default                       -> null;
        };
    }

    private static AdminCommandType resolveType(final int wireValue) {
        for (final AdminCommandType t : AdminCommandType.values()) {
            if (t.wireValue()
                    == wireValue) {
                return t;
            }
        }
        throw new IllegalArgumentException("Unknown AdminCommandType wire value: " + wireValue);
    }

    // -------------------------------------------------------------------------
    // Feature 022: Fill index management
    // -------------------------------------------------------------------------

    /// Records a fill in the fill index. Called by InstrumentProcessor after each fill.
    ///
    /// @param fillId unique fill identity
    /// @param buyOrderId buy-side order ID
    /// @param sellOrderId sell-side order ID
    /// @param fillPrice fill price (fixed-point x 10,000)
    /// @param fillQty fill quantity
    public void recordFill(final long fillId, final long buyOrderId, final long sellOrderId,
                           final long fillPrice, final long fillQty) {
        recordFill(fillId, buyOrderId, sellOrderId, fillPrice, fillQty, 0, 0, 0, 0, 0);
    }

    /// Records a fill in the fill index, with its instrument and the accounts of its two orders
    /// (T-0271: its bust or correction events carry them). The index is the bust window: when its
    /// pool is empty, the oldest fill leaves it for this one and is no longer bustable.
    ///
    /// @param fillId unique fill identity
    /// @param buyOrderId buy-side order ID
    /// @param sellOrderId sell-side order ID
    /// @param fillPrice fill price (fixed-point x 10,000)
    /// @param fillQty fill quantity
    /// @param instrumentId the fill's instrument
    /// @param buyAccountId the buying order's account
    /// @param sellAccountId the selling order's account
    /// @param buySessionId the buying order's session (T-0522)
    /// @param sellSessionId the selling order's session (T-0522)
    public void recordFill(final long fillId, final long buyOrderId, final long sellOrderId,
                           final long fillPrice, final long fillQty, final int instrumentId,
                           final int buyAccountId, final int sellAccountId, final int buySessionId,
                           final int sellSessionId) {
        FillEntryPool pool = fillEntryPool;
        if (pool == null || !recording) {
            // bust/correction not enabled
            return;
        }
        FillEntry entry = pool.claim();
        if (entry == null && evictOldest(pool)) {
            entry = pool.claim();
        }
        if (entry == null) {
            return; // a pool of no capacity: nothing is bustable
        }
        entry.fillId(fillId);
        entry.buyOrderId(buyOrderId);
        entry.sellOrderId(sellOrderId);
        entry.fillPrice(fillPrice);
        entry.fillQty(fillQty);
        entry.busted(false);
        entry.attribution(instrumentId, buyAccountId, sellAccountId);
        entry.sessions(buySessionId, sellSessionId);
        fillIndex.put(fillId, entry);
        remember(fillId, pool);
    }

    /// T-0271: fills that left the bust window for newer ones.
    ///
    /// @return the count
    public long evictedFills() {
        return evicted;
    }

    private void remember(final long fillId, final FillEntryPool pool) {
        if (fillOrderSize == fillOrder.length) {
            evictOldest(pool); // the ring holds stale ids too: make room
            if (fillOrderSize == fillOrder.length) {
                fillOrderHead = (fillOrderHead + 1) % fillOrder.length;
                fillOrderSize--;
            }
        }
        fillOrder[(fillOrderHead + fillOrderSize) % fillOrder.length] = fillId;
        fillOrderSize++;
    }

    /// Takes the oldest fill out of the index, its entry back to the pool.
    private boolean evictOldest(final FillEntryPool pool) {
        while (fillOrderSize > 0) {
            long fillId = fillOrder[fillOrderHead];
            fillOrderHead = (fillOrderHead + 1) % fillOrder.length;
            fillOrderSize--;
            FillEntry entry = fillIndex.remove(fillId);
            if (entry == null) {
                continue; // busted or corrected since
            }
            pool.release(entry);
            evicted++;
            if (evicted == 1L) {
                LOG.warn("Bust window full: from now on each new fill makes the oldest one unbustable (the window "
                        + "holds the last {} fills of this shard: market.matching.order-state-pool-size)",
                        pool.capacity());
            } else if (evicted % 1_000_000L == 0L) {
                LOG.info("Bust window: {} fills have left it since start", evicted);
            }
            return true;
        }
        return false;
    }

    /// Returns the fill index for read access (used by InstrumentProcessor).
    ///
    /// @return the fill index map keyed by fill ID
    public Long2ObjectHashMap<FillEntry> fillIndex() {
        return fillIndex;
    }

    /// T-0210: writes the bustable-fill index to a venue snapshot (ascending fill id).
    ///
    /// @param out the snapshot
    void writeFillIndex(final SnapshotBuffer out) {
        long[] ids = new long[fillIndex.size()];
        int n = 0;
        for (Long2ObjectHashMap<FillEntry>.KeyIterator it = fillIndex.keySet().iterator(); it.hasNext();) {
            ids[n++] = it.nextLong();
        }
        Arrays.sort(ids, 0, n);
        out.putInt(n);
        for (int i = 0; i < n; i++) {
            FillEntry entry = fillIndex.get(ids[i]);
            out.putLong(entry.fillId()).putLong(entry.buyOrderId()).putLong(entry.sellOrderId())
                    .putLong(entry.fillPrice()).putLong(entry.fillQty()).putBoolean(entry.busted());
            // T-0271 (venue snapshot version 2)
            out.putInt(entry.instrumentId()).putInt(entry.buyAccountId()).putInt(entry.sellAccountId());
            // T-0522 (venue snapshot version 4)
            out.putInt(entry.buySessionId()).putInt(entry.sellSessionId());
        }
    }

    /// T-0210: restores the index written by [#writeFillIndex] into this (empty) index, so fills
    /// from before the snapshot stay bustable.
    ///
    /// @param in the snapshot
    void restoreFillIndex(final SnapshotBuffer in) {
        restoreFillIndex(in, VenueSnapshots.VERSION);
    }

    /// As [#restoreFillIndex(SnapshotBuffer)], from a snapshot of the given format version (1
    /// has no instruments and accounts).
    ///
    /// @param in the snapshot
    /// @param version the snapshot's format version
    void restoreFillIndex(final SnapshotBuffer in, final int version) {
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            long fillId = in.getLong();
            long buyOrderId = in.getLong();
            long sellOrderId = in.getLong();
            long fillPrice = in.getLong();
            long fillQty = in.getLong();
            boolean busted = in.getBoolean();
            int instrumentId = version >= 2 ? in.getInt() : 0;
            int buyAccountId = version >= 2 ? in.getInt() : 0;
            int sellAccountId = version >= 2 ? in.getInt() : 0;
            int buySessionId = version >= 4 ? in.getInt() : 0;
            int sellSessionId = version >= 4 ? in.getInt() : 0;
            recordFill(fillId, buyOrderId, sellOrderId, fillPrice, fillQty, instrumentId, buyAccountId,
                    sellAccountId, buySessionId, sellSessionId);
            FillEntry entry = fillIndex.get(fillId);
            if (entry != null) {
                entry.busted(busted);
            }
        }
    }

    /// ADR 041 (T-0092): whether fills are added to the bustable-fill index. Off while a shard
    /// applies another shard's commands to an instrument moving here: those fills stay bustable on
    /// the shard that made them. Matching thread only.
    ///
    /// @param recordingArg whether to record fills
    public void recordingFills(final boolean recordingArg) {
        this.recording = recordingArg;
    }

    /// Sets the post-settlement bust listener. Called by market-app wiring after EOD beans load.
    ///
    /// @param listener listener to fire when a fill is busted post-settlement; null disables
    public void setBustEventListener(final @Nullable BustEventListener listener) {
        this.bustEventListener = listener;
    }

    // -------------------------------------------------------------------------
    // Feature 022: Bust handling
    // -------------------------------------------------------------------------

    private void handleBust(final AdminCommand command, final long seqNo) {
        long fillId = command.fillId();
        FillEntry entry = fillIndex.get(fillId);
        if (entry == null || entry.busted()) {
            LOG.warn("bust-correction.late-failure fillId={} commandType=BUST_TRADE seqNo={}",
                     fillId, seqNo);
            return;
        }

        // Mark as busted and emit events for both sides
        entry.busted(true);
        long buyOrderId = entry.buyOrderId();
        long sellOrderId = entry.sellOrderId();
        long originalFillPrice = entry.fillPrice();
        long originalFillQty = entry.fillQty();
        int instrumentId = entry.instrumentId();
        int buyAccountId = entry.buyAccountId();
        int sellAccountId = entry.sellAccountId();
        int buySessionId = entry.buySessionId();
        int sellSessionId = entry.sellSessionId();

        // Remove from index and release to pool
        fillIndex.remove(fillId);
        if (fillEntryPool != null) {
            fillEntryPool.release(entry);
        }

        // Emit BustCancel event for buy-side order
        emitBustCorrectionEvent(buyOrderId, originalFillPrice, originalFillQty,
                                fillId, ExecType.BUST_CANCEL.wireValue(), instrumentId,
                                Side.BUY.wireValue(), buyAccountId, buySessionId);

        // Emit BustCancel event for sell-side order
        emitBustCorrectionEvent(sellOrderId, originalFillPrice, originalFillQty,
                                fillId, ExecType.BUST_CANCEL.wireValue(), instrumentId,
                                Side.SELL.wireValue(), sellAccountId, sellSessionId);

        if (bustEventListener != null) {
            bustEventListener.onBustedFill(fillId, originalFillPrice, originalFillQty);
        }
    }

    // -------------------------------------------------------------------------
    // Feature 022: Correction handling
    // -------------------------------------------------------------------------

    private void handleCorrect(final AdminCommand command, final long seqNo) {
        long fillId = command.fillId();
        FillEntry entry = fillIndex.get(fillId);
        if (entry == null || entry.busted()) {
            LOG.warn("bust-correction.late-failure fillId={} commandType=CORRECT_TRADE seqNo={}",
                     fillId, seqNo);
            return;
        }

        long correctedPrice = command.correctedPrice() > 0 ? command.correctedPrice() : entry.fillPrice();
        long correctedQty = command.correctedQty() > 0 ? command.correctedQty() : entry.fillQty();

        long buyOrderId = entry.buyOrderId();
        long sellOrderId = entry.sellOrderId();
        int instrumentId = entry.instrumentId();
        int buyAccountId = entry.buyAccountId();
        int sellAccountId = entry.sellAccountId();
        int buySessionId = entry.buySessionId();
        int sellSessionId = entry.sellSessionId();

        // Mark original as busted
        entry.busted(true);
        fillIndex.remove(fillId);

        // Record corrected fill with a derived fillId
        long correctedFillId = correctedFillId(fillId);
        FillEntryPool pool = fillEntryPool;
        if (pool != null) {
            // Reuse the entry for the corrected fill
            entry.fillId(correctedFillId);
            entry.fillPrice(correctedPrice);
            entry.fillQty(correctedQty);
            entry.busted(false);
            fillIndex.put(correctedFillId, entry);
            remember(correctedFillId, pool);
        }

        // Emit BustCorrect event for buy-side order
        emitBustCorrectionEvent(buyOrderId, correctedPrice, correctedQty,
                                fillId, ExecType.BUST_CORRECT.wireValue(), instrumentId,
                                Side.BUY.wireValue(), buyAccountId, buySessionId);

        // Emit BustCorrect event for sell-side order
        emitBustCorrectionEvent(sellOrderId, correctedPrice, correctedQty,
                                fillId, ExecType.BUST_CORRECT.wireValue(), instrumentId,
                                Side.SELL.wireValue(), sellAccountId, sellSessionId);
    }

    /// The id a fill is known by once it has been corrected: a later bust or correction of the
    /// corrected fill names this id. The correction's own events carry the id before it.
    ///
    /// @param fillId the fill's id before the correction
    /// @return its id after
    public static long correctedFillId(final long fillId) {
        return fillId ^ 0x8000_0000_0000_0000L;
    }

    /// ADR 041: the time of a bust or correction, from the instruments' [MatchingClock].
    private long now() {
        MatchingInstruments registry = instruments;
        return registry != null ? registry.clock().nanos() : System.nanoTime();
    }

    private void emitBustCorrectionEvent(final long orderId, final long fillPrice, final long fillQty,
                                          final long fillId, final int execType, final int instrumentId,
                                          final int side, final int accountId, final int sessionId) {
        bustEvent.reset();
        bustEvent.eventType(1)
                 .orderId(orderId)
                 .execType(execType)
                 .fillPrice(fillPrice)
                 .fillQuantity(fillQty)
                 .leavesQuantity(0)
                 .cumulativeQuantity(0)
                 .eventSeqNo(0)
                 // fillId carried via fillId() so DuplicateEventFilter is not triggered
                 .fillId(fillId)
                 .receiptTimestampNs(0)
                 .executionTimestampNs(now())
                 .clOrdId("")
                 .attribution(instrumentId, side, accountId) // T-0271
                 .sessionId(sessionId); // T-0522: the order is usually closed by now

        // Route the event once, through any processor: routing only writes the event log or the
        // journal, from which each gateway takes its own sessions' events. T-0202: with one
        // processor per instrument, routing through every processor would deliver one copy per
        // instrument.
        for (final InstrumentProcessor processor : processors()) {
            if (processor != null) {
                processor.routeBustCorrectionEvent(bustEvent);
                return;
            }
        }
    }
}
