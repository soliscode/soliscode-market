/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.eventfeed.checkpoint.Checkpoint;
import com.soliscode.market.eventfeed.checkpoint.FileCheckpointStore;
import com.soliscode.market.eventfeed.checkpoint.NoCheckpointStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileCheckpointStoreTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("missing file loads empty")
    void missingFileLoadsEmpty() {
        FileCheckpointStore store = new FileCheckpointStore(tmp.resolve("feed/checkpoint"), List.of());
        assertThat(store.load()).isEqualTo(Checkpoint.EMPTY);
    }

    @Test
    @DisplayName("save then load round trips and leaves no temp file")
    void saveThenLoadRoundTripsAndLeavesNoTempFile() {
        Path file = tmp.resolve("feed/checkpoint");
        FileCheckpointStore store = new FileCheckpointStore(file, List.of());
        store.save(Checkpoint.of(Map.of("event-log", 123L, "command-log", 456L)));
        store.save(new Checkpoint(Map.of("event-log", 124L, "command-log", 456L),
                Map.of("trade-stats", new byte[] {1, 2, 3}, "book", new byte[0])));

        Checkpoint loaded = new FileCheckpointStore(file, List.of()).load();
        assertThat(loaded.positions())
                .containsExactlyInAnyOrderEntriesOf(Map.of("event-log", 124L, "command-log", 456L));
        assertThat(loaded.states()).containsOnlyKeys("trade-stats", "book");
        assertThat(loaded.states().get("trade-stats")).containsExactly(1, 2, 3);
        assertThat(loaded.states().get("book")).isEmpty();
        assertThat(Files.exists(file.resolveSibling("checkpoint.tmp"))).isFalse();
        assertThat(store.file()).isEqualTo(file.toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("malformed file is treated as no checkpoint")
    void malformedFileIsTreatedAsNoCheckpoint() throws Exception {
        Path file = tmp.resolve("checkpoint");
        Files.writeString(file, "event-log=not-a-number\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);

        Files.writeString(file, "no-equals-sign\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);

        Files.writeString(file, "@state.book=not base64!\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);
    }

    /// T-0290 (ADR 046): a checkpoint without the price-scale line was written with prices at 4
    /// decimals; its projection state would be misread, so the feed cold-starts.
    @Test
    @DisplayName("a checkpoint written before the price scale cold starts")
    void aCheckpointWrittenBeforeThePriceScaleColdStarts() throws Exception {
        Path file = tmp.resolve("checkpoint");
        new FileCheckpointStore(file, List.of()).save(Checkpoint.of(Map.of("event-log", 7L)));
        assertThat(Files.readAllLines(file)).contains("@price-scale=9");
        assertThat(new FileCheckpointStore(file, List.of()).load().positions()).containsEntry("event-log", 7L);

        List<String> old = Files.readAllLines(file).stream().filter(l -> !l.startsWith("@price-scale")).toList();
        Files.write(file, old);
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);

        Files.write(file, old.stream().map(l -> l.startsWith("event-log") ? "@price-scale=4\n" + l : l).toList());
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);
    }

    @Test
    @DisplayName("file inside a venue directory is rejected")
    void fileInsideAVenueDirectoryIsRejected() {
        Path venue = tmp.resolve("venue/event-log");
        assertThatThrownBy(() -> new FileCheckpointStore(venue.resolve("checkpoint"), List.of(venue)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("I-2");
        assertThat(Files.exists(venue)).isFalse();
    }

    @Test
    @DisplayName("no checkpoint store keeps nothing")
    void noCheckpointStoreKeepsNothing() {
        NoCheckpointStore store = new NoCheckpointStore();
        store.save(Checkpoint.of(Map.of("event-log", 1L)));
        assertThat(store.load()).isEqualTo(Checkpoint.EMPTY);
    }
}
