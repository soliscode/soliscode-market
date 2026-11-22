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
    @DisplayName("should delegate event type when accessor called")
    void shouldDelegateEventTypeWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.eventType()).isEqualTo(1);
    }

    @Test
    @DisplayName("should delegate order id when accessor called")
    void shouldDelegateOrderIdWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.orderId()).isEqualTo(77777L);
    }

    @Test
    @DisplayName("should delegate exec type when accessor called")
    void shouldDelegateExecTypeWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.execType()).isEqualTo(2);
    }

    @Test
    @DisplayName("should delegate fill price when accessor called")
    void shouldDelegateFillPriceWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.fillPrice()).isEqualTo(15000000L);
    }

    @Test
    @DisplayName("should delegate fill quantity when accessor called")
    void shouldDelegateFillQuantityWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.fillQuantity()).isEqualTo(100L);
    }

    @Test
    @DisplayName("should delegate leaves quantity when accessor called")
    void shouldDelegateLeavesQuantityWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.leavesQuantity()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should delegate cumulative quantity when accessor called")
    void shouldDelegateCumulativeQuantityWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.cumulativeQuantity()).isEqualTo(200L);
    }

    @Test
    @DisplayName("should delegate event seq no when accessor called")
    void shouldDelegateEventSeqNoWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.eventSeqNo()).isEqualTo(42L);
    }

    @Test
    @DisplayName("should delegate cl ord id when accessor called")
    void shouldDelegateClOrdIdWhenAccessorCalled() {
        MatchingEvent fw = encodeDecode(partialFillEvent());
        assertThat(fw.clOrdId()).isEqualTo("FW-EVT");
    }

    @Test
    @DisplayName("should reflect new decoder when wrapped with new decoder")
    void shouldReflectNewDecoderWhenWrappedWithNewDecoder() {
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
    @DisplayName("should carry the attribution when encoded and decoded")
    void shouldCarryTheAttributionWhenEncodedAndDecoded() {
        MatchingEvent decoded = encodeDecode(partialFillEvent().attribution(3, 2, 44));
        assertThat(decoded.instrumentId()).isEqualTo(3);
        assertThat(decoded.side()).isEqualTo(2);
        assertThat(decoded.accountId()).isEqualTo(44);
        MatchingEvent none = encodeDecode(partialFillEvent());
        assertThat(none.instrumentId()).isZero();
        assertThat(none.accountId()).isZero();
    }
}
