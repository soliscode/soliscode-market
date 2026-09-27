package com.soliscode.market.eventfeed;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
        assertThat(store.load()).isEmpty();
    }

    @Test
    void saveThenLoad_roundTrips_andLeavesNoTempFile() {
        Path file = tmp.resolve("feed/checkpoint");
        FileCheckpointStore store = new FileCheckpointStore(file, List.of());
        store.save(Map.of("event-log", 123L, "command-log", 456L));
        store.save(Map.of("event-log", 124L, "command-log", 456L));

        assertThat(new FileCheckpointStore(file, List.of()).load())
                .containsExactlyInAnyOrderEntriesOf(Map.of("event-log", 124L, "command-log", 456L));
        assertThat(Files.exists(file.resolveSibling("checkpoint.tmp"))).isFalse();
        assertThat(store.file()).isEqualTo(file.toAbsolutePath().normalize());
    }

    @Test
    void malformedFile_isTreatedAsNoCheckpoint() throws Exception {
        Path file = tmp.resolve("checkpoint");
        Files.writeString(file, "event-log=not-a-number\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEmpty();

        Files.writeString(file, "no-equals-sign\n");
        assertThat(new FileCheckpointStore(file, List.of()).load()).isEmpty();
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
        store.save(Map.of("event-log", 1L));
        assertThat(store.load()).isEmpty();
    }
}
