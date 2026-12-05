/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0539 (ADR 055, section 7): the store's newest checkpoint is the one loaded, a refused newest
/// one stops the load, and the history keeps the two newest and one an hour.
@Tag("unit")
class CheckpointStoreTest {

    private static final long HOUR = Duration.ofHours(1).toMillis();
    /// A whole hour and a little, so that "the same hour" below does not depend on when the test runs.
    private static final long NOW = System.currentTimeMillis() / HOUR * HOUR + 1234;

    @TempDir
    private Path dir;

    private CheckpointStore store() {
        return new CheckpointStore(dir, Duration.ofHours(24));
    }

    private static OrderRecords stateAt(final long recordNumber) {
        OrderRecords records = new OrderRecords(1);
        records.open(new OrderRecord.Origin(0, 1, 5, 1, 1, 64, 10, 3, 9, 2), "S1", "A", RecordFeed.anyBlock(10, "A"),
                false, 100);
        records.applied(0, new Place(5, 5, 0, recordNumber, 1, recordNumber, recordNumber * 64));
        return records;
    }

    @Test
    @DisplayName("an empty store loads nothing; the newest checkpoint written is the one loaded")
    void newestIsLoaded() {
        CheckpointStore store = store();
        assertThat(store.load(1)).isNull();
        assertThat(store.newest()).isNull();

        store.write(stateAt(7));
        Path second = store.write(stateAt(8));

        assertThat(store.newest()).isEqualTo(second);
        assertThat(store.checkpoints().keySet()).containsExactly(1L, 2L);
        OrderRecords loaded = store.load(1);
        assertThat(loaded).isNotNull();
        assertThat(loaded.place(0).recordNumber()).isEqualTo(8);
        assertThat(loaded.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("what an unfinished write left is removed when the store is opened, and is never a checkpoint")
    void temporaryFilesAreRemoved() throws IOException {
        store().write(stateAt(7));
        Path left = Files.write(dir.resolve("checkpoint-write.tmp"), new byte[] {1, 2, 3});

        CheckpointStore store = store();

        assertThat(left).doesNotExist();
        assertThat(store.checkpoints()).hasSize(1);
    }

    @Test
    @DisplayName("a refused newest checkpoint stops the load: the older one is not taken in its place")
    void aRefusedNewestStopsTheLoad() throws IOException {
        CheckpointStore store = store();
        store.write(stateAt(7));
        Path newest = store.write(stateAt(8));
        byte[] bytes = Files.readAllBytes(newest);
        bytes[bytes.length - 9] ^= 1;
        Files.write(newest, bytes);

        assertThatThrownBy(() -> store.load(1))
                .isInstanceOfSatisfying(AggregationException.class,
                        e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.CHECKPOINT_REFUSED))
                .hasMessageContaining(String.valueOf(newest.getFileName()));

        // The operator removes the file: the older one is then the newest.
        store.remove(newest);
        OrderRecords loaded = store.load(1);
        assertThat(loaded).isNotNull();
        assertThat(loaded.place(0).recordNumber()).isEqualTo(7);
    }

    @Test
    @DisplayName("the two newest are kept, and of the others the newest of each hour of the last day")
    void historyIsThinned() throws IOException {
        CheckpointStore store = store();
        // Written 30 h, 5 h, 5 h (a little later), 2 h and 1 minute ago, then two now.
        long[] ages = {30 * HOUR, 5 * HOUR, 5 * HOUR - 60_000, 2 * HOUR, 60_000};
        for (int i = 0; i < ages.length; i++) {
            Path file = store.write(stateAt(10 + i));
            Files.setLastModifiedTime(file, FileTime.fromMillis(NOW - ages[i]));
        }
        Files.setLastModifiedTime(store.write(stateAt(20)), FileTime.fromMillis(NOW - 1));
        // The last write thins the others, counting back from its own time on disk.
        Path newest = store.write(stateAt(21));
        Files.setLastModifiedTime(newest, FileTime.fromMillis(NOW));
        store.write(stateAt(22));
        Files.delete(store.newest());

        // 1 (30 h old) is past the history; 2 shares its hour with 3, which is newer.
        assertThat(store.checkpoints().keySet()).containsExactly(3L, 4L, 5L, 6L, 7L);
    }

    @Test
    @DisplayName("the operator's list names each checkpoint's place in each shard, and a refused one")
    void theListOfPlaces() throws IOException {
        CheckpointStore store = store();
        store.write(stateAt(7));
        OrderRecords incomplete = stateAt(9);
        incomplete.incompleteFrom(0, 4);
        Path newest = store.write(incomplete);
        Path broken = dir.resolve("checkpoint-00000000000000000003.ckpt");
        Files.write(broken, java.util.Arrays.copyOf(Files.readAllBytes(newest), 30));
        java.util.List<String> lines = new java.util.ArrayList<>();

        assertThat(CheckpointPlacesMain.list(dir, lines::add)).isEqualTo(3);

        assertThat(lines.get(0)).startsWith("checkpoint-00000000000000000001.ckpt")
                .contains("shard 0: record 7, log position 448, incarnation 5");
        assertThat(lines.get(1)).contains("shard 0: record 9, log position 576")
                .contains("incomplete from shard 0 record 4");
        assertThat(lines.get(2)).startsWith("checkpoint-00000000000000000003.ckpt").contains("REFUSED");
        assertThat(Files.exists(broken)).as("the list changes nothing").isTrue();
    }

    @Test
    @DisplayName("a copy is installed as the newest checkpoint only if it is a good one")
    void aCopyIsCheckedBeforeItIsInstalled() throws IOException {
        CheckpointStore peer = new CheckpointStore(dir.resolve("peer"), Duration.ofHours(24));
        Path source = peer.write(stateAt(9));
        CheckpointStore store = store();

        Files.copy(source, store.copyTarget());
        Path installed = store.install(store.copyTarget());
        assertThat(Files.readAllBytes(installed)).isEqualTo(Files.readAllBytes(source));
        assertThat(store.newest()).isEqualTo(installed);

        byte[] cut = Files.readAllBytes(source);
        Files.write(store.copyTarget(), java.util.Arrays.copyOf(cut, cut.length - 3));
        assertThatThrownBy(() -> store.install(store.copyTarget())).isInstanceOf(AggregationException.class);
        assertThat(store.copyTarget()).doesNotExist();
        assertThat(store.checkpoints()).hasSize(1);
        assertThat(store.directory()).isEqualTo(dir);
    }
}
