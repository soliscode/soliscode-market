/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.fixp.FixpSessionState.Status;
import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 042 design §3.1, §3.4, §3.6: a configured session's appends, its supersession with the
/// unwritten messages carried over, the end-of-day cut, and its state and store across a restart
/// (RTX-6).
@Tag("unit")
class FixpSessionTest {

    private static final String COMP_ID = FixpFixture.CLIENT;
    private static final int LENGTH = FixpOutboundHeader.MIN_LENGTH + Long.BYTES;
    private static final VenueClock CLOCK = VenueClock.of(Clock.fixed(Instant.ofEpochMilli(5), ZoneOffset.UTC));

    @TempDir
    Path dir;

    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[LENGTH]);

    FixpSessionTest() {
        Sofh.write(frame, 0, LENGTH);
        new MessageHeaderEncoder().wrap(frame, Sofh.HEADER_LENGTH).blockLength(LENGTH - Sofh.MIN_FRAME_LENGTH)
                .templateId(10).schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(1);
    }

    private long append(final FixpSession session, final long marker, final int shard, final long position) {
        frame.putLong(FixpOutboundHeader.MIN_LENGTH, marker, ByteOrder.LITTLE_ENDIAN);
        return session.append(frame, 0, LENGTH, shard, position);
    }

    private static FixpMessageStore store(final FixpSession session) {
        FixpMessageStore store = session.store();
        assertThat(store).isNotNull();
        return store;
    }

    private FixpStores mapped() {
        return FixpStores.mapped(dir, FixpFixture.GEOMETRY, FixpEvictionListener.warning());
    }

    @Test
    @DisplayName("an append writes seqNum and the sending time in place and clears possRetrans")
    void header() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID),
                FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()), CLOCK)) {
            assertThat(append(session, 1, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION))
                    .isEqualTo(FixpSession.NOT_APPENDED);
            session.negotiate(1, 2);
            frame.putByte(FixpOutboundHeader.POSS_RETRANS_OFFSET, (byte) 1);

            assertThat(append(session, 1, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(1);
            assertThat(append(session, 2, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(2);

            UnsafeBuffer read = new UnsafeBuffer(new byte[LENGTH]);
            store(session).read(2, read, 0);
            assertThat(read.getLong(FixpOutboundHeader.SEQ_NUM_OFFSET, ByteOrder.LITTLE_ENDIAN)).isEqualTo(2);
            assertThat(read.getLong(FixpOutboundHeader.SENDING_TIME_OFFSET, ByteOrder.LITTLE_ENDIAN))
                    .isEqualTo(5_000_000L);
            assertThat(read.getByte(FixpOutboundHeader.POSS_RETRANS_OFFSET)).isZero();
            assertThat(session.appendedBytes()).isEqualTo(2L * LENGTH);
            assertThat(session.compId()).isEqualTo(COMP_ID);
            assertThat(session.info().senderCompId()).isEqualTo(FixpFixture.VENUE);
        }
    }

    @Test
    @DisplayName("RTX-6: the state, the numbers and the messages with their journal positions survive a restart")
    void restart() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            session.negotiate(1, 2);
            session.state().highestAccepted(7);
            append(session, 10, 0, 100);
            append(session, 11, 1, 200);
            append(session, 12, 0, 101);
        }
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            assertThat(session.state().status()).isEqualTo(Status.NEGOTIATED);
            assertThat(session.state().highestAccepted()).isEqualTo(7);
            FixpMessageStore store = store(session);
            assertThat(store.nextSeqNo()).isEqualTo(4);
            assertThat(store.journalPosition(0)).isEqualTo(101);
            assertThat(store.journalPosition(1)).isEqualTo(200);
            assertThat(store.holds(0, 100)).isTrue();
            assertThat(append(session, 13, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(4);
        }
    }

    @Test
    @DisplayName("T-0513: a session that is given a store before any Negotiate takes messages into it, no client "
            + "can negotiate its id, and the first Negotiate carries the messages over")
    void aStoreBeforeAnyNegotiate() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID),
                FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()), CLOCK)) {
            assertThat(append(session, 9, 0, 100)).as("no store yet").isEqualTo(FixpSession.NOT_APPENDED);

            session.startStore();
            assertThat(append(session, 10, 0, 100)).isEqualTo(1);
            assertThat(append(session, 11, 0, 101)).isEqualTo(2);
            assertThat(session.isTaken(0, 0)).as("the store's own id cannot be negotiated").isTrue();
            session.startStore();
            assertThat(store(session).nextSeqNo()).as("a second call changes nothing").isEqualTo(3);

            session.negotiate(1, 2);

            FixpMessageStore store = store(session);
            assertThat(store.nextSeqNo()).as("both carried over").isEqualTo(3);
            UnsafeBuffer read = new UnsafeBuffer(new byte[LENGTH]);
            store.read(2, read, 0);
            assertThat(read.getLong(FixpOutboundHeader.MIN_LENGTH, ByteOrder.LITTLE_ENDIAN)).isEqualTo(11);
            assertThat(store.holds(0, 101)).isTrue();
            assertThat(session.isTaken(0, 0)).as("the first store is gone").isFalse();
        }
    }

    @Test
    @DisplayName("T-0513: a session counts the messages that its stores dropped unwritten, the stores before the "
            + "current one too")
    void theSessionCountsWhatItsStoresDroppedUnwritten() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID),
                FixpStores.inMemory(Geometry.of(8, 1 << 20, 1), FixpEvictionListener.warning()), CLOCK)) {
            assertThat(session.evictedUnsent()).as("no store").isZero();
            session.startStore();
            for (int i = 1; i <= 10; i++) {
                append(session, i, 0, 100 + i);
            }
            long dropped = session.evictedUnsent();
            assertThat(dropped).as("ten into a store of eight").isEqualTo(2);

            session.negotiate(1, 2);

            assertThat(session.evictedUnsent()).as("kept across the Negotiate").isGreaterThanOrEqualTo(dropped);
        }
    }

    @Test
    @DisplayName("design §3.1: supersession carries each unwritten message over, renumbered, and no written one")
    void supersession() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            session.negotiate(1, 2);
            append(session, 10, 0, 100);
            append(session, 11, 1, 200);
            append(session, 12, 0, 101);
            store(session).markWritten(1);
            store(session).markMessageWritten(3);
            Path old = FixpFiles.store(dir, COMP_ID, 1, 2);
            assertThat(old).exists();

            session.negotiate(3, 4);

            assertThat(old).doesNotExist();
            assertThat(FixpFiles.store(dir, COMP_ID, 3, 4)).exists();
            FixpMessageStore store = store(session);
            assertThat(store.nextSeqNo()).as("only 2 carried: 3 was written").isEqualTo(2);
            assertThat(store.highestWritten()).isZero();
            UnsafeBuffer read = new UnsafeBuffer(new byte[LENGTH]);
            store.read(1, read, 0);
            assertThat(read.getLong(FixpOutboundHeader.SEQ_NUM_OFFSET, ByteOrder.LITTLE_ENDIAN)).isEqualTo(1);
            assertThat(read.getLong(FixpOutboundHeader.MIN_LENGTH, ByteOrder.LITTLE_ENDIAN)).isEqualTo(11);
            assertThat(store.shardOf(1)).isEqualTo(1);
            assertThat(store.holds(0, 101)).as("the old store's position, carried without its record").isTrue();
            assertThat(session.appendedBytes()).isEqualTo(LENGTH);
            assertThat(session.state().isUsed(1, 2)).isTrue();
        }
    }

    @Test
    @DisplayName("RTX-6: a supersession keeps the old store's journal positions, every message written or not")
    void positionsKept() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            session.negotiate(1, 2);
            append(session, 10, 0, 100);
            append(session, 11, 1, 200);
            store(session).markWritten(2);

            session.negotiate(3, 4);

            FixpMessageStore store = store(session);
            assertThat(store.nextSeqNo()).isEqualTo(1);
            assertThat(store.holds(0, 100)).isTrue();
            assertThat(store.holds(1, 200)).isTrue();
            assertThat(store.holds(1, 201)).isFalse();
        }
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            assertThat(store(session).holds(1, 200)).isTrue();
        }
    }

    @Test
    @DisplayName("once the state names the new id, a superseded store that cannot be removed is logged, not refused")
    void deleteFailure() {
        FixpStores inMemory = FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning());
        FixpStores failing = new FixpStores() {
            @Override
            public FixpSessionState state(final String compId) {
                return inMemory.state(compId);
            }

            @Override
            public boolean exists(final String compId, final long high, final long low) {
                return false;
            }

            @Override
            public java.util.@org.jspecify.annotations.Nullable UUID find(final String compId) {
                return null;
            }

            @Override
            public FixpMessageStore open(final String compId, final long high, final long low) {
                return inMemory.open(compId, high, low);
            }

            @Override
            public FixpMessageStore create(final String compId, final long high, final long low) {
                return inMemory.create(compId, high, low);
            }

            @Override
            public void prune(final String compId, final boolean keep, final long high, final long low) {
            }

            @Override
            public void delete(final String compId, final long high, final long low) {
                throw new java.io.UncheckedIOException(new java.io.IOException("permission denied"));
            }
        };
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), failing, CLOCK)) {
            session.negotiate(1, 2);
            session.negotiate(3, 4);
            assertThat(session.state().sessionIdHigh()).isEqualTo(3);
            assertThat(append(session, 1, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("at start-up, store files other than the current FIXP session's are removed")
    void prune() throws Exception {
        FixpStores stores = mapped();
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), stores, CLOCK)) {
            session.negotiate(1, 2);
        }
        stores.open(COMP_ID, 5, 6).close();
        Files.createDirectories(FixpFiles.sessionDirectory(dir, COMP_ID).resolve("stray"));
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), stores, CLOCK)) {
            assertThat(FixpFiles.store(dir, COMP_ID, 5, 6)).doesNotExist();
            assertThat(FixpFiles.sessionDirectory(dir, COMP_ID).resolve("stray")).isDirectory();
            assertThat(FixpFiles.store(dir, COMP_ID, 1, 2)).exists();
            assertThat(session.state().status()).isEqualTo(Status.NEGOTIATED);
        }
        FixpSessionState state = FixpSessionState.open(FixpFiles.state(dir, COMP_ID));
        state.status(Status.NONE);
        state.close();
        stores.open(COMP_ID, 7, 8).close();
        FixpSession.open(FixpFixture.info(COMP_ID), stores, CLOCK).close();
        assertThat(FixpFiles.store(dir, COMP_ID, 1, 2)).as("the id a NONE state names").exists();
        assertThat(FixpFiles.store(dir, COMP_ID, 7, 8)).doesNotExist();
    }

    @Test
    @DisplayName("a message over the 65,535-byte frame limit, or under the venue header, is a store failure")
    void tooLong() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID),
                FixpStores.inMemory(Geometry.of(8, 1 << 20, 1), FixpEvictionListener.warning()), CLOCK)) {
            session.negotiate(1, 2);
            UnsafeBuffer tiny = new UnsafeBuffer(new byte[64]);
            assertThat(session.append(tiny, 0, FixpOutboundHeader.MIN_LENGTH - 1, OrderEntrySink.NO_SHARD,
                    OrderEntrySink.NO_POSITION))
                    .isEqualTo(FixpSession.NOT_APPENDED);
            assertThat(session.storeFailed()).isTrue();
            session.negotiate(3, 4);
            UnsafeBuffer big = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES + 1]);
            assertThat(session.append(big, 0, big.capacity(), OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION))
                    .isEqualTo(FixpSession.NOT_APPENDED);
            assertThat(session.storeFailed()).isTrue();
        }
    }

    @Test
    @DisplayName("Codex: a stop inside begin, the status fallen to NONE, keeps the store the state names; carried")
    void stopInsideBegin() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            session.negotiate(1, 2);
            append(session, 10, 0, 100);
            append(session, 11, 0, 101);
        }
        try (FixpSessionState state = FixpSessionState.open(FixpFiles.state(dir, COMP_ID))) {
            state.status(Status.NONE);
        }
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            assertThat(session.state().status()).isEqualTo(Status.NONE);
            assertThat(FixpFiles.store(dir, COMP_ID, 1, 2)).exists();
            assertThat(session.isTaken(1, 2)).as("a retry with the kept store's id").isTrue();
            assertThatThrownBy(() -> session.negotiate(1, 2)).isInstanceOf(IllegalStateException.class);
            session.negotiate(3, 4);
            assertThat(store(session).nextSeqNo()).as("both carried").isEqualTo(3);
            assertThat(FixpFiles.store(dir, COMP_ID, 1, 2)).doesNotExist();
        }
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            assertThat(store(session).nextSeqNo()).as("the carried messages survive a restart").isEqualTo(3);
        }
    }

    @Test
    @DisplayName("Codex: an id torn by a stop inside begin names no store; the one left beside it is kept and carried")
    void tornId() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            session.negotiate(1, 2);
            append(session, 10, 0, 100);
        }
        try (FixpSessionState state = FixpSessionState.open(FixpFiles.state(dir, COMP_ID))) {
            state.begin(1, 9);
            state.status(Status.NONE);
        }
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), mapped(), CLOCK)) {
            assertThat(store(session).nextSeqNo()).isEqualTo(2);
            assertThat(session.isTaken(1, 2)).isTrue();
            session.negotiate(3, 4);
            assertThat(store(session).nextSeqNo()).as("carried").isEqualTo(2);
            assertThat(store(session).holds(0, 100)).isTrue();
            assertThat(FixpFiles.store(dir, COMP_ID, 1, 2)).doesNotExist();
        }
    }

    @Test
    @DisplayName("a store left under a new id by a Negotiate stopped part way is replaced, not reused")
    void leftoverStore() throws Exception {
        FixpStores stores = mapped();
        try (FixpMessageStore leftover = stores.open(COMP_ID, 3, 4)) {
            frame.putLong(FixpOutboundHeader.SEQ_NUM_OFFSET, 1);
            leftover.append(frame, 0, LENGTH, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
        }
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID), stores, CLOCK)) {
            session.negotiate(3, 4);
            assertThat(store(session).nextSeqNo()).isEqualTo(1);
        }
        stores.delete(COMP_ID, 9, 9);
        try (Stream<Path> files = Files.list(FixpFiles.sessionDirectory(dir, COMP_ID))) {
            assertThat(files).hasSize(2);
        }
    }

    @Test
    @DisplayName("design §3.5: the end-of-day cut clears the used ids and evicts what was written; numbering goes on")
    void endOfDay() {
        try (FixpSession session = FixpSession.open(FixpFixture.info(COMP_ID),
                FixpStores.inMemory(FixpFixture.GEOMETRY, FixpEvictionListener.warning()), CLOCK)) {
            session.endOfDay();
            session.negotiate(1, 2);
            session.negotiate(3, 4);
            append(session, 1, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
            append(session, 2, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
            store(session).markWritten(1);

            session.endOfDay();

            assertThat(session.state().usedCount()).isZero();
            assertThat(store(session).firstRetained()).isEqualTo(2);
            assertThat(append(session, 3, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)).isEqualTo(3);
        }
    }
}
