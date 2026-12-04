/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.fixoe.FixDataFields;

import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.otf.OtfParser;
import uk.co.real_logic.artio.util.AsciiBuffer;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Reusable [OtfMessageAcceptor] that snapshots the inbound order
/// message's ClOrdID / OrigClOrdID / Symbol / Side (and, since T-0375, the RFQ ids and a mass
/// cancel's scope). Used by [ArtioMarketAcceptor] to echo these on the synthesized reject ER /
/// OrderCancelReject. Single-threaded (library poll thread). Moved out of the acceptor (T-0375).
final class InboundOrderContext implements OtfMessageAcceptor {
    static final int TAG_CL_ORD_ID = 11;
    static final int TAG_ORIG_CL_ORD_ID = 41;
    static final int TAG_SIDE = 54;
    static final int TAG_SYMBOL = 55;
    static final int TAG_POSS_DUP_FLAG = 43;
    static final int TAG_SENDER_COMP_ID = 49;
    static final int TAG_QUOTE_REQ_ID = 131;
    static final int TAG_QUOTE_ID = 117;
    static final int TAG_APPL_VER_ID = 1128;
    static final int TAG_MSG_SEQ_NUM = 34;
    static final int TAG_THROTTLE_INST = 1685;
    private static final int APPL_VER_ID_CAPACITY = 16;
    private static final int MAX_DIGITS = 9;
    private static final int MAX_SEQ_NUM_DIGITS = 10;
    private static final byte SOH = 1;
    private static final String FIXT = "8=FIXT.1.1\u0001";

    @Nullable String clOrdId;
    /// T-0325: the participant the message should come from, and whether its SenderCompID is
    /// another (compared in place, without a copy).
    @Nullable String expectedSender;
    boolean senderMismatch;
    boolean possDup;
    /// T-0456: the message was replayed by the engine as it handed the session over, and is at or
    /// below the highest message taken: it may be one taken already (a replay starts after the last
    /// message taken in order, and those read while Artio waited for a gap to be filled are taken
    /// past it), so it is taken once at most, like a resent one. A replay of a message above it is
    /// new, and goes on to the translator's checks (a used ClOrdID is refused there).
    boolean replayedRepeat;
    @Nullable String origClOrdId;
    @Nullable String symbol;
    /// T-0375: the RFQ ids a throttle reject names (BusinessRejectRefID).
    @Nullable String quoteReqId;
    @Nullable String quoteId;
    int side;
    /// T-0182: the length of the Side (54) whose first character [#side] is.
    int sideLength;
    /// T-0181: the header's `ApplVerID (1128)`, copied in place; `applVerIdLength` 0 when absent. A
    /// longer value keeps its first bytes and `applVerIdTooLong` (it matches no dialect's).
    final byte[] applVerId = new byte[APPL_VER_ID_CAPACITY];
    int applVerIdLength;
    boolean applVerIdTooLong;
    /// T-0181: the message's `MsgSeqNum (34)`, 0 if not read: what a session reject of it refers to.
    int msgSeqNum;
    /// T-0376 (Feature 027 Rule TX-5): the message's `ThrottleInst (1685)` when it is `0` or `1`, the
    /// values FIX defines; otherwise [SessionRateLimitContext#NO_THROTTLE_INST]. The dialect refuses an
    /// unreadable one once the message is decoded.
    int throttleInst = SessionRateLimitContext.NO_THROTTLE_INST;
    /// T-0182: what [#scan] reads a FIXT.1.1 order message through.
    private final MutableAsciiBuffer message = new MutableAsciiBuffer(new byte[0]);

    /// Scans a message. T-0182: a FIXT.1.1 order message is read by the rule the SP2 dialect has
    /// ([FixDataFields]), to its end whatever is in it. Artio's parser takes what is inside a data field
    /// for fields, and stops at a part of it that is not one. Any other message goes through it, as before.
    ///
    /// @param parser Artio's parser, which gives its fields to this
    /// @param buffer the buffer
    /// @param offset where the message starts
    /// @param length its length
    /// @param msgType its type, packed as Artio packs it
    void scan(final OtfParser parser, final DirectBuffer buffer, final int offset, final int length,
            final long msgType) {
        message.wrap(buffer);
        if (FixDataFields.isOrderMessage(msgType) && length > FIXT.length()
                && same(FIXT, message, offset, FIXT.length())) {
            scanFixt(offset, offset + length, msgType);
        } else {
            parser.onMessage(buffer, offset, length);
        }
    }

    private void scanFixt(final int offset, final int end, final long msgType) {
        int dataTag = -1; // the data field the field before this one is the length of
        int dataLength = -1;
        int at = offset;
        while (at < end) {
            int stop = indexOf(SOH, at, end);
            int equals = indexOf((byte) '=', at, stop);
            int tag = number(message, at, equals - at);
            int value = equals + 1;
            if (equals < stop && tag > 0) {
                if (tag == dataTag && dataLength >= 0 && dataLength < end - value
                        && message.getByte(value + dataLength) == SOH) {
                    stop = value + dataLength;
                }
                dataTag = FixDataFields.dataTag(msgType, tag);
                dataLength = dataTag < 0 ? -1 : number(message, value, stop - value);
                if (tag == TAG_MSG_SEQ_NUM) {
                    readMsgSeqNum(value, stop - value);
                } else {
                    read(tag, message, value, stop - value);
                }
            } else {
                dataTag = -1;
            }
            at = stop + 1;
        }
    }

