/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.function.Consumer;

import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;

/// The per-instrument `InstrumentProcessor`s of the matching layer, and the one place that decides
/// which of them a sequenced command reaches (T-0202).
///
/// Every instrument gets its own processor, and so its own order book, trading state, stops,
/// auctions and pegs. [#dispatch] sends a command to the processor of its `instrumentId`, or to
/// every processor for the fan-out commands (`CANCEL_ALL`, `CANCEL_ALL_DAY`, `KILL_SWITCH_*`,
/// `KILL_SWITCH_RELEASE`, `BREACH_LEVEL`, `RESET`, and `STATE_TRANSITION` for instrument −1). A
/// kill switch or release is acknowledged once, with a `KILL_SWITCH_ACK` on the event log (T-0190),
/// and a breach level with a `BREACH_LEVEL_ACK` (T-0587). A
/// processor is created on first sight of an instrument, through the
/// [InstrumentProcessorFactory], so instruments created at runtime trade
/// in their own book too. The live shard loop (`MatchingShard`) and recovery replay
/// (`InstrumentRouter`) both dispatch through here, so they apply identical routing.
///
/// [#dispatch] also tracks the highest sequence number routed, which is the shard's sequence: the
/// live loop numbers each new command one past it, continuing after a recovery replay.
///
/// ADR 041 (T-0092): an instrument moving between shards is, on the target, a **shadow** until the
/// move completes: it receives only the source's commands ([#dispatchTo]), not this shard's
/// venue-wide ones, and [#dispatch] refuses commands addressed to it. On the source it is
/// **retired** at the fence ([#retire]): its processor leaves the registry and is not created
/// again on sight.
///
/// Thread safety: [#dispatch], [#getOrCreate] and [#setRecoveryMode] are called by one thread at a
/// time — the recovery thread before the matching thread starts, then the matching thread. Readers
/// on other threads ([#processor], [#all]) see a consistent snapshot through the volatile arrays.
public final class MatchingInstruments {

    /// T-0238: `quantity` of a `CANCEL_ALL_DAY` that cancels the Day orders of one instrument, the
    /// one in `instrumentId`. With any other value the command reaches every instrument.
    public static final long ONE_INSTRUMENT = 1L;

    private static final Logger LOG = LoggerFactory.getLogger(MatchingInstruments.class);

    private static final int INITIAL_CAPACITY = 64;

    private final InstrumentProcessorFactory factory;

    /// Indexed by instrumentId; null where no processor exists yet.
    private volatile @Nullable InstrumentProcessor[] byInstrument = new InstrumentProcessor[INITIAL_CAPACITY];
    /// Every processor, in creation order.
    private volatile InstrumentProcessor[] all = new InstrumentProcessor[0];
    /// Every processor but the shadows: the targets of venue-wide commands.
    private volatile InstrumentProcessor[] active = new InstrumentProcessor[0];
    /// ADR 041: instruments arriving from another shard, not yet this shard's.
    private final IntHashSet shadows = new IntHashSet();
    /// ADR 041: instruments that have left for another shard.
    private final IntHashSet retired = new IntHashSet();

    private @Nullable Consumer<InstrumentProcessor> initializer;
    private boolean recoveryMode;
    private @Nullable CommandEventStamp commandEventStamp;
    private boolean started;
    /// T-0209: one fill-id allocator for every instrument (all on the matching thread).
    private final FillIdAllocator fillIds = new FillIdAllocator();
    private volatile long lastSequence;
    /// T-0523 (ADR 061): the `DAY_CLOSED` record, reused (dispatch is single-threaded; routing copies
    /// it).
    private final ClobMatchingEngine.MutableMatchingEventImpl dayClosed =
            new ClobMatchingEngine.MutableMatchingEventImpl();
    /// T-0523 (ADR 061, section 2): the business date this shard has closed.
    private final DayState day = new DayState();
    /// T-0523: where a `DAY_CLOSED` goes instead of the first processor's route, on a matching
    /// cluster (its output, written by the clustered service whether or not the shard has instruments).
    private @Nullable Consumer<MatchingEvent> dayClosedSink;
    /// T-0523: this shard's id, 0 off a cluster; a `DAY_CLOSED` names it in its instrument field.
    private int shardId;
    /// T-0190 / T-0587: the acknowledgement of a kill switch, release or breach level, reused.
    private final ControlAck controlAck = new ControlAck();
    /// ADR 041: the clock every instrument reads (see [MatchingClock]).
    private MatchingClock clock = MatchingClock.system();
    /// ADR 041: the collar set through the command log, if any; applied to new instruments too.
    private @Nullable MarketOrderPriceProtection collarProtection;
    private int collarWidthBps;
    private CollarReference collarReference = CollarReference.LAST_TRADE;

