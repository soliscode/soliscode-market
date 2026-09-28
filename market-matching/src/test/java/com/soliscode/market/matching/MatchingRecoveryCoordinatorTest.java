package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for [MatchingRecoveryCoordinator].
///
/// Uses Mockito mocks for all dependencies to verify coordination
/// logic: snapshot loading, watermark reading, replay start
/// calculation, RECOVERY_FENCE writing, and recovered-flag setting.
@Tag("unit")
class MatchingRecoveryCoordinatorTest {

    private EventLogWriter eventLogWriter;
    private SnapshotLoader snapshotLoader;
    private WatermarkStore watermarkStore;
    private InstrumentRouter router;

    @BeforeEach
    void setUp(final @TempDir Path tempDir) {
        eventLogWriter = new EventLogWriter(
                tempDir.resolve("events").toString());
        snapshotLoader = mock(SnapshotLoader.class);
        router = mock(InstrumentRouter.class);
        watermarkStore = new WatermarkStore(
                tempDir.resolve("watermark.dat"));
    }

    @AfterEach
    void tearDown() {
        if (eventLogWriter != null) {
            eventLogWriter.close();
        }
    }

    @Test
    void should_replayFromStart_when_noSnapshotsZeroWatermark() {
        when(snapshotLoader.loadAll())
                .thenReturn(Collections.emptyMap());

        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        replayer, eventLogWriter, router);

        coordinator.recover();

        // max(0, 0) + 1 = 1
        assertThat(replayer.startSeqNo).isEqualTo(1L);
    }

    @Test
    void should_replayFromSnapshot_when_snapshotPresent() {
        when(snapshotLoader.loadAll()).thenReturn(Map.of(42,
                new SnapshotLoader.InstrumentSnapshot(
                        42, 500L, TradingState.CONTINUOUS, 0L,
                        Collections.emptyList(),
                        Collections.emptyList())));

        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        replayer, eventLogWriter, router);

        coordinator.recover();

        // max(500, 0) + 1 = 501
        assertThat(replayer.startSeqNo).isEqualTo(501L);
    }

    @Test
    void should_replayFromTheOldestSnapshot_when_instrumentsWereSnapshottedAtDifferentSequences() {
        // T-0202: snapshots are per instrument. Replaying after the newest (700) would skip
        // commands 501..700 that instrument 7 (snapshotted at 500) still needs.
        when(snapshotLoader.loadAll()).thenReturn(Map.of(
                7, new SnapshotLoader.InstrumentSnapshot(
                        7, 500L, TradingState.CONTINUOUS, 0L,
                        Collections.emptyList(), Collections.emptyList()),
                8, new SnapshotLoader.InstrumentSnapshot(
                        8, 700L, TradingState.CONTINUOUS, 0L,
                        Collections.emptyList(), Collections.emptyList())));

        StubLogReplayer replayer = new StubLogReplayer();
        new MatchingRecoveryCoordinator(snapshotLoader, watermarkStore, replayer, eventLogWriter, router)
                .recover();

        assertThat(replayer.startSeqNo).isEqualTo(501L);
    }

    @Test
    void should_replayFromWatermark_when_watermarkHigher() {
        when(snapshotLoader.loadAll()).thenReturn(Map.of(42,
                new SnapshotLoader.InstrumentSnapshot(
                        42, 300L, TradingState.CONTINUOUS, 0L,
                        Collections.emptyList(),
                        Collections.emptyList())));
        watermarkStore.write(400L);

        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        replayer, eventLogWriter, router);

        coordinator.recover();

        // max(300, 400) + 1 = 401
        assertThat(replayer.startSeqNo).isEqualTo(401L);
    }

    @Test
    void should_writeFenceToEventLog_when_recoveryCalled() {
        when(snapshotLoader.loadAll())
                .thenReturn(Collections.emptyMap());

        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        replayer, eventLogWriter, router);

        coordinator.recover();

        ExcerptTailer tailer =
                eventLogWriter.queue().createTailer();
        boolean foundFence = false;
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    break;
                }
                var bytes = dc.wire().bytes();
                int eventType = bytes.readInt();
                if (eventType == MatchingRecoveryCoordinator
                        .RECOVERY_FENCE_EVENT_TYPE) {
                    foundFence = true;
                }
            }
        }
        assertThat(foundFence).isTrue();
    }

    @Test
    void should_setRecoveredFlag_when_recoverCompletes() {
        when(snapshotLoader.loadAll())
                .thenReturn(Collections.emptyMap());

        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        replayer, eventLogWriter, router);

        assertThat(coordinator.isRecovered()).isFalse();
        coordinator.recover();
        assertThat(coordinator.isRecovered()).isTrue();
    }

    @Test
    void should_routeCommandsViaRouter_when_replayed() {
        when(snapshotLoader.loadAll())
                .thenReturn(Collections.emptyMap());

        List<Long> routedSeqNos = new ArrayList<>();
        doAnswer(invocation -> {
            routedSeqNos.add(invocation.getArgument(0, Long.class));
            return null;
        }).when(router).route(anyLong(), any(MatchingCommand.class));

        // Configure replayer to invoke callback with seqNos 1..3
        StubLogReplayer replayer = new StubLogReplayer();
        replayer.commandsToReplay = List.of(1L, 2L, 3L);

        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshotLoader, watermarkStore,
                        replayer, eventLogWriter, router);

        coordinator.recover();

        assertThat(routedSeqNos).containsExactly(1L, 2L, 3L);
        verify(router, Mockito.times(3))
                .route(anyLong(), any(MatchingCommand.class));
    }

    // -----------------------------------------------------------------
    // Stubs
    // -----------------------------------------------------------------

    /// Stub replayer that records the startSeqNo and optionally
    /// invokes the callback with pre-configured seqNos.
    static final class StubLogReplayer
            implements CommandLogReplayer {

        long startSeqNo = -1;
        List<Long> commandsToReplay = Collections.emptyList();

        @Override
        public long replay(final long startSeqNoArg,
                           final ReplayCallback callback) {
            this.startSeqNo = startSeqNoArg;
            for (long seqNo : commandsToReplay) {
                callback.onCommand(seqNo, new StubCommand());
            }
            return commandsToReplay.size();
        }

        @Override
        public void close() { }
    }

    /// Minimal MatchingCommand stub for replay testing.
    static final class StubCommand implements MatchingCommand {
        @Override public int commandType()        { return 1; }
        @Override public int sessionId()          { return 1; }
        @Override public int instrumentId()       { return 0; }
        @Override public long orderId()           { return 1L; }
        @Override public int side()               { return 0; }
        @Override public int orderType()          { return 0; }
        @Override public int accountId()          { return 0; }
        @Override public int firmId()             { return 0; }
        @Override public long price()             { return 0L; }
        @Override public long stopPrice()         { return 0L; }
        @Override public long quantity()          { return 0L; }
        @Override public long displayQuantity()   { return 0L; }
        @Override public long minQuantity()       { return 0L; }
        @Override public long receiptTimestampNs(){ return 0L; }
        @Override public String clOrdId()         { return ""; }
    }
}
