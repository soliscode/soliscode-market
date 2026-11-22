/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies the T-0099 N5 integration on `SbeDefaultPlugin`:
/// `onSnapshotRefresh` encodes a `SnapshotFullRefresh` to the dedicated
/// snapshot channel and (when present) appends to the snapshot
/// retransmission ring buffer, independently of the live channel.
class SbeDefaultPluginSnapshotChannelTest {

    @Test
    @DisplayName("on snapshot refresh publishes to snapshot channel not live")
    void onSnapshotRefreshPublishesToSnapshotChannelNotLive() {
        InMemoryChannelBinding live = new InMemoryChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST);
        InMemoryChannelBinding snapshot = new InMemoryChannelBinding("snapshot",
                MdSbeTransportKind.AERON_MULTICAST);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(live,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES,
                null,  // no live retransmission
                snapshot,
                null);  // no snapshot retransmission
        plugin.start();

        plugin.onSnapshotRefresh(new EmptyBookChanged(1, 7L));

        assertThat(live.captured()).isEmpty();
        assertThat(snapshot.captured()).hasSize(1);
    }

    @Test
    @DisplayName("on snapshot refresh is noop when snapshot channel absent")
    void onSnapshotRefreshIsNoopWhenSnapshotChannelAbsent() {
        InMemoryChannelBinding live = new InMemoryChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(live,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES);
        plugin.start();

        plugin.onSnapshotRefresh(new EmptyBookChanged(1, 7L));

        assertThat(live.captured()).isEmpty();
    }

    @Test
    @DisplayName("channels includes snapshot binding when configured")
    void channelsIncludesSnapshotBindingWhenConfigured() {
        InMemoryChannelBinding live = new InMemoryChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST);
        InMemoryChannelBinding snapshot = new InMemoryChannelBinding("snapshot",
                MdSbeTransportKind.AERON_MULTICAST);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(live,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES, null, snapshot, null);

        assertThat(plugin.channels())
                .extracting(b -> b.channelName())
                .containsExactly("live", "snapshot");
    }

    @Test
    @DisplayName("snapshot channel captures independently from live channel")
    void snapshotChannelCapturesIndependentlyFromLiveChannel() {
        InMemoryChannelBinding live = new InMemoryChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST);
        InMemoryChannelBinding snapshot = new InMemoryChannelBinding("snapshot",
                MdSbeTransportKind.AERON_MULTICAST);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(live,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES, null, snapshot, null);
        plugin.start();

        // Publish 3 on live, 2 on snapshot — each channel's capture is
        // independent.
        plugin.onBookChanged(new EmptyBookChanged(1, 100L));
        plugin.onBookChanged(new EmptyBookChanged(1, 101L));
        plugin.onBookChanged(new EmptyBookChanged(1, 102L));
        plugin.onSnapshotRefresh(new EmptyBookChanged(1, 102L));
        plugin.onSnapshotRefresh(new EmptyBookChanged(1, 102L));

        assertThat(live.captured()).hasSize(3);
        assertThat(snapshot.captured()).hasSize(2);
    }

    @Test
    @DisplayName("on snapshot refresh appends to snapshot retransmission store")
    void onSnapshotRefreshAppendsToSnapshotRetransmissionStore() {
        InMemoryChannelBinding live = new InMemoryChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST);
        InMemoryChannelBinding snapshot = new InMemoryChannelBinding("snapshot",
                MdSbeTransportKind.AERON_MULTICAST);
        RingBufferRetransmissionStore liveStore =
                new RingBufferRetransmissionStore(64, 8192);
        RingBufferRetransmissionStore snapStore =
                new RingBufferRetransmissionStore(64, 8192);
        SbeDefaultPlugin plugin = new SbeDefaultPlugin(live,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES,
                liveStore, snapshot, snapStore);
        plugin.start();

        plugin.onSnapshotRefresh(new EmptyBookChanged(1, 42L));

        assertThat(snapStore.writeHead())
                .as("snapshot store should hold the snapshot")
                .isEqualTo(1L);
        assertThat(liveStore.writeHead())
                .as("live store must NOT hold the snapshot")
                .isZero();

        // Bytes must match the wire-side capture.
        UnsafeBuffer dst = new UnsafeBuffer(new byte[512]);
        RingBufferRetransmissionStore.ReadResult result = snapStore.read(1L, dst);
        assertThat(result).isInstanceOf(RingBufferRetransmissionStore.Ok.class);
        int len = ((RingBufferRetransmissionStore.Ok) result).length();
        byte[] storeBytes = new byte[len];
        dst.getBytes(0, storeBytes);

        List<byte[]> wire = snapshot.captured();
        assertThat(wire).hasSize(1);
        assertThat(storeBytes).isEqualTo(wire.get(0));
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
