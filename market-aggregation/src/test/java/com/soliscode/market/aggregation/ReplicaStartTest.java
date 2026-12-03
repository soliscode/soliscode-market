/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0539 (ADR 055, section 7; acceptance box 5): a replica whose newest checkpoint is refused does
/// not start, and names the file. It never falls back to an older checkpoint or to a cold start.
@Tag("unit")
class ReplicaStartTest {

    @TempDir
    private Path dir;

    private ReplicaSettings settings(final int shards) {
        ShardSource source = new ShardSource(List.of("localhost"), 20_000);
        return new ReplicaSettings(dir, shards == 1 ? List.of(source) : List.of(source, source),
                Duration.ofMinutes(1), Duration.ofMillis(20), Duration.ofHours(24), "unused", "localhost:0",
                "localhost:0", "localhost:0", null, List.of(), dir.resolve("ready"));
    }

    private Path writeCheckpoints() {
        CheckpointStore store = new CheckpointStore(dir, Duration.ofHours(24));
        OrderRecords records = new OrderRecords(2);
        records.applied(0, new Place(5, 5, 0, 7, 1, 7, 448));
        store.write(records);
        records.applied(1, new Place(6, 6, 0, 3, 1, 3, 192));
        return store.write(records);
    }

    @Test
    @DisplayName("a checkpoint written by another format is refused at start-up: the replica is not created")
    void anotherFormatStopsTheStart() throws IOException {
        Path newest = writeCheckpoints();
        byte[] bytes = Files.readAllBytes(newest);
        bytes[Long.BYTES + 3] = 0; // the format version: 0, an older one
        Files.write(newest, bytes);
        Path ready = Files.writeString(dir.resolve("ready"), "READY\n"); // left by a run that was killed

        assertThatThrownBy(() -> new Replica(settings(2)))
                .isInstanceOfSatisfying(AggregationException.class,
                        e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.CHECKPOINT_REFUSED))
                .hasMessageContaining(String.valueOf(newest.getFileName()))
                .hasMessageContaining("format version 0; this release reads version 1");
        assertThat(Files.readAllBytes(newest)).as("the refused file is left as it is").isEqualTo(bytes);
        assertThat(ready).as("a readiness file of an earlier run does not outlive a refused start").doesNotExist();
    }

    @Test
    @DisplayName("fewer shards set than the newest checkpoint has places for: the start is refused")
    void fewerShardsStopTheStart() {
        writeCheckpoints();

        assertThatThrownBy(() -> new Replica(settings(1)))
                .isInstanceOfSatisfying(AggregationException.class,
                        e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.CHECKPOINT_MISFIT));
    }

    @Test
    @DisplayName("a good newest checkpoint is loaded when the replica is created")
    void aGoodCheckpointIsLoaded() {
        writeCheckpoints();

        Replica replica = new Replica(settings(2));

        assertThat(replica.place(0).recordNumber()).isEqualTo(7);
        assertThat(replica.place(1).recordNumber()).isEqualTo(3);
        assertThat(replica.ready()).isFalse();
        assertThat(replica.stoppedBecause()).isNull();
        assertThat(replica.inspect(records -> { }, 1_000_000L)).as("a replica that does not run reads nothing")
                .isFalse();
        assertThat(replica.member(0)).isEqualTo(-1);
        assertThat(replica.openRecords()).isZero();
    }
}
