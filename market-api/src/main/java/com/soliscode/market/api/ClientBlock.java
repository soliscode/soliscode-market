/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import org.jspecify.annotations.Nullable;

/// ADR 041, "The client block in the log entry" (T-0520, ADR 054): the order as a gateway accepted
/// it, in one self-describing piece of bytes. A gateway makes it, a matching shard's log entry
/// carries it beside the matching command, and only readers of the log's recording decode it. The
/// matching service never decodes or copies it.
///
/// All integers are little-endian. Layout, version [#VERSION]:
///
/// | Offset | Field | |
/// |-------:|-------|-|
/// | 0 | version | short |
/// | 2 | type | short: [#TYPE_ORDER], [#TYPE_SUSPENDED], [#TYPE_REPLACE] |
/// | 4 | length | int: the whole block, this header included |
/// | 8 | orderId | long |
/// | 16 | instrumentId, sessionId, side, orderType, timeInForce | five ints |
/// | 36 | price, quantity, displayQuantity, minQuantity | four longs |
/// | 68 | accountId, firmId | two ints |
/// | 76 | gtdExpireAt, receiptTimestampNs, stopPx | three longs |
/// | 100 | pegType | byte, then three bytes of zero |
/// | 104 | pegOffset | int |
/// | 108 | pegLimitPrice | long |
/// | 116 | execInst | int: the flags |
/// | 120 | counted | long: the value that the gateway counted against the session's open exposure (T-0543) |
/// | 128 | firmCounted | long: the value that the gateway counted against the firm's open exposure (T-0584) |
/// | 136 | multiplier | long: the contract multiplier of the notional basis the gateway applies (T-0584) |
/// | 144 | priceBasis | int: that basis's [PriceBasis]: 1 per unit, 2 percent of par (T-0584) |
/// | 148 | restingCounted | int: 1 if the gateway counted the order in its firm's resting orders, else 0 (T-0584) |
/// | 152 | the texts | `ClOrdID`, the expiry date, the account, `SenderCompID`, `ExecInst` as sent |
///
/// A text is a 16-bit length and that many bytes, one for each character as the decoder gave it
/// (read back as ISO-8859-1; a character that is not one byte is written as `?`); a text that the
/// order does not have has the length [#ABSENT] and no bytes. A text has no
/// limit of its own: a block is whole or it is not made ([#MAX_LENGTH]).
///
/// One instance is reused for every order of a thread: [#encode] overwrites it, and a transport
/// copies its bytes before its send returns. Decoding allocates; it is not on the order path.
public final class ClientBlock {

    /// The version of the layout above. 2 is T-0543's: the counted value, and the replace's type. 3
    /// is T-0584's (ADR 058, section 1): what the gateway counted for the order's firm, and the
    /// notional basis it applies.
    public static final int VERSION = 3;
    /// Type: an order whose entry also holds its matching command.
    public static final int TYPE_ORDER = 1;
    /// Type: an order that entered suspended (`ExecInst` S): its entry has no matching command.
    public static final int TYPE_SUSPENDED = 2;
    /// Type kept for the cancel of a suspended order (T-0496). It has no layout yet, and
    /// [#decode] refuses it.
    public static final int TYPE_SUSPENDED_CANCEL = 3;
    /// Type: an order as it is after a replace (T-0543), behind the replace's matching command: its
    /// terms as the gateway applied them, and the replace's own `ClOrdID`.
    public static final int TYPE_REPLACE = 4;
    /// The longest block: a log entry's limit (2,048 bytes) less its header (28) and the matching
    /// command (164). `market-cluster` tests that it is what `ClusterProtocol` allows.
    public static final int MAX_LENGTH = 1856;
    /// The length of a text that the order does not have.
    public static final int ABSENT = 0xFFFF;

