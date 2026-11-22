/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.Codec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [ChronicleQueueTransport] + [ChronicleQueueTransportMatchingSide].
///
/// Simulates two JVMs by opening both sides of the transport against the same
/// temp directory and asserting that commands written on one side are read by
/// the other, and vice versa for events. Uses a trivial `Long`/`Long` codec
/// to keep the test focused on the IPC pipe rather than codec semantics.
class ChronicleQueueTransportTest {

    /// Trivial codec: encodes a `Long` as 8 bytes, decodes 8 bytes back.
    /// Same encoding for commands and events.
    private static final Codec<Long, Long> LONG_CODEC = new Codec<>() {
        @Override
        public int encode(final Long command, final ByteBuffer buffer, final int offset) {
            buffer.putLong(offset, command);
            return 8;
        }

        @Override
        public Long decode(final ByteBuffer buffer, final int offset) {
            return buffer.getLong(offset);
        }

        @Override
        public int encodeEvent(final Long event, final ByteBuffer buffer, final int offset) {
            buffer.putLong(offset, event);
            return 8;
        }

        @Override
        public Long decodeCommand(final ByteBuffer buffer, final int offset) {
            return buffer.getLong(offset);
        }
    };

    @Test
    @DisplayName("command written by session side is read by matching side")
    void commandWrittenBySessionSideIsReadByMatchingSide(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {

            assertThat(session.send(42L)).isTrue();
            assertThat(session.send(43L)).isTrue();
            assertThat(session.send(44L)).isTrue();

            assertThat(matching.poll()).isEqualTo(42L);
            assertThat(matching.poll()).isEqualTo(43L);
            assertThat(matching.poll()).isEqualTo(44L);
            assertThat(matching.poll()).isNull();
        }
    }

    /// T-0242: several threads of the session process send commands (the order-entry poller, the
    /// good-till-date monitor, the outbound-event poller). Before, the second thread to send got a
    /// `ThreadingIllegalStateException` from Chronicle Queue and its command was lost.
    @Test
    @DisplayName("commands sent from several threads all arrive and each threads stay in order")
    void commandsSentFromSeveralThreadsAllArriveAndEachThreadsStayInOrder(final @TempDir Path tmp)
            throws Exception {
        int threads = 4;
        int perThread = 200;
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {
            java.util.List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            java.util.List<Thread> senders = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final long base = (t + 1) * 1_000_000L;
                Thread sender = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            if (!session.send(base + i)) {
                                throw new IllegalStateException("send refused");
                            }
                        }
                    } catch (final Throwable e) {
                        failures.add(e);
                    }
                }, "sender-" + t);
                senders.add(sender);
                sender.start();
            }
            start.countDown();
            for (final Thread sender : senders) {
                sender.join(20_000);
            }

            assertThat(failures).isEmpty();
            java.util.Map<Long, Long> lastOfThread = new java.util.HashMap<>();
            int received = 0;
            for (Long command = matching.poll(); command != null; command = matching.poll()) {
                long thread = command / 1_000_000L;
                Long previous = lastOfThread.put(thread, command);
                assertThat(previous == null || previous < command).as("thread %d in order", thread).isTrue();
                received++;
            }
            assertThat(received).isEqualTo(threads * perThread);
            assertThat(lastOfThread).hasSize(threads);
        }
    }

    @Test
    @DisplayName("event written by matching side is read by session side")
    void eventWrittenByMatchingSideIsReadBySessionSide(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {

            assertThat(matching.send(100L)).isTrue();
            assertThat(matching.send(200L)).isTrue();

            assertThat(session.poll()).isEqualTo(100L);
            assertThat(session.poll()).isEqualTo(200L);
            assertThat(session.poll()).isNull();
        }
    }

    @Test
    @DisplayName("drain returns count and invokes handler per event")
    void drainReturnsCountAndInvokesHandlerPerEvent(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {

            matching.send(1L);
            matching.send(2L);
            matching.send(3L);

            List<Long> drained = new ArrayList<>();
            int n = session.drain(drained::add, 10);

            assertThat(n).isEqualTo(3);
            assertThat(drained).containsExactly(1L, 2L, 3L);
        }
    }

    @Test
    @DisplayName("drain respects limit")
    void drainRespectsLimit(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {

            for (long i = 1; i <= 10; i++) {
                matching.send(i);
            }

            List<Long> drained = new ArrayList<>();
            int n = session.drain(drained::add, 3);

            assertThat(n).isEqualTo(3);
            assertThat(drained).containsExactly(1L, 2L, 3L);
        }
    }

    @Test
    @DisplayName("after close send returns false poll returns null")
    void afterCloseSendReturnsFalsePollReturnsNull(final @TempDir Path tmp) {
        var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
        var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC);

        session.close();
        matching.close();

        assertThat(session.send(99L)).isFalse();
        assertThat(matching.send(99L)).isFalse();
        assertThat(session.poll()).isNull();
        assertThat(matching.poll()).isNull();
    }

    @Test
    @DisplayName("matching side drain hands over each command up to the limit and nothing after close")
    void matchingSideDrainHandsOverEachCommandUpToTheLimit(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {
            for (long i = 1; i <= 3; i++) {
                session.send(i);
            }
            List<Long> received = new ArrayList<>();
            assertThat(matching.drain(received::add, 2)).isEqualTo(2);
            assertThat(received).containsExactly(1L, 2L);
            assertThat(matching.drain(received::add, 10)).isEqualTo(1);
            assertThat(received).containsExactly(1L, 2L, 3L);

            session.send(4L);
            matching.close();
            assertThat(matching.drain(received::add, 10)).isZero();
            assertThat(received).hasSize(3);
        }
    }

    /// An entry larger than the decode buffer is refused, on both sides.
    @Test
    @DisplayName("an entry larger than the buffer is refused")
    void anEntryLargerThanTheBufferIsRefused(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC, 8);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC, 8)) {
            for (final String queue : new String[] {"events", "commands"}) {
                try (ChronicleQueue raw = ChronicleQueue.singleBuilder(tmp.resolve(queue))
                        .rollCycle(LegacyRollCycles.DAILY).build()) {
                    ExcerptAppender appender = raw.createAppender();
                    try (DocumentContext dc = appender.writingDocument()) {
                        dc.wire().bytes().write(new byte[16]);
                    }
                }
            }
            assertThatThrownBy(session::poll).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Event larger than decode buffer: 16 > 8");
            assertThatThrownBy(matching::poll).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Command larger than decode buffer: 16 > 8");
        }
    }

    @Test
    @DisplayName("bidirectional send and receive in one session")
    void bidirectionalSendAndReceiveInOneSession(final @TempDir Path tmp) {
        try (var session = new ChronicleQueueTransport<>(tmp, LONG_CODEC);
             var matching = new ChronicleQueueTransportMatchingSide<>(tmp, LONG_CODEC)) {

            // Session sends commands
            session.send(10L);
            session.send(20L);

            // Matching reads commands and sends events back
            assertThat(matching.poll()).isEqualTo(10L);
            assertThat(matching.poll()).isEqualTo(20L);
            matching.send(100L);
            matching.send(200L);

            // Session reads events
            assertThat(session.poll()).isEqualTo(100L);
            assertThat(session.poll()).isEqualTo(200L);
        }
    }
}