    /// Creates an empty registry.
    ///
    /// @param factoryArg builds the processor for an instrument on first sight
    public MatchingInstruments(final InstrumentProcessorFactory factoryArg) {
        this.factory = factoryArg;
    }

    /// Creates a registry over already-built processors, without a factory: a command for any other
    /// instrument is dropped with a warning. For tests and tools.
    ///
    /// @param processors processors, one per instrument
    /// @return the registry
    public static MatchingInstruments of(final InstrumentProcessor... processors) {
        MatchingInstruments instruments = new MatchingInstruments(instrumentId -> null);
        for (final InstrumentProcessor processor : processors) {
            instruments.register(processor);
        }
        return instruments;
    }

    /// Sets a hook run on every processor — the existing ones now, each new one when created —
    /// e.g. to wire listeners that are only available after the registry is built.
    ///
    /// @param initializerArg the hook
    public void setInitializer(final Consumer<InstrumentProcessor> initializerArg) {
        Consumer<InstrumentProcessor> previous = this.initializer;
        this.initializer = previous == null ? initializerArg : previous.andThen(initializerArg);
        for (final InstrumentProcessor processor : all) {
            initializerArg.accept(processor);
        }
    }

    /// T-0092 — this process has acquired the matching lease: every instrument is promoted on its
    /// matching thread at its next command or idle poll (it announces its state, and submits stops
    /// triggered while it was standby). Called from the lease's heartbeat thread.
    public void promoteAll() {
        for (final InstrumentProcessor processor : all) {
            processor.setPromotionPending();
        }
    }

    /// ADR 041: sets the clock every instrument, existing and future, reads for its decisions and
    /// timestamps. In an Aeron Cluster it is the log timestamp of the message being applied.
    ///
    /// @param clockArg the clock
    public void setClock(final MatchingClock clockArg) {
        this.clock = clockArg;
        for (final InstrumentProcessor processor : all) {
            processor.matchingEngine.setClock(clockArg);
        }
    }

    /// ADR 041: applies a market-order collar change to every instrument, and to every instrument
    /// created later. Called on the matching thread, from a command in the log, in place of the
    /// config thread's `CollarConfigReloader`, so that every replica changes it at the same command.
    ///
    /// @param protection the price-protection mode
    /// @param widthBps the collar width in basis points
    /// @param reference the collar reference
    public void updateCollar(final MarketOrderPriceProtection protection, final int widthBps,
            final CollarReference reference) {
        this.collarProtection = protection;
        this.collarWidthBps = widthBps;
        this.collarReference = reference;
        for (final InstrumentProcessor processor : all) {
            processor.matchingEngine.updateCollar(protection, widthBps, reference);
        }
    }

    /// The clock the instruments read.
    ///
    /// @return the clock
    public MatchingClock clock() {
        return clock;
    }

    /// Returns the processor of `instrumentId`, if one exists.
    ///
    /// @param instrumentId the instrument
    /// @return the processor, or `null`
    public @Nullable InstrumentProcessor processor(final int instrumentId) {
        @Nullable InstrumentProcessor[] table = byInstrument;
        return instrumentId >= 0 && instrumentId < table.length ? table[instrumentId] : null;
    }

    /// The trading state the matching layer holds for `instrumentId` (T-0244): the state of its
    /// state store, which is what the transition table is checked against and what a snapshot
    /// records. For tests and diagnostics; read from another thread it may be a moment old.
    ///
    /// @param instrumentId the instrument
    /// @return the state, or `null` if the instrument has no processor
    public @Nullable TradingState tradingState(final int instrumentId) {
        InstrumentProcessor processor = processor(instrumentId);
        return processor == null ? null : processor.stateStore().getState();
    }

