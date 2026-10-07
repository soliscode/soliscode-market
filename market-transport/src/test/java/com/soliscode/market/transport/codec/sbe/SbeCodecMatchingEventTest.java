package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.BeforeEach;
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
    void should_encodeAndDecodePartialFill_when_allFieldsPopulated() {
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
    void should_encodeAndDecodeFullFill_when_leavesQtyZero() {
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
    void should_encodeAndDecodeMaxValues_when_longFieldsAtMaxLong() {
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
    void should_returnFlyweightNotCopy_when_decoding() {
        MutableMatchingEvent evt = partialFillEvent(1L);
        codec.encodeEvent(evt, buffer, 0);

        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded).isInstanceOf(FlyweightMatchingEvent.class);
    }

    @Test
    void should_invalidateFlyweight_when_subsequentDecodeIsCalled() {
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
    void should_encodeAllEventTypes_when_1Through5() {
        for (int type = 1; type <= 5; type++) {
            buffer.clear();
            MutableMatchingEvent evt = partialFillEvent(1L).eventType(type);
            codec.encodeEvent(evt, buffer, 0);
            assertThat(codec.decode(buffer, 0).eventType()).isEqualTo(type);
        }
    }

    @Test
    void should_encodeAllExecTypes_when_0Through6() {
        for (int type = 0; type <= 6; type++) {
            buffer.clear();
            MutableMatchingEvent evt = partialFillEvent(1L).execType(type);
            codec.encodeEvent(evt, buffer, 0);
            assertThat(codec.decode(buffer, 0).execType()).isEqualTo(type);
        }
    }

    @Test
    void should_encodeAtNonZeroOffset() {
        MutableMatchingEvent evt = partialFillEvent(999L);
        codec.encodeEvent(evt, buffer, 4);

        MatchingEvent decoded = codec.decode(buffer, 4);
        assertThat(decoded.orderId()).isEqualTo(999L);
    }

    @Test
    void should_notThrow_when_encodingAndDecoding() {
        assertThatNoException().isThrownBy(() -> {
            for (int i = 0; i < 100; i++) {
                buffer.clear();
                codec.encodeEvent(partialFillEvent(i), buffer, 0);
                codec.decode(buffer, 0);
            }
        });
    }

    @Test
    void should_returnConsistentEncodedLength_when_encoding() {
        MutableMatchingEvent evt = partialFillEvent(1L);
        int length = codec.encodeEvent(evt, buffer, 0);
        assertThat(length).isGreaterThan(0);

        // Encoding again should yield the same length
        int length2 = codec.encodeEvent(evt, buffer, 0);
        assertThat(length2).isEqualTo(length);
    }

    @Test
    void should_encodeAndDecodeReceiptTimestamp_when_set() {
        MutableMatchingEvent evt = partialFillEvent(1L).receiptTimestampNs(555L);
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(555L);
    }

    @Test
    void should_encodeAndDecodeExecutionTimestamp_when_set() {
        MutableMatchingEvent evt = partialFillEvent(1L).executionTimestampNs(777L);
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.executionTimestampNs()).isEqualTo(777L);
    }

    @Test
    void should_encodeAndDecodeClOrdId_when_set() {
        MutableMatchingEvent evt = partialFillEvent(1L).clOrdId("EVT-XYZ");
        codec.encodeEvent(evt, buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.clOrdId()).isEqualTo("EVT-XYZ");
    }

    @Test
    void should_encodeAndDecodeZeroValues_when_allFieldsZero() {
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
    void fillId_roundTrips() {
        codec.encodeEvent(partialFillEvent(777L).fillId(3L << 20 | 2L), buffer, 0);

        assertThat(codec.decode(buffer, 0).fillId()).isEqualTo(3L << 20 | 2L);
    }

    @Test
    void refusalMarker_roundTrips_andIsZeroWhenNotSet() {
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
    void refusalMarker_doesNotDisturbTheNeighbouringFields() {
        // The marker occupies the two bytes between eventSeqNo and receiptTimestampNs.
        codec.encodeEvent(partialFillEvent(777L).eventSeqNo(Long.MAX_VALUE).receiptTimestampNs(-1L)
                .refusal(255, 255), buffer, 0);
        MatchingEvent decoded = codec.decode(buffer, 0);
        assertThat(decoded.eventSeqNo()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(-1L);
    }
}
