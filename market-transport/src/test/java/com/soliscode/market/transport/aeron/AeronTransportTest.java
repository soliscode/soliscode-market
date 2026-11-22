/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.aeron;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.Codec;
import com.soliscode.market.transport.aeron.AeronTransport.Endpoint;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — [AeronTransport]: the `AERON` matching channel, both sides against one embedded media
/// driver (as two processes would be against theirs).
class AeronTransportTest {

    /// Trivial codec: a command is a `Long` as 8 bytes, an event a `Long` negated, so a test can
    /// tell which method encoded it.
    private static final Codec<Long, Long> LONG_CODEC = new Codec<>() {
        @Override
        public int encode(final Long command, final ByteBuffer buffer, final int offset) {
            buffer.putLong(offset, command);
            return 8;
        }

        @Override
        public Long decode(final ByteBuffer buffer, final int offset) {
            return -buffer.getLong(offset);
        }

        @Override
        public int encodeEvent(final Long event, final ByteBuffer buffer, final int offset) {
            buffer.putLong(offset, -event);
            return 8;
        }

        @Override
        public Long decodeCommand(final ByteBuffer buffer, final int offset) {
            return buffer.getLong(offset);
        }
    };

    private static final Endpoint COMMANDS = new Endpoint("aeron:ipc", 1001);
    private static final Endpoint EVENTS = new Endpoint("aeron:ipc", 1002);

    private @Nullable MediaDriver driver;
    private @Nullable Aeron aeron;

