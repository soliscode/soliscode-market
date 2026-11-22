/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.Objects;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.TradingState;

/// Flyweight encoder / decoder for the `RelayFrameType.MATCHING_EVENT`
/// payload body (T-0110 §2 item 1). One frame body carries exactly one
/// matching event, prefixed by a sub-type byte:
///
///   - `0x01` — `BookDelta` (full implementation)
///   - `0x02` — `BookChanged` (full implementation)
///   - `0x03` — `Trade` (reserved — see T-0110 §10 risk #2)
///   - `0x04` — `SecurityState` (reserved)
///   - `0x05` — `SystemEvent` (reserved)
///   - `0x06` — RFQ trade (T-0307, ADR 049 §5): the `Trade` body under its
///     own sub-type, so a relay of the previous release, which does not know
///     it, rejects the frame (`IllegalArgumentException`, logged by
///     `RelayMatchingEventConsumer`) rather than print it as an unmarked
///     order-book trade
///
/// Wire layout (all multi-byte fields big-endian, no schema versioning
/// per T-0110 §2 item 1 — pre-production clean cut):
///
/// **BookDelta (`0x01`)**:
///
///     byte  0       : subType (0x01)
///     bytes 1..4    : instrumentId (int)
///     bytes 5..12   : sequenceNumber (long)
///     bytes 13..14  : entryCount (short)
///     bytes 15..    : entries — 20 bytes each:
///                       byte 0        : side (0=bid, 1=ask)
///                       byte 1        : updateAction (0=ADD, 1=MODIFY, 2=DELETE)
///                       bytes 2..3    : orderCount (short)
///                       bytes 4..11   : price (long, fixed-point × 10,000)
///                       bytes 12..19  : quantity (long)
///
/// **BookChanged (`0x02`)**:
///
///     byte  0       : subType (0x02)
///     bytes 1..4    : instrumentId (int)
///     bytes 5..12   : sequenceNumber (long)
///     bytes 13..14  : bidLevelCount (short)
///     bytes 15..16  : askLevelCount (short)
///     bytes 17..    : bid levels — 16 bytes each (bidPrice + bidQuantity)
///                      then ask levels — 16 bytes each (askPrice + askQuantity)
///
/// **Allocation policy.** `decode(...)` re-wraps one of two pre-allocated
/// flyweights (`BookDeltaFlyweight`, `BookChangedFlyweight`) over the
/// caller's buffer and invokes the appropriate `MatchingEventListener`
/// callback. Zero allocation per decoded event on the standby relay-drain
/// thread (T-0110 §6).
///
/// **Thread safety.** Not safe for concurrent use. One codec per encoding
/// thread (primary's `MdEventPump`) and one per decoding thread
/// (standby's `RelayMatchingEventConsumer`).
public final class MatchingEventCodec {

    /// Sub-type byte for `BookDelta` payloads.
    public static final byte SUBTYPE_BOOK_DELTA = 0x01;
    /// Sub-type byte for `BookChanged` payloads.
    public static final byte SUBTYPE_BOOK_CHANGED = 0x02;
    /// Sub-type byte for `Trade` payloads (reserved, not yet implemented).
    public static final byte SUBTYPE_TRADE = 0x03;
    /// Sub-type byte for `SecurityState` payloads (reserved).
    public static final byte SUBTYPE_SECURITY_STATE = 0x04;
    /// Sub-type byte for `SystemEvent` payloads (reserved).
    public static final byte SUBTYPE_SYSTEM_EVENT = 0x05;
    /// Sub-type byte for RFQ trade payloads (T-0307); the body is laid out as a `Trade`'s.
    public static final byte SUBTYPE_RFQ_TRADE = 0x06;

    /// Fixed prefix length for a `BookDelta` body (subType + instrumentId
    /// + seq + entryCount).
    public static final int BOOK_DELTA_HEADER_BYTES = 1 + 4 + 8 + 2;
    /// Per-entry length inside a `BookDelta` body: `side(1) + updateAction(1)
    /// + orderCount(2) + price(8) + quantity(8) = 20 bytes`. Matches the
    /// retired `DeltaEncoder.SEG2_ENTRY_BYTES` layout.
    public static final int BOOK_DELTA_ENTRY_BYTES = 20;

