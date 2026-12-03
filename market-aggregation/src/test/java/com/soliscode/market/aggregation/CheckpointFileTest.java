/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.CRC32C;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0539 (ADR 055, section 7): a checkpoint's file holds a state whole, a state has one file, and
/// a file of another format or with a wrong byte is refused before a record of it is read.
@Tag("unit")
class CheckpointFileTest {

    private static final long FIRST = 0x7777L;

    @TempDir
    private Path dir;

    private static OrderRecord open(final OrderRecords records, final int shard, final long recordNumber,
            final long orderId, final String sender, final String clOrdId, final boolean suspended) {
        return records.open(new OrderRecord.Origin(shard, recordNumber, FIRST + shard, recordNumber + 1000, 1,
                recordNumber * 64, orderId, 3, 9, 2), sender, clOrdId, new byte[] {(byte) orderId, 5, (byte) 0xE9},
                suspended, 100);
    }

    private static OrderRecords state(final boolean reversed) {
        OrderRecords records = new OrderRecords(3);
        Runnable[] opens = {
            () -> open(records, 0, 4, 10, "S1", "A", false),
            () -> open(records, 0, 9, 11, "S1", "café", true),
            () -> open(records, 1, 2, 12, "", "C", false),
        };
        if (reversed) {
            for (int i = opens.length - 1; i >= 0; i--) {
                opens[i].run();
            }
        } else {
            Arrays.stream(opens).forEach(Runnable::run);
        }
        records.report(0, 10, ExecType.PARTIAL_FILL.wireValue(), 0, 30, 70, "");
        records.report(0, 10, ExecType.REPLACE.wireValue(), 0, 0, 50, "A2");
        records.fence(1, 44);
        records.incompleteFrom(1, 2);
        records.applied(0, new Place(FIRST, FIRST + 5, 0, 1009, 2, 9, 576));
        records.applied(1, new Place(FIRST + 1, FIRST + 1, 7, 1002, 1, 2, 128));
        return records;
    }

