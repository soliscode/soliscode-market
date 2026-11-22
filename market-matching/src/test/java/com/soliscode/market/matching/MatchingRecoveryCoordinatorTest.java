/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import com.soliscode.market.api.CommandLogReplayer;
import com.soliscode.market.api.MatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit tests for [MatchingRecoveryCoordinator] (T-0210): replay start, venue-snapshot restore,
/// RECOVERY_FENCE writing, and the recovered flag. The router is a mock; the snapshot store is real.
@Tag("unit")
class MatchingRecoveryCoordinatorTest {

    private EventLogWriter eventLogWriter;
    private VenueSnapshotStore snapshots;
    private Path snapshotDir;
    private InstrumentRouter router;

    @BeforeEach
    void setUp(final @TempDir Path tempDir) {
        eventLogWriter = new EventLogWriter(
                tempDir.resolve("events").toString());
        snapshotDir = tempDir.resolve("snapshots");
        snapshots = new VenueSnapshotStore(snapshotDir, 2);
        router = mock(InstrumentRouter.class);
    }

    @AfterEach
    void tearDown() {
        if (eventLogWriter != null) {
            eventLogWriter.close();
        }
    }

    @Test
    @DisplayName("without a snapshot the whole log is replayed")
    void withoutASnapshotTheWholeLogIsReplayed() {
        StubLogReplayer replayer = new StubLogReplayer();

        new MatchingRecoveryCoordinator(snapshots, replayer, eventLogWriter, router).recover();

        assertThat(replayer.startSeqNo).isEqualTo(1L);
        verify(router, Mockito.never()).restoreSnapshot(any());
    }

    @Test
    @DisplayName("without a snapshot store the whole log is replayed")
    void withoutASnapshotStoreTheWholeLogIsReplayed() {
        StubLogReplayer replayer = new StubLogReplayer();

        new MatchingRecoveryCoordinator(null, replayer, eventLogWriter, router).recover();

        assertThat(replayer.startSeqNo).isEqualTo(1L);
    }

    @Test
    @DisplayName("with a snapshot it is restored and replay continues after it")
    void withASnapshotItIsRestoredAndReplayContinuesAfterIt() {
        byte[] snapshot = {1, 2, 3};
        snapshots.write(400L, snapshot);
        when(router.restoreSnapshot(any())).thenReturn(400L);
        StubLogReplayer replayer = new StubLogReplayer();

        new MatchingRecoveryCoordinator(snapshots, replayer, eventLogWriter, router).recover();

        verify(router).restoreSnapshot(snapshot);
        assertThat(replayer.startSeqNo).isEqualTo(401L);
    }

    @Test
    @DisplayName("a corrupt newest snapshot falls back to the older one")
    void aCorruptNewestSnapshotFallsBackToTheOlderOne() throws Exception {
        snapshots.write(100L, new byte[] {1});
        snapshots.write(200L, new byte[] {2});
        try (var files = java.nio.file.Files.list(snapshotDir)) {
            Path newest = files.filter(f -> f.getFileName().toString().contains("200")).findFirst().orElseThrow();
            java.nio.file.Files.write(newest, new byte[] {9, 9, 9, 9, 9, 9});
        }
        when(router.restoreSnapshot(any())).thenAnswer(inv -> ((byte[]) inv.getArgument(0))[0] == 1 ? 100L : -1L);
        StubLogReplayer replayer = new StubLogReplayer();

        new MatchingRecoveryCoordinator(snapshots, replayer, eventLogWriter, router).recover();

        assertThat(replayer.startSeqNo).isEqualTo(101L);
    }

    @Test
    @DisplayName("should write fence to event log when recovery called")
    void shouldWriteFenceToEventLogWhenRecoveryCalled() {
        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshots, replayer, eventLogWriter, router);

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
    @DisplayName("should set recovered flag when recover completes")
    void shouldSetRecoveredFlagWhenRecoverCompletes() {
        StubLogReplayer replayer = new StubLogReplayer();
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(
                        snapshots, replayer, eventLogWriter, router);

        assertThat(coordinator.isRecovered()).isFalse();
        coordinator.recover();
        assertThat(coordinator.isRecovered()).isTrue();
    }

    /// T-0213: one command that throws on replay does not stop the venue from starting; the
    /// commands after it are still applied, as they were live.
    @Test
    @DisplayName("a command that throws on replay is logged and replay continues")
    void aCommandThatThrowsOnReplayIsLoggedAndReplayContinues() {
        List<Long> applied = new ArrayList<>();
        doAnswer(invocation -> {
            long seqNo = invocation.getArgument(0, Long.class);
            if (seqNo == 2L) {
                throw new IllegalStateException("boom");
            }
            applied.add(seqNo);
            return null;
        }).when(router).route(anyLong(), any(MatchingCommand.class));
        StubLogReplayer replayer = new StubLogReplayer();
        replayer.commandsToReplay = List.of(1L, 2L, 3L);
        MatchingRecoveryCoordinator coordinator =
                new MatchingRecoveryCoordinator(snapshots, replayer, eventLogWriter, router);

        coordinator.recover();

        assertThat(applied).containsExactly(1L, 3L);
        assertThat(coordinator.replayFailures()).isEqualTo(1L);
        assertThat(coordinator.isRecovered()).isTrue();
        verify(router).setRecoveryMode(false);
    }

    @Test
    @DisplayName("should route commands via router when replayed")
    void shouldRouteCommandsViaRouterWhenReplayed() {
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
                        snapshots, replayer, eventLogWriter, router);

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
            for (final long seqNo : commandsToReplay) {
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