    /// Fixed prefix length for a `BookChanged` body (subType + instrumentId
    /// + seq + bidLevelCount + askLevelCount).
    public static final int BOOK_CHANGED_HEADER_BYTES = 1 + 4 + 8 + 2 + 2;
    /// Per-level length inside a `BookChanged` body (price + quantity).
    public static final int BOOK_CHANGED_LEVEL_BYTES = 16;

    /// Fixed length of a `SecurityState` body (T-0035 sub-scope A):
    /// `subType:1 | instrumentId:4 | tradingStateOrdinal:1 | reasonCode:4
    ///  | eventTimeNanos:8`.
    public static final int SECURITY_STATE_BODY_BYTES = 1 + 4 + 1 + 4 + 8;

    /// Fixed length of a `Trade` body (T-0116):
    /// `subType:1 | instrumentId:4 | tradeId:8 | price:8 | quantity:8
    ///  | aggressorIsBuy:1 | executionTimeNanos:8` = 38 bytes.
    public static final int TRADE_BODY_BYTES = 1 + 4 + 8 + 8 + 8 + 1 + 8;

    /// Fixed length of a `SystemEvent` body (T-0117):
    /// `subType:1 | eventCode:4 | eventTimeNanos:8` = 13 bytes. No
    /// instrumentId — system events are venue-wide.
    public static final int SYSTEM_EVENT_BODY_BYTES = 1 + 4 + 8;

    private static final byte[] EMPTY_BODY = new byte[0];

    private static final TradingState[] TRADING_STATES =
            TradingState.values();

    private final BookDeltaFlyweight bookDeltaFlyweight = new BookDeltaFlyweight();
    private final BookChangedFlyweight bookChangedFlyweight = new BookChangedFlyweight();

    /// Creates a codec with freshly allocated decode flyweights. One codec
    /// per encoding or decoding thread (the class is not thread-safe).
    public MatchingEventCodec() {
    }

    /// Returns the maximum encoded size of a `BookDelta` body with up to
    /// `maxEntries` per-level entries.
    ///
    /// @param maxEntries the maximum entry count
    /// @return the maximum body length in bytes
    public static int bookDeltaMaxSize(final int maxEntries) {
        return BOOK_DELTA_HEADER_BYTES + maxEntries * BOOK_DELTA_ENTRY_BYTES;
    }

    /// Returns the maximum encoded size of a `BookChanged` body with up to
    /// `maxDepth` levels on each side.
    ///
    /// @param maxDepth the maximum per-side depth
    /// @return the maximum body length in bytes
    public static int bookChangedMaxSize(final int maxDepth) {
        return BOOK_CHANGED_HEADER_BYTES + 2 * maxDepth * BOOK_CHANGED_LEVEL_BYTES;
    }

    /// Encodes a `BookDelta` into `out` starting at `offset`. Returns the
    /// number of bytes written.
    ///
    /// @param delta  the delta to encode
    /// @param out    the output buffer
    /// @param offset the start offset within `out`
    /// @return number of bytes written
    public int encodeBookDelta(final BookDelta delta, final byte[] out, final int offset) {
        int entryCount = delta.entryCount();
        int off = offset;
        out[off++] = SUBTYPE_BOOK_DELTA;
        writeIntBE(out, off, delta.instrumentId());
        off += 4;
        writeLongBE(out, off, delta.sequenceNumber());
        off += 8;
        writeShortBE(out, off, (short) entryCount);
        off += 2;
        for (int i = 0; i < entryCount; i++) {
            out[off] = (byte) delta.side(i);
            out[off + 1] = (byte) delta.updateAction(i);
            writeShortBE(out, off + 2, (short) delta.orderCount(i));
            writeLongBE(out, off + 4, delta.price(i));
            writeLongBE(out, off + 12, delta.quantity(i));
            off += BOOK_DELTA_ENTRY_BYTES;
        }
        return off - offset;
    }