    private static final int VERSION_OFFSET = 0;
    private static final int TYPE_OFFSET = 2;
    private static final int LENGTH_OFFSET = 4;
    private static final int ORDER_ID_OFFSET = 8;
    private static final int INSTRUMENT_OFFSET = 16;
    private static final int SESSION_OFFSET = 20;
    private static final int SIDE_OFFSET = 24;
    private static final int ORDER_TYPE_OFFSET = 28;
    private static final int TIF_OFFSET = 32;
    private static final int PRICE_OFFSET = 36;
    private static final int QUANTITY_OFFSET = 44;
    private static final int DISPLAY_OFFSET = 52;
    private static final int MIN_QUANTITY_OFFSET = 60;
    private static final int ACCOUNT_ID_OFFSET = 68;
    private static final int FIRM_OFFSET = 72;
    private static final int EXPIRE_AT_OFFSET = 76;
    private static final int RECEIPT_OFFSET = 84;
    private static final int STOP_OFFSET = 92;
    private static final int PEG_TYPE_OFFSET = 100;
    private static final int PEG_OFFSET_OFFSET = 104;
    private static final int PEG_LIMIT_OFFSET = 108;
    private static final int EXEC_INST_OFFSET = 116;
    private static final int COUNTED_OFFSET = 120;
    private static final int FIRM_COUNTED_OFFSET = 128;
    private static final int MULTIPLIER_OFFSET = 136;
    private static final int PRICE_BASIS_OFFSET = 144;
    private static final int RESTING_COUNTED_OFFSET = 148;
    private static final int TEXTS_OFFSET = 152;
    private static final int BASIS_PER_UNIT = 1;
    private static final int BASIS_PERCENT_OF_PAR = 2;
    private static final int TEXTS = 5;
    private static final char REPLACEMENT = 0xFFFD;

    /// The shortest block: the header, the fixed fields and five texts with no bytes.
    public static final int MIN_LENGTH = TEXTS_OFFSET + TEXTS * Short.BYTES;

    private static final VarHandle SHORT =
            MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private final byte[] bytes = new byte[MAX_LENGTH];
    private int length;

    /// Creates an empty block.
    public ClientBlock() {
    }

    /// Why a block was not decoded.
    public enum Refusal {
        /// The block's version is not [#VERSION].
        UNKNOWN_VERSION,
        /// The block's type is not one that this release reads.
        UNKNOWN_TYPE,
        /// The block's length disagrees with the bytes given, or a text runs past its end.
        BAD_LENGTH,
        /// T-0584: a fixed field holds a value that no gateway writes (a notional basis).
        BAD_VALUE
    }

    /// A block that was not decoded.
    public static final class RefusedException extends IllegalArgumentException {
        /// The serial version.
        private static final long serialVersionUID = 1L;
        /// Why the block was not decoded.
        private final Refusal refusal;

        /// Creates the exception.
        ///
        /// @param refusalArg why
        /// @param message what was found
        public RefusedException(final Refusal refusalArg, final String message) {
            super(message);
            this.refusal = refusalArg;
        }

        /// Why the block was not decoded.
        ///
        /// @return the reason
        public Refusal refusal() {
            return refusal;
        }
    }

    /// A decoded block.
    ///
    /// @param type [#TYPE_ORDER], [#TYPE_SUSPENDED] or [#TYPE_REPLACE]
    /// @param order the order's numbers, its `ClOrdID` and its expiry date
    /// @param account the account as sent, or `null`
    /// @param senderCompId the sender, or `null`
    /// @param execInstText `ExecInst` as sent, or `null`
    /// @param counted the value that the gateway counted against the session's open exposure
    /// @param firmCounted the value that the gateway counted against the firm's open exposure (T-0584)
    /// @param restingCounted whether the gateway counted the order in its firm's resting orders
    /// @param basis the notional basis that the gateway applies to the instrument's fills
    public record Order(int type, OrderContext order, @Nullable String account, @Nullable String senderCompId,
            @Nullable String execInstText, long counted, long firmCounted, boolean restingCounted,
            NotionalBasis basis) {
    }

    /// Writes an order into this block, replacing what it held.
    ///
    /// @param type [#TYPE_ORDER], [#TYPE_SUSPENDED] or [#TYPE_REPLACE]
    /// @param order the order
    /// @param account the account as sent, or `null`
    /// @param senderCompId the sender, or `null`
    /// @param execInstText `ExecInst` as sent, or `null`
    /// @return whether the block was made: `false`, with the block left empty, if it would be longer
    ///         than [#MAX_LENGTH]
    public boolean encode(final int type, final OrderContext order, final @Nullable CharSequence account,
            final @Nullable CharSequence senderCompId, final @Nullable CharSequence execInstText) {
        length = 0;
        int end = TEXTS_OFFSET;
        end = putText(end, order.clOrdId());
        end = putText(end, order.expireDate());
        end = putText(end, account);
        end = putText(end, senderCompId);
        end = putText(end, execInstText);
        if (end < 0) {
            return false;
        }
        SHORT.set(bytes, VERSION_OFFSET, (short) VERSION);
        SHORT.set(bytes, TYPE_OFFSET, (short) type);
        INT.set(bytes, LENGTH_OFFSET, end);
        putNumbers(order);
        LONG.set(bytes, COUNTED_OFFSET, 0L);
        firmCounts(0L, false, NotionalBasis.DEFAULT);
        length = end;
        return true;
    }

