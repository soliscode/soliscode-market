/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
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

/// End-to-end IT for the F-037 Aeron transport. Spins up an embedded
/// MediaDriver in IPC mode (no multicast NIC needed; runs on any host
/// including dev laptops and CI), wires an
/// {@link AeronChannelBinding} into an {@link SbeDefaultPlugin}, fires a
/// `BookChanged` event, and asserts that an Aeron `Subscription` test
/// client receives the SBE-encoded `IncrementalRefresh` bytes and
/// decodes them correctly.
///
/// **Why IPC and not UDP multicast?** This IT exists to prove the
/// AeronChannelBinding wiring works end-to-end against a real Aeron
/// publication + subscription pair. Multicast adds NIC / IGMP / network
/// concerns that the publication/subscription contract doesn't change;
/// switching `aeron:ipc` for `aeron:udp?endpoint=...` is a config
/// substitution. AC-10 perf measurement (M7) does use UDP multicast.
@Tag("release")
class AeronChannelBindingIT {

    private static final String IPC_CHANNEL = "aeron:ipc";
    private static final int STREAM_ID = 1001;

    private Path aeronDir;
    private MediaDriver mediaDriver;
    private Aeron aeronClient;
    private ExclusivePublication publication;
    private Subscription subscription;
    private AeronChannelBinding binding;
    private SbeDefaultPlugin plugin;

    @BeforeEach
    void setUp() throws Exception {
        aeronDir = Files.createTempDirectory("aeron-md-it-");
        MediaDriver.Context driverCtx = new MediaDriver.Context()
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true)
                .threadingMode(ThreadingMode.SHARED)
                .aeronDirectoryName(aeronDir.toString());
        mediaDriver = MediaDriver.launch(driverCtx);

        Aeron.Context aeronCtx = new Aeron.Context()
                .aeronDirectoryName(mediaDriver.aeronDirectoryName());
        aeronClient = Aeron.connect(aeronCtx);

        publication = aeronClient.addExclusivePublication(IPC_CHANNEL, STREAM_ID);
        subscription = aeronClient.addSubscription(IPC_CHANNEL, STREAM_ID);

        // Wait for publication to be connected to the subscription.
        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!publication.isConnected() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(publication.isConnected())
                .as("publication must be connected to subscription before test runs")
                .isTrue();

