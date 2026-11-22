/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.RealTime;

/// Orchestrates matching-layer startup recovery (T-0210).
///
///   1. If the [VenueSnapshotStore] holds a valid venue snapshot, restore it into the fresh
///      instrument processors (and the bustable-fill index): every instrument's state as of the
///      snapshot's sequence number `S`.
///   2. Replay the command log from `S + 1` — or from the start when there is no snapshot. Each
///      processor skips commands at or below its own last applied sequence number.
///      T-0404: a command logged before the stop may not have got to write (all) its records to the
///      event log. The event log's tail says the last command `L` with records and how many it
///      wrote ([EventLogWriter#scanTail]): commands before `L` are replayed silently (recovery mode:
///      state only); command `L` is replayed with the records it did not write written, the ones the
///      log holds dropped; every command after it is replayed with its records written. Where the
///      event log is not the journal (no stamp), or this process does not hold the matching lease,
///      the whole replay is silent, as before.
///   3. Write the RECOVERY_FENCE sentinel to the event log, naming the last command applied.
///
/// The command log is never truncated, so a full replay always rebuilds the exact pre-crash state;
/// a snapshot only shortens it. (Before T-0210 recovery skipped every command up to a periodically
/// written "watermark" without restoring any state, losing resting orders on restart.)
///
/// The coordinator is called once at startup before the matching thread begins accepting live
/// commands.
///
/// Thread safety: single-threaded. Called during startup; no concurrent access.
public final class MatchingRecoveryCoordinator {

    /// RECOVERY_FENCE clOrdId marker text.
    static final String RECOVERY_FENCE_MARKER = "RECOVERY_FENCE";

    /// RECOVERY_FENCE eventType sentinel value.
    /// Written to the event log after replay completes to mark the
    /// boundary between orphan entries (from a pre-crash partial
    /// execution) and clean post-recovery events.
    static final int RECOVERY_FENCE_EVENT_TYPE = -1;

    private static final Logger LOG =
            LoggerFactory.getLogger(
                    MatchingRecoveryCoordinator.class);

    private final @Nullable VenueSnapshotStore snapshotStore;
    private final CommandLogReplayer logReplayer;
    private final EventLogWriter eventLogWriter;
    private final InstrumentRouter router;
    private final BooleanSupplier eventsRouted;

    private volatile boolean recovered;
    private volatile long restoredSnapshotSeqNo;
    private final AtomicLong replayFailures = new AtomicLong();

    /// Creates a recovery coordinator.
    ///
    /// @param snapshotStoreArg venue snapshots, or `null` to always replay the full log
    /// @param logReplayerArg replays decoded commands from the command log
    /// @param eventLogWriterArg writes the RECOVERY_FENCE sentinel
    /// @param routerArg dispatches decoded commands to instrument processors and restores snapshots
    public MatchingRecoveryCoordinator(
            final @Nullable VenueSnapshotStore snapshotStoreArg,
            final CommandLogReplayer logReplayerArg,
            final EventLogWriter eventLogWriterArg,
            final InstrumentRouter routerArg) {
        this(snapshotStoreArg, logReplayerArg, eventLogWriterArg, routerArg, () -> true);
    }

    /// Creates a recovery coordinator (T-0404) that writes the records a command logged before the
    /// stop did not get to write only while `eventsRoutedArg` says they would be routed: with a
    /// matching lease, only while this process holds it.
    ///
    /// @param snapshotStoreArg venue snapshots, or `null` to always replay the full log
    /// @param logReplayerArg replays decoded commands from the command log
    /// @param eventLogWriterArg the event log
    /// @param routerArg dispatches decoded commands to instrument processors and restores snapshots
    /// @param eventsRoutedArg whether the processors' events are routed (`false` on a standby)
    public MatchingRecoveryCoordinator(
            final @Nullable VenueSnapshotStore snapshotStoreArg,
            final CommandLogReplayer logReplayerArg,
            final EventLogWriter eventLogWriterArg,
            final InstrumentRouter routerArg,
            final BooleanSupplier eventsRoutedArg) {
        this.snapshotStore = snapshotStoreArg;
        this.logReplayer = logReplayerArg;
        this.eventLogWriter = eventLogWriterArg;
        this.router = routerArg;
        this.eventsRouted = eventsRoutedArg;
    }

