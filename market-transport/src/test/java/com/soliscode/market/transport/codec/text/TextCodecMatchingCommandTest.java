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

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TextCodecMatchingCommandTest {

    private TextCodec codec;
    private ByteBuffer buffer;

    @BeforeEach
    void setUp() {
        codec = new TextCodec();
        buffer = ByteBuffer.allocate(1024);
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
                .timeInForce(1) // GTC
                .price(15000000L)
                .stopPrice(0L)
                .quantity(100L)
                .displayQuantity(0L)
                .minQuantity(0L)
                .receiptTimestampNs(0L)
                .clOrdId("ORD-001");
    }

    @Test
    @DisplayName("should round trip all fields")
    void shouldRoundTripAllFields() {
        MutableMatchingCommand original = newOrderCmd();
        int len = codec.encode(original, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.commandType()).isEqualTo(1);
        assertThat(decoded.sessionId()).isEqualTo(42);
        assertThat(decoded.instrumentId()).isEqualTo(1);
        assertThat(decoded.orderId()).isEqualTo(2814749767106560L);
        assertThat(decoded.side()).isEqualTo(0);
        assertThat(decoded.orderType()).isEqualTo(0);
        assertThat(decoded.accountId()).isEqualTo(100);
        assertThat(decoded.firmId()).isEqualTo(1);
        assertThat(decoded.timeInForce()).as("T-0278").isEqualTo(1);
        assertThat(decoded.price()).isEqualTo(15000000L);
        assertThat(decoded.stopPrice()).isEqualTo(0L);
        assertThat(decoded.quantity()).isEqualTo(100L);
        assertThat(decoded.displayQuantity()).isEqualTo(0L);
        assertThat(decoded.minQuantity()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should encode non zero bytes")
    void shouldEncodeNonZeroBytes() {
        MutableMatchingCommand cmd = newOrderCmd();
        int len = codec.encode(cmd, buffer, 0);
        assertThat(len).isGreaterThan(0);
    }

    @Test
    @DisplayName("should round trip cancel command")
    void shouldRoundTripCancelCommand() {
        MutableMatchingCommand cancel = new MutableMatchingCommand()
                .commandType(2)
                .sessionId(5)
                .instrumentId(3)
                .orderId(99L);
        int len = codec.encode(cancel, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.commandType()).isEqualTo(2);
        assertThat(decoded.sessionId()).isEqualTo(5);
        assertThat(decoded.orderId()).isEqualTo(99L);
    }

    @Test
    @DisplayName("should round trip max values")
    void shouldRoundTripMaxValues() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(Integer.MAX_VALUE)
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
                .receiptTimestampNs(Long.MAX_VALUE)
                .clOrdId("MAX");
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.orderId()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.price()).isEqualTo(Long.MAX_VALUE);
        assertThat(decoded.quantity()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    @DisplayName("should round trip zero values")
    void shouldRoundTripZeroValues() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(0)
                .sessionId(0)
                .instrumentId(0)
                .orderId(0L)
                .side(0)
                .orderType(0)
                .accountId(0)
                .firmId(0)
                .price(0L)
                .stopPrice(0L)
                .quantity(0L)
                .displayQuantity(0L)
                .minQuantity(0L)
                .receiptTimestampNs(0L)
                .clOrdId("");
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.commandType()).isEqualTo(0);
        assertThat(decoded.orderId()).isEqualTo(0L);
        assertThat(decoded.price()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should round trip cl ord id")
    void shouldRoundTripClOrdId() {
        MutableMatchingCommand cmd = newOrderCmd().clOrdId("MY-SPECIAL-ID-42");
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.clOrdId()).isEqualTo("MY-SPECIAL-ID-42");
    }

    @Test
    @DisplayName("should round trip stop limit order")
    void shouldRoundTripStopLimitOrder() {
        MutableMatchingCommand cmd = new MutableMatchingCommand()
                .commandType(1)
                .sessionId(1)
                .instrumentId(1)
                .orderId(42L)
                .side(0)
                .orderType(5)
                .price(10000L)
                .stopPrice(9500L)
                .quantity(50L);
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.orderType()).isEqualTo(5);
        assertThat(decoded.price()).isEqualTo(10000L);
        assertThat(decoded.stopPrice()).isEqualTo(9500L);
    }

    @Test
    @DisplayName("should round trip iceberg order")
    void shouldRoundTripIcebergOrder() {
        MutableMatchingCommand cmd = newOrderCmd()
                .displayQuantity(25L)
                .minQuantity(10L);
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);

        assertThat(decoded.displayQuantity()).isEqualTo(25L);
        assertThat(decoded.minQuantity()).isEqualTo(10L);
    }

    @Test
    @DisplayName("should round trip receipt timestamp")
    void shouldRoundTripReceiptTimestamp() {
        MutableMatchingCommand cmd = newOrderCmd().receiptTimestampNs(123456789L);
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.receiptTimestampNs()).isEqualTo(123456789L);
    }

    @Test
    @DisplayName("should produce pipe delimited format")
    void shouldProducePipeDelimitedFormat() {
        MutableMatchingCommand cmd = newOrderCmd();
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        byte[] bytes = new byte[len];
        buffer.get(bytes);
        String text = new String(bytes);
        assertThat(text).contains("commandType=1");
        assertThat(text).contains("|sessionId=42");
        assertThat(text).contains("|price=15000000");
    }

    @Test
    @DisplayName("should return mutable matching command when decoding")
    void shouldReturnMutableMatchingCommandWhenDecoding() {
        MutableMatchingCommand cmd = newOrderCmd();
        codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded).isInstanceOf(MutableMatchingCommand.class);
    }

    @Test
    @DisplayName("should reuse decode target when decoding twice")
    void shouldReuseDecodeTargetWhenDecodingTwice() {
        MutableMatchingCommand cmd1 = newOrderCmd().orderId(111L);
        MutableMatchingCommand cmd2 = newOrderCmd().orderId(222L);

        ByteBuffer buf1 = ByteBuffer.allocate(1024);
        ByteBuffer buf2 = ByteBuffer.allocate(1024);
        codec.encode(cmd1, buf1, 0);
        buf1.flip();
        codec.encode(cmd2, buf2, 0);
        buf2.flip();

        MatchingCommand ref = codec.decodeCommand(buf1, 0);
        assertThat(ref.orderId()).isEqualTo(111L);

        // Decode second command - same object reused
        codec.decodeCommand(buf2, 0);
        // ref is the same MutableMatchingCommand instance, now with cmd2 values
        assertThat(ref.orderId()).isEqualTo(222L);
    }

    @Test
    @DisplayName("should encode fields in expected order")
    void shouldEncodeFieldsInExpectedOrder() {
        MutableMatchingCommand cmd = newOrderCmd();
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        byte[] bytes = new byte[len];
        buffer.get(bytes);
        String text = new String(bytes);
        assertThat(text).startsWith("commandType=");
    }

    @Test
    @DisplayName("should round trip negative price")
    void shouldRoundTripNegativePrice() {
        MutableMatchingCommand cmd = newOrderCmd().price(-1L);
        int len = codec.encode(cmd, buffer, 0);
        buffer.flip();
        MatchingCommand decoded = codec.decodeCommand(buffer, 0);
        assertThat(decoded.price()).isEqualTo(-1L);
    }
}