        binding = new AeronChannelBinding("live",
                MdSbeTransportKind.AERON_IPC, publication);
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
        if (subscription != null) {
            subscription.close();
        }
        if (aeronClient != null) {
            aeronClient.close();
        }
        if (mediaDriver != null) {
            mediaDriver.close();
        }
    }

    @Test
    @DisplayName("book changed emits sbe bytes that aeron subscriber can decode")
    void bookChangedEmitsSbeBytesThatAeronSubscriberCanDecode() {
        plugin.onBookChanged(new StubBookChanged(42, 7L,
                new long[]{100_0000L, 99_0000L}, new long[]{10L, 20L},
                new long[]{101_0000L, 102_0000L}, new long[]{15L, 25L}));

        DecodedSnapshot received = pollOnce();

        // SBE header
        assertThat(received.templateId)
                .isEqualTo(SnapshotFullRefreshDecoder.TEMPLATE_ID);
        assertThat(received.schemaId).isEqualTo(200);
        assertThat(received.version).isEqualTo(SnapshotFullRefreshDecoder.SCHEMA_VERSION);

        // Snapshot body fields
        SnapshotFullRefreshDecoder dec =
                new SnapshotFullRefreshDecoder();
        dec.wrap(received.payload, MessageHeaderDecoder.ENCODED_LENGTH,
                received.blockLength, SnapshotFullRefreshDecoder.SCHEMA_VERSION);
        assertThat(dec.seqNum()).isEqualTo(1L);
        assertThat(dec.instrumentId()).isEqualTo(42);
        assertThat(dec.lastBookSeqNo()).isEqualTo(7L);

        var bids = dec.bids();
        assertThat(bids.count()).isEqualTo(2);
        bids.next();
        assertThat(bids.price().mantissa()).isEqualTo(100_0000L);
        bids.next();
        assertThat(bids.price().mantissa()).isEqualTo(99_0000L);

        var asks = dec.asks();
        assertThat(asks.count()).isEqualTo(2);
        asks.next();
        assertThat(asks.price().mantissa()).isEqualTo(101_0000L);
        asks.next();
        assertThat(asks.price().mantissa()).isEqualTo(102_0000L);
    }

    @Test
    @DisplayName("multiple events arrive in order with monotonic seq nums")
    void multipleEventsArriveInOrderWithMonotonicSeqNums() {
        plugin.onBookChanged(new StubBookChanged(1, 10L,
                new long[]{}, new long[]{}, new long[]{}, new long[]{}));
        plugin.onBookChanged(new StubBookChanged(1, 11L,
                new long[]{}, new long[]{}, new long[]{}, new long[]{}));
        plugin.onBookChanged(new StubBookChanged(1, 12L,
                new long[]{}, new long[]{}, new long[]{}, new long[]{}));

        // Drain three messages from the subscription.
        long[] seqNums = new long[3];
        for (int i = 0; i < 3; i++) {
            DecodedSnapshot rec = pollOnce();
            SnapshotFullRefreshDecoder dec =
                    new SnapshotFullRefreshDecoder();
            dec.wrap(rec.payload, MessageHeaderDecoder.ENCODED_LENGTH,
                    rec.blockLength, SnapshotFullRefreshDecoder.SCHEMA_VERSION);
            seqNums[i] = dec.seqNum();
        }
        assertThat(seqNums).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("no back pressure under normal load")
    void noBackPressureUnderNormalLoad() {
        for (int i = 0; i < 50; i++) {
            plugin.onBookChanged(new StubBookChanged(1, i,
                    new long[]{}, new long[]{}, new long[]{}, new long[]{}));
        }
        // Drain receiver side so the publication isn't blocked.
        for (int i = 0; i < 50; i++) {
            pollOnce();
        }
        assertThat(binding.backPressureCount()).isZero();
        assertThat(binding.closedCount()).isZero();
    }

    // --- helpers --------------------------------------------------------

    /// Poll the subscription until one fragment arrives; copy the bytes
    /// into a buffer and decode the SBE header.
    private DecodedSnapshot pollOnce() {
        AtomicReference<DecodedSnapshot> result = new AtomicReference<>();
        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (result.get() == null && System.nanoTime() < deadline) {
            subscription.poll((buffer, offset, length, header) -> {
                byte[] copy = new byte[length];
                buffer.getBytes(offset, copy);
                MutableDirectBuffer wrapped = new UnsafeBuffer(copy);
                MessageHeaderDecoder hdr = new MessageHeaderDecoder();
                hdr.wrap(wrapped, 0);
                result.set(new DecodedSnapshot(
                        wrapped, hdr.blockLength(), hdr.templateId(),
                        hdr.schemaId(), hdr.version()));
            }, 1);
            Thread.onSpinWait();
        }
        DecodedSnapshot snap = result.get();
        assertThat(snap)
                .as("subscription should have received an SBE message within 5 s")
                .isNotNull();
        return snap;
    }

    private record DecodedSnapshot(DirectBuffer payload,
                                    int blockLength,
                                    int templateId,
                                    int schemaId,
                                    int version) {
    }

    private record StubBookChanged(int instrumentId, long seqNo,
                                    long[] bidPrices, long[] bidQtys,
                                    long[] askPrices, long[] askQtys)
            implements BookChanged {
        @Override public long sequenceNumber() { return seqNo; }
        @Override public int bidLevelCount() { return bidPrices.length; }
        @Override public int askLevelCount() { return askPrices.length; }
        @Override public long bidPrice(final int level) { return bidPrices[level]; }
        @Override public long bidQuantity(final int level) { return bidQtys[level]; }
        @Override public long askPrice(final int level) { return askPrices[level]; }
        @Override public long askQuantity(final int level) { return askQtys[level]; }
    }
}
