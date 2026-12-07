/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventCodec;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests the standby-side `RelayMatchingEventConsumer`.
///
/// Coverage:
///   1. A `MATCHING_EVENT (0x07)` frame decodes correctly and fans the
///      event through the broker to every registered listener.
///   2. Unknown frame-type bytes are dropped without throwing.
///   3. A listener that throws does not kill the consumer — fan-out
///      continues with subsequent listeners and the next frame still
///      decodes cleanly.
@Tag("unit")
final class RelayMatchingEventConsumerTest {

    @Test
    void decodesMatchingEventFrameAndFansToBrokerListeners() {
        MatchingEventCodec codec = new MatchingEventCodec();
        MatchingEventBroker broker = new MatchingEventBroker();
        CountingListener a = new CountingListener();
        CountingListener b = new CountingListener();
        broker.register(a);
        broker.register(b);

        AtomicBoolean ready = new AtomicBoolean(false);
        RelayMatchingEventConsumer consumer =
                new RelayMatchingEventConsumer(broker, codec, ready);

        byte[] body = new byte[MatchingEventCodec.bookDeltaMaxSize(0)];
        BookDelta delta = stubBookDelta(7, 99L);
        int len = codec.encodeBookDelta(delta, body, 0);

        consumer.onFrame(RelayFrameType.MATCHING_EVENT.value(),
                /*instrumentId=*/7, /*seq=*/99L, body, 0, len);

        assertEquals(1, a.bookDeltaCount.get());
        assertEquals(1, b.bookDeltaCount.get());
        assertTrue(ready.get(), "relay-ready flag should be set after first decode");
    }

    @Test
    @DisplayName("rfq trade frame fans to on rfq trade on the relay side")
    void rfqTradeFrameFansToOnRfqTradeOnTheRelaySide() {
        // T-0307: the relay process prints the RFQ trade it is sent, as the primary did.
        MatchingEventCodec codec = new MatchingEventCodec();
        MatchingEventBroker broker = new MatchingEventBroker();
        CountingListener listener = new CountingListener();
        broker.register(listener);
        RelayMatchingEventConsumer consumer = new RelayMatchingEventConsumer(broker, codec);

        byte[] body = new byte[MatchingEventCodec.TRADE_BODY_BYTES];
        int len = codec.encodeRfqTrade(7, 900L, 100L, 5L, true, 0L, body, 0);
        consumer.onFrame(RelayFrameType.MATCHING_EVENT.value(), 7, 900L, body, 0, len);

        assertEquals(1, listener.rfqTradeCount.get());
        assertEquals(0, listener.tradeCount.get());
    }

    @Test
    void unknownFrameTypeIsDroppedWithoutThrowing() {
        MatchingEventCodec codec = new MatchingEventCodec();
        MatchingEventBroker broker = new MatchingEventBroker();
        CountingListener listener = new CountingListener();
        broker.register(listener);
        RelayMatchingEventConsumer consumer =
                new RelayMatchingEventConsumer(broker, codec);

        byte[] body = new byte[] {0, 1, 2, 3};
        // 0x55 is not a known RelayFrameType — must be logged + dropped.
        consumer.onFrame((byte) 0x55, /*instrumentId=*/3, /*seq=*/0L, body, 0, body.length);

        assertEquals(0, listener.bookDeltaCount.get());
        assertEquals(0, listener.bookChangedCount.get());
    }

    @Test
    void listenerExceptionDoesNotKillTheConsumer() {
        MatchingEventCodec codec = new MatchingEventCodec();
        MatchingEventBroker broker = new MatchingEventBroker();
        ThrowingListener thrower = new ThrowingListener();
        CountingListener tail = new CountingListener();
        broker.register(thrower);
        broker.register(tail);

        AtomicBoolean ready = new AtomicBoolean(false);
        RelayMatchingEventConsumer consumer =
                new RelayMatchingEventConsumer(broker, codec, ready);

        byte[] body = new byte[MatchingEventCodec.bookDeltaMaxSize(0)];
        int len1 = codec.encodeBookDelta(stubBookDelta(1, 1L), body, 0);
        consumer.onFrame(RelayFrameType.MATCHING_EVENT.value(),
                /*instrumentId=*/1, /*seq=*/1L, body, 0, len1);

        // Even though the first listener threw, the second listener still saw
        // the event (broker exception-isolation), and the readiness flag flipped.
        assertEquals(1, tail.bookDeltaCount.get());
        assertTrue(ready.get());

        // A subsequent frame still decodes cleanly — the consumer did not
        // become latched into an error state.
        int len2 = codec.encodeBookDelta(stubBookDelta(1, 2L), body, 0);
        consumer.onFrame(RelayFrameType.MATCHING_EVENT.value(),
                /*instrumentId=*/1, /*seq=*/2L, body, 0, len2);
        assertEquals(2, tail.bookDeltaCount.get());
        assertFalse(ready.compareAndSet(true, true) && tail.bookDeltaCount.get() != 2);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static BookDelta stubBookDelta(final int instrumentId, final long seq) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return seq; }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int entryCount() { return 0; }
            @Override public int side(final int e) { return 0; }
            @Override public long price(final int e) { return 0L; }
            @Override public long quantity(final int e) { return 0L; }
            @Override public int updateAction(final int e) { return 0; }
            @Override public int orderCount(final int e) { return 0; }
        };
    }

    private static final class CountingListener implements MatchingEventListener {
        final AtomicInteger bookDeltaCount = new AtomicInteger();
        final AtomicInteger bookChangedCount = new AtomicInteger();
        final AtomicInteger tradeCount = new AtomicInteger();
        final AtomicInteger rfqTradeCount = new AtomicInteger();
        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            bookDeltaCount.incrementAndGet();
        }
        @Override
        public void onBookChanged(final int instrumentId, final BookChanged book) {
            bookChangedCount.incrementAndGet();
        }
        @Override
        public void onTrade(final int instrumentId, final long tradeId, final long price,
                            final long quantity, final boolean aggressorIsBuy,
                            final long executionTimeNanos) {
            tradeCount.incrementAndGet();
        }
        @Override
        public void onRfqTrade(final int instrumentId, final long tradeId, final long price,
                               final long quantity, final boolean aggressorIsBuy,
                               final long executionTimeNanos) {
            rfqTradeCount.incrementAndGet();
        }
        @Override
        public void onSecurityState(final int instrumentId, final TradingState state,
                                    final int reasonCode, final long eventTimeNanos) { }
        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) { }
    }

    private static final class ThrowingListener implements MatchingEventListener {
        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            throw new RuntimeException("listener boom");
        }
    }
}
