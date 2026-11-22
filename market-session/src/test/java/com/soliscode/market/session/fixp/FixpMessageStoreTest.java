/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 design §3.4 and §3.6 (RTX-1, RTX-4, RTX-6): both stores number from 1, keep what
/// the retention allows and evict the oldest first, count a message evicted before any connection
/// wrote it, cut what was written at the end of day, and keep the highest journal position per shard.
@Tag("unit")
class FixpMessageStoreTest {

    @TempDir
    static Path dir;

    private static final long ID_HIGH = 0x1234L;
    private static final long ID_LOW = 0x5678L;
    private static final long DATA = RingFixpMessageStore.MIN_DATA_CAPACITY;

    private static final List<String> EVICTED = new ArrayList<>();
    private static final FixpEvictionListener EVICTIONS = (label, seqNo, buffer, offset, length) ->
            EVICTED.add(label + ":" + seqNo + ":" + length + ":" + (buffer.getByte(offset + length - 1) & 0xFF));

    private static int files;

    private final UnsafeBuffer message = new UnsafeBuffer(new byte[(int) DATA]);
    private final UnsafeBuffer copy = new UnsafeBuffer(new byte[(int) DATA]);
    private FixpMessageStore store =
            InMemoryFixpMessageStore.create("x", FixpEvictionListener.warning(), Geometry.of(1, DATA, 1), 0, 0);

    static Stream<Arguments> stores() {
        BiFunction<String, Geometry, FixpMessageStore> memory =
                (label, geometry) -> InMemoryFixpMessageStore.create(label, EVICTIONS, geometry, ID_HIGH, ID_LOW);
        BiFunction<String, Geometry, FixpMessageStore> mapped = (label, geometry) -> MappedFixpMessageStore.open(label,
                EVICTIONS, dir.resolve("store-" + files++ + ".dat"), geometry, ID_HIGH, ID_LOW);
        return Stream.of(Arguments.of("in memory", memory), Arguments.of("mapped", mapped));
    }