    /// T-0543: sets, in the block that [#encode] last wrote, the order's peg values: a replace that
    /// names none leaves the order's as they are, and the block takes them without a second order
    /// being made to encode.
    ///
    /// @param pegType the peg type's wire value
    /// @param pegOffset the peg offset
    /// @param pegLimitPrice the peg's limit price
    public void peg(final byte pegType, final int pegOffset, final long pegLimitPrice) {
        INT.set(bytes, PEG_TYPE_OFFSET, pegType & 0xFF);
        INT.set(bytes, PEG_OFFSET_OFFSET, pegOffset);
        LONG.set(bytes, PEG_LIMIT_OFFSET, pegLimitPrice);
    }

    /// T-0543: sets, in the block that [#encode] last wrote, the value that the gateway counted
    /// against the session's open exposure for the order. A gateway knows it only after its checks,
    /// which run after the block is made.
    ///
    /// @param value the counted value, 0 if the gateway counts none
    public void counted(final long value) {
        LONG.set(bytes, COUNTED_OFFSET, value);
    }

    /// T-0584 (ADR 058, section 1): sets, in the block that [#encode] last wrote, what the gateway
    /// counted for the order's firm and the notional basis that it applies to the instrument's
    /// fills. Like [#counted], known only after the checks.
    ///
    /// @param firmCounted the value counted against the firm's open exposure, 0 if none
    /// @param restingCounted whether the order was counted in its firm's resting orders
    /// @param basis the notional basis
    public void firmCounts(final long firmCounted, final boolean restingCounted, final NotionalBasis basis) {
        LONG.set(bytes, FIRM_COUNTED_OFFSET, firmCounted);
        LONG.set(bytes, MULTIPLIER_OFFSET, basis.multiplier());
        int code = switch (basis.priceBasis()) {
            case PER_UNIT -> BASIS_PER_UNIT;
            case PERCENT_OF_PAR -> BASIS_PERCENT_OF_PAR;
        };
        INT.set(bytes, PRICE_BASIS_OFFSET, code);
        INT.set(bytes, RESTING_COUNTED_OFFSET, restingCounted ? 1 : 0);
    }

    private void putNumbers(final OrderContext order) {
        LONG.set(bytes, ORDER_ID_OFFSET, order.orderId());
        INT.set(bytes, INSTRUMENT_OFFSET, order.instrumentId());
        INT.set(bytes, SESSION_OFFSET, order.sessionId());
        INT.set(bytes, SIDE_OFFSET, order.side());
        INT.set(bytes, ORDER_TYPE_OFFSET, order.orderType());
        INT.set(bytes, TIF_OFFSET, order.timeInForce());
        LONG.set(bytes, PRICE_OFFSET, order.price());
        LONG.set(bytes, QUANTITY_OFFSET, order.quantity());
        LONG.set(bytes, DISPLAY_OFFSET, order.displayQuantity());
        LONG.set(bytes, MIN_QUANTITY_OFFSET, order.minQuantity());
        INT.set(bytes, ACCOUNT_ID_OFFSET, order.accountId());
        INT.set(bytes, FIRM_OFFSET, order.firmId());
        LONG.set(bytes, EXPIRE_AT_OFFSET, order.gtdExpireAt());
        LONG.set(bytes, RECEIPT_OFFSET, order.receiptTimestampNs());
        LONG.set(bytes, STOP_OFFSET, order.stopPx());
        INT.set(bytes, PEG_TYPE_OFFSET, order.pegType() & 0xFF);
        INT.set(bytes, PEG_OFFSET_OFFSET, order.pegOffset());
        LONG.set(bytes, PEG_LIMIT_OFFSET, order.pegLimitPrice());
        INT.set(bytes, EXEC_INST_OFFSET, order.execInst());
    }

