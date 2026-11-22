/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for the T-0143 / ADR-033 [MdEventChannel] + [MdEventPump]
/// pair: ownership transfer of book buffers, emission-order fan-out of
/// all five event types, overflow semantics, buffer recycling, the
/// auxiliary hook, and exception isolation.
@Tag("unit")
class MdEventPumpTest {

    private static final int INSTRUMENT_ID = 7;

    private MdEventChannel channel;
    private MatchingEventBroker broker;
    private RecordingListener listener;
    private List<Object> releasedBooks;
    private List<Object> releasedDeltas;
    private MdEventPump pump;

    @BeforeEach
    void setUp() {
        channel = new MdEventChannel(16);
        broker = new MatchingEventBroker();
        listener = new RecordingListener();
        broker.register(listener);
        releasedBooks = new ArrayList<>();
        releasedDeltas = new ArrayList<>();
        pump = new MdEventPump(channel, broker,
                releasedBooks::add, releasedDeltas::add);
    }

    @Test
    @DisplayName("book changed is fanned out then released")
    void bookChangedIsFannedOutThenReleased() {
        StubBookChanged book = new StubBookChanged(INSTRUMENT_ID, 1L);

        assertThat(channel.bookChangedTransport().send(book)).isTrue();
        int processed = pump.processEvents();

        assertThat(processed).isEqualTo(1);
        assertThat(listener.events).containsExactly("bookChanged:7:1");
        assertThat(releasedBooks).containsExactly(book);
        assertThat(releasedDeltas).isEmpty();
    }

    @Test
    @DisplayName("book delta is fanned out then released")
    void bookDeltaIsFannedOutThenReleased() {
        StubBookDelta delta = new StubBookDelta(INSTRUMENT_ID, 2L);

        assertThat(channel.bookDeltaTransport().send(delta)).isTrue();
        pump.processEvents();

        assertThat(listener.events).containsExactly("bookDelta:7:2");
        assertThat(releasedDeltas).containsExactly(delta);
        assertThat(releasedBooks).isEmpty();
    }

    @Test
    @DisplayName("primitive events carry field fidelity")
    void primitiveEventsCarryFieldFidelity() {
        MatchingEventListener producer = channel.producer();
        producer.onTrade(INSTRUMENT_ID, 42L, 100_500L, 3L, true, 999L);
        producer.onSecurityState(INSTRUMENT_ID, TradingState.HALTED, 5, 888L);
        producer.onSystemEvent(3, 777L);

        pump.processEvents();

        assertThat(listener.events).containsExactly(
                "trade:7:42:100500:3:true:999",
                "state:7:HALTED:5:888",
                "system:3:777");
    }

    @Test
    @DisplayName("mixed events fan out in exact emission order")
    void mixedEventsFanOutInExactEmissionOrder() {
        MatchingEventListener producer = channel.producer();
        producer.onTrade(INSTRUMENT_ID, 1L, 10L, 1L, false, 1L);
        channel.bookDeltaTransport().send(new StubBookDelta(INSTRUMENT_ID, 1L));
        producer.onTrade(INSTRUMENT_ID, 2L, 20L, 2L, true, 2L);
        channel.bookChangedTransport().send(new StubBookChanged(INSTRUMENT_ID, 2L));

        pump.processEvents();

        assertThat(listener.events).containsExactly(
                "trade:7:1:10:1:false:1",
                "bookDelta:7:1",
                "trade:7:2:20:2:true:2",
                "bookChanged:7:2");
    }

    @Test
    @DisplayName("envelopes are recycled after fan out")
    void envelopesAreRecycledAfterFanOut() {
        // Capacity 16: cycle 50 events through to prove the free list works.
        for (int i = 0; i < 50; i++) {
            assertThat(channel.bookChangedTransport()
                    .send(new StubBookChanged(INSTRUMENT_ID, i))).isTrue();
            pump.processEvents();
        }
        assertThat(listener.events).hasSize(50);
        assertThat(releasedBooks).hasSize(50);
    }