    /// Executes the full recovery sequence. Blocks until the processors hold the pre-crash state.
    public void recover() {
        long startTimeMs = RealTime.millis();
        LOG.info("Recovery started");

        // Step 1: restore the newest valid venue snapshot, if any.
        long snapshotSeqNo = 0L;
        byte[] snapshot = snapshotStore == null ? null : snapshotStore.latest();
        if (snapshot == null) {
            LOG.info("No venue snapshot -- full command-log replay");
        } else {
            snapshotSeqNo = router.restoreSnapshot(snapshot);
            restoredSnapshotSeqNo = snapshotSeqNo;
            LOG.info("Venue snapshot restored: seqNo={} ({} bytes)", snapshotSeqNo, snapshot.length);
        }

        // T-0404: how far the commands' records in the event log go.
        boolean stamped = router.stampsEventLog();
        TailScan tail = stamped ? eventLogWriter.scanTail() : new TailScan();
        long writeFrom = switch (tail.kind()) {
            case COUNTED -> tail.seqNo();
            case FENCE -> tail.seqNo() + 1;
            case UNKNOWN -> Long.MAX_VALUE;
        };
        if (!stamped) {
            LOG.warn("Recovery: the event log is not the journal the session layer reads, so its records are not"
                    + " stamped: the events of a command logged before the stop, if it did not get to write them,"
                    + " are not recovered");
        } else if (tail.kind() == TailScan.Kind.UNKNOWN) {
            LOG.warn("Recovery: the event log's tail was written before T-0404, or the log is empty: the"
                    + " records of a command logged before the stop, if it did not get to write them, cannot"
                    + " be recovered this time");
        }
        boolean writes = stamped && eventsRouted.getAsBoolean();

        // Step 2: replay the rest of the log: silently (recovery mode: state only) up to the last
        // command with records in the event log, then with its records written, the first ones of
        // that command excepted (in the log already). Replay runs on the Spring init thread, before
        // the matching thread starts; the event log keeps an appender per thread.
        long replayStart = snapshotSeqNo + 1;
        ReplayProgress progress = new ReplayProgress(writeFrom, writes, tail);
        router.setRecoveryMode(true);
        long replayed;
        try {
            replayed = logReplayer.replay(replayStart, progress::onCommand);
        } finally {
            router.setRecoveryMode(false);
        }
        long lastSeqNo = Math.max(snapshotSeqNo, progress.lastSeqNo);
        reportTail(tail, writes, writeFrom, lastSeqNo, progress);

        // Step 3: write RECOVERY_FENCE to the event log.
        writeFence(lastSeqNo);

        recovered = true;
        long elapsedMs = RealTime.millis() - startTimeMs;
        LOG.info("Recovery complete: replayed {} commands from seqNo {} in {} ms (snapshotSeqNo={},"
                + " failedCommands={}, recoveredCommands={})", replayed, replayStart, elapsedMs, snapshotSeqNo,
                replayFailures.get(), progress.written);
    }