    /// Encodes a `BookChanged` into `out` starting at `offset`. Returns the
    /// number of bytes written.
    ///
    /// @param book   the snapshot to encode
    /// @param out    the output buffer
    /// @param offset the start offset within `out`
    /// @return number of bytes written
    public int encodeBookChanged(final BookChanged book, final byte[] out, final int offset) {
        int bidCount = book.bidLevelCount();
        int askCount = book.askLevelCount();
        int off = offset;
        out[off++] = SUBTYPE_BOOK_CHANGED;
        writeIntBE(out, off, book.instrumentId());
        off += 4;
        writeLongBE(out, off, book.sequenceNumber());
        off += 8;
        writeShortBE(out, off, (short) bidCount);
        off += 2;
        writeShortBE(out, off, (short) askCount);
        off += 2;
        for (int i = 0; i < bidCount; i++) {
            writeLongBE(out, off, book.bidPrice(i));
            writeLongBE(out, off + 8, book.bidQuantity(i));
            off += BOOK_CHANGED_LEVEL_BYTES;
        }
        for (int i = 0; i < askCount; i++) {
            writeLongBE(out, off, book.askPrice(i));
            writeLongBE(out, off + 8, book.askQuantity(i));
            off += BOOK_CHANGED_LEVEL_BYTES;
        }
        return off - offset;
    }

    /// Encodes a `Trade` event into `out` starting at `offset`. Returns the
    /// number of bytes written (always `TRADE_BODY_BYTES`). T-0116 wire format:
    /// `subType:1 | instrumentId:4 | tradeId:8 | price:8 | quantity:8
    ///  | aggressorIsBuy:1 | executionTimeNanos:8` = 38 bytes.
    ///
    /// @param instrumentId        the instrument that traded
    /// @param tradeId             venue-unique trade identifier
    /// @param price               execution price (fixed-point × 10,000)
    /// @param quantity            executed quantity
    /// @param aggressorIsBuy      `true` if the buy side was the aggressor
    /// @param executionTimeNanos  venue-side execution timestamp
    /// @param out                 the output buffer
    /// @param offset              the start offset within `out`
    /// @return number of bytes written
    public int encodeTrade(final int instrumentId,
                            final long tradeId,
                            final long price,
                            final long quantity,
                            final boolean aggressorIsBuy,
                            final long executionTimeNanos,
                            final byte[] out, final int offset) {
        int off = offset;
        out[off++] = SUBTYPE_TRADE;
        writeIntBE(out, off, instrumentId);
        off += 4;
        writeLongBE(out, off, tradeId);
        off += 8;
        writeLongBE(out, off, price);
        off += 8;
        writeLongBE(out, off, quantity);
        off += 8;
        out[off++] = (byte) (aggressorIsBuy ? 1 : 0);
        writeLongBE(out, off, executionTimeNanos);
        off += 8;
        return off - offset;
    }

    /// Encodes an RFQ trade (T-0307) into `out` starting at `offset`: the
    /// `Trade` layout under [#SUBTYPE_RFQ_TRADE]. Returns the number of bytes
    /// written (always `TRADE_BODY_BYTES`).
    ///
    /// @param instrumentId        the instrument that traded
    /// @param tradeId             the RFQ trade id
    /// @param price               execution price (fixed-point × 10,000)
    /// @param quantity            executed quantity
    /// @param aggressorIsBuy      `true` if the requester bought
    /// @param executionTimeNanos  venue-side execution timestamp
    /// @param out                 the output buffer
    /// @param offset              the start offset within `out`
    /// @return number of bytes written
    public int encodeRfqTrade(final int instrumentId,
                              final long tradeId,
                              final long price,
                              final long quantity,
                              final boolean aggressorIsBuy,
                              final long executionTimeNanos,
                              final byte[] out, final int offset) {
        final int length = encodeTrade(instrumentId, tradeId, price, quantity,
                aggressorIsBuy, executionTimeNanos, out, offset);
        out[offset] = SUBTYPE_RFQ_TRADE;
        return length;
    }

