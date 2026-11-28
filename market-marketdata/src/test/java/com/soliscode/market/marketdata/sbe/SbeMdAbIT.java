/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;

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

/// T-0099 N2 — A/B arbitration under simulated packet loss.
///
/// N1's `AeronChannelBindingAbIT` verified the venue side: both
/// publications carry identical bytes with identical seqNums. N2
/// verifies the resilience story: when one stream loses packets, a
/// subscriber arbitrating across both still receives every event.
///
/// **What this test exercises**
///
///   1. Venue publishes N events on the A/B-paired binding (single
///      encode, dual offer per Rule AB-3).
///   2. A subscribe on stream A applies a drop-filter that simulates
///      packet loss — e.g., drop every other seqNum, drop a random
///      subset, drop the first half.
///   3. Subscribe on stream B receives every packet (no drops).
///   4. A reference {@link SeqArbitrator} (last-delivered watermark)
///      is fed packets from both streams; it emits a deduplicated
///      monotonic sequence.
///   5. Assert the arbitrator emitted every seqNum 1..N.
///
/// **What's NOT covered**
///
/// Real-world Aeron packet loss happens at the network layer (NIC drops,
/// switch congestion, multicast group filtering). Simulating it in-test
/// at the subscriber's poll callback gives us the same "arbitration logic
/// sees a gap on this stream" shape without needing a real lossy network.
/// Subscriber arbitration is a client-library concern per F-037 design.md
/// §7; the {@link SeqArbitrator} is a reference implementation embedded
/// in the test, not a production class.
@Tag("release")
class SbeMdAbIT {

    private static final String IPC_CHANNEL_A = "aeron:ipc";
    private static final String IPC_CHANNEL_B = "aeron:ipc";
    private static final int STREAM_ID_A = 1201;
    private static final int STREAM_ID_B = 1202;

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
        aeronDir = Files.createTempDirectory("aeron-sbe-ab-");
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
        assertThat(publicationA.isConnected()).isTrue();
        assertThat(publicationB.isConnected()).isTrue();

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
    @DisplayName("every other drop on a arbitrator recovers full sequence")
    void everyOtherDropOnAArbitratorRecoversFullSequence() {
        int n = 100;
        emitN(n);

        // Stream A: drop every other seqNum (odd seqNums survive A;
        // even seqNums come from B; together both halves arrive).
        List<Long> survivorsA = drainWithFilter(subscriptionA, n, seq -> seq % 2 == 1);
        List<Long> survivorsB = drainAll(subscriptionB, n);

        assertThat(survivorsA.size()).isEqualTo(n / 2);
        assertThat(survivorsB.size()).isEqualTo(n);

        SeqArbitrator arb = new SeqArbitrator();
        List<Long> delivered = new ArrayList<>();
        // Interleave A and B feeds to mimic a real arbitrator processing
        // packets in arrival order. The exact interleave doesn't matter
        // for correctness — arbitrator dedupes regardless.
        feedArbitrator(arb, delivered, survivorsA, survivorsB);

        assertSequence(delivered, n);
    }

    @Test
    @DisplayName("first half drop on a arbitrator recovers via b")
    void firstHalfDropOnAArbitratorRecoversViaB() {
        int n = 60;
        emitN(n);

        // Stream A: drop the first half (seqNums 1..30 lost on A);
        // B has every seqNum.
        long halfway = n / 2;
        List<Long> survivorsA = drainWithFilter(subscriptionA, n, seq -> seq > halfway);
        List<Long> survivorsB = drainAll(subscriptionB, n);

        assertThat(survivorsA.size()).isEqualTo(n / 2);

        SeqArbitrator arb = new SeqArbitrator();
        List<Long> delivered = new ArrayList<>();
        // Process A's late-arriving seqNums BEFORE B's full set —
        // arbitrator should still produce 1..N in order from B.
        feedArbitrator(arb, delivered, survivorsB, survivorsA);

        assertSequence(delivered, n);
    }

    @Test
    @DisplayName("alternating drops on both streams arbitrator recovers when complementary")
    void alternatingDropsOnBothStreamsArbitratorRecoversWhenComplementary() {
        int n = 80;
        emitN(n);

        // Stream A drops even seqNums; stream B drops odd seqNums.
        // Together, every seqNum survives on exactly one stream.
        List<Long> survivorsA = drainWithFilter(subscriptionA, n, seq -> seq % 2 == 1);
        List<Long> survivorsB = drainWithFilter(subscriptionB, n, seq -> seq % 2 == 0);

        assertThat(survivorsA.size()).isEqualTo(n / 2);
        assertThat(survivorsB.size()).isEqualTo(n / 2);

        SeqArbitrator arb = new SeqArbitrator();
        List<Long> delivered = new ArrayList<>();
        feedArbitrator(arb, delivered, survivorsA, survivorsB);

        assertSequence(delivered, n);
    }