    /// T-0404: says what recovery could not write.
    private static void reportTail(final TailScan tail, final boolean writes, final long writeFrom,
            final long lastSeqNo, final ReplayProgress progress) {
        if (tail.kind() == TailScan.Kind.UNKNOWN) {
            return;
        }
        if (writeFrom > lastSeqNo + 1 || (tail.kind() == TailScan.Kind.COUNTED && tail.seqNo() > lastSeqNo)) {
            LOG.warn("Recovery: the event log has records of command seqNo={} but the command log ends at {}:"
                    + " the two logs are out of step; nothing written", tail.seqNo(), lastSeqNo);
            return;
        }
        if (!writes && lastSeqNo >= writeFrom) {
            LOG.warn("Recovery: commands from seqNo={} to {} may lack records in the event log, and their events"
                    + " are not written (this process does not hold the matching lease): they are lost for good",
                    writeFrom, lastSeqNo);
            return;
        }
        if (progress.outcome == EventLogWriter.RecoveredCommand.DIVERGED) {
            LOG.warn("Recovery: command seqNo={} made again does not match its last record in the event log"
                    + " ({}): it read the clock, or the logs are out of step; the rest of its events are not"
                    + " written", tail.seqNo(), tail.last());
        } else if (progress.outcome == EventLogWriter.RecoveredCommand.FEWER) {
            LOG.warn("Recovery: command seqNo={} made again fewer events than the {} the event log holds;"
                    + " nothing more of it is written", tail.seqNo(), tail.written());
        }
    }

    /// T-0404: the replay's progress, and the switch from replaying silently to writing.
    private final class ReplayProgress {

        private final long writeFrom;
        private final boolean writes;
        private final TailScan tail;
        private boolean writing;
        private long lastSeqNo;
        private long written;
        private EventLogWriter.@Nullable RecoveredCommand outcome;

        ReplayProgress(final long writeFromArg, final boolean writesArg, final TailScan tailArg) {
            this.writeFrom = writeFromArg;
            this.writes = writesArg;
            this.tail = tailArg;
        }

        void onCommand(final long seqNo, final MatchingCommand command) {
            lastSeqNo = seqNo;
            if (writes && !writing && seqNo >= writeFrom) {
                router.setRecoveryMode(false);
                writing = true;
            }
            if (!writing) {
                replayCommand(seqNo, command);
                return;
            }
            written++;
            if (tail.kind() != TailScan.Kind.COUNTED || seqNo != tail.seqNo()) {
                replayCommand(seqNo, command);
                return;
            }
            eventLogWriter.recoverCommand(seqNo, tail.written(), tail.last());
            try {
                replayCommand(seqNo, command);
            } finally {
                outcome = eventLogWriter.endRecoveredCommand();
            }
        }
    }

    /// Applies one replayed command. A command that throws is logged and replay goes on
    /// (T-0213), which is what the live matching loop does with it (`MatchingShard`): the same
    /// code fails the same way on the same state, so the venue comes back as it was. Stopping
    /// here instead would mean one command in the log could keep the venue from ever starting.
    private void replayCommand(final long seqNo, final MatchingCommand command) {
        try {
            router.route(seqNo, command);
        } catch (final RuntimeException e) {
            replayFailures.incrementAndGet();
            LOG.error("Recovery: command seqNo={} type={} instrument={} orderId={} failed on replay, as it did"
                    + " live; continuing", seqNo, command.commandType(), command.instrumentId(),
                    command.orderId(), e);
        }
    }

    /// The number of replayed commands that threw (T-0213); 0 in a healthy log.
    ///
    /// @return the count
    public long replayFailures() {
        return replayFailures.get();
    }

    /// The sequence number of the venue snapshot recovery restored, or 0 for a full replay.
    ///
    /// @return the snapshot's sequence number, or 0
    public long restoredSnapshotSeqNo() {
        return restoredSnapshotSeqNo;
    }

    /// Returns true if recovery has completed successfully.
    ///
    /// @return true if `recover()` has finished
    public boolean isRecovered() {
        return recovered;
    }

    /// Writes a RECOVERY_FENCE sentinel entry to the event log: the boundary between what the
    /// previous run wrote (and what recovery wrote for it, T-0404) and what this run writes. T-0404:
    /// it names the last command applied, so a later recovery knows each command up to it has its
    /// records.
    ///
    /// @param lastSeqNo the last command applied
    private void writeFence(final long lastSeqNo) {
        eventLogWriter.appendFence(lastSeqNo, RECOVERY_FENCE_MARKER);
        LOG.info("RECOVERY_FENCE written to event log");
    }
}
