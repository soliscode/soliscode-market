/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.DepthCacheEntry;
import com.soliscode.market.marketdata.DepthCacheSnapshotProvider;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.FieldGroup;
import com.soliscode.market.marketdata.sbe.v1.generated.MessageHeaderDecoder;
import com.soliscode.market.marketdata.sbe.v1.generated.SnapshotFullRefreshDecoder;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0099 N6 — end-to-end recovery for a mid-stream subscriber join.
///
/// Two scenarios cover the F-037 Phase 2 recovery story:
///
///   - **TCP retransmission** (`recoveryViaTcpRetransmission`): a
///     late-joining subscriber receives only seqNums after K on the live
///     channel. Its arbitrator detects the gap [1..K-1], the
///     {@link GapRecoveringSubscriber} requests the missing range from
///     the {@link RetransmissionService} over TCP, feeds the replies
///     back into the arbitrator, and delivers the full sequence
///     [1..N].
///   - **Snapshot-wait** (`recoveryViaPeriodicSnapshot`): a late
///     joiner subscribes to both live + snapshot channels mid-stream.
///     The {@link SnapshotRefresher} (running on a short interval, with
///     a {@link DepthCacheSnapshotProvider} sourced from a live
///     {@link DepthCacheStore}) publishes the current book state on
///     the snapshot channel; the subscriber uses the snapshot's
///     `lastBookSeqNo` to align with the live stream and resume.
///
/// Scenarios run on Aeron IPC so the test exercises the real Aeron
/// publication / subscription path end-to-end without needing
/// multicast networking.
@Tag("release")
class SbeMdRecoveryIT {

    private static final String FORMAT_ID = SbeDefaultPlugin.FORMAT_ID;
    private static final String LIVE_CHANNEL_NAME = "live";
    private static final String SNAPSHOT_CHANNEL_NAME = "snapshot";

    private static final String LIVE_IPC = "aeron:ipc";
    private static final String SNAPSHOT_IPC = "aeron:ipc";
    private static final int LIVE_STREAM_ID = 1601;
    private static final int SNAPSHOT_STREAM_ID = 1602;

    private Path aeronDir;
    private MediaDriver mediaDriver;
    private Aeron aeronClient;

    @BeforeEach
    void setUp() throws Exception {
        aeronDir = Files.createTempDirectory("aeron-sbe-recovery-");
        MediaDriver.Context driverCtx = new MediaDriver.Context()
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
                .aeronDirectoryName(aeronDir.toString());
        mediaDriver = MediaDriver.launch(driverCtx);

        Aeron.Context aeronCtx = new Aeron.Context()
                .aeronDirectoryName(mediaDriver.aeronDirectoryName());
        aeronClient = Aeron.connect(aeronCtx);
    }

    @AfterEach
    void tearDown() {
        if (aeronClient != null) {
            aeronClient.close();
        }
        if (mediaDriver != null) {
            mediaDriver.close();
        }
    }

    // ============================================================
    // Scenario A: TCP retransmission recovery
    // ============================================================

