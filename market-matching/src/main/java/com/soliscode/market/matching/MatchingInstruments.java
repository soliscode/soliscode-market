package com.soliscode.market.matching;

import java.util.Arrays;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.TradingState;

/// The per-instrument `InstrumentProcessor`s of the matching layer, and the one place that decides
/// which of them a sequenced command reaches (T-0202).
///
/// Every instrument gets its own processor, and so its own order book, trading state, stops,
/// auctions and pegs. [#dispatch] sends a command to the processor of its `instrumentId`, or to
/// every processor for the fan-out commands (`CANCEL_ALL`, `CANCEL_ALL_DAY`, `KILL_SWITCH_*`,
/// `KILL_SWITCH_RELEASE`, `RESET`, and `STATE_TRANSITION` for instrument −1). A kill switch
/// or release is acknowledged once, with a `KILL_SWITCH_ACK` on the event log (T-0190). A
/// processor is created on first sight of an instrument, through the
/// [InstrumentProcessorFactory], so instruments created at runtime trade
/// in their own book too. The live shard loop (`MatchingShard`) and recovery replay
/// (`InstrumentRouter`) both dispatch through here, so they apply identical routing.
///
/// [#dispatch] also tracks the highest sequence number routed, which is the shard's sequence: the
/// live loop numbers each new command one past it, continuing after a recovery replay.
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

    private @Nullable Consumer<InstrumentProcessor> initializer;
    private boolean recoveryMode;
    private boolean started;
    /// T-0209: one fill-id allocator for every instrument (all on the matching thread).
    private final FillIdAllocator fillIds = new FillIdAllocator();
    private volatile long lastSequence;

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
        for (InstrumentProcessor processor : processors) {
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
        for (InstrumentProcessor processor : all) {
            initializerArg.accept(processor);
        }
    }

    /// Returns the processor of `instrumentId`, if one exists.
    ///
    /// @param instrumentId the instrument
    /// @return the processor, or `null`
    public @Nullable InstrumentProcessor processor(final int instrumentId) {
        InstrumentProcessor[] table = byInstrument;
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
        if (existing != null || instrumentId < 0) {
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
        for (InstrumentProcessor processor : all) {
            processor.announceState();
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

    /// Enables or disables recovery mode on every processor, including ones created later.
    ///
    /// @param enabled `true` around recovery replay
    public void setRecoveryMode(final boolean enabled) {
        this.recoveryMode = enabled;
        for (InstrumentProcessor processor : all) {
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
        int commandType = command.commandType();
        int instrumentId = command.instrumentId();
        if (commandType == CommandType.CANCEL_ALL_DAY.wireValue() && command.quantity() == ONE_INSTRUMENT) {
            // T-0238: the Day orders of one instrument, cancelled when that instrument closes.
            InstrumentProcessor only = processor(instrumentId);
            if (only != null) {
                only.processCommand(seqNo, command);
            }
            return;
        }
        if (isFanOut(commandType)
                || (commandType == CommandType.STATE_TRANSITION.wireValue() && instrumentId == -1)) {
            InstrumentProcessor[] targets = all;
            for (int i = 0; i < targets.length; i++) {
                targets[i].processCommand(seqNo, command);
            }
            acknowledgeKillSwitch(seqNo, command, targets);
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

    /// T-0190: one `KILL_SWITCH_ACK` per kill switch or release, after every instrument has
    /// applied it — emitted through the first processor (any processor writes the same event log).
    private static void acknowledgeKillSwitch(final long seqNo, final MatchingCommand command,
            final InstrumentProcessor[] targets) {
        if (targets.length == 0) {
            return;
        }
        int commandType = command.commandType();
        KillSwitchScope scope;
        boolean blocked = true;
        if (commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()) {
            scope = KillSwitchScope.fromWireValue(command.quantity());
            blocked = false;
        } else if (commandType == CommandType.KILL_SWITCH_SESSION.wireValue()) {
            scope = KillSwitchScope.SESSION;
        } else if (commandType == CommandType.KILL_SWITCH_FIRM.wireValue()) {
            scope = KillSwitchScope.FIRM;
        } else if (commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()) {
            scope = KillSwitchScope.ACCOUNT;
        } else {
            return;
        }
        if (scope == null) {
            LOG.warn("KILL_SWITCH_RELEASE seqNo={} without a valid scope ({}); not acknowledged",
                    seqNo, command.quantity());
            return;
        }
        int targetId = switch (scope) {
            case SESSION -> command.sessionId();
            case FIRM -> command.firmId();
            case ACCOUNT -> command.accountId();
        };
        targets[0].emitKillSwitchAck(scope.wireValue(), targetId, blocked, seqNo);
    }

    private static boolean isFanOut(final int commandType) {
        return commandType == CommandType.CANCEL_ALL.wireValue()
                || commandType == CommandType.CANCEL_ALL_DAY.wireValue()
                || commandType == CommandType.KILL_SWITCH_SESSION.wireValue()
                || commandType == CommandType.KILL_SWITCH_FIRM.wireValue()
                || commandType == CommandType.KILL_SWITCH_ACCOUNT.wireValue()
                || commandType == CommandType.KILL_SWITCH_RELEASE.wireValue()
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
        Consumer<InstrumentProcessor> hook = initializer;
        if (hook != null) {
            hook.accept(processor);
        }
        InstrumentProcessor[] table = byInstrument;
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
    }
}
