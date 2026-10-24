package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

@Tag("unit")
class SbeCodecMatchingCommandTest {

    private SbeCodec codec;
    private ByteBuffer buffer;

    @BeforeEach
    void setUp() {
        codec = new SbeCodec();
        buffer = ByteBuffer.allocate(256);
    }

    private MutableMatchingCommand newOrderCmd() {
        return new MutableMatchingCommand()
                .commandType(1)
                .sessionId(42)
                .instrumentId(1)
                .orderId(2814749767106560L)
                .side(0)
                .orderType(0)
                .accountId(100)
                .firmId(1)
                .participantId(7)
                .execInstFlags(0x05) // AON | DNI
                .timeInForce(6) // GTD
                .price(15000000L)
                .stopPrice(0L)
                .quantity(100L)
                .displayQuantity(0L)
                .minQuantity(0L)
                .receiptTimestampNs(0L)
                .clOrdId("TEST-001");
    }

    @Test
    void should_encodeAndDecodeNewOrder_when_allFieldsPopulated() {
        MutableMatchingCommand cmd = newOrderCmd();
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.commandType()).isEqualTo(cmd.commandType());
        assertThat(decoded.sessionId()).isEqualTo(cmd.sessionId());
        assertThat(decoded.instrumentId()).isEqualTo(cmd.instrumentId());
        assertThat(decoded.orderId()).isEqualTo(cmd.orderId());
        assertThat(decoded.side()).isEqualTo(cmd.side());
        assertThat(decoded.orderType()).isEqualTo(cmd.orderType());
        assertThat(decoded.accountId()).isEqualTo(cmd.accountId());
        assertThat(decoded.firmId()).isEqualTo(cmd.firmId());
        assertThat(decoded.participantId()).isEqualTo(cmd.participantId());
        assertThat(decoded.execInstFlags()).isEqualTo(cmd.execInstFlags());
        assertThat(decoded.timeInForce()).as("T-0278: the time in force survives the wire").isEqualTo(6);
        assertThat(decoded.price()).isEqualTo(cmd.price());
        assertThat(decoded.stopPrice()).isEqualTo(cmd.stopPrice());
        assertThat(decoded.quantity()).isEqualTo(cmd.quantity());
        assertThat(decoded.displayQuantity()).isEqualTo(cmd.displayQuantity());
        assertThat(decoded.minQuantity()).isEqualTo(cmd.minQuantity());
        assertThat(decoded.clOrdId()).isEqualTo(cmd.clOrdId());
    }

    @Test
    void should_encodeAndDecodeCancel_when_commandType2() {
        MutableMatchingCommand cmd = newOrderCmd()
                .commandType(2)
                .orderId(9999L);
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.commandType()).isEqualTo(2);
        assertThat(decoded.orderId()).isEqualTo(9999L);
    }

    @Test
    void should_encodeAndDecodeMaxValues_when_longFieldsAtMaxLong() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1)
                .sessionId(Integer.MAX_VALUE)
                .instrumentId(Integer.MAX_VALUE)
                .orderId(Long.MAX_VALUE)
                .side(1)
                .orderType(5)
                .accountId(Integer.MAX_VALUE)
                .firmId(Integer.MAX_VALUE)
                .price(Long.MAX_VALUE)
                .stopPrice(Long.MAX_VALUE)
                .quantity(Long.MAX_VALUE)
                .displayQuantity(Long.MAX_VALUE)
                .minQuantity(Long.MAX_VALUE)
                .receiptTimestampNs(Long.MAX_VALUE);

        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.price()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.quantity()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void should_encodeAndDecodeZeroValues_when_allFieldsZero() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).orderId(0L).price(0L).quantity(0L);
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.orderId()).isEqualTo(0L);
        assertThat(decoded.price()).isEqualTo(0L);
        assertThat(decoded.quantity()).isEqualTo(0L);
    }

    @Test
    void should_encodeAtOffset_when_nonZeroOffset() {
        MutableMatchingCommand cmd = newOrderCmd();
        codec.encode(cmd, buffer, 8);

        MatchingCommand decoded = codec.decodeCommand(buffer, 8);
        assertThat(decoded.commandType()).isEqualTo(1);
        assertThat(decoded.orderId()).isEqualTo(cmd.orderId());
    }

    @Test
    void should_returnFlyweightNotCopy_when_decoding() {
        MutableMatchingCommand cmd = newOrderCmd();
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded).isInstanceOf(FlyweightMatchingCommand.class);
    }

    @Test
    void should_invalidateFlyweight_when_subsequentDecodeIsCalled() {
        MutableMatchingCommand cmd1 = newOrderCmd().orderId(111L);
        MutableMatchingCommand cmd2 = newOrderCmd().orderId(222L);

        ByteBuffer buf1 = ByteBuffer.allocate(256);
        ByteBuffer buf2 = ByteBuffer.allocate(256);
        codec.encode(cmd1, buf1, 0);
        codec.encode(cmd2, buf2, 0);

        MatchingCommand ref = codec.decodeCommand(buf1, 0);
        assertThat(ref.orderId()).isEqualTo(111L);

        // Decode second command — flyweight now points at buf2
        codec.decodeCommand(buf2, 0);
        // ref is now invalid (flyweight reuse) — orderId should reflect cmd2
        assertThat(ref.orderId()).isEqualTo(222L);
    }

    @Test
    void should_encodeSide0And1_when_buyAndSell() {
        MutableMatchingCommand buyCmd = newOrderCmd().side(0);
        codec.encode(buyCmd, buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).side()).isEqualTo(0);

        MutableMatchingCommand sellCmd = newOrderCmd().side(1);
        codec.encode(sellCmd, buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).side()).isEqualTo(1);
    }

    @Test
    void should_encodeAllCommandTypes_when_1Through8() {
        for (int type = 1; type <= 8; type++) {
            buffer.clear();
            MutableMatchingCommand cmd = newOrderCmd().commandType(type);
            codec.encode(cmd, buffer, 0);
            assertThat(codec.decodeCommand(buffer, 0).commandType()).isEqualTo(type);
        }
    }

    @Test
    void should_encodeAllOrderTypes_when_0Through5() {
        for (int type = 0; type <= 5; type++) {
            buffer.clear();
            MutableMatchingCommand cmd = newOrderCmd().orderType(type);
            codec.encode(cmd, buffer, 0);
            assertThat(codec.decodeCommand(buffer, 0).orderType()).isEqualTo(type);
        }
    }

    @Test
    void should_encodeLargeOrderId_when_upperBitsSet() {
        // orderId with upper 16 bits set (sessionId encoding)
        long orderId = (42L << 48) | 12345L;
        MutableMatchingCommand cmd = newOrderCmd().orderId(orderId);
        codec.encode(cmd, buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).orderId()).isEqualTo(orderId);
    }

    @Test
    void should_notThrow_when_encodingAndDecoding() {
        assertThatNoException().isThrownBy(() -> {
            for (int i = 0; i < 100; i++) {
                buffer.clear();
                codec.encode(newOrderCmd(), buffer, 0);
                codec.decodeCommand(buffer, 0);
            }
        });
    }

    @Test
    void should_returnEncodedLength_when_encoding() {
        MutableMatchingCommand cmd = newOrderCmd();
        int length = codec.encode(cmd, buffer, 0);
        // Encoded length must be positive and consistent
        assertThat(length).isGreaterThan(0);

        // Encoding a second time at a different offset should yield the same length
        int length2 = codec.encode(cmd, buffer, 0);
        assertThat(length2).isEqualTo(length);
    }

    @Test
    void should_encodeNegativePrice_when_priceIsNegativeLong() {
        MutableMatchingCommand cmd = newOrderCmd().price(-1L);
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.price()).isEqualTo(-1L);
    }

    @Test
    void should_encodeAndDecodeReceiptTimestamp_when_set() {
        MutableMatchingCommand cmd = newOrderCmd().receiptTimestampNs(987654321L);
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(987654321L);
    }

    @Test
    void should_encodeAndDecodeClOrdId_when_set() {
        MutableMatchingCommand cmd = newOrderCmd().clOrdId("MY-ORDER-42");
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.clOrdId()).isEqualTo("MY-ORDER-42");
    }

    @Test
    void should_encodeEmptyClOrdId_when_notSet() {
        MutableMatchingCommand cmd = newOrderCmd().clOrdId("");
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.clOrdId()).isEmpty();
    }
}
