/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

@Tag("unit")
class SbeCodecMatchingEventTest {

    private SbeCodec codec;
    private ByteBuffer buffer;

    @BeforeEach
    void setUp() {
        codec = new SbeCodec();
        buffer = ByteBuffer.allocate(256);
    }

    private MutableMatchingEvent partialFillEvent(final long orderId) {
        return new MutableMatchingEvent()
                .eventType(1)
                .orderId(orderId)
                .execType(1)
                .fillPrice(10000L)
                .fillQuantity(50L)
                .leavesQuantity(50L)
                .cumulativeQuantity(50L)
                .eventSeqNo(1L)
                .receiptTimestampNs(100L)
                .executionTimestampNs(200L)
                .clOrdId("EVT-001");
    }

    @Test
    @DisplayName("should encode and decode partial fill when all fields populated")
    void shouldEncodeAndDecodePartialFillWhenAllFieldsPopulated() {
        MutableMatchingEvent evt = partialFillEvent(777L);
        codec.encodeEvent(evt, buffer, 0);

        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.eventType()).isEqualTo(1);
        assertThat(decoded.orderId()).isEqualTo(777L);
        assertThat(decoded.execType()).isEqualTo(1);
        assertThat(decoded.fillPrice()).isEqualTo(10000L);
        assertThat(decoded.fillQuantity()).isEqualTo(50L);
        assertThat(decoded.leavesQuantity()).isEqualTo(50L);
        assertThat(decoded.cumulativeQuantity()).isEqualTo(50L);
        assertThat(decoded.eventSeqNo()).isEqualTo(1L);
        assertThat(decoded.clOrdId()).isEqualTo("EVT-001");
    }

    @Test
    @DisplayName("T-0522: an event's session survives the wire")
    void anEventsSessionSurvivesTheWire() {
        codec.encodeEvent(partialFillEvent(777L).sessionId((4094 << 16) | 65535), buffer, 0);
        assertThat(codec.decode(buffer, 0).sessionId()).isEqualTo((4094 << 16) | 65535);
        codec.encodeEvent(partialFillEvent(778L), buffer, 0);
        assertThat(codec.decode(buffer, 0).sessionId()).as("an event of no session").isZero();
    }

    @Test
    @DisplayName("should encode and decode full fill when leaves qty zero")
    void shouldEncodeAndDecodeFullFillWhenLeavesQtyZero() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(1)
                .orderId(888L)
                .execType(2)
                .fillPrice(10000L)
                .fillQuantity(100L)
                .leavesQuantity(0L)
                .cumulativeQuantity(100L);
        codec.encodeEvent(evt, buffer, 0);

        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.execType()).isEqualTo(2);
        assertThat(decoded.leavesQuantity()).isEqualTo(0L);
        assertThat(decoded.cumulativeQuantity()).isEqualTo(100L);
    }

    @Test
    @DisplayName("should encode and decode max values when long fields at max long")
    void shouldEncodeAndDecodeMaxValuesWhenLongFieldsAtMaxLong() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(1)
                .orderId(Long.MAX_VALUE)
                .execType(2)
                .fillPrice(Long.MAX_VALUE)
                .fillQuantity(Long.MAX_VALUE)
                .leavesQuantity(Long.MAX_VALUE)
                .cumulativeQuantity(Long.MAX_VALUE)
                .eventSeqNo(Long.MAX_VALUE);
        codec.encodeEvent(evt, buffer, 0);

        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.fillPrice()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.fillQuantity()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should return flyweight not copy when decoding")
    void shouldReturnFlyweightNotCopyWhenDecoding() {
        MutableMatchingEvent evt = partialFillEvent(1L);
        codec.encodeEvent(evt, buffer, 0);

        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded).isInstanceOf(FlyweightMatchingEvent.class);
    }

    @Test
    @DisplayName("should invalidate flyweight when subsequent decode is called")
    void shouldInvalidateFlyweightWhenSubsequentDecodeIsCalled() {
        ByteBuffer buf1 = ByteBuffer.allocate(256);
        ByteBuffer buf2 = ByteBuffer.allocate(256);

        MutableMatchingEvent evt1 = partialFillEvent(111L);
        MutableMatchingEvent evt2 = partialFillEvent(222L);
        codec.encodeEvent(evt1, buf1, 0);
        codec.encodeEvent(evt2, buf2, 0);

        MatchingEvent ref = codec.decode(buf1, 0);
        assertThat(ref.orderId()).isEqualTo(111L);

        codec.decode(buf2, 0);
        // Flyweight now points at buf2
        assertThat(ref.orderId()).isEqualTo(222L);
    }

    @Test
    @DisplayName("should encode all event types when 1 through 5")
    void shouldEncodeAllEventTypesWhen1Through5() {
        for (int type = 1; type <= 5; type++) {
            buffer.clear();
            MutableMatchingEvent evt = partialFillEvent(1L).eventType(type);
            codec.encodeEvent(evt, buffer, 0);
            assertThat(codec.decode(buffer, 0).eventType()).isEqualTo(type);
        }
    }

    @Test
    @DisplayName("should encode all exec types when 0 through 6")
    void shouldEncodeAllExecTypesWhen0Through6() {
        for (int type = 0; type <= 6; type++) {
            buffer.clear();
            MutableMatchingEvent evt = partialFillEvent(1L).execType(type);
            codec.encodeEvent(evt, buffer, 0);
            assertThat(codec.decode(buffer, 0).execType()).isEqualTo(type);
        }
    }

    @Test
    @DisplayName("should encode at non zero offset")
    void shouldEncodeAtNonZeroOffset() {
        MutableMatchingEvent evt = partialFillEvent(999L);
        codec.encodeEvent(evt, buffer, 4);

        MatchingEvent decoded = codec.decode(buffer, 4);
        assertThat(decoded.orderId()).isEqualTo(999L);
    }

    @Test
    @DisplayName("should not throw when encoding and decoding")
    void shouldNotThrowWhenEncodingAndDecoding() {
        assertThatNoException().isThrownBy(() -> {
            for (int i = 0; i < 100; i++) {
                buffer.clear();
                codec.encodeEvent(partialFillEvent(i), buffer, 0);
                codec.decode(buffer, 0);
            }
        });
    }

    @Test
    @DisplayName("should return consistent encoded length when encoding")
    void shouldReturnConsistentEncodedLengthWhenEncoding() {
        MutableMatchingEvent evt = partialFillEvent(1L);
        int length = codec.encodeEvent(evt, buffer, 0);
        assertThat(length).isGreaterThan(0);

        // Encoding again should yield the same length
        int length2 = codec.encodeEvent(evt, buffer, 0);
        assertThat(length2).isEqualTo(length);
    }

    @Test
    @DisplayName("should encode and decode receipt timestamp when set")
    void shouldEncodeAndDecodeReceiptTimestampWhenSet() {
        MutableMatchingEvent evt = partialFillEvent(1L).receiptTimestampNs(555L);
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(555L);
    }

    @Test
    @DisplayName("should encode and decode execution timestamp when set")
    void shouldEncodeAndDecodeExecutionTimestampWhenSet() {
        MutableMatchingEvent evt = partialFillEvent(1L).executionTimestampNs(777L);
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.executionTimestampNs()).isEqualTo(777L);
    }

    @Test
    @DisplayName("should encode and decode cl ord id when set")
    void shouldEncodeAndDecodeClOrdIdWhenSet() {
        MutableMatchingEvent evt = partialFillEvent(1L).clOrdId("EVT-XYZ");
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.clOrdId()).isEqualTo("EVT-XYZ");
    }

    @Test
    @DisplayName("encodes and decodes the replace-fill marker (T-0387)")
    void encodesAndDecodesTheReplaceFillMarker() {
        codec.encodeEvent(partialFillEvent(1L).replaceFill(true), buffer, 0);
        assertThat(codec.decode(buffer, 0).isReplaceFill()).isTrue();

        codec.encodeEvent(partialFillEvent(1L), buffer, 0);
        assertThat(codec.decode(buffer, 0).isReplaceFill()).isFalse();
    }

    @Test
    @DisplayName("should encode and decode zero values when all fields zero")
    void shouldEncodeAndDecodeZeroValuesWhenAllFieldsZero() {
        MutableMatchingEvent evt = new MutableMatchingEvent()
                .eventType(0)
                .orderId(0L)
                .execType(0)
                .fillPrice(0L)
                .fillQuantity(0L)
                .leavesQuantity(0L)
                .cumulativeQuantity(0L)
                .eventSeqNo(0L);
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.orderId()).isEqualTo(0L);
        assertThat(decoded.fillPrice()).isEqualTo(0L);
        assertThat(decoded.eventSeqNo()).isEqualTo(0L);
    }

    @Test
    @DisplayName("fill id round trips")
    void fillIdRoundTrips() {
        codec.encodeEvent(partialFillEvent(777L).fillId(3L << 20 | 2L), buffer, 0);

        assertThat(codec.decode(buffer, 0).fillId()).isEqualTo(3L << 20 | 2L);
    }

    @Test
    @DisplayName("refusal marker round trips and is zero when not set")
    void refusalMarkerRoundTripsAndIsZeroWhenNotSet() {
        codec.encodeEvent(partialFillEvent(777L).refusal(3, 5), buffer, 0);
        MatchingEvent refusal = codec.decode(buffer, 0);
        assertThat(refusal.refusedCommandType()).isEqualTo(3);
        assertThat(refusal.refusalReason()).isEqualTo(5);
        assertThat(refusal.isRequestRefusal()).isTrue();

        // A later event encoded into the same buffer must not inherit the marker.
        codec.encodeEvent(partialFillEvent(778L), buffer, 0);
        MatchingEvent plain = codec.decode(buffer, 0);
        assertThat(plain.refusedCommandType()).isZero();
        assertThat(plain.refusalReason()).isZero();
        assertThat(plain.isRequestRefusal()).isFalse();
    }

    @Test
    @DisplayName("refusal marker does not disturb the neighbouring fields")
    void refusalMarkerDoesNotDisturbTheNeighbouringFields() {
        // The marker occupies the two bytes between eventSeqNo and receiptTimestampNs.
        codec.encodeEvent(partialFillEvent(777L).eventSeqNo(Long.MAX_VALUE).receiptTimestampNs(-1L)
                .refusal(255, 255), buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.eventSeqNo()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(-1L);
    }
}
