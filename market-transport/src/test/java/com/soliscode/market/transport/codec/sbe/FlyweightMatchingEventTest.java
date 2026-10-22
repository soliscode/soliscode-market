package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FlyweightMatchingEvent`.
/// Uses SbeCodec to wrap a real decoder (no Mockito mocks of generated SBE classes).
@Tag("unit")
class FlyweightMatchingEventTest {

    private SbeCodec codec;
    private ByteBuffer buffer;

    @BeforeEach
    void setUp() {
        codec = new SbeCodec();
        buffer = ByteBuffer.allocate(256);
    }

    private MutableMatchingEvent partialFillEvent() {
        return new MutableMatchingEvent()
                .eventType(1)
                .orderId(77777L)
                .execType(2)
                .fillPrice(15000000L)
                .fillQuantity(100L)
                .leavesQuantity(0L)
                .cumulativeQuantity(200L)
                .eventSeqNo(42L)
                .receiptTimestampNs(111L)
                .executionTimestampNs(222L)
                .clOrdId("FW-EVT");
    }

    private MatchingEvent encodeDecode(final MutableMatchingEvent evt) {
        buffer.clear();
        codec.encodeEvent(evt, buffer, 0);
        return codec.decode(buffer, 0);
    }

    @Test
    void should_delegateEventType_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.eventType()).isEqualTo(1);
    }

    @Test
    void should_delegateOrderId_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.orderId()).isEqualTo(77777L);
    }

    @Test
    void should_delegateExecType_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.execType()).isEqualTo(2);
    }

    @Test
    void should_delegateFillPrice_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.fillPrice()).isEqualTo(15000000L);
    }

    @Test
    void should_delegateFillQuantity_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.fillQuantity()).isEqualTo(100L);
    }

    @Test
    void should_delegateLeavesQuantity_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.leavesQuantity()).isEqualTo(0L);
    }

    @Test
    void should_delegateCumulativeQuantity_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.cumulativeQuantity()).isEqualTo(200L);
    }

    @Test
    void should_delegateEventSeqNo_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.eventSeqNo()).isEqualTo(42L);
    }

    @Test
    void should_delegateClOrdId_when_accessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.clOrdId()).isEqualTo("FW-EVT");
    }

    @Test
    void should_reflectNewDecoder_when_wrappedWithNewDecoder() {
        MutableMatchingEvent evt1 = partialFillEvent().orderId(111L);
        MutableMatchingEvent evt2 = partialFillEvent().orderId(222L);

        ByteBuffer buf1 = ByteBuffer.allocate(256);
        ByteBuffer buf2 = ByteBuffer.allocate(256);
        codec.encodeEvent(evt1, buf1, 0);
        codec.encodeEvent(evt2, buf2, 0);

        MatchingEvent ref = codec.decode(buf1, 0);
        assertThat(ref.orderId()).isEqualTo(111L);

        // Decode second event overwrites flyweight
        codec.decode(buf2, 0);
        assertThat(ref.orderId()).isEqualTo(222L);
    }

    /// T-0271: the instrument, account and side of the order an execution belongs to cross the
    /// SBE event.
    @Test
    void should_carryTheAttribution_when_encodedAndDecoded() {
        MatchingEvent decoded = encodeDecode(partialFillEvent().attribution(3, 2, 44));
        assertThat(decoded.instrumentId()).isEqualTo(3);
        assertThat(decoded.side()).isEqualTo(2);
        assertThat(decoded.accountId()).isEqualTo(44);
        MatchingEvent none = encodeDecode(partialFillEvent());
        assertThat(none.instrumentId()).isZero();
        assertThat(none.accountId()).isZero();
    }
}