    @Test
    @DisplayName("identical drops on both streams arbitrator has gaps demonstrates AB limit")
    void identicalDropsOnBothStreamsArbitratorHasGapsDemonstratesABLimit() {
        // Sanity check that the test infrastructure is actually testing
        // something. If BOTH streams drop the same seqNum, A/B can't
        // help — the subscriber must fall back to the snapshot +
        // retransmission path (Phase 2 features). This test confirms
        // the arbitrator surfaces a gap when both streams agree to drop.
        int n = 40;
        emitN(n);

        long bothDrop = 20L;
        List<Long> survivorsA = drainWithFilter(subscriptionA, n, seq -> seq != bothDrop);
        List<Long> survivorsB = drainWithFilter(subscriptionB, n, seq -> seq != bothDrop);

        SeqArbitrator arb = new SeqArbitrator();
        List<Long> delivered = new ArrayList<>();
        feedArbitrator(arb, delivered, survivorsA, survivorsB);

        // Arbitrator should stop at seqNum=19 (the watermark before the
        // gap). The remaining seqNums (20..40) are observed-after-gap;
        // arbitrator buffers them but doesn't deliver until the gap
        // closes via retransmission (Phase 2). The test asserts the
        // arbitration policy: deliver-in-order means the watermark
        // stalls.
        assertThat(delivered).containsExactlyInAnyOrderElementsOf(
                java.util.stream.LongStream.rangeClosed(1, 19)
                        .boxed().toList());
        assertThat(arb.outOfOrderBufferSize())
                .as("post-gap seqNums (21..40) sit in the out-of-order buffer")
                .isEqualTo(n - 20);
    }

    // --- helpers --------------------------------------------------------

    private void emitN(final int n) {
        for (int i = 0; i < n; i++) {
            plugin.onBookChanged(new EmptyBookChanged(1, 100 + i));
        }
    }

    /// Drains the subscription, applying a filter on seqNum. Packets
    /// for which the filter returns `false` are dropped (simulating
    /// per-stream packet loss). Returns the seqNums that survived the
    /// filter in arrival order.
    private static List<Long> drainWithFilter(final Subscription sub,
                                                final int expected,
                                                final LongPredicate keep) {
        List<Long> survivors = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Set<Long> seen = new HashSet<>();
        while (seen.size() < expected && System.nanoTime() < deadline) {
            sub.poll((buffer, offset, length, header) -> {
                byte[] copy = new byte[length];
                buffer.getBytes(offset, copy);
                long seq = decodeSeqNum(copy);
                if (seen.add(seq) && keep.test(seq)) {
                    survivors.add(seq);
                }
            }, expected);
            Thread.onSpinWait();
        }
        return survivors;
    }

    private static List<Long> drainAll(final Subscription sub, final int expected) {
        return drainWithFilter(sub, expected, seq -> true);
    }

    private static void feedArbitrator(final SeqArbitrator arb,
                                        final List<Long> delivered,
                                        final List<Long> streamX,
                                        final List<Long> streamY) {
        int i = 0;
        int j = 0;
        while (i < streamX.size() || j < streamY.size()) {
            if (i < streamX.size()) {
                arb.offer(streamX.get(i++), delivered);
            }
            if (j < streamY.size()) {
                arb.offer(streamY.get(j++), delivered);
            }
        }
    }

    private static void assertSequence(final List<Long> delivered, final int n) {
        List<Long> expected = new ArrayList<>(n);
        for (long s = 1; s <= n; s++) {
            expected.add(s);
        }
        assertThat(delivered).containsExactlyElementsOf(expected);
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

    /// Reference subscriber-side arbitration. Maintains a watermark
    /// (`lastDelivered`); seqNums equal to `lastDelivered + 1` are
    /// delivered; out-of-order seqNums (greater than the watermark
    /// but not its successor) are buffered until the gap closes.
    /// Duplicates (≤ watermark) are silently dropped.
    ///
    /// This is a reference implementation embedded in the test. Real
    /// client libraries will have their own arbitration with timing
    /// + buffering policies; F-037 design.md §7 documents the
    /// expected dedup-by-seqNum shape but does not prescribe an
    /// implementation.
    private static final class SeqArbitrator {
        private long lastDelivered = 0L;
        private final java.util.TreeSet<Long> outOfOrder = new java.util.TreeSet<>();

        void offer(final long seq, final List<Long> delivered) {
            if (seq <= lastDelivered) {
                return;   // duplicate
            }
            if (seq == lastDelivered + 1) {
                lastDelivered = seq;
                delivered.add(seq);
                // Flush any consecutive buffered seqNums.
                while (!outOfOrder.isEmpty() && outOfOrder.first() == lastDelivered + 1) {
                    long next = outOfOrder.pollFirst();
                    lastDelivered = next;
                    delivered.add(next);
                }
            } else {
                outOfOrder.add(seq);
            }
        }

        int outOfOrderBufferSize() {
            return outOfOrder.size();
        }
    }
}
