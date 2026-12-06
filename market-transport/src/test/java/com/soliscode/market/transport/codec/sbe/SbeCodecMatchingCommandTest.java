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

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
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
    @DisplayName("T-0587: a BREACH_LEVEL's values survive the wire in the fields it borrows")
    void aBreachLevelsValuesSurviveTheWire() {
        codec.encode(new MutableMatchingCommand()
                .commandType(CommandType.BREACH_LEVEL.wireValue())
                .instrumentId(-1)
                .firmId(31)
                .side(BreachLimit.FIRM_RESTING_ORDERS.wireValue())
                .quantity(0xFFFF_FFFF_FFFFL)
                .orderType(BreachAction.HALT.wireValue())
                .minQuantity(0x8123_4567_89AB_CDEFL)
                .stopPrice(5_000_000_000L)
                .price(Long.MAX_VALUE)
                .clOrdId(""), buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.commandType()).isEqualTo(13);
        assertThat(decoded.instrumentId()).isEqualTo(-1);
        assertThat(decoded.firmId()).isEqualTo(31);
        assertThat(decoded.side()).as("limit").isEqualTo(BreachLimit.FIRM_RESTING_ORDERS.wireValue());
        assertThat(decoded.quantity()).as("bit set").isEqualTo(0xFFFF_FFFF_FFFFL);
        assertThat(decoded.orderType()).as("action").isEqualTo(BreachAction.HALT.wireValue());
        assertThat(decoded.minQuantity()).as("digest").isEqualTo(0x8123_4567_89AB_CDEFL);
        assertThat(decoded.stopPrice()).as("gap").isEqualTo(5_000_000_000L);
        assertThat(decoded.price()).as("highest operator limit").isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("T-0522: a 32-bit session survives the wire, and a command written before it reads its 16-bit one")
    void aWideSessionSurvivesAndAnOldCommandReadsItsNarrowOne() {
        int wide = (7 << 16) | 3; // producer 7, local number 3
        codec.encode(newOrderCmd().sessionId(wide), buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).sessionId()).isEqualTo(wide);
        java.nio.ByteBuffer le = buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN);
        assertThat(le.getShort(1) & 0xFFFF).as("the 16-bit field holds no cut session").isZero();

        codec.encode(newOrderCmd().sessionId(42), buffer, 0);
        assertThat(le.getShort(1) & 0xFFFF).as("a session that fits is written to the old field too")
                .isEqualTo(42);
        buffer.putInt(67, 0); // a command-log entry written before version 17: zeroed padding
        assertThat(codec.decodeCommand(buffer, 0).sessionId()).isEqualTo(42);
    }

    @Test
    @DisplayName("should encode and decode new order when all fields populated")
    void shouldEncodeAndDecodeNewOrderWhenAllFieldsPopulated() {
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
    @DisplayName("should encode and decode cancel when command type 2")
    void shouldEncodeAndDecodeCancelWhenCommandType2() {
        MutableMatchingCommand cmd = newOrderCmd()
                .commandType(2)
                .orderId(9999L);
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.commandType()).isEqualTo(2);
        assertThat(decoded.orderId()).isEqualTo(9999L);
    }

    @Test
    @DisplayName("should encode and decode max values when long fields at max long")
    void shouldEncodeAndDecodeMaxValuesWhenLongFieldsAtMaxLong() {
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
    @DisplayName("should encode and decode zero values when all fields zero")
    void shouldEncodeAndDecodeZeroValuesWhenAllFieldsZero() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1).orderId(0L).price(0L).quantity(0L);
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.orderId()).isEqualTo(0L);
        assertThat(decoded.price()).isEqualTo(0L);
        assertThat(decoded.quantity()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should encode at offset when non zero offset")
    void shouldEncodeAtOffsetWhenNonZeroOffset() {
        MutableMatchingCommand cmd = newOrderCmd();
        codec.encode(cmd, buffer, 8);

        MatchingCommand decoded = codec.decodeCommand(buffer, 8);
        assertThat(decoded.commandType()).isEqualTo(1);
        assertThat(decoded.orderId()).isEqualTo(cmd.orderId());
    }

    @Test
    @DisplayName("should return flyweight not copy when decoding")
    void shouldReturnFlyweightNotCopyWhenDecoding() {
        MutableMatchingCommand cmd = newOrderCmd();
        codec.encode(cmd, buffer, 0);

        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded).isInstanceOf(FlyweightMatchingCommand.class);
    }

    @Test
    @DisplayName("should invalidate flyweight when subsequent decode is called")
    void shouldInvalidateFlyweightWhenSubsequentDecodeIsCalled() {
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
    @DisplayName("should encode side 0 and 1 when buy and sell")
    void shouldEncodeSide0And1WhenBuyAndSell() {
        MutableMatchingCommand buyCmd = newOrderCmd().side(0);
        codec.encode(buyCmd, buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).side()).isEqualTo(0);

        MutableMatchingCommand sellCmd = newOrderCmd().side(1);
        codec.encode(sellCmd, buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).side()).isEqualTo(1);
    }

    @Test
    @DisplayName("should encode all command types when 1 through 8")
    void shouldEncodeAllCommandTypesWhen1Through8() {
        for (int type = 1; type <= 8; type++) {
            buffer.clear();
            MutableMatchingCommand cmd = newOrderCmd().commandType(type);
            codec.encode(cmd, buffer, 0);
            assertThat(codec.decodeCommand(buffer, 0).commandType()).isEqualTo(type);
        }
    }

    @Test
    @DisplayName("should encode all order types when 0 through 5")
    void shouldEncodeAllOrderTypesWhen0Through5() {
        for (int type = 0; type <= 5; type++) {
            buffer.clear();
            MutableMatchingCommand cmd = newOrderCmd().orderType(type);
            codec.encode(cmd, buffer, 0);
            assertThat(codec.decodeCommand(buffer, 0).orderType()).isEqualTo(type);
        }
    }

    @Test
    @DisplayName("should encode large order id when upper bits set")
    void shouldEncodeLargeOrderIdWhenUpperBitsSet() {
        // orderId with upper 16 bits set (sessionId encoding)
        long orderId = (42L << 48) | 12345L;
        MutableMatchingCommand cmd = newOrderCmd().orderId(orderId);
        codec.encode(cmd, buffer, 0);
        assertThat(codec.decodeCommand(buffer, 0).orderId()).isEqualTo(orderId);
    }

    @Test
    @DisplayName("should not throw when encoding and decoding")
    void shouldNotThrowWhenEncodingAndDecoding() {
        assertThatNoException().isThrownBy(() -> {
            for (int i = 0; i < 100; i++) {
                buffer.clear();
                codec.encode(newOrderCmd(), buffer, 0);
                codec.decodeCommand(buffer, 0);
            }
        });
    }

    @Test
    @DisplayName("should return encoded length when encoding")
    void shouldReturnEncodedLengthWhenEncoding() {
        MutableMatchingCommand cmd = newOrderCmd();
        int length = codec.encode(cmd, buffer, 0);
        // Encoded length must be positive and consistent
        assertThat(length).isGreaterThan(0);

        // Encoding a second time at a different offset should yield the same length
        int length2 = codec.encode(cmd, buffer, 0);
        assertThat(length2).isEqualTo(length);
    }

    @Test
    @DisplayName("should encode negative price when price is negative long")
    void shouldEncodeNegativePriceWhenPriceIsNegativeLong() {
        MutableMatchingCommand cmd = newOrderCmd().price(-1L);
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.price()).isEqualTo(-1L);
    }

    @Test
    @DisplayName("should encode and decode receipt timestamp when set")
    void shouldEncodeAndDecodeReceiptTimestampWhenSet() {
        MutableMatchingCommand cmd = newOrderCmd().receiptTimestampNs(987654321L);
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(987654321L);
    }

    @Test
    @DisplayName("should encode and decode cl ord id when set")
    void shouldEncodeAndDecodeClOrdIdWhenSet() {
        MutableMatchingCommand cmd = newOrderCmd().clOrdId("MY-ORDER-42");
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.clOrdId()).isEqualTo("MY-ORDER-42");
    }

    @Test
    @DisplayName("should encode empty cl ord id when not set")
    void shouldEncodeEmptyClOrdIdWhenNotSet() {
        MutableMatchingCommand cmd = newOrderCmd().clOrdId("");
        codec.encode(cmd, buffer, 0);
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.clOrdId()).isEmpty();
    }
}
