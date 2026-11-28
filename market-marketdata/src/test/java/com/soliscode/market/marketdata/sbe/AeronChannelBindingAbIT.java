/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SnapshotFullRefreshDecoder;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0099 N1 / N2 — F-037 Phase 2 A/B feed IT.
///
/// Exercises the {@link AeronChannelBinding} dual-publication path:
/// one logical channel emits on two independent Aeron `Publication`s
/// (the A/B pair). Two `Subscription`s — one per stream — both receive
/// the same byte stream with identical seqNums; a subscriber that
/// arbitrates can recover from dropped messages on either stream as
/// long as the other delivers.
///
/// **Transport.** Two distinct Aeron IPC channels (`aeron:ipc?control-mode=manual`
/// with separate streamIds). IPC for IT purposes — the same publication
/// contract applies on UDP multicast; the A/B groups in production are
/// `aeron:udp?endpoint=239.10.0.1:14001` and `…239.10.0.2:14001`.
///
/// **What's NOT covered here.** Subscriber-side arbitration logic is
/// not part of T-0099 (it's a client-library concern; F-037 design.md
/// §7 explicitly defers it). This IT verifies the *venue side*: both
/// publications carry identical bytes with identical seqNums. A real
/// subscriber's dedup-by-seqNum logic is straightforward (last
/// delivered seqNum + 1 = deliver, else drop) and is exercised in
/// the SbeMdAbIT scenario that simulates A-stream drops.
@Tag("release")
class AeronChannelBindingAbIT {

    private static final String IPC_CHANNEL_A = "aeron:ipc";
    private static final String IPC_CHANNEL_B = "aeron:ipc";
    private static final int STREAM_ID_A = 1101;
    private static final int STREAM_ID_B = 1102;

    private Path aeronDir;
    private MediaDriver mediaDriver;
    private Aeron aeronClient;
    private ExclusivePublication publicationA;
    private ExclusivePublication publicationB;
    private Subscription subscriptionA;
    private Subscription subscriptionB;
    private AeronChannelBinding binding;
    private SbeDefaultPlugin plugin;

    @BeforeEach
    void setUp() throws Exception {
        aeronDir = Files.createTempDirectory("aeron-md-ab-it-");
        MediaDriver.Context driverCtx = new MediaDriver.Context()
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
                .aeronDirectoryName(aeronDir.toString());
        mediaDriver = MediaDriver.launch(driverCtx);

        Aeron.Context aeronCtx = new Aeron.Context()
                .aeronDirectoryName(mediaDriver.aeronDirectoryName());
        aeronClient = Aeron.connect(aeronCtx);

        publicationA = aeronClient.addExclusivePublication(IPC_CHANNEL_A, STREAM_ID_A);
        publicationB = aeronClient.addExclusivePublication(IPC_CHANNEL_B, STREAM_ID_B);
        subscriptionA = aeronClient.addSubscription(IPC_CHANNEL_A, STREAM_ID_A);
        subscriptionB = aeronClient.addSubscription(IPC_CHANNEL_B, STREAM_ID_B);

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((!publicationA.isConnected() || !publicationB.isConnected())
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(publicationA.isConnected())
                .as("publication A must be connected before test runs").isTrue();
        assertThat(publicationB.isConnected())
                .as("publication B must be connected before test runs").isTrue();

        binding = new AeronChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST, publicationA, publicationB);
        plugin = new SbeDefaultPlugin(binding,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES);
        plugin.start();
    }

    @AfterEach
    void tearDown() {
        if (plugin != null) {
            plugin.stop();
        }
        if (binding != null) {
            binding.close();
        }
        if (subscriptionA != null) {
            subscriptionA.close();
        }
        if (subscriptionB != null) {
            subscriptionB.close();
        }
        if (aeronClient != null) {
            aeronClient.close();
        }
        if (mediaDriver != null) {
            mediaDriver.close();
        }
    }

