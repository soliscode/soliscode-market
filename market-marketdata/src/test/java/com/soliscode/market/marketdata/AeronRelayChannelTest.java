/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.Arrays;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// Unit test for {@link AeronRelayChannel}. Mockito's inline mock-maker mocks
/// the final {@link ExclusivePublication} / {@link Subscription} so no
/// MediaDriver is required — the 17-byte frame-header encode/decode is verified
/// against a captured offer buffer and a hand-built fragment.
@Tag("unit")
final class AeronRelayChannelTest {

    private static final int STREAM = 1001;
    private static final String CHANNEL = "aeron:ipc";
    private static final int MAX_BODY = 256;

    private AeronRelayChannel primaryChannel(final ExclusivePublication pub) {
        final Aeron aeron = mock(Aeron.class);
        when(aeron.addExclusivePublication(CHANNEL, STREAM)).thenReturn(pub);
        return AeronRelayChannel.forPrimary(aeron, CHANNEL, STREAM, MAX_BODY);
    }

    private AeronRelayChannel relayChannel(final Subscription sub) {
        final Aeron aeron = mock(Aeron.class);
        when(aeron.addSubscription(CHANNEL, STREAM)).thenReturn(sub);
        return AeronRelayChannel.forRelay(aeron, CHANNEL, STREAM, MAX_BODY);
    }