    @Test
    @DisplayName("recovery via tcp retransmission")
    void recoveryViaTcpRetransmission() throws Exception {
        ExclusivePublication livePub = aeronClient.addExclusivePublication(
                LIVE_IPC, LIVE_STREAM_ID);
        Subscription liveSub = aeronClient.addSubscription(LIVE_IPC, LIVE_STREAM_ID);
        waitConnected(livePub);

        RingBufferRetransmissionStore liveStore =
                new RingBufferRetransmissionStore(256, 16 * 1024);
        AeronChannelBinding liveBinding = new AeronChannelBinding(LIVE_CHANNEL_NAME,
                MdSbeTransportKind.AERON_MULTICAST, livePub);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(liveBinding,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES, liveStore);
        plugin.start();

        Map<RetransmissionService.RouteKey, RingBufferRetransmissionStore> routes =
                new HashMap<>();
        routes.put(new RetransmissionService.RouteKey(FORMAT_ID, LIVE_CHANNEL_NAME),
                liveStore);
        RetransmissionService retransmissionService = new RetransmissionService(0, routes);
        retransmissionService.start();

        try {
            int totalEvents = 40;
            int missedCount = 15;  // subscriber missed seqNums 1..15

            // Publisher: emit all N events on the live channel.
            for (int i = 0; i < totalEvents; i++) {
                plugin.onBookChanged(new StubBookChanged(1, 100 + i));
            }

            GapRecoveringSubscriber subscriber = new GapRecoveringSubscriber(
                    FORMAT_ID, LIVE_CHANNEL_NAME, "localhost",
                    retransmissionService.boundPort());

            // Drain the live subscription, simulating mid-stream join by
            // filtering out the first `missedCount` seqNums (the subscriber's
            // arbitrator never sees them). This matches SbeMdAbIT's
            // subscriber-side filter pattern.
            subscriber.drainFromWithFilter(liveSub, totalEvents,
                    seq -> seq > missedCount);

            assertThat(subscriber.lastDelivered())
                    .as("before recovery: arbitrator is stuck at watermark 0 "
                            + "(can't deliver post-gap seqNums until 1..15 arrive)")
                    .isEqualTo(0L);
            assertThat(subscriber.outOfOrderBufferSize())
                    .as("post-gap seqNums (16..40) sit in arbitrator's buffer")
                    .isEqualTo(totalEvents - missedCount);

            // Subscriber detects gap → requests [1..15] from RetransmissionService.
            subscriber.requestRetransmission(1L, missedCount);

            assertThat(subscriber.lastDelivered())
                    .as("after recovery: arbitrator delivered every seqNum 1..40")
                    .isEqualTo(totalEvents);
            assertThat(subscriber.deliveredCount()).isEqualTo(totalEvents);
            assertThat(subscriber.outOfOrderBufferSize()).isZero();

            assertThat(retransmissionService.requestsServed())
                    .as("retransmission service answered exactly one request")
                    .isEqualTo(1L);

            liveSub.close();
        } finally {
            retransmissionService.stop();
            plugin.stop();
            liveBinding.close();
        }
    }

    // ============================================================
    // Scenario B: Snapshot-wait recovery
    // ============================================================