    /// Encodes a `SystemEvent` into `out` starting at `offset`. Returns
    /// the number of bytes written (always `SYSTEM_EVENT_BODY_BYTES`).
    /// T-0117 wire format: `subType:1 | eventCode:4 | eventTimeNanos:8`.
    /// SBE SystemEventCode semantics: `1=SESSION_START, 2=SESSION_END,
    /// 3=MARKET_OPEN, 4=MARKET_CLOSE, 5=MARKET_STATE_CHANGE`.
    ///
    /// @param eventCode      the system-event code
    /// @param eventTimeNanos venue-side timestamp
    /// @param out            the output buffer
    /// @param offset         the start offset within `out`
    /// @return number of bytes written
    public int encodeSystemEvent(final int eventCode, final long eventTimeNanos,
                                  final byte[] out, final int offset) {
        int off = offset;
        out[off++] = SUBTYPE_SYSTEM_EVENT;
        writeIntBE(out, off, eventCode);
        off += 4;
        writeLongBE(out, off, eventTimeNanos);
        off += 8;
        return off - offset;
    }

    // The trading state goes on the wire as its ordinal: the format's tradingStateOrdinal byte.
    /// Encodes a `SecurityState` event into `out` starting at `offset`. Returns
    /// the number of bytes written (always `SECURITY_STATE_BODY_BYTES`).
    /// T-0035 sub-scope A wire format:
    /// `subType:1 | instrumentId:4 | tradingStateOrdinal:1 | reasonCode:4
    ///  | eventTimeNanos:8`.
    ///
    /// @param instrumentId    the affected instrument
    /// @param state           the new trading state (ordinal encoded as 1 byte;
    ///                        the `TradingState` enum has 10 values, fits in a byte)
    /// @param reasonCode      reason code; `0` if none
    /// @param eventTimeNanos  venue-side timestamp
    /// @param out             the output buffer
    /// @param offset          the start offset within `out`
    /// @return number of bytes written
    @SuppressWarnings("EnumOrdinal")
    public int encodeSecurityState(final int instrumentId,
                                   final TradingState state,
                                   final int reasonCode,
                                   final long eventTimeNanos,
                                   final byte[] out, final int offset) {
        int off = offset;
        out[off++] = SUBTYPE_SECURITY_STATE;
        writeIntBE(out, off, instrumentId);
        off += 4;
        out[off++] = (byte) state.ordinal();
        writeIntBE(out, off, reasonCode);
        off += 4;
        writeLongBE(out, off, eventTimeNanos);
        off += 8;
        return off - offset;
    }