    @Test
    @DisplayName("book send returns false when channel full")
    void bookSendReturnsFalseWhenChannelFull() {
        MdEventChannel tiny = new MdEventChannel(2);
        assertThat(tiny.bookChangedTransport().send(new StubBookChanged(1, 1L))).isTrue();
        assertThat(tiny.bookChangedTransport().send(new StubBookChanged(1, 2L))).isTrue();
        // Pool/queue exhausted — caller keeps ownership, exactly the
        // pre-T-0143 transport-full contract.
        assertThat(tiny.bookChangedTransport().send(new StubBookChanged(1, 3L))).isFalse();
        assertThat(tiny.droppedEvents()).isZero();
    }

    @Test
    @DisplayName("rfq trade prints are drained after the event channel to on rfq trade")
    void rfqTradePrintsAreDrainedAfterTheEventChannelToOnRfqTrade() {
        // T-0307: the pump drains the RFQ print channel each iteration, after its event channel.
        RfqTradePrintChannel rfq = new RfqTradePrintChannel(8);
        pump.setRfqTradePrints(rfq);
        rfq.offer(INSTRUMENT_ID, 900L, 100L, 5L, true, 77L);
        channel.producer().onTrade(INSTRUMENT_ID, 1L, 99L, 3L, false, 66L);

        int processed = pump.processEvents();

        assertThat(processed).isEqualTo(2);
        assertThat(listener.events).containsExactly(
                "trade:7:1:99:3:false:66", "rfqTrade:7:900:100:5:true:77");
        assertThat(rfq.size()).isZero();
    }

    @Test
    @DisplayName("rfq trade print listener failure does not stop the pump")
    void rfqTradePrintListenerFailureDoesNotStopThePump() {
        RfqTradePrintChannel rfq = new RfqTradePrintChannel(8);
        pump.setRfqTradePrints(rfq);
        broker.register(new MatchingEventListener() {
            @Override
            public void onRfqTrade(final int instrumentId, final long tradeId, final long price,
                                   final long quantity, final boolean aggressorIsBuy,
                                   final long executionTimeNanos) {
                throw new IllegalStateException("boom");
            }
        });
        rfq.offer(INSTRUMENT_ID, 1L, 100L, 5L, true, 0L);
        rfq.offer(INSTRUMENT_ID, 2L, 100L, 5L, true, 0L);

        pump.processEvents();

        assertThat(listener.events).containsExactly(
                "rfqTrade:7:1:100:5:true:0", "rfqTrade:7:2:100:5:true:0");
    }

    @Test
    @DisplayName("without an rfq channel the pump runs as before")
    void withoutAnRfqChannelThePumpRunsAsBefore() {
        pump.setRfqTradePrints(null);
        assertThat(pump.processEvents()).isZero();
    }

    @Test
    @DisplayName("primitive overflow drops with counter")
    void primitiveOverflowDropsWithCounter() {
        MdEventChannel tiny = new MdEventChannel(2);
        MatchingEventListener producer = tiny.producer();
        producer.onTrade(1, 1L, 1L, 1L, true, 1L);
        producer.onTrade(1, 2L, 2L, 2L, true, 2L);
        producer.onTrade(1, 3L, 3L, 3L, true, 3L); // overflow — dropped

        assertThat(tiny.droppedEvents()).isEqualTo(1);
    }

    @Test
    @DisplayName("auxiliary hook runs each iteration")
    void auxiliaryHookRunsEachIteration() {
        int[] runs = {0};
        pump.setAuxiliary(() -> runs[0]++);

        pump.processEvents();
        pump.processEvents();

        assertThat(runs[0]).isEqualTo(2);
    }

    @Test
    @DisplayName("listener failure does not stop pump or leak buffers")
    void listenerFailureDoesNotStopPumpOrLeakBuffers() {
        broker.register(new MatchingEventListener() {
            @Override
            public void onBookChanged(final int instrumentId, final BookChanged book) {
                throw new IllegalStateException("boom");
            }
        });
        StubBookChanged first = new StubBookChanged(INSTRUMENT_ID, 1L);
        StubBookChanged second = new StubBookChanged(INSTRUMENT_ID, 2L);
        channel.bookChangedTransport().send(first);
        channel.bookChangedTransport().send(second);

        int processed = pump.processEvents();

        assertThat(processed).isEqualTo(2);
        assertThat(listener.events).containsExactly("bookChanged:7:1", "bookChanged:7:2");
        assertThat(releasedBooks).containsExactly(first, second);
    }