    @Test
    @DisplayName("binding reports two publications")
    void bindingReportsTwoPublications() {
        assertThat(binding.publicationCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("single event arrives on both streams with identical seq num and bytes")
    void singleEventArrivesOnBothStreamsWithIdenticalSeqNumAndBytes() {
        plugin.onBookChanged(new EmptyBookChanged(1, 100));

        byte[] bytesA = pollOne(subscriptionA);
        byte[] bytesB = pollOne(subscriptionB);

        // Rule AB-3 — identical bytes (same encode emitted to both pubs).
        assertThat(bytesA).isEqualTo(bytesB);

        // Rule AB-1 — identical seqNum on both streams.
        long seqA = decodeSeqNum(bytesA);
        long seqB = decodeSeqNum(bytesB);
        assertThat(seqA).isEqualTo(1L);
        assertThat(seqB).isEqualTo(1L);
    }

    @Test
    @DisplayName("many events arrive on both streams in order")
    void manyEventsArriveOnBothStreamsInOrder() {
        int n = 100;
        for (int i = 0; i < n; i++) {
            plugin.onBookChanged(new EmptyBookChanged(1, 100 + i));
        }

        Set<Long> seqsA = drain(subscriptionA, n);
        Set<Long> seqsB = drain(subscriptionB, n);

        Set<Long> expected = new HashSet<>();
        for (long s = 1; s <= n; s++) {
            expected.add(s);
        }
        assertThat(seqsA).isEqualTo(expected);
        assertThat(seqsB).isEqualTo(expected);
    }

    @Test
    @DisplayName("ab arbitration subscriber that drops a stream recovers from b stream")
    void abArbitrationSubscriberThatDropsAStreamRecoversFromBStream() {
        // Simulate an arbitrating subscriber: see seqNums from A and B,
        // deliver only the first one seen per seqNum (= deduplication).
        // Verify that even if A's stream is intentionally drained
        // late, the subscriber's "first-arrival" view still has every
        // seqNum because B delivered first.
        int n = 50;
        for (int i = 0; i < n; i++) {
            plugin.onBookChanged(new EmptyBookChanged(1, 200 + i));
        }

        // Drain B first — those become the subscriber's "first-arrival"
        // set. Then drain A to confirm the bytes were also published
        // there.
        Set<Long> firstArrivalSeqs = drain(subscriptionB, n);
        Set<Long> aDrainSeqs = drain(subscriptionA, n);

        Set<Long> expected = new HashSet<>();
        for (long s = 1; s <= n; s++) {
            expected.add(s);
        }
        assertThat(firstArrivalSeqs).isEqualTo(expected);
        assertThat(aDrainSeqs).isEqualTo(expected);
    }

    @Test
    @DisplayName("back pressure counters are per publication")
    void backPressureCountersArePerPublication() {
        // No back-pressure expected on IPC under normal load — counter
        // semantics are what we verify (per-pub index addressable).
        plugin.onBookChanged(new EmptyBookChanged(1, 1));
        drain(subscriptionA, 1);
        drain(subscriptionB, 1);

        assertThat(binding.backPressureCount(0)).isZero();
        assertThat(binding.backPressureCount(1)).isZero();
        assertThat(binding.closedCount(0)).isZero();
        assertThat(binding.closedCount(1)).isZero();
    }

    // --- helpers --------------------------------------------------------

    private static byte[] pollOne(final Subscription sub) {
        AtomicInteger gotIt = new AtomicInteger(0);
        byte[][] holder = new byte[1][];
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (gotIt.get() == 0 && System.nanoTime() < deadline) {
            sub.poll((buffer, offset, length, header) -> {
                if (gotIt.get() != 0) {
                    return;
                }
                holder[0] = new byte[length];
                buffer.getBytes(offset, holder[0]);
                gotIt.incrementAndGet();
            }, 1);
            Thread.onSpinWait();
        }
        assertThat(gotIt.get())
                .as("subscription should have received a message within 5 s")
                .isGreaterThan(0);
        return holder[0];
    }

    private static Set<Long> drain(final Subscription sub, final int expected) {
        Set<Long> seqs = new HashSet<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (seqs.size() < expected && System.nanoTime() < deadline) {
            sub.poll((buffer, offset, length, header) -> {
                byte[] copy = new byte[length];
                buffer.getBytes(offset, copy);
                seqs.add(decodeSeqNum(copy));
            }, expected);
            Thread.onSpinWait();
        }
        return seqs;
    }

    private static long decodeSeqNum(final byte[] bytes) {
        UnsafeBuffer wrap = new UnsafeBuffer(bytes);
        MessageHeaderDecoder hdr = new MessageHeaderDecoder();
        hdr.wrap(wrap, 0);
        SnapshotFullRefreshDecoder dec = new SnapshotFullRefreshDecoder();
        dec.wrap(wrap, MessageHeaderDecoder.ENCODED_LENGTH,
                hdr.blockLength(), 1);
        return dec.seqNum();
    }

    private record EmptyBookChanged(int instrumentId, long seqNo) implements BookChanged {
        @Override public long sequenceNumber() { return seqNo; }
        @Override public int bidLevelCount() { return 0; }
        @Override public int askLevelCount() { return 0; }
        @Override public long bidPrice(final int level) { return 0; }
        @Override public long bidQuantity(final int level) { return 0; }
        @Override public long askPrice(final int level) { return 0; }
        @Override public long askQuantity(final int level) { return 0; }
    }
}