    @Test
    void constructorRejectsNonPositiveMaxBody() {
        final Aeron aeron = mock(Aeron.class);
        when(aeron.addExclusivePublication(any(), anyInt()))
                .thenReturn(mock(ExclusivePublication.class));
        assertThatThrownBy(() -> AeronRelayChannel.forPrimary(aeron, CHANNEL, STREAM, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxBodyBytes");
    }

    @Test
    void publishFrameWritesHeaderAndOffersExactlyHeaderPlusBody() {
        final ExclusivePublication pub = mock(ExclusivePublication.class);
        when(pub.offer(any(), anyInt(), anyInt())).thenReturn(7L);
        final AeronRelayChannel channel = primaryChannel(pub);

        final byte[] body = {10, 20, 30, 40};
        final boolean ok = channel.publishFrame((byte) 0x07, 0xABCD, 99L, body, 0, body.length);
        assertThat(ok).isTrue();

        final ArgumentCaptor<DirectBuffer> bufCap = ArgumentCaptor.forClass(DirectBuffer.class);
        final ArgumentCaptor<Integer> offCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Integer> lenCap = ArgumentCaptor.forClass(Integer.class);
        verify(pub).offer(bufCap.capture(), offCap.capture(), lenCap.capture());

        // Exactly 17 + len bytes were offered, starting at offset 0.
        assertThat(offCap.getValue()).isZero();
        assertThat(lenCap.getValue()).isEqualTo(AeronRelayChannel.FRAME_HEADER_BYTES + body.length);

        final DirectBuffer wire = bufCap.getValue();
        assertThat(wire.getByte(0)).isEqualTo((byte) 0x07);     // frameType
        assertThat(wire.getInt(1)).isEqualTo(0xABCD);            // instrumentId
        assertThat(wire.getLong(5)).isEqualTo(99L);              // seq
        assertThat(wire.getInt(13)).isEqualTo(body.length);      // bodyLength
        for (int i = 0; i < body.length; i++) {
            assertThat(wire.getByte(17 + i)).isEqualTo(body[i]);
        }
    }

    @Test
    void publishFrameReturnsFalseOnNegativeOffer() {
        final ExclusivePublication pub = mock(ExclusivePublication.class);
        when(pub.offer(any(), anyInt(), anyInt())).thenReturn(-2L); // BACK_PRESSURED-like
        final AeronRelayChannel channel = primaryChannel(pub);
        assertThat(channel.publishFrame((byte) 1, 1, 1L, new byte[]{1}, 0, 1)).isFalse();
    }

    @Test
    void publishFrameReturnsFalseWhenNoPublication() {
        // Relay-mode channel has no publication → publishFrame is a no-op false.
        final AeronRelayChannel channel = relayChannel(mock(Subscription.class));
        assertThat(channel.publishFrame((byte) 1, 1, 1L, new byte[]{1}, 0, 1)).isFalse();
    }

    @Test
    void publishFrameRejectsBadRange() {
        final ExclusivePublication pub = mock(ExclusivePublication.class);
        final AeronRelayChannel channel = primaryChannel(pub);
        assertThatThrownBy(() ->
                channel.publishFrame((byte) 1, 1, 1L, new byte[]{1, 2}, 1, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("invalid body range");
    }

    @Test
    void publishFrameRejectsOversizeBody() {
        final ExclusivePublication pub = mock(ExclusivePublication.class);
        when(pub.offer(any(), anyInt(), anyInt())).thenReturn(1L);
        final AeronRelayChannel channel = primaryChannel(pub);
        // body larger than the write buffer capacity (maxBody) overruns the
        // pre-allocated UnsafeBuffer.
        final byte[] tooBig = new byte[MAX_BODY + 1];
        assertThatThrownBy(() ->
                channel.publishFrame((byte) 1, 1, 1L, tooBig, 0, tooBig.length))
                .isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void pollFrameReturnsFalseWhenNoSubscription() {
        final ExclusivePublication pub = mock(ExclusivePublication.class);
        final AeronRelayChannel channel = primaryChannel(pub);
        assertThat(channel.pollFrame((t, i, s, b, o, l) -> { })).isFalse();
    }

    @Test
    void dispatchFragmentParsesHeaderAndBody() {
        // Build a wire frame and feed it through the subscription's poll →
        // the registered FragmentHandler is invoked with our buffer.
        final byte[] body = {5, 6, 7};
        final UnsafeBuffer wire =
                new UnsafeBuffer(new byte[AeronRelayChannel.FRAME_HEADER_BYTES + body.length]);
        wire.putByte(0, (byte) 0x02);
        wire.putInt(1, 12345);
        wire.putLong(5, 777L);
        wire.putInt(13, body.length);
        wire.putBytes(17, body);

        final Subscription sub = mock(Subscription.class);
        when(sub.poll(any(), anyInt())).thenAnswer(inv -> {
            final FragmentHandler h = inv.getArgument(0);
            h.onFragment(wire, 0, wire.capacity(), mock(Header.class));
            return 1;
        });
        final AeronRelayChannel channel = relayChannel(sub);

        final byte[] capturedType = new byte[1];
        final int[] capturedInstr = new int[1];
        final long[] capturedSeq = new long[1];
        final byte[][] capturedBody = new byte[1][];
        final boolean consumed = channel.pollFrame((type, instrumentId, seq, b, off, len) -> {
            capturedType[0] = type;
            capturedInstr[0] = instrumentId;
            capturedSeq[0] = seq;
            final byte[] copy = new byte[len];
            System.arraycopy(b, off, copy, 0, len);
            capturedBody[0] = copy;
        });

        assertThat(consumed).isTrue();
        assertThat(capturedType[0]).isEqualTo((byte) 0x02);
        assertThat(capturedInstr[0]).isEqualTo(12345);
        assertThat(capturedSeq[0]).isEqualTo(777L);
        assertThat(capturedBody[0]).containsExactly(5, 6, 7);
        verify(sub).poll(any(), eq(1));
    }

    @Test
    void aFragmentShorterThanTheHeaderIsIgnored() {
        final UnsafeBuffer wire = new UnsafeBuffer(new byte[AeronRelayChannel.FRAME_HEADER_BYTES - 1]);
        final AeronRelayChannel channel = relayChannel(subscriptionDelivering(wire));
        final int[] frames = new int[1];

        assertThat(channel.pollFrame((t, i, s, b, o, l) -> frames[0]++)).isTrue();

        assertThat(frames[0]).isZero();
    }

    @Test
    void aFrameWithAnEmptyBodyIsDeliveredWithLengthZero() {
        final UnsafeBuffer wire = frame((byte) 0x03, 9, 1L, 0, AeronRelayChannel.FRAME_HEADER_BYTES);
        final AeronRelayChannel channel = relayChannel(subscriptionDelivering(wire));
        final int[] lengths = {-1};
        final int[] instruments = new int[1];

        channel.pollFrame((t, i, s, b, o, l) -> {
            lengths[0] = l;
            instruments[0] = i;
        });

        assertThat(lengths[0]).isZero();
        assertThat(instruments[0]).isEqualTo(9);
    }

    @Test
    void aBodyLengthBeyondTheScratchBufferOrNegativeIsRefused() {
        final int headerOnly = AeronRelayChannel.FRAME_HEADER_BYTES;
        final AeronRelayChannel tooLong = relayChannel(
                subscriptionDelivering(frame((byte) 0x02, 1, 1L, MAX_BODY + 1, headerOnly)));
        assertThatThrownBy(() -> tooLong.pollFrame((t, i, s, b, o, l) -> { }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exceeds scratch buffer capacity");

        final AeronRelayChannel negative = relayChannel(
                subscriptionDelivering(frame((byte) 0x02, 1, 1L, -1, headerOnly)));
        assertThatThrownBy(() -> negative.pollFrame((t, i, s, b, o, l) -> { }))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFragmentDeliveredOutsideAPollReachesNoHandler() {
        final byte[] body = {1};
        final UnsafeBuffer wire = frame((byte) 0x02, 1, 1L, body.length,
                AeronRelayChannel.FRAME_HEADER_BYTES + body.length);
        final FragmentHandler[] dispatcher = new FragmentHandler[1];
        final Subscription sub = mock(Subscription.class);
        when(sub.poll(any(), anyInt())).thenAnswer(inv -> {
            dispatcher[0] = inv.getArgument(0);
            return 0;
        });
        final AeronRelayChannel channel = relayChannel(sub);
        final int[] frames = new int[1];

        assertThat(channel.pollFrame((t, i, s, b, o, l) -> frames[0]++)).as("nothing consumed").isFalse();
        dispatcher[0].onFragment(wire, 0, wire.capacity(), mock(Header.class));

        assertThat(frames[0]).isZero();
    }

    @Test
    void theMessagePollPassesTheInstrumentAndBodyOn() {
        final byte[] body = {4, 2};
        final UnsafeBuffer wire = frame((byte) 0x02, 77, 5L, body.length,
                AeronRelayChannel.FRAME_HEADER_BYTES + body.length);
        wire.putBytes(AeronRelayChannel.FRAME_HEADER_BYTES, body);
        final AeronRelayChannel channel = relayChannel(subscriptionDelivering(wire));
        final int[] instrument = new int[1];
        final byte[][] received = new byte[1][];

        assertThat(channel.poll((instrumentId, b, off, len) -> {
            instrument[0] = instrumentId;
            received[0] = Arrays.copyOfRange(b, off, off + len);
        })).isTrue();

        assertThat(instrument[0]).isEqualTo(77);
        assertThat(received[0]).containsExactly(4, 2);
    }

    @Test
    void closeOfARelayChannelClosesItsSubscription() {
        final Subscription sub = mock(Subscription.class);
        relayChannel(sub).close();
        verify(sub).close();
    }

    private static UnsafeBuffer frame(final byte type, final int instrumentId, final long seq,
                                      final int bodyLength, final int capacity) {
        final UnsafeBuffer wire = new UnsafeBuffer(new byte[capacity]);
        wire.putByte(0, type);
        wire.putInt(1, instrumentId);
        wire.putLong(5, seq);
        wire.putInt(13, bodyLength);
        return wire;
    }

    private static Subscription subscriptionDelivering(final UnsafeBuffer wire) {
        final Subscription sub = mock(Subscription.class);
        when(sub.poll(any(), anyInt())).thenAnswer(inv -> {
            final FragmentHandler h = inv.getArgument(0);
            h.onFragment(wire, 0, wire.capacity(), mock(Header.class));
            return 1;
        });
        return sub;
    }

    @Test
    void closeClosesUnderlyingResources() {
        final ExclusivePublication pub = mock(ExclusivePublication.class);
        final AeronRelayChannel channel = primaryChannel(pub);
        channel.close();
        verify(pub).close();
    }
}
