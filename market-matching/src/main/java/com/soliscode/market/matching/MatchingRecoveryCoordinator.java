package com.soliscode.market.matching;

import java.util.concurrent.atomic.AtomicLong;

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
///   3. Write the RECOVERY_FENCE sentinel to the event log.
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
        this.snapshotStore = snapshotStoreArg;
        this.logReplayer = logReplayerArg;
        this.eventLogWriter = eventLogWriterArg;
        this.router = routerArg;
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

        // Step 2: replay the rest of the log (suppress event-log writes during replay —
        // replay runs on the Spring init thread, not the matching thread, so the
        // Chronicle Queue StoreAppender must not be stamped to the wrong thread).
        long replayStart = snapshotSeqNo + 1;
        router.setRecoveryMode(true);
        long replayed;
        try {
            replayed = logReplayer.replay(replayStart, this::replayCommand);
        } finally {
            router.setRecoveryMode(false);
        }

        // Step 3: write RECOVERY_FENCE to the event log.
        writeFence();

        recovered = true;
        long elapsedMs = RealTime.millis() - startTimeMs;
        LOG.info("Recovery complete: replayed {} commands from seqNo {} in {} ms (snapshotSeqNo={},"
                + " failedCommands={})", replayed, replayStart, elapsedMs, snapshotSeqNo, replayFailures.get());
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

    /// Writes a RECOVERY_FENCE sentinel entry to the event log.
    ///
    /// The fence marks the boundary between potentially orphan
    /// entries (from a pre-crash partial execution) and clean
    /// post-recovery events. Session-layer catch-up readers use
    /// the fence to skip the orphan range (Rule P-19).
    private void writeFence() {
        try (var dc = eventLogWriter.queue()
                .createAppender().writingDocument()) {
            var bytes = dc.wire().bytes();
            bytes.writeInt(RECOVERY_FENCE_EVENT_TYPE);
            bytes.writeLong(0L); // orderId
            bytes.writeInt(0);   // execType
            bytes.writeLong(0L); // fillPrice
            bytes.writeLong(0L); // fillQuantity
            bytes.writeLong(0L); // leavesQuantity
            bytes.writeLong(0L); // cumulativeQuantity
            bytes.writeLong(0L); // eventSeqNo
            bytes.writeLong(0L); // receiptTimestampNs
            bytes.writeLong(0L); // executionTimestampNs
            bytes.writeUtf8(RECOVERY_FENCE_MARKER);
        }
        LOG.info("RECOVERY_FENCE written to event log");
    }
}