    /// Returns the processor of `instrumentId`, creating it through the factory on first sight.
    ///
    /// @param instrumentId the instrument (≥ 0)
    /// @return the processor, or `null` if the factory declines the instrument
    public @Nullable InstrumentProcessor getOrCreate(final int instrumentId) {
        InstrumentProcessor existing = processor(instrumentId);
        if (existing != null || instrumentId < 0 || retired.contains(instrumentId)) {
            return existing;
        }
        InstrumentProcessor created = factory.create(instrumentId);
        if (created == null) {
            return null;
        }
        register(created);
        LOG.info("Matching processor created for instrument {}", instrumentId);
        if (started) {
            created.announceState(); // T-0206: an instrument first seen after start
        }
        return created;
    }

    /// T-0206: called by the matching thread when it starts, after recovery: each processor
    /// announces its current state ([InstrumentProcessor#announceState]), as does every processor
    /// created from now on.
    public void start() {
        started = true;
        for (final InstrumentProcessor processor : all) {
            processor.announceState();
        }
    }

    /// T-0266: each of this shard's instruments (not a migration's shadow, nor one that has left)
    /// writes its book and trading state as market data ([InstrumentProcessor#refreshMarketData]), in
    /// instrument order, so that every member of a matching cluster writes the same records.
    public void refreshMarketData() {
        @Nullable InstrumentProcessor[] table = byInstrument;
        for (int id = 0; id < table.length; id++) {
            InstrumentProcessor processor = table[id];
            if (processor != null && !shadows.contains(id) && !retired.contains(id)) {
                processor.refreshMarketData();
            }
        }
    }

    /// Returns every processor.
    ///
    /// @return a snapshot array; do not modify
    public InstrumentProcessor[] all() {
        return all;
    }

    /// Returns the trading state of `instrumentId`, if its processor exists.
    ///
    /// @param instrumentId the instrument
    /// @return the state store, or `null`
    public @Nullable InstrumentStateStore stateStore(final int instrumentId) {
        InstrumentProcessor processor = processor(instrumentId);
        return processor == null ? null : processor.stateStore();
    }

    /// T-0210: records that the registry was restored from a venue snapshot taken at `seqNo`, so
    /// sequencing continues after it.
    ///
    /// @param seqNo the snapshot's sequence number
    void restoredTo(final long seqNo) {
        if (seqNo > lastSequence) {
            lastSequence = seqNo;
        }
    }

    /// Returns the highest sequence number dispatched so far (0 before any).
    ///
    /// @return the last sequence number
    public long lastSequence() {
        return lastSequence;
    }

    /// T-0404: marks the event-log records each command writes with the command
    /// ([CommandEventStamp]). Set where the event log is the journal the session layer reads
    /// (Topologies B and C); `null` elsewhere.
    ///
    /// @param stamp the event log's stamp, or `null`
    public void setCommandEventStamp(final @Nullable CommandEventStamp stamp) {
        this.commandEventStamp = stamp;
    }

    /// T-0404: the stamp set by [#setCommandEventStamp], or `null`.
    ///
    /// @return the stamp
    @Nullable CommandEventStamp commandEventStamp() {
        return commandEventStamp;
    }

    /// Enables or disables recovery mode on every processor, including ones created later.
    ///
    /// @param enabled `true` around recovery replay
    public void setRecoveryMode(final boolean enabled) {
        this.recoveryMode = enabled;
        for (final InstrumentProcessor processor : all) {
            processor.setRecoveryMode(enabled);
        }
    }

