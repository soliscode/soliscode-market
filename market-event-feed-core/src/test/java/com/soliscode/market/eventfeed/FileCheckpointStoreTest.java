package com.soliscode.market.eventfeed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
    void missingFile_loadsEmpty() {
        FileCheckpointStore store = new FileCheckpointStore(tmp.resolve("feed/checkpoint"), List.of());
        assertThat(store.load()).isEqualTo(Checkpoint.EMPTY);
    }

    @Test
    void saveThenLoad_roundTrips_andLeavesNoTempFile() {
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
    void malformedFile_isTreatedAsNoCheckpoint() throws Exception {
        Path file = tmp.resolve("checkpoint");
        Files.writeString(file, "event-log=not-a-number\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);

        Files.writeString(file, "no-equals-sign\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);

        Files.writeString(file, "@state.book=not base64!\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEqualTo(Checkpoint.EMPTY);
    }

    @Test
    void fileInsideAVenueDirectory_isRejected() {
        Path venue = tmp.resolve("venue/event-log");
        assertThatThrownBy(() -> new FileCheckpointStore(venue.resolve("checkpoint"), List.of(venue)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("I-2");
        assertThat(Files.exists(venue)).isFalse();
    }

    @Test
    void noCheckpointStore_keepsNothing() {
        NoCheckpointStore store = new NoCheckpointStore();
        store.save(Checkpoint.of(Map.of("event-log", 1L)));
        assertThat(store.load()).isEqualTo(Checkpoint.EMPTY);
    }
}