    /// Decodes the body at `in[offset..offset+length)` and dispatches the
    /// event to the appropriate `MatchingEventListener` callback. The body
    /// references handed to the listener are flyweights and are valid only
    /// for the duration of the `decode` call.
    ///
    /// @param in     the input buffer
    /// @param offset the start offset within `in`
    /// @param length the body length in bytes
    /// @param target the listener invoked once with the decoded event
    /// @throws IllegalArgumentException if the sub-type byte is unknown or
    ///         the buffer is shorter than the fixed prefix for the sub-type
    public void decode(final byte[] in, final int offset, final int length,
                       final MatchingEventListener target) {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(target, "target");
        if (length < 1) {
            throw new IllegalArgumentException("matching-event body too short: " + length);
        }
        byte subType = in[offset];
        switch (subType) {
            case SUBTYPE_BOOK_DELTA -> {
                if (length < BOOK_DELTA_HEADER_BYTES) {
                    throw new IllegalArgumentException(
                            "BookDelta body too short: " + length);
                }
                bookDeltaFlyweight.wrap(in, offset);
                target.onBookDelta(bookDeltaFlyweight.instrumentId(), bookDeltaFlyweight);
            }
            case SUBTYPE_BOOK_CHANGED -> {
                if (length < BOOK_CHANGED_HEADER_BYTES) {
                    throw new IllegalArgumentException(
                            "BookChanged body too short: " + length);
                }
                bookChangedFlyweight.wrap(in, offset);
                target.onBookChanged(bookChangedFlyweight.instrumentId(), bookChangedFlyweight);
            }
            case SUBTYPE_SECURITY_STATE -> {
                if (length < SECURITY_STATE_BODY_BYTES) {
                    throw new IllegalArgumentException(
                            "SecurityState body too short: " + length);
                }
                final int instrumentId = readIntBE(in, offset + 1);
                final int stateOrdinal = in[offset + 5] & 0xFF;
                if (stateOrdinal >= TRADING_STATES.length) {
                    throw new IllegalArgumentException(
                            "SecurityState ordinal out of range: " + stateOrdinal);
                }
                final TradingState state = TRADING_STATES[stateOrdinal];
                final int reasonCode = readIntBE(in, offset + 6);
                final long eventTimeNanos = readLongBE(in, offset + 10);
                target.onSecurityState(instrumentId, state, reasonCode, eventTimeNanos);
            }
            case SUBTYPE_TRADE -> {
                if (length < TRADE_BODY_BYTES) {
                    throw new IllegalArgumentException(
                            "Trade body too short: " + length);
                }
                final int instrumentId = readIntBE(in, offset + 1);
                final long tradeId = readLongBE(in, offset + 5);
                final long price = readLongBE(in, offset + 13);
                final long quantity = readLongBE(in, offset + 21);
                final boolean aggressorIsBuy = in[offset + 29] != 0;
                final long executionTimeNanos = readLongBE(in, offset + 30);
                target.onTrade(instrumentId, tradeId, price, quantity,
                        aggressorIsBuy, executionTimeNanos);
            }
            case SUBTYPE_RFQ_TRADE -> {
                if (length < TRADE_BODY_BYTES) {
                    throw new IllegalArgumentException(
                            "RFQ trade body too short: " + length);
                }
                final int instrumentId = readIntBE(in, offset + 1);
                final long tradeId = readLongBE(in, offset + 5);
                final long price = readLongBE(in, offset + 13);
                final long quantity = readLongBE(in, offset + 21);
                final boolean aggressorIsBuy = in[offset + 29] != 0;
                final long executionTimeNanos = readLongBE(in, offset + 30);
                target.onRfqTrade(instrumentId, tradeId, price, quantity,
                        aggressorIsBuy, executionTimeNanos);
            }
            case SUBTYPE_SYSTEM_EVENT -> {
                if (length < SYSTEM_EVENT_BODY_BYTES) {
                    throw new IllegalArgumentException(
                            "SystemEvent body too short: " + length);
                }
                final int eventCode = readIntBE(in, offset + 1);
                final long eventTimeNanos = readLongBE(in, offset + 5);
                target.onSystemEvent(eventCode, eventTimeNanos);
            }
            default -> throw new IllegalArgumentException(
                    "unknown matching-event sub-type: 0x"
                            + Integer.toHexString(subType & 0xFF));
        }
    }

    /// Test-only: returns the pre-allocated `BookDelta` flyweight used by
    /// the last `decode` call. Useful for unit tests that need to inspect
    /// the flyweight outside of a listener callback. Not for production use.
    ///
    /// @return the flyweight
    BookDelta lastDecodedBookDelta() {
        return bookDeltaFlyweight;
    }

    /// Test-only: returns the pre-allocated `BookChanged` flyweight used
    /// by the last `decode` call.
    ///
    /// @return the flyweight
    BookChanged lastDecodedBookChanged() {
        return bookChangedFlyweight;
    }

    // ------------------------------------------------------------------
    // Big-endian primitive read / write helpers
    // ------------------------------------------------------------------

    private static void writeIntBE(final byte[] buf, final int off, final int value) {
        buf[off] = (byte) (value >>> 24);
        buf[off + 1] = (byte) (value >>> 16);
        buf[off + 2] = (byte) (value >>> 8);
        buf[off + 3] = (byte) value;
    }

