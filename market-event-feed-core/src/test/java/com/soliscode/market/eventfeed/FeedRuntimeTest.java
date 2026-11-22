/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.eventfeed.checkpoint.Checkpoint;
import com.soliscode.market.eventfeed.checkpoint.FileCheckpointStore;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// [FeedRuntime] behaviour against real (read-only) Chronicle queues and the
/// in-memory sink: delivery, checkpoint resume, gap resync, sink back-pressure
/// (ADR-037 rule I-5), commit-gated checkpoints, and projection isolation.
class FeedRuntimeTest {

    private static final String SOURCE = "values";
    private static final long INTERVAL = 1_000L;

    @TempDir
    Path tmp;

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final RecordingProjection projection = new RecordingProjection();

    @Test
    @DisplayName("records flow through projections into the sink and status is published")
    void recordsFlowThroughProjectionsIntoTheSinkAndStatusIsPublished() {
        Path venue = tmp.resolve("venue/values");
        TestQueues.writeLongs(venue, 1, 2, 3);
        try (FeedRuntime runtime = runtime(venue, null)) {
            assertThat(runtime.doWork()).isEqualTo(3);

            assertThat(sink.rows("values")).containsOnlyKeys("1", "2", "3");
            assertThat(projection.resets).containsExactly(OpenResult.COLD_START);
            FeedRow status = sink.row(FeedSink.FEED_STATUS_ENTITY, FeedStatus.ROW_KEY).orElseThrow();
            assertThat(status.fields())
                    .containsEntry("valuesOpen", true).containsEntry("valuesLag", 0L)
                    .containsEntry("valuesGap", false).containsEntry("sinkAccepting", true);
            assertThat(runtime.latestStatus()).isNotNull();
        }
    }

    @Test
    @DisplayName("absent venue queue is not created and is picked up once the venue writes it")
    void absentVenueQueueIsNotCreatedAndIsPickedUpOnceTheVenueWritesIt() {
        Path venue = tmp.resolve("venue/values");
        try (FeedRuntime runtime = runtime(venue, null)) {
            assertThat(runtime.doWork()).isZero();
            assertThat(Files.exists(tmp.resolve("venue"))).isFalse();
            assertThat(runtime.status().source(SOURCE)).map(SourceStatus::open).contains(false);

            TestQueues.writeLongs(venue, 5, 6);
            assertThat(runtime.doWork()).isEqualTo(2);
            assertThat(sink.rows("values")).containsOnlyKeys("5", "6");
        }
    }

    @Test
    @DisplayName("restart resumes from the committed checkpoint without reprocessing")
    void restartResumesFromTheCommittedCheckpointWithoutReprocessing() {
        Path venue = tmp.resolve("venue/values");
        Path checkpoint = tmp.resolve("feed/checkpoint");
        TestQueues.writeLongs(venue, 1, 2, 3);
        try (FeedRuntime runtime = runtime(venue, checkpoint)) {
            runtime.doWork();
            clock.addAndGet(INTERVAL);
            runtime.doWork();
        }
        assertThat(Files.exists(checkpoint)).isTrue();

        TestQueues.writeLongs(venue, 4, 5);
        RecordingProjection second = new RecordingProjection();
        try (FeedRuntime runtime = runtime(venue, checkpoint, second)) {
            runtime.doWork();
        }
        assertThat(second.values).containsExactly(4L, 5L);
        assertThat(second.resets).isEmpty();
    }

    @Test
    @DisplayName("restart restores stateful projections from the checkpoint")
    void restartRestoresStatefulProjectionsFromTheCheckpoint() {
        Path venue = tmp.resolve("venue/values");
        Path checkpoint = tmp.resolve("feed/checkpoint");
        TestQueues.writeLongs(venue, 1, 2, 3);
        SummingProjection first = new SummingProjection();
        try (FeedRuntime runtime = summing(venue, checkpoint, first)) {
            runtime.doWork();
            clock.addAndGet(INTERVAL);
            runtime.doWork();
        }

        TestQueues.writeLongs(venue, 4, 5);
        SummingProjection second = new SummingProjection();
        try (FeedRuntime runtime = summing(venue, checkpoint, second)) {
            runtime.doWork();
        }
        assertThat(second.total).as("continues from the checkpointed total, not from zero").isEqualTo(15L);
        assertThat(sink.row("total", "total").orElseThrow().fields()).containsEntry("total", 15L);
    }

    @Test
    @DisplayName("a projection state that cannot be restored is counted and the projection starts empty")
    void aProjectionStateThatCannotBeRestoredIsCountedAndTheProjectionStartsEmpty() {
        Path venue = tmp.resolve("venue/values");
        Path checkpoint = tmp.resolve("feed/checkpoint");
        new FileCheckpointStore(checkpoint, List.of(venue)).save(
                new Checkpoint(Map.of(), Map.of("total", new byte[] {1})));
        SummingProjection broken = new SummingProjection();
        try (FeedRuntime runtime = summing(venue, checkpoint, broken)) {
            assertThat(runtime.status().projectionErrors()).isEqualTo(1L);
        }
        assertThat(broken.total).isZero();
    }

