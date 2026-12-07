/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Round-trip tests for `MatchingEventCodec`. Each event sub-type is
/// encoded, decoded, and the listener-callback view is compared field-by
/// -field against the original POJO.
@Tag("unit")
final class MatchingEventCodecTest {

    @Test
    void bookDeltaRoundTripsAllFields() {
        BookDelta original = new PojoBookDelta(
                /*instrumentId=*/4242,
                /*sequenceNumber=*/0x0102030405060708L,
                /*sides=*/         new int[]{0, 1, 1},
                /*actions=*/       new int[]{0, 1, 2},
                /*orderCounts=*/   new int[]{5, 7, 0},
                /*prices=*/        new long[]{1_000_000L, 1_005_000L, 999_500L},
                /*quantities=*/    new long[]{100L, 50L, 0L});

        MatchingEventCodec encoder = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.bookDeltaMaxSize(8)];
        int length = encoder.encodeBookDelta(original, buf, 0);
        assertEquals(MatchingEventCodec.BOOK_DELTA_HEADER_BYTES
                + 3 * MatchingEventCodec.BOOK_DELTA_ENTRY_BYTES, length);

        MatchingEventCodec decoder = new MatchingEventCodec();
        CapturingListener listener = new CapturingListener();
        decoder.decode(buf, 0, length, listener);