    /// Applies a sequenced command to the processor(s) it targets.
    ///
    /// @param seqNo the command's sequence number
    /// @param command the command
    public void dispatch(final long seqNo, final MatchingCommand command) {
        if (seqNo > lastSequence) {
            lastSequence = seqNo;
        }
        fillIds.beginCommand(seqNo); // T-0209: this command's fills are numbered under its seqNo
        CommandEventStamp stamp = commandEventStamp;
        if (stamp == null) {
            dispatchCommand(seqNo, command);
            return;
        }
        stamp.begin(seqNo); // T-0404: the records this command writes are counted under its seqNo
        try {
            dispatchCommand(seqNo, command);
        } finally {
            stamp.end();
        }
    }

    private void dispatchCommand(final long seqNo, final MatchingCommand command) {
        int commandType = command.commandType();
        int instrumentId = command.instrumentId();
        if (appliedWithoutInstruments(seqNo, command)) {
            return;
        }
        if (commandType == CommandType.CANCEL_ALL_DAY.wireValue() && command.quantity() == ONE_INSTRUMENT) {
            // T-0238: the Day orders of one instrument, cancelled when that instrument closes.
            InstrumentProcessor only = processor(instrumentId);
            if (only != null && !shadows.contains(instrumentId)) {
                only.processCommand(seqNo, command);
            }
            return;
        }
        if (isFanOut(commandType)
                || (commandType == CommandType.STATE_TRANSITION.wireValue() && instrumentId == -1)) {
            InstrumentProcessor[] targets = active;
            for (int i = 0; i < targets.length; i++) {
                targets[i].processCommand(seqNo, command);
            }
            acknowledge(seqNo, command, targets);
            return;
        }
        if (shadows.contains(instrumentId) || retired.contains(instrumentId)) {
            LOG.warn("Instrument {} is {} this shard; commandType={} seqNo={} dropped", instrumentId,
                    shadows.contains(instrumentId) ? "moving to" : "no longer on", commandType, seqNo);
            return;
        }
        InstrumentProcessor target = getOrCreate(instrumentId);
        if (target == null) {
            LOG.warn("No matching processor for instrumentId={} commandType={} seqNo={}; dropped",
                    instrumentId, commandType, seqNo);
            return;
        }
        target.processCommand(seqNo, command);
    }

    /// ADR 041 (T-0092): applies a command of another shard to one instrument only, the shadow of
    /// an instrument moving here: its own commands, and the venue-wide ones as they reach it (a
    /// kill switch cancels its orders for the target, without an acknowledgement: the source
    /// acknowledged it).
    ///
    /// @param instrumentId the instrument
    /// @param seqNo this shard's number for the command
    /// @param command the command
    public void dispatchTo(final int instrumentId, final long seqNo, final MatchingCommand command) {
        InstrumentProcessor target = processor(instrumentId);
        if (target == null) {
            LOG.warn("dispatchTo: no processor for instrument {}; commandType={} dropped", instrumentId,
                    command.commandType());
            return;
        }
        if (seqNo > lastSequence) {
            lastSequence = seqNo;
        }
        fillIds.beginCommand(seqNo);
        target.processCommand(seqNo, command);
    }

    /// ADR 041 (T-0092): whether a command changes an instrument: it is addressed to it, or to
    /// every instrument.
    ///
    /// @param command the command
    /// @param instrumentId the instrument
    /// @return whether `command` reaches `instrumentId`
    public static boolean affects(final MatchingCommand command, final int instrumentId) {
        int commandType = command.commandType();
        if (commandType == CommandType.CANCEL_ALL_DAY.wireValue() && command.quantity() == ONE_INSTRUMENT) {
            return command.instrumentId() == instrumentId;
        }
        return command.instrumentId() == instrumentId || isVenueWide(command);
    }

    /// ADR 041 (T-0092): whether a command reaches every instrument (a mass cancel, a kill switch,
    /// a reset, a transition of every instrument), and so every shard.
    ///
    /// @param command the command
    /// @return whether it is venue-wide
    public static boolean isVenueWide(final MatchingCommand command) {
        int commandType = command.commandType();
        if (commandType == CommandType.CANCEL_ALL_DAY.wireValue() && command.quantity() == ONE_INSTRUMENT) {
            return false;
        }
        return isFanOut(commandType) || commandType == CommandType.CLOSE_DAY.wireValue()
                || (commandType == CommandType.STATE_TRANSITION.wireValue() && command.instrumentId() == -1);
    }