    private static int readIntBE(final byte[] buf, final int off) {
        return ((buf[off] & 0xFF) << 24)
                | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    private static void writeShortBE(final byte[] buf, final int off, final short value) {
        buf[off] = (byte) (value >>> 8);
        buf[off + 1] = (byte) value;
    }

    private static int readShortBE(final byte[] buf, final int off) {
        return (((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF)) & 0xFFFF;
    }

    private static void writeLongBE(final byte[] buf, final int off, final long value) {
        buf[off] = (byte) (value >>> 56);
        buf[off + 1] = (byte) (value >>> 48);
        buf[off + 2] = (byte) (value >>> 40);
        buf[off + 3] = (byte) (value >>> 32);
        buf[off + 4] = (byte) (value >>> 24);
        buf[off + 5] = (byte) (value >>> 16);
        buf[off + 6] = (byte) (value >>> 8);
        buf[off + 7] = (byte) value;
    }

    private static long readLongBE(final byte[] buf, final int off) {
        return ((long) (buf[off] & 0xFF) << 56)
                | ((long) (buf[off + 1] & 0xFF) << 48)
                | ((long) (buf[off + 2] & 0xFF) << 40)
                | ((long) (buf[off + 3] & 0xFF) << 32)
                | ((long) (buf[off + 4] & 0xFF) << 24)
                | ((long) (buf[off + 5] & 0xFF) << 16)
                | ((long) (buf[off + 6] & 0xFF) << 8)
                | ((long) (buf[off + 7] & 0xFF));
    }

    // ------------------------------------------------------------------
    // Flyweights
    // ------------------------------------------------------------------

    /// Read-only flyweight over the `BookDelta` body. Reusable; `wrap`
    /// before each read cycle.
    private static final class BookDeltaFlyweight implements BookDelta {
        private byte[] buf = EMPTY_BODY;
        private int offset;

        void wrap(final byte[] bufArg, final int offsetArg) {
            this.buf = bufArg;
            this.offset = offsetArg;
        }

        @Override public int instrumentId() { return readIntBE(buf, offset + 1); }
        @Override public long sequenceNumber() { return readLongBE(buf, offset + 5); }
        @Override public int entryCount() { return readShortBE(buf, offset + 13); }
        @Override public int side(final int entry) {
            return buf[entryOffset(entry)] & 0xFF;
        }
        @Override public int updateAction(final int entry) {
            return buf[entryOffset(entry) + 1] & 0xFF;
        }
        @Override public int orderCount(final int entry) {
            return readShortBE(buf, entryOffset(entry) + 2);
        }
        @Override public long price(final int entry) {
            return readLongBE(buf, entryOffset(entry) + 4);
        }
        @Override public long quantity(final int entry) {
            return readLongBE(buf, entryOffset(entry) + 12);
        }

        private int entryOffset(final int entry) {
            return offset + BOOK_DELTA_HEADER_BYTES + entry * BOOK_DELTA_ENTRY_BYTES;
        }
    }

    /// Read-only flyweight over the `BookChanged` body. Reusable; `wrap`
    /// before each read cycle.
    private static final class BookChangedFlyweight implements BookChanged {
        private byte[] buf = EMPTY_BODY;
        private int offset;

        void wrap(final byte[] bufArg, final int offsetArg) {
            this.buf = bufArg;
            this.offset = offsetArg;
        }

        @Override public int instrumentId() { return readIntBE(buf, offset + 1); }
        @Override public long sequenceNumber() { return readLongBE(buf, offset + 5); }
        @Override public int bidLevelCount() { return readShortBE(buf, offset + 13); }
        @Override public int askLevelCount() { return readShortBE(buf, offset + 15); }

        @Override public long bidPrice(final int level) {
            return readLongBE(buf, bidLevelOffset(level));
        }
        @Override public long bidQuantity(final int level) {
            return readLongBE(buf, bidLevelOffset(level) + 8);
        }
        @Override public long askPrice(final int level) {
            return readLongBE(buf, askLevelOffset(level));
        }
        @Override public long askQuantity(final int level) {
            return readLongBE(buf, askLevelOffset(level) + 8);
        }

        private int bidLevelOffset(final int level) {
            return offset + BOOK_CHANGED_HEADER_BYTES + level * BOOK_CHANGED_LEVEL_BYTES;
        }

        private int askLevelOffset(final int level) {
            return bidLevelOffset(bidLevelCount()) + level * BOOK_CHANGED_LEVEL_BYTES;
        }
    }
}