    /// Writes a text at an offset.
    ///
    /// @return where the next text starts, or -1 if this one, or one before it, did not fit
    private int putText(final int offset, final @Nullable CharSequence text) {
        if (offset < 0) {
            return -1;
        }
        if (text == null) {
            if (offset + Short.BYTES > MAX_LENGTH) {
                return -1;
            }
            SHORT.set(bytes, offset, (short) ABSENT);
            return offset + Short.BYTES;
        }
        int size = text.length();
        int end = offset + Short.BYTES + size;
        if (end > MAX_LENGTH) {
            return -1;
        }
        SHORT.set(bytes, offset, (short) size);
        for (int i = 0; i < size; i++) {
            bytes[offset + Short.BYTES + i] = oneByte(text.charAt(i));
        }
        return end;
    }

    /// The byte of a character of a text. A character up to 0xFF is its byte. A byte of 0x80 or more
    /// that a decoder gave as a char with its sign extended (Artio's `(char) getByte`) is that byte
    /// again. Any other character is one that a decoder made of bytes it could not read (U+FFFD, the
    /// replacement character) or that no FIX field holds: the client's byte is lost before the
    /// block, and `?` stands for it. A text is never refused for its characters. (A caller that is
    /// not a FIX decoder and gives a character from U+FF80 to U+FFFC gets its low byte: no FIX path
    /// makes one. And two texts that differ only in a lost byte and a real `?` are equal in the
    /// block, though the session layer holds them apart.)
    private static byte oneByte(final char c) {
        if (c <= 0xFF || (c >= 0xFF80 && c != REPLACEMENT)) {
            return (byte) c;
        }
        return '?';
    }

    /// T-0513: a text as a block gives it back: what a decoder of a block reads for a text that an
    /// encoder was given. A character that the block holds as its byte is that byte's character,
    /// and one that the block does not hold (a byte that a FIX decoder lost) is `?`. A text of
    /// characters up to U+00FF is returned as it is.
    ///
    /// @param text the text as a FIX decoder gave it
    /// @return the text as its block holds it
    public static String asRead(final String text) {
        int length = text.length();
        int at = 0;
        while (at < length && text.charAt(at) <= 0xFF) {
            at++;
        }
        if (at == length) {
            return text;
        }
        char[] chars = text.toCharArray();
        for (int i = at; i < length; i++) {
            chars[i] = (char) (oneByte(chars[i]) & 0xFF);
        }
        return new String(chars);
    }

    /// The block's bytes, from offset 0. A transport copies them before its send returns.
    ///
    /// @return the bytes, [#length] of which are the block
    public byte[] bytes() {
        return bytes;
    }

    /// The block's length.
    ///
    /// @return the length, 0 if the block is empty
    public int length() {
        return length;
    }

    /// The version of a block.
    ///
    /// @param source the bytes
    /// @param offset where the block starts
    /// @return its version
    public static int version(final byte[] source, final int offset) {
        return (short) SHORT.get(source, offset + VERSION_OFFSET) & 0xFFFF;
    }

    /// Decodes a block.
    ///
    /// @param source the bytes
    /// @param offset where the block starts
    /// @param available the bytes from there to the end of the entry
    /// @return the order
    /// @throws RefusedException if the block is of a version or a type that this release does not
    ///         read, or its length disagrees with `available`
    public static Order decode(final byte[] source, final int offset, final int available) {
        if (available < MIN_LENGTH) {
            throw new RefusedException(Refusal.BAD_LENGTH, "a client block of " + available + " bytes: the shortest "
                    + "is " + MIN_LENGTH);
        }
        int version = version(source, offset);
        if (version != VERSION) {
            throw new RefusedException(Refusal.UNKNOWN_VERSION, "a client block of version " + version
                    + ": this release reads version " + VERSION);
        }
        int type = (short) SHORT.get(source, offset + TYPE_OFFSET) & 0xFFFF;
        if (type != TYPE_ORDER && type != TYPE_SUSPENDED && type != TYPE_REPLACE) {
            throw new RefusedException(Refusal.UNKNOWN_TYPE, "a client block of type " + type
                    + ": this release reads types " + TYPE_ORDER + ", " + TYPE_SUSPENDED + " and " + TYPE_REPLACE);
        }
        int stated = (int) INT.get(source, offset + LENGTH_OFFSET);
        if (stated != available) {
            throw new RefusedException(Refusal.BAD_LENGTH, "a client block that says " + stated + " bytes in an "
                    + "entry that has " + available + " for it");
        }
        Texts texts = new Texts(source, offset, offset + TEXTS_OFFSET, offset + available);
        String clOrdId = texts.next();
        String expireDate = texts.next();
        String account = texts.next();
        String senderCompId = texts.next();
        String execInstText = texts.next();
        texts.finish();
        if (clOrdId == null) {
            throw new RefusedException(Refusal.BAD_LENGTH, "a client block with no ClOrdID");
        }
        return new Order(type, numbers(source, offset, clOrdId, expireDate), account, senderCompId, execInstText,
                (long) LONG.get(source, offset + COUNTED_OFFSET), (long) LONG.get(source, offset + FIRM_COUNTED_OFFSET),
                (int) INT.get(source, offset + RESTING_COUNTED_OFFSET) != 0, basis(source, offset));
    }