    /// Keeps a `MsgSeqNum (34)` that can be read. Artio's reader throws at one that cannot, which would
    /// end the scan.
    private void readMsgSeqNum(final int offset, final int length) {
        long value = length > 0 && length <= MAX_SEQ_NUM_DIGITS ? 0L : -1L;
        for (int i = 0; i < length && value >= 0L; i++) {
            int digit = message.getByte(offset + i) - '0';
            value = digit >= 0 && digit <= 9 ? value * 10 + digit : -1L;
        }
        if (value >= 0L && value <= Integer.MAX_VALUE) {
            msgSeqNum = (int) value;
        }
    }

    private int indexOf(final byte wanted, final int from, final int end) {
        int at = from;
        while (at < end && message.getByte(at) != wanted) {
            at++;
        }
        return at;
    }

    void reset() {
        clOrdId = null;
        origClOrdId = null;
        symbol = null;
        quoteReqId = null;
        quoteId = null;
        side = 0;
        sideLength = 0;
        possDup = false;
        replayedRepeat = false;
        expectedSender = null;
        senderMismatch = false;
        applVerIdLength = 0;
        applVerIdTooLong = false;
        msgSeqNum = 0;
        throttleInst = SessionRateLimitContext.NO_THROTTLE_INST;
    }

    /// T-0181: whether the message carried an `ApplVerID (1128)` other than `expected`.
    ///
    /// @param expected the session dialect's application version
    /// @return `true` if one is present and differs
    boolean applVerIdDiffers(final byte[] expected) {
        if (applVerIdLength == 0) {
            return false;
        }
        return applVerIdTooLong || !Arrays.equals(applVerId, 0, applVerIdLength, expected, 0,
                expected.length);
    }

    @Override
    public MessageControl onNext() { return MessageControl.CONTINUE; }

    @Override
    public MessageControl onComplete() { return MessageControl.CONTINUE; }

    @Override
    public boolean onError(final ValidationError error, final long messageType,
                            final int tagNumber, final AsciiFieldFlyweight field) {
        return false;
    }

    @Override
    public MessageControl onGroupHeader(final int tag, final int numInGroup) {
        return MessageControl.CONTINUE;
    }

    @Override
    public MessageControl onGroupBegin(final int tag, final int numInGroup, final int index) {
        return MessageControl.CONTINUE;
    }

    @Override
    public MessageControl onGroupEnd(final int tag, final int numInGroup, final int index) {
        return MessageControl.CONTINUE;
    }

    @Override
    public MessageControl onField(final int tag, final AsciiBuffer buffer,
                                   final int offset, final int length) {
        read(tag, buffer, offset, length);
        return MessageControl.CONTINUE;
    }

    private void read(final int tag, final AsciiBuffer buffer, final int offset, final int length) {
        switch (tag) {
            case TAG_CL_ORD_ID, ArtioFixDecoders.TAG_QUOTE_RESP_ID -> clOrdId = readString(buffer, offset, length);
            case TAG_ORIG_CL_ORD_ID -> origClOrdId = readString(buffer, offset, length);
            case TAG_SYMBOL -> symbol = readString(buffer, offset, length);
            case TAG_QUOTE_REQ_ID -> quoteReqId = readString(buffer, offset, length);
            case TAG_QUOTE_ID -> quoteId = readString(buffer, offset, length);
            case TAG_POSS_DUP_FLAG -> possDup = length > 0 && buffer.getByte(offset) == 'Y';
            case TAG_SENDER_COMP_ID -> senderMismatch = !isExpectedSender(buffer, offset, length);
            case TAG_SIDE -> {
                if (length > 0) {
                    side = buffer.getByte(offset);
                    sideLength = length;
                }
            }
            case TAG_MSG_SEQ_NUM -> msgSeqNum = buffer.getNatural(offset, offset + length);
            case TAG_THROTTLE_INST -> throttleInst = throttleInstOf(buffer, offset, length);
            case TAG_APPL_VER_ID -> {
                applVerIdLength = Math.min(length, APPL_VER_ID_CAPACITY);
                applVerIdTooLong = length > APPL_VER_ID_CAPACITY;
                buffer.getBytes(offset, applVerId, 0, applVerIdLength);
            }
            default -> { /* ignored */ }
        }
    }

    /// T-0376: a `ThrottleInst (1685)` of `0` or `1`, the values FIX defines, or
    /// [SessionRateLimitContext#NO_THROTTLE_INST].
    private static int throttleInstOf(final AsciiBuffer buffer, final int offset, final int length) {
        int value = length == 1 ? buffer.getByte(offset) - '0' : -1;
        boolean defined = value == SessionRateLimitContext.THROTTLE_INST_REJECT
                || value == SessionRateLimitContext.THROTTLE_INST_QUEUE;
        return defined ? value : SessionRateLimitContext.NO_THROTTLE_INST;
    }

    /// A tag or a length, or -1 when it is not a number.
    private static int number(final AsciiBuffer buffer, final int offset, final int length) {
        if (length < 1 || length > MAX_DIGITS) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < length; i++) {
            int digit = buffer.getByte(offset + i) - '0';
            if (digit < 0 || digit > 9) {
                return -1;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    private boolean isExpectedSender(final AsciiBuffer buf, final int offset, final int length) {
        String expected = expectedSender;
        return expected == null || same(expected, buf, offset, length);
    }

    /// Whether a value is the expected one, compared in place, without a copy.
    private static boolean same(final String expected, final AsciiBuffer buf, final int offset, final int length) {
        if (expected.length() != length) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (buf.getByte(offset + i) != expected.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static String readString(final AsciiBuffer buf, final int offset, final int length) {
        byte[] copy = new byte[length];
        buf.getBytes(copy, offset, length);
        return new String(copy, StandardCharsets.US_ASCII);
    }
}