    @BeforeEach
    void startDriver(final @TempDir Path dir) {
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .aeronDirectoryName(dir.resolve("aeron").toString())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    @AfterEach
    void stopDriver() {
        if (aeron != null) {
            aeron.close();
        }
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("commands go from the session side to the matching side and events back")
    void commandsGoFromTheSessionSideToTheMatchingSideAndEventsBack() {
        try (var session = AeronTransport.sessionSide(aeron(), LONG_CODEC, COMMANDS, EVENTS, 5_000);
             var matching = AeronTransport.matchingSide(aeron(), LONG_CODEC, COMMANDS, EVENTS, 5_000)) {
            awaitConnected(session, matching);

            assertThat(session.send(42L)).isTrue();
            assertThat(session.send(43L)).isTrue();
            assertThat(await(matching::poll)).isEqualTo(42L);
            assertThat(await(matching::poll)).isEqualTo(43L);
            assertThat(matching.poll()).isNull();

            assertThat(matching.send(7L)).as("the matching side sends events").isTrue();
            assertThat(await(session::poll)).isEqualTo(7L);
        }
    }

    @Test
    @DisplayName("commands sent from several threads all arrive and each threads stay in order")
    void commandsSentFromSeveralThreadsAllArriveAndEachThreadsStayInOrder() throws Exception {
        int threads = 4;
        int perThread = 500;
        try (var session = AeronTransport.sessionSide(aeron(), LONG_CODEC, COMMANDS, EVENTS, 5_000);
             var matching = AeronTransport.matchingSide(aeron(), LONG_CODEC, COMMANDS, EVENTS, 5_000)) {
            awaitConnected(session, matching);
            List<Throwable> failures = new CopyOnWriteArrayList<>();
            CountDownLatch start = new CountDownLatch(1);
            List<Thread> senders = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                long base = (t + 1) * 1_000_000L;
                Thread sender = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            assertThat(session.send(base + i)).isTrue();
                        }
                    } catch (final Throwable e) {
                        failures.add(e);
                    }
                });
                senders.add(sender);
                sender.start();
            }
            start.countDown();
            List<Long> received = new ArrayList<>();
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (received.size() < threads * perThread && System.nanoTime() < deadline) {
                matching.drain(received::add, 64);
            }
            for (final Thread sender : senders) {
                sender.join();
            }

            assertThat(failures).isEmpty();
            assertThat(received).hasSize(threads * perThread);
            for (int t = 0; t < threads; t++) {
                long base = (t + 1) * 1_000_000L;
                assertThat(received.stream().filter(v -> v / 1_000_000L == base / 1_000_000L).toList())
                        .isSorted().hasSize(perThread);
            }
        }
    }

    @Test
    @DisplayName("with no subscriber a send gives up after its timeout and returns false")
    void withNoSubscriberASendGivesUpAfterItsTimeoutAndReturnsFalse() {
        try (var session = AeronTransport.sessionSide(aeron(), LONG_CODEC, COMMANDS, EVENTS, 50)) {
            long started = System.nanoTime();

            assertThat(session.send(1L)).isFalse();
            assertThat(System.nanoTime() - started).isGreaterThanOrEqualTo(50_000_000L);
        }
    }

    @Test
    @DisplayName("after close send and poll do nothing")
    void afterCloseSendAndPollDoNothing() {
        var session = AeronTransport.sessionSide(aeron(), LONG_CODEC, COMMANDS, EVENTS, 50);
        session.close();

        assertThat(session.send(1L)).isFalse();
        assertThat(session.poll()).isNull();
        assertThat(session.drain(v -> { }, 10)).isZero();
    }

    @Test
    @DisplayName("over udp too")
    void overUdpToo() throws IOException {
        Endpoint commands = new Endpoint("aeron:udp?endpoint=localhost:" + freePort(), 1001);
        Endpoint events = new Endpoint("aeron:udp?endpoint=localhost:" + freePort(), 1002);
        try (var session = AeronTransport.sessionSide(aeron(), LONG_CODEC, commands, events, 5_000);
             var matching = AeronTransport.matchingSide(aeron(), LONG_CODEC, commands, events, 5_000)) {
            awaitConnected(session, matching);

            assertThat(session.send(99L)).isTrue();
            assertThat(await(matching::poll)).isEqualTo(99L);
            assertThat(matching.send(5L)).isTrue();
            assertThat(await(session::poll)).isEqualTo(5L);
        }
    }

    @Test
    @DisplayName("events on a manual multi destination channel reach every session side")
    void eventsOnAManualMultiDestinationChannelReachEverySessionSide() throws IOException {
        String first = "aeron:udp?endpoint=localhost:" + freePort();
        String second = "aeron:udp?endpoint=localhost:" + freePort();
        Endpoint commands = new Endpoint("aeron:udp?endpoint=localhost:" + freePort(), 1001);
        Endpoint published = new Endpoint("aeron:udp?control-mode=manual", 1002, List.of(first, second));
        try (var matching = AeronTransport.matchingSide(aeron(), LONG_CODEC, commands, published, 5_000);
             var sessionA = AeronTransport.sessionSide(aeron(), LONG_CODEC, commands, new Endpoint(first, 1002), 5_000);
             var sessionB = AeronTransport.sessionSide(aeron(), LONG_CODEC, commands, new Endpoint(second, 1002),
                     5_000)) {
            awaitConnected(sessionA, matching);
            awaitConnected(sessionB, matching);

            assertThat(sessionA.send(1L)).isTrue();
            assertThat(sessionB.send(2L)).isTrue();
            assertThat(List.of(await(matching::poll), await(matching::poll))).containsExactlyInAnyOrder(1L, 2L);

            assertThat(matching.send(9L)).isTrue();
            assertThat(await(sessionA::poll)).isEqualTo(9L);
            assertThat(await(sessionB::poll)).isEqualTo(9L);
        }
    }

    private Aeron aeron() {
        Aeron client = aeron;
        assertThat(client).isNotNull();
        return client;
    }

    private static void awaitConnected(final AeronTransport<?, ?> first, final AeronTransport<?, ?> second) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!(first.isConnected() && second.isConnected())) {
            assertThat(System.nanoTime()).as("both sides connect").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static <T> T await(final Supplier<@Nullable T> poll) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (true) {
            T value = poll.get();
            if (value != null) {
                return value;
            }
            assertThat(System.nanoTime()).as("a message arrives").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static int freePort() throws IOException {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