    private FeedRuntime summing(final Path venue, final Path checkpoint, final SummingProjection target) {
        return FeedRuntime.builder().sink(sink).clock(clock::get)
                .checkpointIntervalMillis(INTERVAL).statusIntervalMillis(INTERVAL)
                .source(TestQueues.longSource(SOURCE, venue), List.of(target))
                .stateful(List.of(target))
                .checkpointStore(new FileCheckpointStore(checkpoint, List.of(venue)))
                .build();
    }

    /// Keeps a running total — state a resumed feed must not lose.
    private static final class SummingProjection implements Projection<Long>, StatefulProjection {
        private long total;

        @Override
        public void onRecord(final Long record, final long srcSeq, final FeedSink out) {
            total += record;
            out.upsert("total", "total", FeedRow.builder(1, srcSeq, 0L).int64("total", total).build());
        }

        @Override
        public String stateKey() {
            return "total";
        }

        @Override
        public byte[] saveState() {
            return StateCodec.writer().putLong(total).toByteArray();
        }

        @Override
        public void restoreState(final byte[] state) {
            total = StateCodec.reader(state).getLong();
        }
    }

    @Test
    @DisplayName("checkpointed index that no longer exists flags a gap resets projections and replays")
    void checkpointedIndexThatNoLongerExistsFlagsAGapResetsProjectionsAndReplays() {
        Path venue = tmp.resolve("venue/values");
        Path checkpoint = tmp.resolve("feed/checkpoint");
        TestQueues.writeLongs(venue, 1, 2, 3, 4, 5);
        try (FeedRuntime runtime = runtime(venue, checkpoint)) {
            runtime.doWork();
        }
        TestQueues.deleteRecursively(venue);
        TestQueues.writeLongs(venue, 8, 9);

        RecordingProjection second = new RecordingProjection();
        try (FeedRuntime runtime = runtime(venue, checkpoint, second)) {
            runtime.doWork();
            assertThat(second.resets).containsExactly(OpenResult.GAP);
            assertThat(second.values).containsExactly(8L, 9L);
            assertThat(sink.row(FeedSink.FEED_STATUS_ENTITY, FeedStatus.ROW_KEY).orElseThrow().fields())
                    .containsEntry("valuesGap", true);
        }
    }

    @Test
    @DisplayName("sink back pressure stops polling lag grows and nothing is lost on recovery")
    void sinkBackPressureStopsPollingLagGrowsAndNothingIsLostOnRecovery() {
        Path venue = tmp.resolve("venue/values");
        TestQueues.writeLongs(venue, 1, 2, 3);
        try (FeedRuntime runtime = runtime(venue, null)) {
            sink.setAccepting(false);
            assertThat(runtime.doWork()).isZero();
            assertThat(runtime.status().source(SOURCE)).map(SourceStatus::lag).contains(3L);

            TestQueues.writeLongs(venue, 4, 5);
            clock.addAndGet(INTERVAL);
            assertThat(runtime.doWork()).isZero();
            assertThat(runtime.status().source(SOURCE)).map(SourceStatus::position)
                    .contains(FeedSource.NO_POSITION);
            FeedRow status = sink.row(FeedSink.FEED_STATUS_ENTITY, FeedStatus.ROW_KEY).orElseThrow();
            assertThat(status.fields()).containsEntry("valuesLag", 5L).containsEntry("sinkAccepting", false);
            assertThat(projection.values).isEmpty();

            sink.setAccepting(true);
            clock.addAndGet(INTERVAL);
            assertThat(runtime.doWork()).isEqualTo(5);
            assertThat(projection.values).containsExactly(1L, 2L, 3L, 4L, 5L);
            assertThat(sink.row(FeedSink.FEED_STATUS_ENTITY, FeedStatus.ROW_KEY).orElseThrow().fields())
                    .containsEntry("valuesLag", 0L).containsEntry("sinkAccepting", true);
        }
    }

    @Test
    void checkpointAdvancesOnlyAfterASuccessfulCommit() {
        Path venue = tmp.resolve("venue/values");
        Path checkpoint = tmp.resolve("feed/checkpoint");
        TestQueues.writeLongs(venue, 1, 2);
        sink.setCommitSucceeds(false);
        FeedRuntime runtime = runtime(venue, checkpoint);
        runtime.doWork();
        clock.addAndGet(INTERVAL);
        runtime.doWork();
        assertThat(Files.exists(checkpoint)).isFalse();
        assertThat(runtime.status().lastCommitMillis()).isZero();

        sink.setCommitSucceeds(true);
        clock.addAndGet(INTERVAL);
        runtime.doWork();
        runtime.close();
        assertThat(new FileCheckpointStore(checkpoint, List.of()).load().positions()).containsKey(SOURCE);
        assertThat(sink.commits()).isPositive();
    }