        assertEquals(1, listener.bookDeltaCount);
        BookDelta decoded = listener.lastBookDelta;
        assertEquals(original.instrumentId(), decoded.instrumentId());
        assertEquals(original.sequenceNumber(), decoded.sequenceNumber());
        assertEquals(original.entryCount(), decoded.entryCount());
        for (int i = 0; i < original.entryCount(); i++) {
            assertEquals(original.side(i), decoded.side(i), "side[" + i + "]");
            assertEquals(original.updateAction(i), decoded.updateAction(i), "action[" + i + "]");
            assertEquals(original.orderCount(i), decoded.orderCount(i), "orderCount[" + i + "]");
            assertEquals(original.price(i), decoded.price(i), "price[" + i + "]");
            assertEquals(original.quantity(i), decoded.quantity(i), "quantity[" + i + "]");
        }
    }

    @Test
    void bookDeltaWithZeroEntriesEncodesHeaderOnly() {
        BookDelta original = new PojoBookDelta(7, 42L, new int[0], new int[0],
                new int[0], new long[0], new long[0]);
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.bookDeltaMaxSize(0)];
        int length = codec.encodeBookDelta(original, buf, 0);
        assertEquals(MatchingEventCodec.BOOK_DELTA_HEADER_BYTES, length);

        CapturingListener listener = new CapturingListener();
        codec.decode(buf, 0, length, listener);
        assertEquals(7, listener.lastBookDeltaInstrumentId);
        assertEquals(0, listener.lastBookDelta.entryCount());
    }

    @Test
    void bookChangedRoundTripsAllFields() {
        BookChanged original = new PojoBookChanged(
                /*instrumentId=*/12345,
                /*sequenceNumber=*/0xCAFEBABEF00DL,
                /*bidPrices=*/   new long[]{1_000_000L, 999_900L, 999_800L},
                /*bidQuantities=*/new long[]{500L, 300L, 200L},
                /*askPrices=*/   new long[]{1_000_100L, 1_000_200L},
                /*askQuantities=*/new long[]{400L, 250L});

        MatchingEventCodec encoder = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.bookChangedMaxSize(8)];
        int length = encoder.encodeBookChanged(original, buf, 0);
        assertEquals(MatchingEventCodec.BOOK_CHANGED_HEADER_BYTES
                + 5 * MatchingEventCodec.BOOK_CHANGED_LEVEL_BYTES, length);

        MatchingEventCodec decoder = new MatchingEventCodec();
        CapturingListener listener = new CapturingListener();
        decoder.decode(buf, 0, length, listener);

        assertEquals(1, listener.bookChangedCount);
        BookChanged decoded = listener.lastBookChanged;
        assertEquals(original.instrumentId(), decoded.instrumentId());
        assertEquals(original.sequenceNumber(), decoded.sequenceNumber());
        assertEquals(original.bidLevelCount(), decoded.bidLevelCount());
        assertEquals(original.askLevelCount(), decoded.askLevelCount());
        for (int i = 0; i < original.bidLevelCount(); i++) {
            assertEquals(original.bidPrice(i), decoded.bidPrice(i), "bidPrice[" + i + "]");
            assertEquals(original.bidQuantity(i), decoded.bidQuantity(i), "bidQty[" + i + "]");
        }
        for (int i = 0; i < original.askLevelCount(); i++) {
            assertEquals(original.askPrice(i), decoded.askPrice(i), "askPrice[" + i + "]");
            assertEquals(original.askQuantity(i), decoded.askQuantity(i), "askQty[" + i + "]");
        }
    }

    @Test
    void encodeRespectsOffset() {
        MatchingEventCodec codec = new MatchingEventCodec();
        BookDelta delta = new PojoBookDelta(1, 1L,
                new int[]{0}, new int[]{0}, new int[]{1},
                new long[]{100L}, new long[]{10L});

        byte[] singleBuf = new byte[MatchingEventCodec.bookDeltaMaxSize(1)];
        int len = codec.encodeBookDelta(delta, singleBuf, 0);

        byte[] offsetBuf = new byte[len + 7];
        int offsetLen = codec.encodeBookDelta(delta, offsetBuf, 7);
        assertEquals(len, offsetLen);

        byte[] copyFromOffset = new byte[len];
        System.arraycopy(offsetBuf, 7, copyFromOffset, 0, len);
        assertArrayEquals(singleBuf, copyFromOffset);
    }

    @Test
    void decodeUnknownSubtypeFails() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[]{(byte) 0x7E};
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode(buf, 0, 1, new CapturingListener()));
    }

    @Test
    void systemEventRoundTripsAllFields() {
        // T-0117: SUBTYPE_SYSTEM_EVENT (0x05) encode/decode round-trip.
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.SYSTEM_EVENT_BODY_BYTES];
        int len = codec.encodeSystemEvent(/*eventCode=*/3,
                /*eventTimeNanos=*/0x0a0b0c0d0e0f1011L, buf, 0);
        assertEquals(MatchingEventCodec.SYSTEM_EVENT_BODY_BYTES, len);

        CapturingListener listener = new CapturingListener();
        codec.decode(buf, 0, len, listener);

        assertEquals(1, listener.systemEventCount);
        assertEquals(3, listener.lastSystemEventCode);
        assertEquals(0x0a0b0c0d0e0f1011L, listener.lastSystemEventTimeNanos);
    }

    @Test
    void systemEventDecodeRejectsShortBuffer() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] tooShort = new byte[]{MatchingEventCodec.SUBTYPE_SYSTEM_EVENT, 0, 0};
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode(tooShort, 0, tooShort.length, new CapturingListener()));
    }

    @Test
    void securityStateRoundTripsAllFields() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.SECURITY_STATE_BODY_BYTES];
        int len = codec.encodeSecurityState(/*instrumentId=*/4242,
                com.soliscode.market.api.TradingState.HALTED, /*reasonCode=*/7,
                /*eventTimeNanos=*/0x0102030405060708L, buf, 0);
        assertEquals(MatchingEventCodec.SECURITY_STATE_BODY_BYTES, len);

        CapturingListener listener = new CapturingListener();
        codec.decode(buf, 0, len, listener);

        assertEquals(1, listener.securityStateCount);
        assertEquals(4242, listener.lastSecurityStateInstrumentId);
        assertEquals(com.soliscode.market.api.TradingState.HALTED, listener.lastSecurityStateValue);
        assertEquals(7, listener.lastSecurityStateReasonCode);
        assertEquals(0x0102030405060708L, listener.lastSecurityStateEventTimeNanos);
    }

    /// T-0524 (the codec in market-api): every body that cannot be read is refused.
    @Test
    void decodeRejectsEmptyAndShortBooksAndAnUnknownState() {
        MatchingEventCodec codec = new MatchingEventCodec();
        CapturingListener listener = new CapturingListener();
        assertThrows(IllegalArgumentException.class, () -> codec.decode(new byte[1], 0, 0, listener));
        byte[] delta = new byte[]{MatchingEventCodec.SUBTYPE_BOOK_DELTA, 0, 0};
        assertThrows(IllegalArgumentException.class, () -> codec.decode(delta, 0, delta.length, listener));
        byte[] book = new byte[]{MatchingEventCodec.SUBTYPE_BOOK_CHANGED, 0, 0};
        assertThrows(IllegalArgumentException.class, () -> codec.decode(book, 0, book.length, listener));
        byte[] state = new byte[MatchingEventCodec.SECURITY_STATE_BODY_BYTES];
        state[0] = MatchingEventCodec.SUBTYPE_SECURITY_STATE;
        state[5] = (byte) 0xFF; // no such trading state
        assertThrows(IllegalArgumentException.class, () -> codec.decode(state, 0, state.length, listener));
    }

    @Test
    void securityStateDecodeRejectsShortBuffer() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] tooShort = new byte[]{MatchingEventCodec.SUBTYPE_SECURITY_STATE, 0, 0};
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode(tooShort, 0, tooShort.length, new CapturingListener()));
    }

    @Test
    void tradeRoundTripsAllFields() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.TRADE_BODY_BYTES];
        int len = codec.encodeTrade(/*instrumentId=*/77,
                /*tradeId=*/0x1122334455667788L,
                /*price=*/100_5000L,
                /*quantity=*/250L,
                /*aggressorIsBuy=*/true,
                /*executionTimeNanos=*/0x0a0b0c0d0e0f1011L,
                buf, 0);
        assertEquals(MatchingEventCodec.TRADE_BODY_BYTES, len);

        CapturingListener listener = new CapturingListener();
        codec.decode(buf, 0, len, listener);

        assertEquals(1, listener.tradeCount);
        assertEquals(77, listener.lastTradeInstrumentId);
        assertEquals(0x1122334455667788L, listener.lastTradeId);
        assertEquals(100_5000L, listener.lastTradePrice);
        assertEquals(250L, listener.lastTradeQuantity);
        assertEquals(true, listener.lastTradeAggressorIsBuy);
        assertEquals(0x0a0b0c0d0e0f1011L, listener.lastTradeExecutionTimeNanos);
    }

    @Test
    void tradeRoundTripsSellAggressor() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.TRADE_BODY_BYTES];
        codec.encodeTrade(7, 1L, 99_0000L, 10L, /*aggressorIsBuy=*/false, 12345L, buf, 0);

        CapturingListener listener = new CapturingListener();
        codec.decode(buf, 0, buf.length, listener);

        assertEquals(false, listener.lastTradeAggressorIsBuy);
    }

    @Test
    @DisplayName("rfq trade round trips all fields to on rfq trade only")
    void rfqTradeRoundTripsAllFieldsToOnRfqTradeOnly() {
        // T-0307: an RFQ trade frame decodes to onRfqTrade, never onTrade.
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] buf = new byte[MatchingEventCodec.TRADE_BODY_BYTES];
        int len = codec.encodeRfqTrade(77, 0x1122334455667788L, 100_5000L, 250L,
                /*aggressorIsBuy=*/false, 0x0a0b0c0d0e0f1011L, buf, 0);
        assertEquals(MatchingEventCodec.TRADE_BODY_BYTES, len);
        assertEquals(MatchingEventCodec.SUBTYPE_RFQ_TRADE, buf[0]);

        CapturingListener listener = new CapturingListener();
        codec.decode(buf, 0, len, listener);

        assertEquals(0, listener.tradeCount);
        assertEquals(1, listener.rfqTradeCount);
        assertEquals(77, listener.lastTradeInstrumentId);
        assertEquals(0x1122334455667788L, listener.lastTradeId);
        assertEquals(100_5000L, listener.lastTradePrice);
        assertEquals(250L, listener.lastTradeQuantity);
        assertEquals(false, listener.lastTradeAggressorIsBuy);
        assertEquals(0x0a0b0c0d0e0f1011L, listener.lastTradeExecutionTimeNanos);
    }

    @Test
    @DisplayName("rfq trade sub type is none the previous release knows")
    void rfqTradeSubTypeIsNoneThePreviousReleaseKnows() {
        // A relay of the previous release knows sub-types 0x01..0x05 and throws on any other
        // (its decoder's default branch), so it skips an RFQ trade rather than print it as an
        // order-book trade. Order-book trade frames are unchanged.
        byte rfq = MatchingEventCodec.SUBTYPE_RFQ_TRADE;
        for (final byte known : new byte[] {MatchingEventCodec.SUBTYPE_BOOK_DELTA,
                MatchingEventCodec.SUBTYPE_BOOK_CHANGED,
                MatchingEventCodec.SUBTYPE_TRADE, MatchingEventCodec.SUBTYPE_SECURITY_STATE,
                MatchingEventCodec.SUBTYPE_SYSTEM_EVENT}) {
            org.junit.jupiter.api.Assertions.assertNotEquals(known, rfq);
        }
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] trade = new byte[MatchingEventCodec.TRADE_BODY_BYTES];
        byte[] rfqTrade = new byte[MatchingEventCodec.TRADE_BODY_BYTES];
        codec.encodeTrade(7, 1L, 2L, 3L, true, 4L, trade, 0);
        codec.encodeRfqTrade(7, 1L, 2L, 3L, true, 4L, rfqTrade, 0);
        assertEquals(MatchingEventCodec.SUBTYPE_TRADE, trade[0]);
        // Same body after the sub-type byte.
        assertArrayEquals(java.util.Arrays.copyOfRange(trade, 1, trade.length),
                java.util.Arrays.copyOfRange(rfqTrade, 1, rfqTrade.length));
    }

    @Test
    void rfqTradeDecodeRejectsShortBuffer() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] tooShort = new byte[]{MatchingEventCodec.SUBTYPE_RFQ_TRADE, 0, 0};
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode(tooShort, 0, tooShort.length, new CapturingListener()));
    }

    @Test
    void tradeDecodeRejectsShortBuffer() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] tooShort = new byte[]{MatchingEventCodec.SUBTYPE_TRADE, 0, 0};
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode(tooShort, 0, tooShort.length, new CapturingListener()));
    }

    @Test
    void decodeRejectsShortBuffer() {
        MatchingEventCodec codec = new MatchingEventCodec();
        byte[] tooShort = new byte[]{MatchingEventCodec.SUBTYPE_BOOK_DELTA, 0, 0};
        assertThrows(IllegalArgumentException.class,
                () -> codec.decode(tooShort, 0, tooShort.length, new CapturingListener()));
    }

    // ------------------------------------------------------------------
    // Test fixtures
    // ------------------------------------------------------------------

    private static final class CapturingListener implements MatchingEventListener {
        private int bookDeltaCount;
        private int bookChangedCount;
        private int lastBookDeltaInstrumentId;
        private int lastBookChangedInstrumentId;
        private BookDelta lastBookDelta = new PojoBookDelta(0, 0, new int[0], new int[0],
                new int[0], new long[0], new long[0]);
        private BookChanged lastBookChanged = new PojoBookChanged(0, 0,
                new long[0], new long[0], new long[0], new long[0]);
        private int securityStateCount;
        private int lastSecurityStateInstrumentId;
        private com.soliscode.market.api.TradingState lastSecurityStateValue =
                com.soliscode.market.api.TradingState.CLOSED;
        private int lastSecurityStateReasonCode;
        private long lastSecurityStateEventTimeNanos;

        private int tradeCount;
        private int rfqTradeCount;
        private int lastTradeInstrumentId;
        private long lastTradeId;
        private long lastTradePrice;
        private long lastTradeQuantity;
        private boolean lastTradeAggressorIsBuy;
        private long lastTradeExecutionTimeNanos;

        private int systemEventCount;
        private int lastSystemEventCode;
        private long lastSystemEventTimeNanos;

        @Override
        public void onTrade(final int instrumentId, final long tradeId,
                            final long price, final long quantity,
                            final boolean aggressorIsBuy, final long executionTimeNanos) {
            this.tradeCount++;
            this.lastTradeInstrumentId = instrumentId;
            this.lastTradeId = tradeId;
            this.lastTradePrice = price;
            this.lastTradeQuantity = quantity;
            this.lastTradeAggressorIsBuy = aggressorIsBuy;
            this.lastTradeExecutionTimeNanos = executionTimeNanos;
        }

        @Override
        public void onRfqTrade(final int instrumentId, final long tradeId,
                               final long price, final long quantity,
                               final boolean aggressorIsBuy, final long executionTimeNanos) {
            this.rfqTradeCount++;
            this.lastTradeInstrumentId = instrumentId;
            this.lastTradeId = tradeId;
            this.lastTradePrice = price;
            this.lastTradeQuantity = quantity;
            this.lastTradeAggressorIsBuy = aggressorIsBuy;
            this.lastTradeExecutionTimeNanos = executionTimeNanos;
        }

        @Override
        public void onSystemEvent(final int eventCode, final long eventTimeNanos) {
            this.systemEventCount++;
            this.lastSystemEventCode = eventCode;
            this.lastSystemEventTimeNanos = eventTimeNanos;
        }

        @Override
        public void onSecurityState(final int instrumentId,
                                    final com.soliscode.market.api.TradingState state,
                                    final int reasonCode, final long eventTimeNanos) {
            this.securityStateCount++;
            this.lastSecurityStateInstrumentId = instrumentId;
            this.lastSecurityStateValue = state;
            this.lastSecurityStateReasonCode = reasonCode;
            this.lastSecurityStateEventTimeNanos = eventTimeNanos;
        }

        @Override
        public void onBookDelta(final int instrumentId, final BookDelta delta) {
            this.bookDeltaCount++;
            this.lastBookDeltaInstrumentId = instrumentId;
            // Capture field values by copying into a POJO — the flyweight is
            // only valid for the duration of the callback.
            int n = delta.entryCount();
            int[] sides = new int[n];
            int[] actions = new int[n];
            int[] orderCounts = new int[n];
            long[] prices = new long[n];
            long[] quantities = new long[n];
            for (int i = 0; i < n; i++) {
                sides[i] = delta.side(i);
                actions[i] = delta.updateAction(i);
                orderCounts[i] = delta.orderCount(i);
                prices[i] = delta.price(i);
                quantities[i] = delta.quantity(i);
            }
            this.lastBookDelta = new PojoBookDelta(delta.instrumentId(),
                    delta.sequenceNumber(), sides, actions, orderCounts, prices, quantities);
        }

        @Override
        public void onBookChanged(final int instrumentId, final BookChanged book) {
            this.bookChangedCount++;
            this.lastBookChangedInstrumentId = instrumentId;
            int bn = book.bidLevelCount();
            int an = book.askLevelCount();
            long[] bidPrices = new long[bn];
            long[] bidQtys = new long[bn];
            long[] askPrices = new long[an];
            long[] askQtys = new long[an];
            for (int i = 0; i < bn; i++) {
                bidPrices[i] = book.bidPrice(i);
                bidQtys[i] = book.bidQuantity(i);
            }
            for (int i = 0; i < an; i++) {
                askPrices[i] = book.askPrice(i);
                askQtys[i] = book.askQuantity(i);
            }
            this.lastBookChanged = new PojoBookChanged(book.instrumentId(),
                    book.sequenceNumber(), bidPrices, bidQtys, askPrices, askQtys);
        }
    }

    private record PojoBookDelta(int instrumentId, long sequenceNumber,
                                 int[] sides, int[] actions, int[] orderCounts,
                                 long[] prices, long[] quantities) implements BookDelta {
        @Override public int entryCount() { return sides.length; }
        @Override public int side(final int entry) { return sides[entry]; }
        @Override public int updateAction(final int entry) { return actions[entry]; }
        @Override public int orderCount(final int entry) { return orderCounts[entry]; }
        @Override public long price(final int entry) { return prices[entry]; }
        @Override public long quantity(final int entry) { return quantities[entry]; }
    }

    private record PojoBookChanged(int instrumentId, long sequenceNumber,
                                   long[] bidPrices, long[] bidQuantities,
                                   long[] askPrices, long[] askQuantities) implements BookChanged {
        @Override public int bidLevelCount() { return bidPrices.length; }
        @Override public int askLevelCount() { return askPrices.length; }
        @Override public long bidPrice(final int level) { return bidPrices[level]; }
        @Override public long bidQuantity(final int level) { return bidQuantities[level]; }
        @Override public long askPrice(final int level) { return askPrices[level]; }
        @Override public long askQuantity(final int level) { return askQuantities[level]; }
    }
}