    @Test
    @DisplayName("a state is read back whole: places, records, the moved instruments and the incomplete marks")
    void roundTrip() {
        Path file = dir.resolve("a.ckpt");
        CheckpointFile.write(state(false), file);

        OrderRecords read = CheckpointFile.read(file, 3);

        assertThat(read.place(0)).isEqualTo(new Place(FIRST, FIRST + 5, 0, 1009, 2, 9, 576));
        assertThat(read.place(1)).as("the record's own shard number is kept")
                .isEqualTo(new Place(FIRST + 1, FIRST + 1, 7, 1002, 1, 2, 128));
        assertThat(read.place(2)).isNull();
        assertThat(read.moved()).containsExactly(new OrderRecords.Moved(1, 44));
        assertThat(read.incomplete()).containsExactly(java.util.Map.entry(1, 2L));
        assertThat(read.size()).isEqualTo(3);
        OrderRecord replaced = read.find("S1", "A2").get(0);
        assertThat(replaced.origin()).isEqualTo(new OrderRecord.Origin(0, 4, FIRST, 1004, 1, 256, 10, 3, 9, 2));
        assertThat(replaced.openQuantity()).isEqualTo(50);
        assertThat(replaced.doneQuantity()).isEqualTo(30);
        assertThat(replaced.replaced()).isTrue();
        assertThat(replaced.block()).containsExactly(10, 5, 0xE9);
        OrderRecord suspended = read.find("S1", "café").get(0);
        assertThat(suspended.suspended()).isTrue();
        assertThat(read.find("", "C")).hasSize(1);
        // What was read goes on as the state that was written: a report finds its record by order id.
        read.report(1, 12, ExecType.CANCELLED.wireValue(), 0, 0, 0, "");
        assertThat(read.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("a state has one file, byte for byte, however it was reached and whatever was passed by")
    void oneFileForAState() throws IOException {
        OrderRecords one = state(false);
        OrderRecords other = state(true);
        other.report(2, 999, ExecType.FILL.wireValue(), 0, 1, 0, ""); // counted, and not part of the state
        Path first = dir.resolve("one.ckpt");
        Path second = dir.resolve("other.ckpt");

        CheckpointFile.write(one, first);
        CheckpointFile.write(other, second);

        assertThat(other.reportsPassedBy(2)).isEqualTo(1);
        assertThat(Files.readAllBytes(second)).isEqualTo(Files.readAllBytes(first));
        Path again = dir.resolve("again.ckpt");
        CheckpointFile.write(CheckpointFile.read(first, 3), again);
        assertThat(Files.readAllBytes(again)).isEqualTo(Files.readAllBytes(first));
    }

    @Test
    @DisplayName("the heading gives the places and the incomplete marks, and how far on the checkpoint is")
    void heading() {
        Path file = dir.resolve("a.ckpt");
        CheckpointFile.write(state(false), file);

        CheckpointFile.Heading heading = CheckpointFile.heading(file);

        assertThat(heading.places()).hasSize(3);
        assertThat(heading.places().get(2)).isNull();
        assertThat(heading.progress()).isEqualTo(11);
        assertThat(heading.incompleteFrom()).containsExactly(java.util.Map.entry(1, 2L));
    }

    @Test
    @DisplayName("a checkpoint with more shards than the replica reads is refused; one with fewer is read")
    void shardCounts() {
        Path file = dir.resolve("a.ckpt");
        CheckpointFile.write(state(false), file);

        assertThatThrownBy(() -> CheckpointFile.read(file, 2))
                .isInstanceOfSatisfying(AggregationException.class,
                        e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.CHECKPOINT_MISFIT))
                .hasMessageContaining("has 3 shards").hasMessageContaining("set to read 2");
        OrderRecords wider = CheckpointFile.read(file, 4);
        assertThat(wider.shardCount()).isEqualTo(4);
        assertThat(wider.place(3)).isNull();
    }

    @Test
    @DisplayName("a file of another format version is refused, though its checksum is right")
    void anotherVersionIsRefused() throws IOException {
        Path file = dir.resolve("old.ckpt");
        CheckpointFile.write(state(false), file);
        byte[] bytes = Files.readAllBytes(file);
        ByteBuffer.wrap(bytes).putInt(Long.BYTES, CheckpointFile.FORMAT_VERSION - 1);
        CRC32C checksum = new CRC32C();
        checksum.update(bytes, 0, bytes.length - Integer.BYTES);
        ByteBuffer.wrap(bytes).putInt(bytes.length - Integer.BYTES, (int) checksum.getValue());
        Files.write(file, bytes);

        assertRefused(file, "is of format version 0; this release reads version 1");
    }

    @Test
    @DisplayName("a wrong mark, a changed byte, a cut file and a file with bytes added are each refused")
    void damageIsRefused() throws IOException {
        Path good = dir.resolve("good.ckpt");
        CheckpointFile.write(state(false), good);
        byte[] bytes = Files.readAllBytes(good);

        byte[] mark = bytes.clone();
        mark[0] ^= 1;
        assertRefused(Files.write(dir.resolve("mark.ckpt"), mark), "does not start with a checkpoint's mark");

        byte[] changed = bytes.clone();
        changed[bytes.length / 2] ^= 0x40;
        assertRefused(Files.write(dir.resolve("changed.ckpt"), changed), "its checksum is");

        assertRefused(Files.write(dir.resolve("cut.ckpt"), Arrays.copyOf(bytes, bytes.length - 7)),
                "it says that it is " + bytes.length + " bytes and is " + (bytes.length - 7));
        assertRefused(Files.write(dir.resolve("longer.ckpt"), Arrays.copyOf(bytes, bytes.length + 4)),
                "it says that it is " + bytes.length + " bytes and is " + (bytes.length + 4));
        assertRefused(Files.write(dir.resolve("short.ckpt"), Arrays.copyOf(bytes, 10)),
                "shorter than a checkpoint's start");
    }

    private static void assertRefused(final Path file, final String what) {
        for (final Runnable read : new Runnable[] {() -> CheckpointFile.check(file),
            () -> CheckpointFile.read(file, 3), () -> CheckpointFile.heading(file)}) {
            assertThatThrownBy(read::run)
                    .isInstanceOfSatisfying(AggregationException.class,
                            e -> assertThat(e.reason()).isEqualTo(AggregationException.Reason.CHECKPOINT_REFUSED))
                    .hasMessageContaining(String.valueOf(file)).hasMessageContaining(what);
        }
    }
}