    private static NotionalBasis basis(final byte[] source, final int offset) {
        int code = (int) INT.get(source, offset + PRICE_BASIS_OFFSET);
        long multiplier = (long) LONG.get(source, offset + MULTIPLIER_OFFSET);
        PriceBasis priceBasis = code == BASIS_PER_UNIT ? PriceBasis.PER_UNIT
                : code == BASIS_PERCENT_OF_PAR ? PriceBasis.PERCENT_OF_PAR : null;
        if (priceBasis == null || multiplier < 1) {
            throw new RefusedException(Refusal.BAD_VALUE, "a client block with notional basis " + code
                    + " and multiplier " + multiplier);
        }
        return new NotionalBasis(priceBasis, multiplier);
    }

    private static OrderContext numbers(final byte[] source, final int at, final String clOrdId,
            final @Nullable String expireDate) {
        return new OrderContext(
                (long) LONG.get(source, at + ORDER_ID_OFFSET), clOrdId,
                (int) INT.get(source, at + INSTRUMENT_OFFSET), (int) INT.get(source, at + SESSION_OFFSET),
                (int) INT.get(source, at + SIDE_OFFSET), (int) INT.get(source, at + ORDER_TYPE_OFFSET),
                (int) INT.get(source, at + TIF_OFFSET), (long) LONG.get(source, at + PRICE_OFFSET),
                (long) LONG.get(source, at + QUANTITY_OFFSET), (long) LONG.get(source, at + DISPLAY_OFFSET),
                (long) LONG.get(source, at + MIN_QUANTITY_OFFSET), (int) INT.get(source, at + ACCOUNT_ID_OFFSET),
                (int) INT.get(source, at + FIRM_OFFSET), (long) LONG.get(source, at + EXPIRE_AT_OFFSET),
                (long) LONG.get(source, at + RECEIPT_OFFSET), expireDate, (long) LONG.get(source, at + STOP_OFFSET),
                source[at + PEG_TYPE_OFFSET], (int) INT.get(source, at + PEG_OFFSET_OFFSET),
                (long) LONG.get(source, at + PEG_LIMIT_OFFSET), (int) INT.get(source, at + EXEC_INST_OFFSET));
    }

    /// Reads a block's texts in their order.
    private static final class Texts {
        private final byte[] source;
        private final int start;
        private final int end;
        private int at;

        Texts(final byte[] sourceArg, final int startArg, final int atArg, final int endArg) {
            this.source = sourceArg;
            this.start = startArg;
            this.at = atArg;
            this.end = endArg;
        }

        @Nullable String next() {
            if (at + Short.BYTES > end) {
                throw new RefusedException(Refusal.BAD_LENGTH, "a client block whose texts run past its end, at byte "
                        + (at - start));
            }
            int size = (short) SHORT.get(source, at) & 0xFFFF;
            at += Short.BYTES;
            if (size == ABSENT) {
                return null;
            }
            if (at + size > end) {
                throw new RefusedException(Refusal.BAD_LENGTH, "a client block with a text of " + size
                        + " bytes that runs past its end, at byte " + (at - start));
            }
            String text = new String(source, at, size, StandardCharsets.ISO_8859_1);
            at += size;
            return text;
        }

        void finish() {
            if (at != end) {
                throw new RefusedException(Refusal.BAD_LENGTH, "a client block with " + (end - at)
                        + " bytes after its last text");
            }
        }
    }
}