    @Test
    @DisplayName("producer book callbacks are no ops")
    void producerBookCallbacksAreNoOps() {
        // Book events must travel via the transports (ownership transfer);
        // the producer listener ignores the call-scoped flyweight overloads.
        MatchingEventListener producer = channel.producer();
        producer.onBookChanged(INSTRUMENT_ID, new StubBookChanged(INSTRUMENT_ID, 1L));
        producer.onBookDelta(INSTRUMENT_ID, new StubBookDelta(INSTRUMENT_ID, 1L));

        assertThat(pump.processEvents()).isZero();
        assertThat(listener.events).isEmpty();
    }

    /// Records every callback as a compact string for order-sensitive asserts.
    private static final class RecordingListener implements MatchingEventListener {
        private final List<String> events = new ArrayList<>();

        @Override
        public void onBookChanged(final int instrumentId, final BookChanged book) {
            events.add("bookChanged:" + instrumentId + ":" + book.sequenceNumber());
        }

        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            events.add("bookDelta:" + instrumentId + ":" + delta.sequenceNumber());
        }

        @Override
        public void onTrade(final int instrumentId, final long tradeId, final long price,
                            final long quantity, final boolean aggressorIsBuy,
                            final long executionTimeNanos) {
            events.add("trade:" + instrumentId + ":" + tradeId + ":" + price + ":"
                    + quantity + ":" + aggressorIsBuy + ":" + executionTimeNanos);
        }

        @Override
        public void onRfqTrade(final int instrumentId, final long tradeId, final long price,
                               final long quantity, final boolean aggressorIsBuy,
                               final long executionTimeNanos) {
            events.add("rfqTrade:" + instrumentId + ":" + tradeId + ":" + price + ":"
                    + quantity + ":" + aggressorIsBuy + ":" + executionTimeNanos);
        }

        @Override
        public void onSecurityState(final int instrumentId, final TradingState state,
                                    final int reasonCode, final long eventTimeNanos) {
            events.add("state:" + instrumentId + ":" + state + ":" + reasonCode + ":"
                    + eventTimeNanos);
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            events.add("system:" + eventCode + ":" + eventTimeNanos);
        }
    }

    private static final class StubBookChanged implements BookChanged {
        private final int instrumentId;
        private final long seqNo;

        StubBookChanged(final int instrumentIdArg, final long seqNoArg) {
            this.instrumentId = instrumentIdArg;
            this.seqNo = seqNoArg;
        }

        @Override public long sequenceNumber() {
            return seqNo;
        }

        @Override public int instrumentId() {
            return instrumentId;
        }

        @Override public int bidLevelCount() {
            return 0;
        }

        @Override public int askLevelCount() {
            return 0;
        }

        @Override public long bidPrice(final int level) {
            return 0;
        }

        @Override public long bidQuantity(final int level) {
            return 0;
        }

        @Override public long askPrice(final int level) {
            return 0;
        }

        @Override public long askQuantity(final int level) {
            return 0;
        }
    }

    private static final class StubBookDelta implements BookDelta {
        private final int instrumentId;
        private final long seqNo;

        StubBookDelta(final int instrumentIdArg, final long seqNoArg) {
            this.instrumentId = instrumentIdArg;
            this.seqNo = seqNoArg;
        }

        @Override public int instrumentId() {
            return instrumentId;
        }

        @Override public long sequenceNumber() {
            return seqNo;
        }

        @Override public int entryCount() {
            return 0;
        }

        @Override public int side(final int entry) {
            return 0;
        }

        @Override public int updateAction(final int entry) {
            return 0;
        }

        @Override public long price(final int entry) {
            return 0;
        }

        @Override public long quantity(final int entry) {
            return 0;
        }

        @Override public int orderCount(final int entry) {
            return 0;
        }
    }
}
