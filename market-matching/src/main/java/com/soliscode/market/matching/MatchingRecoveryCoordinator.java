package com.soliscode.market.matching;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandLogReplayer;

/// Orchestrates matching-layer startup recovery.
///
/// Coordinates the full recovery sequence:
///
///   1. Load latest valid snapshots per instrument via
///      [SnapshotLoader]
///   2. Read last applied sequence number from [WatermarkStore]
///   3. Determine replay start position:
///      `max(snapshotSeqNo, watermarkSeqNo) + 1`
///   4. Replay commands from the sequencer log via
///      [CommandLogReplayer]
///   5. Write RECOVERY_FENCE sentinel to event log via
///      [EventLogWriter]
///   6. Signal recovery complete
///
/// The coordinator is called once at startup before the matching
/// thread begins accepting live commands. After `recover()` returns,
/// the matching engine is in a consistent state and ready for live
/// traffic.
///
/// Thread safety: single-threaded. Called on the matching thread
/// during startup. No concurrent access.
public final class MatchingRecoveryCoordinator {

    /// RECOVERY_FENCE clOrdId marker text.
    static final String RECOVERY_FENCE_MARKER = "RECOVERY_FENCE";

    /// RECOVERY_FENCE eventType sentinel value.
    /// Written to the event log after replay completes to mark the
    /// boundary between orphan entries (from a pre-crash partial
    /// execution) and clean post-recovery events.
    static final int RECOVERY_FENCE_EVENT_TYPE = -1;

    private static final Logger log =
            LoggerFactory.getLogger(
                    MatchingRecoveryCoordinator.class);

    private final SnapshotLoader snapshotLoader;
    private final WatermarkStore watermarkStore;
    private final CommandLogReplayer logReplayer;
    private final EventLogWriter eventLogWriter;
    private final InstrumentRouter router;

    private volatile boolean recovered;

    /// Creates a recovery coordinator with all required dependencies.
    ///
    /// @param snapshotLoaderArg loads snapshots from disk
    /// @param watermarkStoreArg reads the last applied sequence number
    /// @param logReplayerArg replays decoded commands from the
    ///     sequencer log
    /// @param eventLogWriterArg writes the RECOVERY_FENCE sentinel
    /// @param routerArg dispatches decoded commands to instrument
    ///     processors
    public MatchingRecoveryCoordinator(
            final SnapshotLoader snapshotLoaderArg,
            final WatermarkStore watermarkStoreArg,
            final CommandLogReplayer logReplayerArg,
            final EventLogWriter eventLogWriterArg,
            final InstrumentRouter routerArg) {
        this.snapshotLoader = snapshotLoaderArg;
        this.watermarkStore = watermarkStoreArg;
        this.logReplayer = logReplayerArg;
        this.eventLogWriter = eventLogWriterArg;
        this.router = routerArg;
    }

    /// Executes the full recovery sequence.
    ///
    /// This method blocks until recovery is complete. After it
    /// returns, the matching engine is in a consistent state with
    /// all snapshots loaded, all commands replayed from the
    /// sequencer log, and a RECOVERY_FENCE written to the event
    /// log.
    ///
    /// If no snapshots exist and the watermark is zero, replay
    /// starts from the beginning of the command log.
    public void recover() {
        long startTimeMs = System.currentTimeMillis();
        log.info("Recovery started");

        // Step 1: Load snapshots
        Map<Integer, SnapshotLoader.InstrumentSnapshot> snapshots =
                snapshotLoader.loadAll();
        // T-0202: snapshots are per instrument and may be taken at different sequence numbers,
        // so replay must start after the OLDEST one — starting after the newest would skip commands
        // an earlier-snapshotted instrument still needs. (With one snapshot per shard, oldest and
        // newest were the same.)
        long oldestSnapshotSeqNo = 0L;

        if (snapshots.isEmpty()) {
            log.info("No snapshots found -- full replay required");
        } else {
            log.info("Loaded {} instrument snapshots",
                    snapshots.size());
            for (var snap : snapshots.values()) {
                log.info("  instrument={} snapshotSeqNo={}"
                        + " orders={} stops={} tradingState={}",
                        snap.instrumentId(),
                        snap.snapshotSeqNo(),
                        snap.orders().size(),
                        snap.stops().size(),
                        snap.tradingState());
                if (oldestSnapshotSeqNo == 0L || snap.snapshotSeqNo() < oldestSnapshotSeqNo) {
                    oldestSnapshotSeqNo = snap.snapshotSeqNo();
                }
            }
        }

        // Step 2: Read watermark
        long watermarkSeqNo = watermarkStore.read();
        log.info("Watermark: lastAppliedSeqNo={}", watermarkSeqNo);

        // Step 3: Determine replay start
        long replayStart =
                Math.max(oldestSnapshotSeqNo, watermarkSeqNo) + 1;
        log.info("Replay start position: {}", replayStart);

        // Step 4: Replay commands (suppress event-log writes during replay —
        // replay runs on the Spring init thread, not the matching thread, so the
        // Chronicle Queue StoreAppender must not be stamped to the wrong thread)
        router.setRecoveryMode(true);
        long replayed;
        try {
            replayed = logReplayer.replay(replayStart, router::route);
        } finally {
            router.setRecoveryMode(false);
        }

        // Step 5: Write RECOVERY_FENCE to event log
        writeFence();

        // Step 6: Signal recovery complete
        recovered = true;
        long elapsedMs = System.currentTimeMillis() - startTimeMs;
        log.info("Recovery complete: replayed {} commands in {} ms"
                + " (snapshotSeqNo={} watermarkSeqNo={}"
                + " replayStart={})",
                replayed, elapsedMs,
                oldestSnapshotSeqNo, watermarkSeqNo, replayStart);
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
        log.info("RECOVERY_FENCE written to event log");
    }
}
