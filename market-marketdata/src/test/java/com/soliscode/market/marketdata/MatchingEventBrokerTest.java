/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
final class MatchingEventBrokerTest {

    @Test
    void fanOutInvokesEveryRegisteredListener() {
        MatchingEventBroker broker = new MatchingEventBroker();
        Recorder a = new Recorder();
        Recorder b = new Recorder();
        Recorder c = new Recorder();
        broker.register(a);
        broker.register(b);
        broker.register(c);
        assertEquals(3, broker.listenerCount());

        BookDelta delta = stubBookDelta(42);
        broker.onBookDelta(42, delta);

        assertEquals(1, a.bookDeltaCount);
        assertEquals(1, b.bookDeltaCount);
        assertEquals(1, c.bookDeltaCount);
        assertSame(delta, a.lastDelta);
        assertSame(delta, b.lastDelta);
        assertSame(delta, c.lastDelta);
    }

    @Test
    void exceptionInOneListenerDoesNotStopOthers() {
        MatchingEventBroker broker = new MatchingEventBroker();
        Recorder a = new Recorder();
        Throwing thrower = new Throwing();
        Recorder c = new Recorder();
        broker.register(a);
        broker.register(thrower);
        broker.register(c);

        broker.onBookDelta(99, stubBookDelta(99));
        broker.onBookChanged(99, stubBookChanged(99));

        assertEquals(1, a.bookDeltaCount);
        assertEquals(1, a.bookChangedCount);
        assertEquals(1, c.bookDeltaCount);
        assertEquals(1, c.bookChangedCount);
        assertTrue(thrower.invoked);
    }

    @Test
    void fanOutCoversAllFiveCallbacks() {
        MatchingEventBroker broker = new MatchingEventBroker();
        Recorder rec = new Recorder();
        broker.register(rec);

        broker.onBookDelta(1, stubBookDelta(1));
        broker.onBookChanged(1, stubBookChanged(1));
        broker.onTrade(1, /*tradeId=*/100L, 1_000_000L, 5L, /*aggressorIsBuy=*/true, 0L);
        broker.onSecurityState(1, TradingState.CONTINUOUS, /*reasonCode=*/0, /*eventTimeNanos=*/0L);
        broker.onSystemEvent(/*eventCode=*/3, /*eventTimeNanos=*/0L);

        assertEquals(1, rec.bookDeltaCount);
        assertEquals(1, rec.bookChangedCount);
        assertEquals(1, rec.tradeCount);
        assertEquals(1, rec.securityStateCount);
        assertEquals(1, rec.systemEventCount);
    }

    @Test
    @DisplayName("rfq trade fans out in registration order and never reaches on trade")
    void rfqTradeFansOutInRegistrationOrderAndNeverReachesOnTrade() {
        // T-0307: an RFQ trade is its own callback, so order-book consumers never see it.
        MatchingEventBroker broker = new MatchingEventBroker();
        List<String> trace = new ArrayList<>();
        Recorder rec = new Recorder();
        broker.register(new RfqTraceListener("a", trace));
        broker.register(rec);
        broker.register(new RfqTraceListener("b", trace));

        broker.onRfqTrade(4, 900L, 1_000_000L, 5L, true, 77L);

        assertEquals(List.of("a:4:900:1000000:5:true:77", "b:4:900:1000000:5:true:77"), trace);
        assertEquals(0, rec.tradeCount);
    }

    @Test
    @DisplayName("rfq trade listener failure does not stop fan out and the adapter forwards it")
    void rfqTradeListenerFailureDoesNotStopFanOutAndTheAdapterForwardsIt() {
        MatchingEventBroker broker = new MatchingEventBroker();
        List<String> trace = new ArrayList<>();
        broker.register(new MatchingEventListener() {
            @Override
            public void onRfqTrade(final int instrumentId, final long tradeId, final long price,
                                   final long quantity, final boolean aggressorIsBuy,
                                   final long executionTimeNanos) {
                throw new IllegalStateException("boom");
            }
        });
        broker.register(new RfqTraceListener("t", trace));

        broker.asListener().onRfqTrade(1, 2L, 3L, 4L, false, 5L);

        assertEquals(List.of("t:1:2:3:4:false:5"), trace);
    }