    /// ADR 041 (T-0092): writes one instrument's complete matching state ([InstrumentProcessor]'s
    /// snapshot section), to move it to another shard.
    ///
    /// @param instrumentId the instrument
    /// @param out the buffer
    /// @return whether the instrument has a processor here
    public boolean writeInstrument(final int instrumentId, final SnapshotBuffer out) {
        InstrumentProcessor processor = processor(instrumentId);
        if (processor == null) {
            return false;
        }
        processor.writeSnapshot(out);
        return true;
    }

    /// ADR 041 (T-0092): restores an instrument written by [#writeInstrument] on another shard, as a
    /// shadow ([#isShadow]): created fresh through the factory, restored, and numbered from this
    /// shard's `seqNo` on, so the source's commands that follow are applied.
    ///
    /// @param instrumentId the instrument
    /// @param bytes its state
    /// @param seqNo this shard's command number of the restore
    /// @throws IllegalStateException if the instrument already trades here, or cannot be created
    public void restoreInstrument(final int instrumentId, final byte[] bytes, final long seqNo) {
        if (processor(instrumentId) != null) {
            throw new IllegalStateException("Instrument " + instrumentId + " is already on this shard");
        }
        retired.remove(instrumentId);
        shadows.add(instrumentId);
        InstrumentProcessor processor = factory.create(instrumentId);
        if (processor == null) {
            shadows.remove(instrumentId);
            throw new IllegalStateException("Instrument " + instrumentId + " cannot be created on this shard");
        }
        register(processor);
        processor.restoreSnapshot(SnapshotBuffer.forReading(bytes, 0, bytes.length));
        processor.lastAppliedSeqNo(seqNo);
        LOG.info("Instrument {} restored from another shard, as a shadow", instrumentId);
    }

    /// ADR 041 (T-0092): makes a shadow this shard's instrument: venue-wide commands reach it, and
    /// commands addressed to it are applied. Nothing is announced: the session layer already holds
    /// the state the instrument had on the source, which is the state it has here.
    ///
    /// @param instrumentId the instrument
    /// @return whether it was a shadow
    public boolean activate(final int instrumentId) {
        if (!shadows.remove(instrumentId)) {
            return false;
        }
        rebuildActive();
        LOG.info("Instrument {} now trades on this shard", instrumentId);
        return true;
    }

    /// ADR 041 (T-0092): whether an instrument is a shadow here.
    ///
    /// @param instrumentId the instrument
    /// @return whether it is
    public boolean isShadow(final int instrumentId) {
        return shadows.contains(instrumentId);
    }

    /// ADR 041 (T-0092): whether an instrument has left this shard.
    ///
    /// @param instrumentId the instrument
    /// @return whether it has
    public boolean isRetired(final int instrumentId) {
        return retired.contains(instrumentId);
    }

    /// ADR 041 (T-0092): the instrument has moved to another shard (or a move here is abandoned):
    /// its processor leaves the registry, returning its orders to the pools without events, and is
    /// not created again when a command names it.
    ///
    /// @param instrumentId the instrument
    /// @return whether it had a processor here
    public boolean retire(final int instrumentId) {
        InstrumentProcessor processor = processor(instrumentId);
        retired.add(instrumentId);
        shadows.remove(instrumentId);
        if (processor == null) {
            return false;
        }
        // Its orders, stops and book entries go back to the shard's pools, without events: they live
        // on in the other shard.
        processor.orderManager.reset(processor.matchingEngine);
        @Nullable InstrumentProcessor[] table = byInstrument.clone();
        table[instrumentId] = null;
        byInstrument = table;
        InstrumentProcessor[] remaining = new InstrumentProcessor[all.length - 1];
        int n = 0;
        for (final InstrumentProcessor each : all) {
            if (each != processor) {
                remaining[n++] = each;
            }
        }
        all = remaining;
        rebuildActive();
        LOG.info("Instrument {} retired from this shard", instrumentId);
        return true;
    }

