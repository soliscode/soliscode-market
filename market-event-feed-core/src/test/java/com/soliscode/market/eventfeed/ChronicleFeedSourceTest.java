package com.soliscode.market.eventfeed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.eventfeed.source.ChronicleFeedSource;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR-037 rule I-2 (read-only) and source positioning for [ChronicleFeedSource].
class ChronicleFeedSourceTest {

    @TempDir
    Path tmp;

    @Test
    void absentQueueDirectory_isNotPresent_andIsNotCreated() {
        Path venue = tmp.resolve("venue").resolve("event-log");
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("event-log", venue)) {
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.NOT_PRESENT);
            assertThat(source.isOpen()).isFalse();
            assertThat(source.poll((r, i) -> { })).isFalse();
            assertThat(source.lag()).isEqualTo(FeedSource.UNKNOWN_LAG);
        }
        assertThat(Files.exists(tmp.resolve("venue"))).isFalse();
    }

    @Test
    void emptyDirectoryWithoutQueueMetadata_isNotPresent_andStaysEmpty() throws Exception {
        Path venue = Files.createDirectories(tmp.resolve("event-log"));
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("event-log", venue)) {
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.NOT_PRESENT);
        }
        try (var entries = Files.list(venue)) {
            assertThat(entries).isEmpty();
        }
    }

    @Test
    void openingAndReadingAnExistingQueue_writesNothingUnderTheVenueDirectory() {
        Path venue = tmp.resolve("event-log");
        TestQueues.writeLongs(venue, 1, 2, 3, 4, 5);
        Map<String, String> before = TestQueues.snapshot(venue);

        List<Long> seen = new ArrayList<>();
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("event-log", venue)) {
            assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.COLD_START);
            while (source.poll((r, i) -> seen.add(r))) {
                assertThat(source.lag()).isGreaterThanOrEqualTo(0);
            }
        }

        assertThat(seen).containsExactly(1L, 2L, 3L, 4L, 5L);
        assertThat(TestQueues.snapshot(venue)).isEqualTo(before);
    }

    @Test
    void coldStart_readsFromFirstRecord_andLagCountsUnreadRecords() {
        Path venue = tmp.resolve("q");
        List<Long> indexes = TestQueues.writeLongs(venue, 10, 20, 30, 40, 50);
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("q", venue)) {
            source.tryOpen(FeedSource.NO_POSITION);
            assertThat(source.position()).isEqualTo(FeedSource.NO_POSITION);
            assertThat(source.lag()).isEqualTo(5);

            List<Long> seen = new ArrayList<>();
            source.poll((r, i) -> seen.add(r));
            source.poll((r, i) -> seen.add(r));
            assertThat(seen).containsExactly(10L, 20L);
            assertThat(source.position()).isEqualTo(indexes.get(1));
            assertThat(source.lag()).isEqualTo(3);

            while (source.poll((r, i) -> seen.add(r))) {
                // drain
            }
            assertThat(source.lag()).isZero();
            assertThat(source.position()).isEqualTo(indexes.get(4));
        }
    }

    @Test
    void resume_continuesJustAfterTheCheckpointedIndex() {
        Path venue = tmp.resolve("q");
        List<Long> indexes = TestQueues.writeLongs(venue, 10, 20, 30, 40);
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("q", venue)) {
            assertThat(source.tryOpen(indexes.get(1))).isEqualTo(OpenResult.RESUMED);
            assertThat(source.position()).isEqualTo(indexes.get(1));
            List<Long> seen = new ArrayList<>();
            while (source.poll((r, i) -> seen.add(r))) {
                // drain
            }
            assertThat(seen).containsExactly(30L, 40L);
        }
    }

    @Test
    void checkpointedIndexThatNoLongerExists_isAGap_andRestartsFromFirstRecord() {
        Path venue = tmp.resolve("q");
        List<Long> old = TestQueues.writeLongs(venue, 1, 2, 3, 4, 5);
        TestQueues.deleteRecursively(venue);
        TestQueues.writeLongs(venue, 7, 8);

        try (ChronicleFeedSource<Long> source = TestQueues.longSource("q", venue)) {
            assertThat(source.tryOpen(old.get(4))).isEqualTo(OpenResult.GAP);
            assertThat(source.position()).isEqualTo(FeedSource.NO_POSITION);
            List<Long> seen = new ArrayList<>();
            while (source.poll((r, i) -> seen.add(r))) {
                // drain
            }
            assertThat(seen).containsExactly(7L, 8L);
        }
    }

    @Test
    void recordsAppendedAfterOpen_areSeen() {
        Path venue = tmp.resolve("q");
        TestQueues.writeLongs(venue, 1);
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("q", venue)) {
            source.tryOpen(FeedSource.NO_POSITION);
            List<Long> seen = new ArrayList<>();
            while (source.poll((r, i) -> seen.add(r))) {
                // drain
            }
            TestQueues.writeLongs(venue, 2, 3);
            assertThat(source.lag()).isEqualTo(2);
            while (source.poll((r, i) -> seen.add(r))) {
                // drain
            }
            assertThat(seen).containsExactly(1L, 2L, 3L);
        }
    }

    @Test
    void openingTwice_isRejected() {
        Path venue = tmp.resolve("q");
        TestQueues.writeLongs(venue, 1);
        try (ChronicleFeedSource<Long> source = TestQueues.longSource("q", venue)) {
            source.tryOpen(FeedSource.NO_POSITION);
            assertThatThrownBy(() -> source.tryOpen(FeedSource.NO_POSITION))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(source.name()).isEqualTo("q");
            assertThat(source.directory()).isEqualTo(venue);
        }
    }
}