    @Test
    void zeroListenersDispatchIsSafe() {
        MatchingEventBroker broker = new MatchingEventBroker();
        broker.onBookDelta(0, stubBookDelta(0));
        broker.onBookChanged(0, stubBookChanged(0));
        // Reaches here without exception.
        assertEquals(0, broker.listenerCount());
    }

    @Test
    void fanOutOrderMatchesRegistrationOrder() {
        MatchingEventBroker broker = new MatchingEventBroker();
        List<String> trace = new ArrayList<>();
        broker.register(new TraceListener("a", trace));
        broker.register(new TraceListener("b", trace));
        broker.register(new TraceListener("c", trace));

        broker.onBookDelta(7, stubBookDelta(7));

        assertEquals(List.of("a", "b", "c"), trace);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private static BookDelta stubBookDelta(final int instrumentId) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return 1L; }
            @Override public int instrumentId() { return instrumentId; }
            @Override public int entryCount() { return 0; }
            @Override public int side(final int e) { return 0; }
            @Override public long price(final int e) { return 0L; }
            @Override public long quantity(final int e) { return 0L; }
            @Override public int updateAction(final int e) { return 0; }
            @Override public int orderCount(final int e) { return 0; }
        };
    }

    private static BookChanged stubBookChanged(final int instrumentId) {
        return new BookChanged() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public int bidLevelCount() { return 0; }
            @Override public int askLevelCount() { return 0; }
            @Override public long bidPrice(final int l) { return 0L; }
            @Override public long bidQuantity(final int l) { return 0L; }
            @Override public long askPrice(final int l) { return 0L; }
            @Override public long askQuantity(final int l) { return 0L; }
        };
    }

    private static final class Recorder implements MatchingEventListener {
        int bookDeltaCount;
        int bookChangedCount;
        int tradeCount;
        int securityStateCount;
        int systemEventCount;
        @SuppressWarnings("NullableProblems")
        BookDelta lastDelta;

        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            this.bookDeltaCount++;
            this.lastDelta = delta;
        }

        @Override
        public void onBookChanged(final int instrumentId, final BookChanged book) {
            this.bookChangedCount++;
        }

        @Override
        public void onTrade(final int instrumentId, final long tradeId, final long price,
                            final long quantity, final boolean aggressorIsBuy,
                            final long executionTimeNanos) {
            this.tradeCount++;
        }

        @Override
        public void onSecurityState(final int instrumentId, final TradingState state,
                                    final int reasonCode, final long eventTimeNanos) {
            this.securityStateCount++;
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            this.systemEventCount++;
        }
    }

    private static final class Throwing implements MatchingEventListener {
        boolean invoked;
        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            invoked = true;
            throw new RuntimeException("boom delta");
        }
        @Override
        public void onBookChanged(final int instrumentId, final BookChanged book) {
            throw new RuntimeException("boom changed");
        }
    }

    private static final class RfqTraceListener implements MatchingEventListener {
        private final String name;
        private final List<String> trace;
        RfqTraceListener(final String nameArg, final List<String> traceArg) {
            this.name = nameArg;
            this.trace = traceArg;
        }
        @Override
        public void onRfqTrade(final int instrumentId, final long tradeId, final long price,
                               final long quantity, final boolean aggressorIsBuy,
                               final long executionTimeNanos) {
            trace.add(name + ":" + instrumentId + ":" + tradeId + ":" + price + ":" + quantity + ":"
                    + aggressorIsBuy + ":" + executionTimeNanos);
        }
    }

    private static final class TraceListener implements MatchingEventListener {
        private final String name;
        private final List<String> trace;
        TraceListener(final String nameArg, final List<String> traceArg) {
            this.name = nameArg;
            this.trace = traceArg;
        }
        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            trace.add(name);
        }
    }
}
