/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 RTX-6: a mapped store survives a restart with its numbers, messages, written mark,
/// evicted count and journal positions, and a position the last append did not raise is raised from
/// that append's record when the store is opened again.
@Tag("unit")
class MappedFixpMessageStoreTest {

    private static final long DATA = RingFixpMessageStore.MIN_DATA_CAPACITY;
    private static final Geometry GEOMETRY = new Geometry(4, DATA, 2);

    @TempDir
    Path dir;

    private final UnsafeBuffer message = new UnsafeBuffer(new byte[50_000]);
    private final UnsafeBuffer copy = new UnsafeBuffer(new byte[50_000]);

    @Test
    @DisplayName("reopened, the store has what it had and carries on around the ring")
    void reopen() {
        Path file = dir.resolve("a/b/s.dat");
        try (MappedFixpMessageStore store = open(file, GEOMETRY, 1, 2)) {
            assertThat(store.file()).isEqualTo(file);
            for (int seqNo = 1; seqNo <= 5; seqNo++) {
                fill(seqNo, 40_000);
                store.append(message, 0, 40_000, seqNo % 2, 10L * seqNo);
            }
            store.markWritten(3);
        }
        Geometry other = new Geometry(9, DATA * 2, 1);
        try (MappedFixpMessageStore store = open(file, other, 1, 2)) {
            assertThat(store.indexCapacity()).isEqualTo(4);
            assertThat(store.dataCapacity()).isEqualTo(DATA);
            assertThat(store.shardCount()).isEqualTo(2);
            assertThat(store.sessionIdHigh()).isEqualTo(1);
            assertThat(store.sessionIdLow()).isEqualTo(2);
            assertThat(store.nextSeqNo()).isEqualTo(6);
            assertThat(store.firstRetained()).isEqualTo(3);
            assertThat(store.highestWritten()).isEqualTo(3);
            assertThat(store.evictedUnsent()).isEqualTo(2);
            assertThat(store.journalPosition(0)).isEqualTo(40);
            assertThat(store.journalPosition(1)).isEqualTo(50);
            fill(6, 40_000);
            assertThat(store.append(message, 0, 40_000, 0, 60)).isEqualTo(6);
            for (long seqNo = 4; seqNo <= 6; seqNo++) {
                assertThat(store.read(seqNo, copy, 0)).isEqualTo(40_000);
                assertThat(copy.getByte(39_999)).isEqualTo((byte) (seqNo + 39_999));
            }
        }
    }

    @Test
    @DisplayName("a position the last append did not raise is raised from its record on reopening")
    void reconcilesTheLastPosition() throws IOException {
        Path file = dir.resolve("s.dat");
        try (MappedFixpMessageStore store = open(file, GEOMETRY, 1, 2)) {
            store.append(message, 0, 10, 1, 77);
        }
        putLong(file, RingFixpMessageStore.POSITIONS_OFFSET + Long.BYTES, OrderEntrySink.NO_POSITION);
        try (MappedFixpMessageStore store = open(file, GEOMETRY, 1, 2)) {
            assertThat(store.journalPosition(1)).isEqualTo(77);
            assertThat(store.holds(1, 77)).isTrue();
        }
    }

    @Test
    @DisplayName("a store cut empty reopens empty and takes the next number")
    void reopenEmpty() {
        Path file = dir.resolve("s.dat");
        try (MappedFixpMessageStore store = open(file, GEOMETRY, 1, 2)) {
            store.append(message, 0, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
            store.markWritten(1);
            store.cutWritten();
        }
        try (MappedFixpMessageStore store = open(file, GEOMETRY, 1, 2)) {
            assertThat(store.firstRetained()).isEqualTo(2);
            fill(2, 10);
            assertThat(store.append(message, 0, 10, 0, 1)).isEqualTo(2);
            assertThat(store.read(2, copy, 0)).isEqualTo(10);
            assertThat(copy.getByte(9)).isEqualTo((byte) 11);
        }
    }

    @Test
    @DisplayName("another FIXP session's file, or one that is not a store, is refused")
    void refusals() throws IOException {
        Path file = dir.resolve("s.dat");
        open(file, GEOMETRY, 1, 2).close();
        assertThatThrownBy(() -> open(file, GEOMETRY, 1, 3))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("another FIXP session");
        assertThatThrownBy(() -> open(file, GEOMETRY, 9, 2))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("another FIXP session");
        putInt(file, RingFixpMessageStore.VERSION_OFFSET, 99);
        assertThatThrownBy(() -> open(file, GEOMETRY, 1, 2))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("version 1");
        Path other = dir.resolve("other.dat");
        Files.write(other, new byte[] {1, 2, 3, 4});
        assertThatThrownBy(() -> open(other, GEOMETRY, 1, 2))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a file that cannot be opened is an I/O failure naming it; a second close changes nothing")
    void ioFailureAndClose() throws IOException {
        Path blocker = dir.resolve("blocker");
        Files.write(blocker, new byte[] {1});
        assertThatThrownBy(() -> open(blocker.resolve("s.dat"), GEOMETRY, 1, 2))
                .isInstanceOf(java.io.UncheckedIOException.class).hasMessageContaining("cannot open the store");
        MappedFixpMessageStore store = open(dir.resolve("s.dat"), GEOMETRY, 1, 2);
        store.close();
        store.close();
    }

    @Test
    @DisplayName("a geometry is checked, and one from a retention holds no more messages than its bytes can")
    void geometry() {
        assertThat(Geometry.of(1_000_000, DATA + 5, 1)).isEqualTo(new Geometry(DATA / 24, DATA, 1));
        assertThat(Geometry.of(10, DATA, 3)).isEqualTo(new Geometry(10, DATA, 3));
        assertThatThrownBy(() -> new Geometry(0, DATA, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Geometry(RingFixpMessageStore.MAX_INDEX_CAPACITY + 1, DATA, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Geometry(1, DATA - 8, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Geometry(1, DATA + 4, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Geometry(1, RingFixpMessageStore.MAX_DATA_CAPACITY + 8, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Geometry(1, DATA, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Geometry(1, DATA, RingFixpMessageStore.MAX_SHARDS + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static MappedFixpMessageStore open(final Path file, final Geometry geometry, final long high,
            final long low) {
        return MappedFixpMessageStore.open("C", FixpEvictionListener.warning(), file, geometry, high, low);
    }

    private void fill(final long seqNo, final int length) {
        for (int i = 0; i < length; i++) {
            message.putByte(i, (byte) (seqNo + i));
        }
    }

    private static void putLong(final Path file, final long offset, final long value) throws IOException {
        write(file, offset, ByteBuffer.allocate(Long.BYTES).order(ByteOrder.nativeOrder()).putLong(0, value));
    }

    private static void putInt(final Path file, final long offset, final int value) throws IOException {
        write(file, offset, ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.nativeOrder()).putInt(0, value));
    }

    private static void write(final Path file, final long offset, final ByteBuffer bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.write(bytes, offset);
        }
    }
}