    @Test
    @DisplayName("recovery via periodic snapshot")
    void recoveryViaPeriodicSnapshot() throws Exception {
        // Live + snapshot Aeron publications/subscriptions.
        ExclusivePublication livePub = aeronClient.addExclusivePublication(
                LIVE_IPC, LIVE_STREAM_ID);
        ExclusivePublication snapshotPub = aeronClient.addExclusivePublication(
                SNAPSHOT_IPC, SNAPSHOT_STREAM_ID);
        Subscription liveSub = aeronClient.addSubscription(LIVE_IPC, LIVE_STREAM_ID);
        Subscription snapshotSub = aeronClient.addSubscription(
                SNAPSHOT_IPC, SNAPSHOT_STREAM_ID);
        waitConnected(livePub);
        waitConnected(snapshotPub);

        AeronChannelBinding liveBinding = new AeronChannelBinding(LIVE_CHANNEL_NAME,
                MdSbeTransportKind.AERON_MULTICAST, livePub);
        AeronChannelBinding snapshotBinding = new AeronChannelBinding(
                SNAPSHOT_CHANNEL_NAME, MdSbeTransportKind.AERON_MULTICAST, snapshotPub);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(liveBinding,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES, null,
                snapshotBinding, null);
        plugin.start();

        // DepthCacheStore with one instrument; matching-layer seqNum 42.
        int instrumentId = 1;
        DepthCacheStore depthCacheStore = new DepthCacheStore(2);
        depthCacheStore.register(instrumentId,
                new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH)));
        depthCacheStore.get(instrumentId).updateFromBookChanged(
                new StubBookChanged(instrumentId, 42L,
                        new long[]{10000L, 9990L}, new long[]{100L, 200L},
                        new long[]{10100L, 10200L}, new long[]{50L, 75L}));

        DepthCacheSnapshotProvider snapshotProvider =
                new DepthCacheSnapshotProvider(depthCacheStore, 5);

        // Publish some live events the subscriber will see live-side. Their
        // matching-layer seqNum is 42 (matches the depth cache snapshot).
        for (int i = 0; i < 5; i++) {
            plugin.onBookChanged(new StubBookChanged(instrumentId, 42L));
        }

        // Refresher fires every 50 ms.
        SnapshotRefresher refresher = new SnapshotRefresher(plugin, snapshotProvider,
                new int[]{instrumentId}, Duration.ofMillis(50),
                "test-snapshot-refresher");
        refresher.start();

        try {
            // The subscriber's recovery path: subscribe to snapshot channel,
            // wait for next refresh, read the snapshot's lastBookSeqNo.
            long snapshotLastBookSeqNo = awaitSnapshot(snapshotSub, 5_000);

            assertThat(snapshotLastBookSeqNo)
                    .as("snapshot's lastBookSeqNo carries the matching-layer "
                            + "per-instrument seqNum (here 42 from the depth cache)")
                    .isEqualTo(42L);

            assertThat(refresher.snapshotsPublished())
                    .as("refresher published at least one snapshot")
                    .isGreaterThanOrEqualTo(1L);
            assertThat(refresher.cyclesCompleted())
                    .as("refresher completed at least one cycle")
                    .isGreaterThanOrEqualTo(1L);

            liveSub.close();
            snapshotSub.close();
        } finally {
            refresher.stop();
            plugin.stop();
            liveBinding.close();
            snapshotBinding.close();
        }
    }

    // --- helpers --------------------------------------------------------

    private static void waitConnected(final ExclusivePublication pub) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!pub.isConnected() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(pub.isConnected()).isTrue();
    }

    /// Polls the snapshot subscription until a `SnapshotFullRefresh`
    /// arrives and returns its `lastBookSeqNo`. Throws if no snapshot
    /// is received before `timeoutMillis`.
    private static long awaitSnapshot(final Subscription sub, final long timeoutMillis) {
        long[] lastBookSeqNo = {-1L};
        long deadlineNanos = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        MessageHeaderDecoder hdr = new MessageHeaderDecoder();
        SnapshotFullRefreshDecoder dec = new SnapshotFullRefreshDecoder();
        while (lastBookSeqNo[0] < 0 && System.nanoTime() < deadlineNanos) {
            sub.poll((buffer, offset, length, header) -> {
                hdr.wrap(buffer, offset);
                dec.wrap(buffer, offset + MessageHeaderDecoder.ENCODED_LENGTH,
                        hdr.blockLength(), 1);
                lastBookSeqNo[0] = dec.lastBookSeqNo();
            }, 16);
            Thread.onSpinWait();
        }
        if (lastBookSeqNo[0] < 0) {
            throw new AssertionError(
                    "No snapshot received within " + timeoutMillis + " ms");
        }
        return lastBookSeqNo[0];
    }

    // --- test types -----------------------------------------------------

    /// Reference subscriber-side recovery implementation.
    ///
    /// Wraps a {@link SeqArbitrator} (last-delivered watermark + out-of-
    /// order buffer) with a TCP retransmission client. The flow:
    ///
    ///   1. {@link #drainFrom} polls the subscription, decodes each
    ///      message's seqNum, and offers it to the arbitrator.
    ///   2. The arbitrator delivers in-order seqNums and buffers
    ///      out-of-order ones. A gap at the head shows up as a non-zero
    ///      out-of-order buffer with a `lastDelivered` watermark below
    ///      the lowest buffered seqNum.
    ///   3. {@link #requestRetransmission} opens a TCP connection to
    ///      the retransmission service, sends a request for [fromSeq,
    ///      toSeq], parses the streamed DATA/END frames, and offers
    ///      each retransmitted seqNum to the arbitrator. The arbitrator
    ///      catches up its watermark and flushes the previously-buffered
    ///      post-gap seqNums.
    ///
    /// This is a reference implementation embedded in the test, not a
    /// production class. F-037 design.md §7 specifies the protocol; the
    /// subscriber-side recovery policy is a client-library concern.
    private static final class GapRecoveringSubscriber {

        private final String formatId;
        private final String channelName;
        private final String retransmissionHost;
        private final int retransmissionPort;
        private final SeqArbitrator arbitrator = new SeqArbitrator();
        private final List<Long> delivered = new ArrayList<>();

        GapRecoveringSubscriber(final String formatIdArg,
                                 final String channelNameArg,
                                 final String hostArg,
                                 final int portArg) {
            this.formatId = formatIdArg;
            this.channelName = channelNameArg;
            this.retransmissionHost = hostArg;
            this.retransmissionPort = portArg;
        }

        void drainFromWithFilter(final Subscription sub, final int expectedCount,
                                  final java.util.function.LongPredicate keep) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int[] obs = {0};
            while (obs[0] < expectedCount && System.nanoTime() < deadline) {
                sub.poll((buffer, offset, length, header) -> {
                    byte[] copy = new byte[length];
                    buffer.getBytes(offset, copy);
                    long seq = decodeChannelSeqNum(copy);
                    obs[0]++;
                    if (keep.test(seq)) {
                        arbitrator.offer(seq, delivered);
                    }
                }, expectedCount - obs[0]);
                Thread.onSpinWait();
            }
        }

        void requestRetransmission(final long fromSeq, final long toSeq)
                throws IOException {
            try (Socket sock = new Socket(retransmissionHost, retransmissionPort);
                 DataOutputStream out = new DataOutputStream(sock.getOutputStream());
                 DataInputStream in = new DataInputStream(sock.getInputStream())) {

                byte[] fmtBytes = formatId.getBytes(StandardCharsets.UTF_8);
                byte[] chBytes = channelName.getBytes(StandardCharsets.UTF_8);
                int frameLen = 1 + fmtBytes.length + 1 + chBytes.length + 8 + 8;
                out.writeInt(frameLen);
                out.writeByte(fmtBytes.length);
                out.write(fmtBytes);
                out.writeByte(chBytes.length);
                out.write(chBytes);
                out.writeLong(fromSeq);
                out.writeLong(toSeq);
                out.flush();

                while (true) {
                    in.readInt();  // frame length — not needed; we read by type
                    byte type = in.readByte();
                    if (type == RetransmissionWireFormat.TYPE_END) {
                        return;
                    }
                    if (type == RetransmissionWireFormat.TYPE_DATA) {
                        long seq = in.readLong();
                        int payloadLen = in.readInt();
                        byte[] payload = new byte[payloadLen];
                        in.readFully(payload);
                        // The retransmitted payload is the exact bytes that
                        // were on the live wire. Decode and offer.
                        long encodedSeq = decodeChannelSeqNum(payload);
                        assertThat(encodedSeq).isEqualTo(seq);
                        arbitrator.offer(seq, delivered);
                    } else if (type == RetransmissionWireFormat.TYPE_ERROR) {
                        short code = in.readShort();
                        short msgLen = in.readShort();
                        byte[] msgBytes = new byte[msgLen];
                        in.readFully(msgBytes);
                        throw new AssertionError("retransmission error "
                                + code + ": "
                                + new String(msgBytes, StandardCharsets.UTF_8));
                    }
                }
            }
        }

        long lastDelivered() {
            return arbitrator.lastDelivered();
        }

        int outOfOrderBufferSize() {
            return arbitrator.outOfOrderBufferSize();
        }

        int deliveredCount() {
            return delivered.size();
        }
    }

    /// Last-delivered-watermark + out-of-order buffer arbitrator,
    /// matching the reference in SbeMdAbIT.
    private static final class SeqArbitrator {
        private long lastDelivered;
        private final TreeSet<Long> outOfOrder = new TreeSet<>();

        void offer(final long seq, final List<Long> delivered) {
            if (seq <= lastDelivered) {
                return;
            }
            if (seq == lastDelivered + 1) {
                lastDelivered = seq;
                delivered.add(seq);
                while (!outOfOrder.isEmpty() && outOfOrder.first() == lastDelivered + 1) {
                    long next = outOfOrder.pollFirst();
                    lastDelivered = next;
                    delivered.add(next);
                }
            } else {
                outOfOrder.add(seq);
            }
        }

        long lastDelivered() {
            return lastDelivered;
        }

        int outOfOrderBufferSize() {
            return outOfOrder.size();
        }
    }

    private static long decodeChannelSeqNum(final byte[] bytes) {
        UnsafeBuffer wrap = new UnsafeBuffer(bytes);
        MessageHeaderDecoder hdr = new MessageHeaderDecoder();
        hdr.wrap(wrap, 0);
        SnapshotFullRefreshDecoder dec = new SnapshotFullRefreshDecoder();
        dec.wrap(wrap, MessageHeaderDecoder.ENCODED_LENGTH, hdr.blockLength(), 1);
        return dec.seqNum();
    }

    /// Two-arg form for tests that don't care about depth.
    private record StubBookChanged(int instId, long seqNum,
                                    long[] bidPx, long[] bidQty,
                                    long[] askPx, long[] askQty)
            implements BookChanged {

        StubBookChanged(final int instIdArg, final long seqNumArg) {
            this(instIdArg, seqNumArg, new long[0], new long[0], new long[0], new long[0]);
        }

        @Override public long sequenceNumber() { return seqNum; }
        @Override public int instrumentId() { return instId; }
        @Override public int bidLevelCount() { return bidPx.length; }
        @Override public int askLevelCount() { return askPx.length; }
        @Override public long bidPrice(final int level) { return bidPx[level]; }
        @Override public long bidQuantity(final int level) { return bidQty[level]; }
        @Override public long askPrice(final int level) { return askPx[level]; }
        @Override public long askQuantity(final int level) { return askQty[level]; }
    }
}
