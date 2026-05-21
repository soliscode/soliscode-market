package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FlyweightMatchingCommand`.
/// Uses SbeCodec to wrap a real decoder (no Mockito mocks of generated SBE classes).
@Tag("unit")
class FlyweightMatchingCommandTest {

    private SbeCodec codec;
    private ByteBuffer buffer;

    @BeforeEach
    void setUp() {
        codec = new SbeCodec();
        buffer = ByteBuffer.allocate(256);
    }

    private MutableMatchingCommand newOrderCmd() {
        return new MutableMatchingCommand()
                .commandType(3)
                .sessionId(42)
                .instrumentId(1)
                .orderId(9876543210L)
                .side(1)
                .orderType(2)
                .accountId(100)
                .firmId(7)
                .price(15000000L)
                .stopPrice(14800000L)
                .quantity(500L)
                .displayQuantity(100L)
                .minQuantity(50L)
                .receiptTimestampNs(123456789L)
                .clOrdId("FW-001");
    }

    private MatchingCommand encodeDecode(final MutableMatchingCommand cmd) {
        buffer.clear();
        codec.encode(cmd, buffer, 0);
        return codec.decodeCommand(buffer, 0);
    }

    @Test
    void should_delegateCommandType_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.commandType()).isEqualTo(3);
    }

    @Test
    void should_delegateSessionId_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.sessionId()).isEqualTo(42);
    }

    @Test
    void should_delegateInstrumentId_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.instrumentId()).isEqualTo(1);
    }

    @Test
    void should_delegateOrderId_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.orderId()).isEqualTo(9876543210L);
    }

    @Test
    void should_delegateSide_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.side()).isEqualTo(1);
    }

    @Test
    void should_delegatePrice_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.price()).isEqualTo(15000000L);
    }

    @Test
    void should_delegateStopPrice_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.stopPrice()).isEqualTo(14800000L);
    }

    @Test
    void should_delegateQuantity_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.quantity()).isEqualTo(500L);
    }

    @Test
    void should_delegateDisplayQuantity_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.displayQuantity()).isEqualTo(100L);
    }

    @Test
    void should_delegateMinQuantity_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.minQuantity()).isEqualTo(50L);
    }

    @Test
    void should_delegateClOrdId_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.clOrdId()).isEqualTo("FW-001");
    }

    @Test
    void should_delegateReceiptTimestampNs_when_accessorCalled() {
        MatchingCommand fw = encodeDecode(newOrderCmd());
        assertThat(fw.receiptTimestampNs()).isEqualTo(123456789L);
    }

    @Test
    void should_reflectNewDecoder_when_wrappedWithNewDecoder() {
        MutableMatchingCommand cmd1 = newOrderCmd().orderId(111L);
        MutableMatchingCommand cmd2 = newOrderCmd().orderId(222L);

        ByteBuffer buf1 = ByteBuffer.allocate(256);
        ByteBuffer buf2 = ByteBuffer.allocate(256);
        codec.encode(cmd1, buf1, 0);
        codec.encode(cmd2, buf2, 0);

        MatchingCommand ref = codec.decodeCommand(buf1, 0);
        assertThat(ref.orderId()).isEqualTo(111L);

        // Decode second command overwrites flyweight
        codec.decodeCommand(buf2, 0);
        assertThat(ref.orderId()).isEqualTo(222L);
    }
}
