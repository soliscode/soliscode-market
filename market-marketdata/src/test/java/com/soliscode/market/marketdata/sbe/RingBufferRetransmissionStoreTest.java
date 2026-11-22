/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/// Unit tests for {@link RingBufferRetransmissionStore} — append/read
/// round-trip, future / aged-out result paths, single-producer-single-
/// consumer correctness under concurrent load, configuration guards.
class RingBufferRetransmissionStoreTest {

    private static UnsafeBuffer payload(final String s) {
        return new UnsafeBuffer(s.getBytes());
    }

    @Test
    @DisplayName("append then read round trips bytes and length")
    void appendThenReadRoundTripsBytesAndLength() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(16, 1024);
        UnsafeBuffer src = payload("hello-seq-1");
        store.append(1L, src, 0, src.capacity());

        UnsafeBuffer dst = new UnsafeBuffer(new byte[256]);
        RingBufferRetransmissionStore.ReadResult result = store.read(1L, dst);

        assertThat(result).isInstanceOf(RingBufferRetransmissionStore.Ok.class);
        int len = ((RingBufferRetransmissionStore.Ok) result).length();
        assertThat(len).isEqualTo(src.capacity());

        byte[] read = new byte[len];
        dst.getBytes(0, read);
        assertThat(new String(read)).isEqualTo("hello-seq-1");
    }

    @Test
    @DisplayName("read future seq returns future")
    void readFutureSeqReturnsFuture() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(16, 1024);
        store.append(1L, payload("a"), 0, 1);

        UnsafeBuffer dst = new UnsafeBuffer(new byte[64]);
        RingBufferRetransmissionStore.ReadResult result = store.read(5L, dst);

        assertThat(result).isInstanceOf(RingBufferRetransmissionStore.Future.class);
    }

    @Test
    @DisplayName("read aged out seq returns aged out")
    void readAgedOutSeqReturnsAgedOut() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(4, 256);
        // Fill more than slotCount; seqNum 1 must be aged out by the wrap.
        for (long seq = 1; seq <= 6; seq++) {
            store.append(seq, payload("data-" + seq), 0, ("data-" + seq).length());
        }

        UnsafeBuffer dst = new UnsafeBuffer(new byte[64]);
        RingBufferRetransmissionStore.ReadResult result = store.read(1L, dst);

        assertThat(result).isInstanceOf(RingBufferRetransmissionStore.AgedOut.class);
    }

    @Test
    @DisplayName("read recent seq after wrap succeeds")
    void readRecentSeqAfterWrapSucceeds() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(4, 256);
        for (long seq = 1; seq <= 6; seq++) {
            store.append(seq, payload("data-" + seq), 0, ("data-" + seq).length());
        }

        UnsafeBuffer dst = new UnsafeBuffer(new byte[64]);
        // seqNum 5 and 6 are still in slots (slot index = seq mod 4 →
        // slot 1 and 2; previous occupants slots 1 (seq 1) and 2 (seq 2)
        // have been overwritten).
        RingBufferRetransmissionStore.ReadResult result5 = store.read(5L, dst);
        RingBufferRetransmissionStore.ReadResult result6 = store.read(6L, dst);
        assertThat(result5).isInstanceOf(RingBufferRetransmissionStore.Ok.class);
        assertThat(result6).isInstanceOf(RingBufferRetransmissionStore.Ok.class);
    }

    @Test
    @DisplayName("write head advances with appends")
    void writeHeadAdvancesWithAppends() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(16, 1024);
        assertThat(store.writeHead()).isZero();
        store.append(1L, payload("a"), 0, 1);
        assertThat(store.writeHead()).isEqualTo(1L);
        store.append(2L, payload("b"), 0, 1);
        store.append(3L, payload("c"), 0, 1);
        assertThat(store.writeHead()).isEqualTo(3L);
    }

    @Test
    @DisplayName("arena wrap does not corrupt recent message")
    void arenaWrapDoesNotCorruptRecentMessage() {
        // Arena small enough to force wrap mid-test. Slot count large
        // so seqNum slot occupancy isn't the constraint — only the
        // byte arena wraps.
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(64, 32);
        // Each message ~10 bytes; arena=32 → ~3 messages per cycle.
        for (long seq = 1; seq <= 6; seq++) {
            UnsafeBuffer src = payload(String.format("data-%02d", seq));
            store.append(seq, src, 0, src.capacity());
        }

        // The latest message must be readable.
        UnsafeBuffer dst = new UnsafeBuffer(new byte[32]);
        RingBufferRetransmissionStore.ReadResult result = store.read(6L, dst);
        assertThat(result).isInstanceOf(RingBufferRetransmissionStore.Ok.class);
        int len = ((RingBufferRetransmissionStore.Ok) result).length();
        byte[] bytes = new byte[len];
        dst.getBytes(0, bytes);
        assertThat(new String(bytes)).isEqualTo("data-06");
    }

    @Test
    @DisplayName("invalid length throws")
    void invalidLengthThrows() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(16, 1024);
        UnsafeBuffer src = payload("x");
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> store.append(1L, src, 0, 0));
    }

    @Test
    @DisplayName("message too large for arena throws")
    void messageTooLargeForArenaThrows() {
        RingBufferRetransmissionStore store = new RingBufferRetransmissionStore(16, 100);
        // Arena = 100; max accepted msg = 50.
        UnsafeBuffer src = new UnsafeBuffer(new byte[60]);
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> store.append(1L, src, 0, 60))
                .withMessageContaining("arena half-capacity");
    }

    @Test
    @DisplayName("single producer single consumer concurrent reads observe consistent messages")
    void singleProducerSingleConsumerConcurrentReadsObserveConsistentMessages()
            throws InterruptedException {
        // Stress test: writer appends N seqNums on one thread; reader
        // on another thread reads them back as fast as it can. We
        // verify the reader either sees the correct bytes for a
        // requested seqNum, or sees Future / AgedOut — never garbage.
        int slotCount = 1024;
        int arenaSize = 1024 * 64;
        int eventCount = 50_000;
        RingBufferRetransmissionStore store =
                new RingBufferRetransmissionStore(slotCount, arenaSize);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean writerDone = new AtomicBoolean(false);
        AtomicLong corrupted = new AtomicLong(0);

        Thread reader = new Thread(() -> {
            UnsafeBuffer dst = new UnsafeBuffer(new byte[256]);
            ready.countDown();
            while (!writerDone.get() || store.writeHead() < eventCount) {
                long target = Math.max(1L, store.writeHead() - 100);
                RingBufferRetransmissionStore.ReadResult result = store.read(target, dst);
                if (result instanceof RingBufferRetransmissionStore.Ok ok) {
                    // Expected payload format: "msg-NNNNNNNN" (12 bytes)
                    int len = ok.length();
                    if (len != 12) {
                        corrupted.incrementAndGet();
                        continue;
                    }
                    byte[] bytes = new byte[len];
                    dst.getBytes(0, bytes);
                    String s = new String(bytes);
                    if (!s.startsWith("msg-")) {
                        corrupted.incrementAndGet();
                    } else {
                        long observedSeq = Long.parseLong(s.substring(4));
                        if (observedSeq != target) {
                            corrupted.incrementAndGet();
                        }
                    }
                }
                Thread.onSpinWait();
            }
            done.countDown();
        }, "store-reader");
        reader.setDaemon(true);
        reader.start();

        ready.countDown();
        ready.await(5, TimeUnit.SECONDS);

        UnsafeBuffer src = new UnsafeBuffer(new byte[16]);
        for (long seq = 1; seq <= eventCount; seq++) {
            byte[] payload = String.format("msg-%08d", seq).getBytes();
            src.putBytes(0, payload);
            store.append(seq, src, 0, payload.length);
        }
        writerDone.set(true);
        done.await(30, TimeUnit.SECONDS);

        assertThat(corrupted.get())
                .as("reader must never see torn bytes or wrong-seqNum payload")
                .isZero();
    }

    @Test
    @DisplayName("read succeeds on all recent seqs after many appends")
    void readSucceedsOnAllRecentSeqsAfterManyAppends() {
        int slotCount = 256;
        int arenaSize = 256 * 32;
        RingBufferRetransmissionStore store =
                new RingBufferRetransmissionStore(slotCount, arenaSize);
        UnsafeBuffer src = new UnsafeBuffer(new byte[16]);
        long lastSeq = 1000L;
        for (long seq = 1; seq <= lastSeq; seq++) {
            byte[] payload = String.format("msg-%08d", seq).getBytes();
            src.putBytes(0, payload);
            store.append(seq, src, 0, payload.length);
        }

        UnsafeBuffer dst = new UnsafeBuffer(new byte[32]);
        // The most recent (slotCount) seqNums should be readable.
        int succeeded = 0;
        for (long seq = lastSeq - slotCount + 1; seq <= lastSeq; seq++) {
            RingBufferRetransmissionStore.ReadResult result = store.read(seq, dst);
            if (result instanceof RingBufferRetransmissionStore.Ok) {
                succeeded++;
            }
        }
        // Allow ~1-slot of slop (the writer overwrites the oldest slot
        // as it appends the newest, so the boundary slot may already be
        // overwritten on a tight wrap).
        assertThat(succeeded).isGreaterThanOrEqualTo(slotCount - 1);

        // SeqNums that are well below the wrap-out point must be AgedOut.
        RingBufferRetransmissionStore.ReadResult oldResult = store.read(1L, dst);
        assertThat(oldResult).isInstanceOf(RingBufferRetransmissionStore.AgedOut.class);
    }
}