    /// ADR 041 (T-0092): the instruments retired here, for the shard's snapshot.
    ///
    /// @return their ids, ascending
    public int[] retiredInstruments() {
        return retired.stream().mapToInt(Integer::intValue).sorted().toArray();
    }

    /// ADR 041 (T-0092): the shadows here, for the shard's snapshot.
    ///
    /// @return their ids, ascending
    public int[] shadowInstruments() {
        return shadows.stream().mapToInt(Integer::intValue).sorted().toArray();
    }

    /// ADR 041 (T-0092): restores the retired and shadow instruments of a shard snapshot, after the
    /// venue snapshot (which holds the shadows' state) is restored.
    ///
    /// @param retiredIds the retired instruments
    /// @param shadowIds the shadows
    public void restoreMigrationState(final int[] retiredIds, final int[] shadowIds) {
        retired.clear();
        shadows.clear();
        for (final int id : retiredIds) {
            retired.add(id);
        }
        for (final int id : shadowIds) {
            shadows.add(id);
        }
        rebuildActive();
    }

    /// ADR 041 (T-0092): numbers this shard's fills under its shard id ([FillIdAllocator]), so they
    /// never meet another shard's.
    ///
    /// @param shard the shard id
    public void fillIdShard(final int shard) {
        fillIds.shard(shard);
        this.shardId = shard; // T-0523: named in each DAY_CLOSED, for settlement's per-shard cuts
    }

    private void rebuildActive() {
        InstrumentProcessor[] everyone = all;
        InstrumentProcessor[] targets = new InstrumentProcessor[everyone.length];
        int n = 0;
        for (final InstrumentProcessor each : everyone) {
            if (!shadows.contains(each.instrumentId)) {
                targets[n++] = each;
            }
        }
        active = Arrays.copyOf(targets, n);
    }

    /// T-0190: one `KILL_SWITCH_ACK` per kill switch or release, and (T-0587) one
    /// `BREACH_LEVEL_ACK` per breach level, after every instrument has applied it — emitted through
    /// the first processor (any processor writes the same event log).
    private void acknowledge(final long seqNo, final MatchingCommand command, final InstrumentProcessor[] targets) {
        if (targets.length == 0 || !ControlAck.isAcknowledged(command.commandType())) {
            return;
        }
        InstrumentProcessor first = targets[0];
        if (!controlAck.set(command, seqNo, first.matchingEngine.clock().nanos())) {
            LOG.warn("KILL_SWITCH_RELEASE seqNo={} without a valid scope ({}); not acknowledged",
                    seqNo, command.quantity());
            return;
        }
        first.emitControlAck(controlAck);
    }

    /// T-0523 (ADR 061, section 2): applies a `CLOSE_DAY`. The day state decides; on a close every
    /// active instrument cancels its Day orders (the command itself, which [InstrumentProcessor] takes as
    /// a `CANCEL_ALL_DAY`); then one `DAY_CLOSED` answers it, whatever the outcome. During a replay of
    /// the command log the record is not emitted again ([InstrumentProcessor#routeEvent]).
    ///
    /// @param seqNo the command's sequence number
    /// @param command the `CLOSE_DAY`
    /// @return the outcome, a [DayClose] constant
    private int applyCloseDay(final long seqNo, final MatchingCommand command) {
        long date = command.price();
        if (date <= 0) {
            LOG.warn("CLOSE_DAY seqNo={} without a date ({}); passed over", seqNo, date);
            return DayClose.ALREADY;
        }
        int outcome = day.apply(date, command.quantity() == 1L);
        InstrumentProcessor[] targets = active;
        if (outcome == DayClose.CLOSED) {
            for (int i = 0; i < targets.length; i++) {
                targets[i].processCommand(seqNo, command);
            }
        }
        long timestamp = targets.length > 0 ? targets[0].matchingEngine.clock().nanos() : clock.nanos();
        dayClosed.reset();
        dayClosed.eventType(EventType.DAY_CLOSED.wireValue())
                .orderId(day.firstClosedDate())
                .execType(outcome)
                .fillPrice(date)
                .fillQuantity(day.closedDate())
                .cumulativeQuantity(day.previousClosedDate())
                .fillId(command.orderId())
                .receiptTimestampNs(day.startDate())
                .leavesQuantity(seqNo)
                .eventSeqNo(seqNo)
                .executionTimestampNs(timestamp)
                .attribution(shardId, command.quantity() == 1L ? 1 : 0, 0)
                .clOrdId("");
        Consumer<MatchingEvent> sink = dayClosedSink;
        if (sink != null) {
            sink.accept(dayClosed);
        } else if (targets.length > 0) {
            targets[0].routeEvent(dayClosed);
        } else {
            LOG.warn("CLOSE_DAY seqNo={} businessDate={}: no instrument on this shard; no DAY_CLOSED", seqNo, date);
        }
        LOG.info("CLOSE_DAY seqNo={} businessDate={}: outcome {}, closed date {} (was {})", seqNo, date, outcome,
                day.closedDate(), day.previousClosedDate());
        return outcome;
    }