    @Test
    @DisplayName("a projection failure skips that record counts it and keeps going")
    void aProjectionFailureSkipsThatRecordCountsItAndKeepsGoing() {
        Path venue = tmp.resolve("venue/values");
        TestQueues.writeLongs(venue, 1, 2, 3);
        Projection<Long> failing = (value, srcSeq, out) -> {
            if (value == 2L) {
                throw new IllegalStateException("boom");
            }
        };
        try (FeedRuntime runtime = FeedRuntime.builder().sink(sink).clock(clock::get)
                .checkpointIntervalMillis(INTERVAL).statusIntervalMillis(INTERVAL)
                .source(TestQueues.longSource(SOURCE, venue), List.of(failing, projection))
                .build()) {
            runtime.doWork();
            assertThat(projection.values).containsExactly(1L, 2L, 3L);
            assertThat(runtime.status().projectionErrors()).isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("projections are ticked every cycle even before their source exists")
    void projectionsAreTickedEveryCycleEvenBeforeTheirSourceExists() {
        Path venue = tmp.resolve("venue/values");
        List<Long> ticks = new ArrayList<>();
        Projection<Long> ticking = new Projection<>() {
            @Override
            public void onRecord(final Long record, final long srcSeq, final FeedSink out) {
            }

            @Override
            public void onTick(final long nowMillis, final FeedSink out) {
                ticks.add(nowMillis);
                if (ticks.size() == 2) {
                    throw new IllegalStateException("tick failure is contained");
                }
            }
        };
        try (FeedRuntime runtime = FeedRuntime.builder().sink(sink).clock(clock::get)
                .source(TestQueues.longSource(SOURCE, venue), List.of(ticking)).build()) {
            runtime.doWork();
            clock.addAndGet(5L);
            runtime.doWork();
            clock.addAndGet(5L);
            runtime.doWork();
            assertThat(ticks).containsExactly(1_000_000L, 1_000_005L, 1_000_010L);
            assertThat(runtime.status().projectionErrors()).isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("max records per cycle bounds work per cycle")
    void maxRecordsPerCycleBoundsWorkPerCycle() {
        Path venue = tmp.resolve("venue/values");
        TestQueues.writeLongs(venue, 1, 2, 3, 4, 5);
        try (FeedRuntime runtime = FeedRuntime.builder().sink(sink).clock(clock::get).maxRecordsPerCycle(2)
                .source(TestQueues.longSource(SOURCE, venue), List.of(projection)).build()) {
            assertThat(runtime.doWork()).isEqualTo(2);
            assertThat(runtime.doWork()).isEqualTo(2);
            assertThat(runtime.doWork()).isEqualTo(1);
            assertThat(runtime.doWork()).isZero();
        }
    }

    @Test
    @DisplayName("run processes until stopped")
    void runProcessesUntilStopped() throws Exception {
        Path venue = tmp.resolve("venue/values");
        TestQueues.writeLongs(venue, 1, 2, 3);
        FeedRuntime runtime = FeedRuntime.builder().sink(sink)
                .idleParkNanos(TimeUnit.MICROSECONDS.toNanos(100))
                .source(TestQueues.longSource(SOURCE, venue), List.of(projection)).build();
        Thread feed = new Thread(runtime::run, "feed-test");
        feed.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (sink.rows("values").size() < 3 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        runtime.stop();
        feed.join(TimeUnit.SECONDS.toMillis(10));

        assertThat(feed.isAlive()).isFalse();
        assertThat(sink.rows("values")).containsOnlyKeys("1", "2", "3");
    }

    @Test
    void builderValidation() {
        assertThatThrownBy(() -> FeedRuntime.builder().build()).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> FeedRuntime.builder().checkpointIntervalMillis(0))
                .isInstanceOf(IllegalArgumentException.class);
        Path venue = tmp.resolve("q");
        FeedRuntime.Builder builder = FeedRuntime.builder().sink(sink)
                .source(TestQueues.longSource("q", venue), List.of(projection));
        assertThatThrownBy(() -> builder.source(TestQueues.longSource("q", venue), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        builder.build().close();
        assertThatThrownBy(builder::build).isInstanceOf(IllegalStateException.class);
    }

    private FeedRuntime runtime(final Path venue, final Path checkpoint) {
        return runtime(venue, checkpoint, projection);
    }

    private FeedRuntime runtime(final Path venue, final Path checkpoint, final RecordingProjection target) {
        FeedRuntime.Builder builder = FeedRuntime.builder().sink(sink).clock(clock::get)
                .checkpointIntervalMillis(INTERVAL).statusIntervalMillis(INTERVAL)
                .source(TestQueues.longSource(SOURCE, venue), List.of(target));
        if (checkpoint != null) {
            builder.checkpointStore(new FileCheckpointStore(checkpoint, List.of(venue)));
        }
        return builder.build();
    }

    /// Upserts one `values` row per record and records what it saw.
    private static final class RecordingProjection implements Projection<Long> {

        private final List<Long> values = new ArrayList<>();
        private final List<OpenResult> resets = new ArrayList<>();

        @Override
        public void onRecord(final Long record, final long srcSeq, final FeedSink out) {
            values.add(record);
            out.upsert("values", String.valueOf(record),
                    FeedRow.builder(1, srcSeq, 0L).int64("value", record).build());
        }

        @Override
        public void onSourceReset(final OpenResult reason, final FeedSink out) {
            resets.add(reason);
        }
    }
}