    @AfterEach
    void close() {
        store.close();
        EVICTED.clear();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("messages are numbered from 1 and read back with their shard and position")
    void appendAndRead(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(10, DATA, 2));
        assertThat(store.nextSeqNo()).isEqualTo(1);
        assertThat(store.firstRetained()).isEqualTo(1);
        assertThat(store.highestWritten()).isZero();
        assertThat(store.shardCount()).isEqualTo(2);
        assertThat(store.indexCapacity()).isEqualTo(10);
        assertThat(store.dataCapacity()).isEqualTo(DATA);

        assertThat(append(1, 30, 0, 7)).isEqualTo(1);
        assertThat(append(2, 5, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(2);
        assertThat(store.nextSeqNo()).isEqualTo(3);
        assertThat(store.length(1)).isEqualTo(30);
        assertRead(1, 30);
        assertRead(2, 5);
        assertThat(store.shardOf(1)).isZero();
        assertThat(store.journalPositionOf(1)).isEqualTo(7);
        assertThat(store.shardOf(2)).isEqualTo(OrderEntrySink.NO_SHARD);
        assertThat(store.journalPositionOf(2)).isEqualTo(OrderEntrySink.NO_POSITION);
        assertThat(store.length(0)).isEqualTo(FixpMessageStore.NOT_RETAINED);
        assertThat(store.length(3)).isEqualTo(FixpMessageStore.NOT_RETAINED);
        assertThat(store.read(3, copy, 0)).isEqualTo(FixpMessageStore.NOT_RETAINED);
        assertThatThrownBy(() -> store.shardOf(3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.journalPositionOf(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("past the message count the oldest is evicted, and one no connection wrote is counted")
    void retentionByCount(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(3, DATA, 1));
        for (int seqNo = 1; seqNo <= 3; seqNo++) {
            append(seqNo, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        }
        store.markWritten(1);
        append(4, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        assertThat(store.firstRetained()).isEqualTo(2);
        assertThat(store.evictedUnsent()).isZero();
        append(5, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        assertThat(store.firstRetained()).isEqualTo(3);
        assertThat(store.evictedUnsent()).isEqualTo(1);
        assertThat(EVICTED).as("the unwritten message 2, with its bytes; not the written 1")
                .containsExactly("CLIENT1:2:10:11");
        assertThat(store.read(2, copy, 0)).isEqualTo(FixpMessageStore.NOT_RETAINED);
        assertRead(3, 10);
        assertRead(5, 10);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("past the bytes the oldest are evicted; a record that would wrap starts the ring again")
    void retentionByBytes(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(1000, DATA, 1));
        int length = 40_000;
        for (int seqNo = 1; seqNo <= 3; seqNo++) {
            append(seqNo, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        }
        assertThat(store.firstRetained()).isEqualTo(1);
        append(4, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        assertThat(store.firstRetained()).isEqualTo(2);
        assertThat(store.evictedUnsent()).isEqualTo(1);
        for (long seqNo = 2; seqNo <= 4; seqNo++) {
            assertRead(seqNo, length);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("around the ring many times, every retained message reads back intact and within the bytes")
    void manyTimesAround(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(500, DATA, 1));
        for (int seqNo = 1; seqNo <= 2000; seqNo++) {
            int length = 1 + seqNo * 7919 % 9000;
            append(seqNo, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
            long bytes = 0;
            for (long held = store.firstRetained(); held < store.nextSeqNo(); held++) {
                int heldLength = 1 + (int) held * 7919 % 9000;
                assertRead(held, heldLength);
                bytes += heldLength;
            }
            assertThat(bytes).isLessThanOrEqualTo(DATA);
            assertThat(store.nextSeqNo() - store.firstRetained()).isLessThanOrEqualTo(500);
        }
        assertThat(store.evictedUnsent()).isEqualTo(store.firstRetained() - 1);
        assertThat(EVICTED).hasSize((int) store.evictedUnsent());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a closed store throws rather than reads its buffers; a second close changes nothing")
    void closed(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(10, DATA, 1));
        append(1, 10, 0, 1);
        store.close();
        assertThatThrownBy(store::nextSeqNo).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> store.read(1, copy, 0)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> store.append(message, 0, 10, 0, 2)).isInstanceOf(IndexOutOfBoundsException.class);
        store.close();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("the highest written only rises, and cannot pass what is stored")
    void markWritten(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(10, DATA, 1));
        append(1, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        append(2, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        store.markWritten(2);
        store.markWritten(1);
        assertThat(store.highestWritten()).isEqualTo(2);
        assertThatThrownBy(() -> store.markWritten(3)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("message 3 not stored");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("T-0442: one message marked written past a gap leaves the gap unwritten, and counted if evicted")
    void markMessageWritten(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(3, DATA, 1));
        for (int seqNo = 1; seqNo <= 3; seqNo++) {
            append(seqNo, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        }
        store.markMessageWritten(1);
        store.markMessageWritten(3);
        assertThat(store.highestWritten()).isEqualTo(1);
        assertThat(store.isWritten(2)).isFalse();
        assertThat(store.isWritten(3)).isTrue();
        assertThat(store.length(3)).isEqualTo(10);
        assertRead(3, 10);

        append(4, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        append(5, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        assertThat(store.evictedUnsent()).as("2 evicted unwritten, 1 and 3 written").isEqualTo(1);
        assertThat(store.isWritten(1)).isTrue();
        store.markMessageWritten(1);
        store.markMessageWritten(4);
        assertThat(store.highestWritten()).as("over 3, written, to 4").isEqualTo(4);
        assertThatThrownBy(() -> store.markMessageWritten(6)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("the end-of-day cut evicts what was written, uncounted, and the numbers continue")
    void cutWritten(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(10, DATA, 1));
        store.cutWritten();
        assertThat(store.firstRetained()).isEqualTo(1);
        for (int seqNo = 1; seqNo <= 5; seqNo++) {
            append(seqNo, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        }
        store.cutWritten();
        assertThat(store.firstRetained()).isEqualTo(1);
        store.markWritten(3);
        store.cutWritten();
        assertThat(store.firstRetained()).isEqualTo(4);
        assertThat(store.evictedUnsent()).isZero();
        assertThat(append(6, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(6);
        store.markWritten(6);
        store.cutWritten();
        assertThat(store.firstRetained()).isEqualTo(7);
        assertThat(append(7, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(7);
        assertRead(7, 10);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("two shards interleaved: each keeps its own highest position, compared only within it")
    void shardPositions(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(10, DATA, 2));
        assertThat(store.journalPosition(0)).isEqualTo(OrderEntrySink.NO_POSITION);
        assertThat(store.holds(0, 0)).isFalse();
        append(1, 10, 0, 100);
        append(2, 10, 1, 5);
        append(3, 10, 0, 101);
        append(4, 10, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        append(5, 10, 1, 4);
        assertThat(store.journalPosition(0)).isEqualTo(101);
        assertThat(store.journalPosition(1)).isEqualTo(5);
        assertThat(store.holds(0, 101)).isTrue();
        assertThat(store.holds(0, 102)).isFalse();
        assertThat(store.holds(1, 5)).isTrue();
        assertThat(store.holds(1, 6)).isFalse();
        assertThat(store.holds(OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isFalse();
        assertThatThrownBy(() -> store.journalPosition(2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.journalPosition(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a shard not the store's and a message longer than the store are refused, and nothing is stored")
    void refusals(final String kind, final BiFunction<String, Geometry, FixpMessageStore> factory) {
        store = factory.apply("CLIENT1", new Geometry(10, DATA, 1));
        assertThatThrownBy(() -> store.append(message, 0, 10, 1, 0)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shard 1");
        assertThatThrownBy(() -> store.append(message, 0, 10, -2, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.append(message, 0, (int) DATA, 0, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("longer than the store");
        assertThat(store.nextSeqNo()).isEqualTo(1);
    }

    private long append(final long seqNo, final int length, final int shard, final long position) {
        for (int i = 0; i < length; i++) {
            message.putByte(i, (byte) (seqNo + i));
        }
        return store.append(message, 0, length, shard, position);
    }

    private void assertRead(final long seqNo, final int length) {
        assertThat(store.read(seqNo, copy, 0)).isEqualTo(length);
        int mismatch = -1;
        for (int i = 0; i < length && mismatch < 0; i++) {
            if (copy.getByte(i) != (byte) (seqNo + i)) {
                mismatch = i;
            }
        }
        assertThat(mismatch).as("first byte of message %d that differs", seqNo).isEqualTo(-1);
    }
}