    /// T-0523 (ADR 061, section 2): the business date this shard has closed. Matching thread only.
    ///
    /// @return the day state
    public DayState day() {
        return day;
    }

    /// T-0523: on a matching cluster, where each `DAY_CLOSED` goes: the clustered service writes it to
    /// the shard's output, whether or not the shard has instruments. Off a cluster none is set, and the
    /// record takes the first processor's route (the event log and the session stream).
    ///
    /// @param sink the clustered service's writer
    public void setDayClosedSink(final Consumer<MatchingEvent> sink) {
        this.dayClosedSink = sink;
    }

    /// The commands that the registry applies, not each instrument: the close of a business day
    /// (T-0523), which reaches the instruments only when it closes; and (T-0588,
    /// ADR 060, section 4) a breach level's release, which is for the deciding replica through the
    /// shard's output, echoed by the clustered service (nothing sends it off a cluster).
    private boolean appliedWithoutInstruments(final long seqNo, final MatchingCommand command) {
        int commandType = command.commandType();
        if (commandType == CommandType.CLOSE_DAY.wireValue()) {
            applyCloseDay(seqNo, command);
            return true;
        }
        if (commandType == CommandType.RESET.wireValue()) {
            day.reset(); // T-0523: a test that moves the clock back closes its dates again; the instruments reset too
            return false;
        }
        return commandType == CommandType.BREACH_RELEASE.wireValue();
    }

    private static boolean isFanOut(final int commandType) {
        return commandType == CommandType.CANCEL_ALL.wireValue()
                || commandType == CommandType.CANCEL_ALL_DAY.wireValue()
                || commandType == CommandType.KILL_SWITCH_SESSION.wireValue()
                || commandType == CommandType.KILL_SWITCH_FIRM.wireValue()
                || commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()
                || commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()
                || commandType == CommandType.BREACH_LEVEL.wireValue()
                || commandType == CommandType.RESET.wireValue();
    }

    private void register(final InstrumentProcessor processor) {
        int instrumentId = processor.instrumentId;
        if (instrumentId < 0) {
            throw new IllegalArgumentException("instrumentId must be >= 0: " + instrumentId);
        }
        if (processor(instrumentId) != null) {
            throw new IllegalStateException("Duplicate processor for instrument " + instrumentId);
        }
        processor.setRecoveryMode(recoveryMode);
        processor.setFillIdAllocator(fillIds);
        processor.matchingEngine.setClock(clock);
        MarketOrderPriceProtection protection = collarProtection;
        if (protection != null) {
            processor.matchingEngine.updateCollar(protection, collarWidthBps, collarReference);
        }
        Consumer<InstrumentProcessor> hook = initializer;
        if (hook != null) {
            hook.accept(processor);
        }
        @Nullable InstrumentProcessor[] table = byInstrument;
        if (instrumentId >= table.length) {
            table = Arrays.copyOf(table, Math.max(instrumentId + 1, table.length * 2));
        } else {
            table = table.clone();
        }
        table[instrumentId] = processor;
        InstrumentProcessor[] everyone = Arrays.copyOf(all, all.length + 1);
        everyone[everyone.length - 1] = processor;
        byInstrument = table;
        all = everyone;
        rebuildActive();
    }
}
