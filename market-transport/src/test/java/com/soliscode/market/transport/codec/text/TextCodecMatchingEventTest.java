/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.text;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TextCodecMatchingEventTest {

    private TextCodec codec;
    private ByteBuffer buffer;

    @BeforeEach
    void setUp() {
        codec = new TextCodec();
        buffer = ByteBuffer.allocate(1024);
    }

    private MutableMatchingEvent fillEvent() {
        return new MutableMatchingEvent()
                .eventType(1)
                .orderId(42L)
                .execType(2)
                .fillPrice(10000L)
                .fillQuantity(100L)
                .leavesQuantity(0L)
                .cumulativeQuantity(100L)
                .eventSeqNo(1L);
    }

    @Test
    @DisplayName("should round trip all fields")
    void shouldRoundTripAllFields() {
        MutableMatchingEvent original = fillEvent();
        int len = codec.encodeEvent(original, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);

        assertThat(decoded.eventType()).isEqualTo(1);
        assertThat(decoded.orderId()).isEqualTo(42L);
        assertThat(decoded.execType()).isEqualTo(2);
        assertThat(decoded.fillPrice()).isEqualTo(10000L);
        assertThat(decoded.fillQuantity()).isEqualTo(100L);
        assertThat(decoded.leavesQuantity()).isEqualTo(0L);
        assertThat(decoded.cumulativeQuantity()).isEqualTo(100L);
        assertThat(decoded.eventSeqNo()).isEqualTo(1L);
    }

    @Test
    @DisplayName("round trips the replace-fill marker (T-0387)")
    void roundTripsTheReplaceFillMarker() {
        for (final boolean marked : new boolean[] {true, false}) {
            buffer.clear();
            codec.encodeEvent(fillEvent().replaceFill(marked), buffer, 0);
            buffer.flip();
            assertThat(codec.decode(buffer, 0).isReplaceFill()).as("marked %s", marked).isEqualTo(marked);
        }
    }

    @Test
    @DisplayName("should encode non zero bytes")
    void shouldEncodeNonZeroBytes() {
        MutableMatchingEvent event = fillEvent();
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);
    }

    @Test
    @DisplayName("should round trip partial fill")
    void shouldRoundTripPartialFill() {
        MutableMatchingEvent event = new MutableMatchingEvent()
                .eventType(1)
                .orderId(77L)
                .execType(1)
                .fillPrice(9500L)
                .fillQuantity(30L)
                .leavesQuantity(70L)
                .cumulativeQuantity(30L)
                .eventSeqNo(5L);
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);

        assertThat(decoded.execType()).isEqualTo(1);
        assertThat(decoded.leavesQuantity()).isEqualTo(70L);
        assertThat(decoded.cumulativeQuantity()).isEqualTo(30L);
    }

    @Test
    @DisplayName("should round trip cancelled event")
    void shouldRoundTripCancelledEvent() {
        MutableMatchingEvent event = new MutableMatchingEvent()
                .eventType(1)
                .orderId(99L)
                .execType(3)
                .fillPrice(0L)
                .fillQuantity(0L)
                .leavesQuantity(0L)
                .cumulativeQuantity(50L)
                .eventSeqNo(10L);
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);

        assertThat(decoded.execType()).isEqualTo(3);
        assertThat(decoded.fillPrice()).isEqualTo(0L);
        assertThat(decoded.fillQuantity()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should round trip new ack event")
    void shouldRoundTripNewAckEvent() {
        MutableMatchingEvent event = new MutableMatchingEvent()
                .eventType(1)
                .orderId(1L)
                .execType(0)
                .fillPrice(0L)
                .fillQuantity(0L)
                .leavesQuantity(100L)
                .cumulativeQuantity(0L)
                .eventSeqNo(0L);
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);

        assertThat(decoded.execType()).isEqualTo(0);
        assertThat(decoded.leavesQuantity()).isEqualTo(100L);
    }

    @Test
    @DisplayName("should round trip max values")
    void shouldRoundTripMaxValues() {
        MutableMatchingEvent event = new MutableMatchingEvent()
                .eventType(Integer.MAX_VALUE)
                .orderId(Long.MAX_VALUE)
                .execType(Integer.MAX_VALUE)
                .fillPrice(Long.MAX_VALUE)
                .fillQuantity(Long.MAX_VALUE)
                .leavesQuantity(Long.MAX_VALUE)
                .cumulativeQuantity(Long.MAX_VALUE)
                .eventSeqNo(Long.MAX_VALUE);
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);

        assertThat(decoded.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.fillPrice()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.eventSeqNo()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should round trip rejected event")
    void shouldRoundTripRejectedEvent() {
        MutableMatchingEvent event = new MutableMatchingEvent()
                .eventType(1)
                .orderId(55L)
                .execType(4)
                .fillPrice(0L)
                .fillQuantity(0L)
                .leavesQuantity(0L)
                .cumulativeQuantity(0L)
                .eventSeqNo(7L);
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);

        assertThat(decoded.execType()).isEqualTo(4);
        assertThat(decoded.orderId()).isEqualTo(55L);
    }

    @Test
    @DisplayName("should produce pipe delimited format")
    void shouldProducePipeDelimitedFormat() {
        MutableMatchingEvent event = fillEvent();
        int len = codec.encodeEvent(event, buffer, 0);
        buffer.flip();
        byte[] bytes = new byte[len];
        buffer.get(bytes);
        String text = new String(bytes);
        assertThat(text).contains("eventType=1");
        assertThat(text).contains("|orderId=42");
        assertThat(text).contains("|execType=2");
    }

    @Test
    @DisplayName("should return mutable matching event when decoding")
    void shouldReturnMutableMatchingEventWhenDecoding() {
        MutableMatchingEvent event = fillEvent();
        codec.encodeEvent(event, buffer, 0);
        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded).isInstanceOf(MutableMatchingEvent.class);
    }

    @Test
    @DisplayName("should reuse decode target when decoding twice")
    void shouldReuseDecodeTargetWhenDecodingTwice() {
        MutableMatchingEvent evt1 = fillEvent().orderId(111L);
        MutableMatchingEvent evt2 = fillEvent().orderId(222L);

        ByteBuffer buf1 = ByteBuffer.allocate(1024);
        ByteBuffer buf2 = ByteBuffer.allocate(1024);
        codec.encodeEvent(evt1, buf1, 0);
        buf1.flip();
        codec.encodeEvent(evt2, buf2, 0);
        buf2.flip();

        MatchingEvent ref = codec.decode(buf1, 0);
        assertThat(ref.orderId()).isEqualTo(111L);

        // Decode second event - same object reused
        codec.decode(buf2, 0);
        assertThat(ref.orderId()).isEqualTo(222L);
    }

    @Test
    @DisplayName("should round trip zero values")
    void shouldRoundTripZeroValues() {
        MutableMatchingEvent event = new MutableMatchingEvent()
                .eventType(0)
                .orderId(0L)
                .execType(0)
                .fillPrice(0L)
                .fillQuantity(0L)
                .leavesQuantity(0L)
                .cumulativeQuantity(0L)
                .eventSeqNo(0L);
        int len = codec.encodeEvent(event, buffer, 0);
        assertThat(len).isGreaterThan(0);

        buffer.flip();
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.eventType()).isEqualTo(0);
        assertThat(decoded.orderId()).isEqualTo(0L);
        assertThat(decoded.fillPrice()).isEqualTo(0L);
    }

    @Test
    @DisplayName("fill id round trips")
    void fillIdRoundTrips() {
        int length = codec.encodeEvent(new MutableMatchingEvent().eventType(1).orderId(5L).fillId(3L << 20 | 2L),
                buffer, 0);
        buffer.limit(length);

        assertThat(codec.decode(buffer, 0).fillId()).isEqualTo(3L << 20 | 2L);
    }

    @Test
    @DisplayName("refusal marker round trips and is zero when not set")
    void refusalMarkerRoundTripsAndIsZeroWhenNotSet() {
        int length = codec.encodeEvent(new MutableMatchingEvent().eventType(1).orderId(5L).refusal(2, 1),
                buffer, 0);
        buffer.limit(length);
        MatchingEvent refusal = codec.decode(buffer, 0);
        assertThat(refusal.refusedCommandType()).isEqualTo(2);
        assertThat(refusal.refusalReason()).isEqualTo(1);

        buffer.clear();
        length = codec.encodeEvent(new MutableMatchingEvent().eventType(1).orderId(6L), buffer, 0);
        buffer.limit(length);
        assertThat(codec.decode(buffer, 0).isRequestRefusal()).isFalse();
    }
}
