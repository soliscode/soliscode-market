/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies the T-0099 N3 integration: when `SbeDefaultPlugin` is
/// constructed with a non-null retransmission store, every published
/// event lands in the store keyed by its channel seqNum and can be
/// read back byte-for-byte equal to what was published on the wire.
class SbeDefaultPluginRetransmissionTest {

    private InMemoryChannelBinding channel;
    private RingBufferRetransmissionStore store;
    private SbeDefaultPlugin plugin;

    @BeforeEach
    void setUp() {
        channel = new InMemoryChannelBinding("live", MdSbeTransportKind.AERON_MULTICAST);
        store = new RingBufferRetransmissionStore(128, 8192);
        plugin = new SbeDefaultPlugin(channel,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES, store);
        plugin.start();
    }

    @Test
    @DisplayName("on book changed stores published bytes keyed by seq num")
    void onBookChangedStoresPublishedBytesKeyedBySeqNum() {
        plugin.onBookChanged(new EmptyBookChanged(1, 7L));

        assertThat(store.writeHead()).isEqualTo(1L);
        UnsafeBuffer dst = new UnsafeBuffer(new byte[256]);
        RingBufferRetransmissionStore.ReadResult result = store.read(1L, dst);
        assertThat(result).isInstanceOf(RingBufferRetransmissionStore.Ok.class);
        int storeLen = ((RingBufferRetransmissionStore.Ok) result).length();

        // The store's bytes must equal what landed on the wire (the
        // channel-side captured publication).
        List<byte[]> published = channel.captured();
        assertThat(published).hasSize(1);
        byte[] wireBytes = published.get(0);
        assertThat(storeLen).isEqualTo(wireBytes.length);

        byte[] storeBytes = new byte[storeLen];
        dst.getBytes(0, storeBytes);
        assertThat(storeBytes).isEqualTo(wireBytes);
    }

    @Test
    @DisplayName("many events are all retrievable from store in order")
    void manyEventsAreAllRetrievableFromStoreInOrder() {
        for (int i = 0; i < 50; i++) {
            plugin.onBookChanged(new EmptyBookChanged(1, 100 + i));
        }
        assertThat(store.writeHead()).isEqualTo(50L);
        // Read each seqNum back; bytes must match the wire-side capture.
        List<byte[]> published = channel.captured();
        UnsafeBuffer dst = new UnsafeBuffer(new byte[256]);
        for (int i = 0; i < 50; i++) {
            long seq = i + 1;
            RingBufferRetransmissionStore.ReadResult result = store.read(seq, dst);
            assertThat(result)
                    .as("seqNum %d must be readable", seq)
                    .isInstanceOf(RingBufferRetransmissionStore.Ok.class);
            int len = ((RingBufferRetransmissionStore.Ok) result).length();
            byte[] storeBytes = new byte[len];
            dst.getBytes(0, storeBytes);
            assertThat(storeBytes)
                    .as("store bytes for seqNum %d must equal wire bytes", seq)
                    .isEqualTo(published.get(i));
        }
    }

    @Test
    @DisplayName("no store plugin behaves identically phase 1 backward compat")
    void noStorePluginBehavesIdenticallyPhase1BackwardCompat() {
        // Plugin without a store must still publish to the channel.
        InMemoryChannelBinding ch = new InMemoryChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST);
        SbeDefaultPlugin noStorePlugin = new SbeDefaultPlugin(ch,
                SbeDefaultPlugin.DEFAULT_ENCODE_BUFFER_BYTES);
        noStorePlugin.start();
        noStorePlugin.onBookChanged(new EmptyBookChanged(1, 1L));
        assertThat(ch.captured()).hasSize(1);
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
