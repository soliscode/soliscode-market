/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.jspecify.annotations.Nullable;

import uk.co.real_logic.artio.ValidationError;
import uk.co.real_logic.artio.fields.AsciiFieldFlyweight;
import uk.co.real_logic.artio.otf.MessageControl;
import uk.co.real_logic.artio.otf.OtfMessageAcceptor;
import uk.co.real_logic.artio.util.AsciiBuffer;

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
    static final int TAG_MASS_CANCEL_REQUEST_TYPE = 530;
    static final int TAG_APPL_VER_ID = 1128;
    static final int TAG_MSG_SEQ_NUM = 34;
    private static final int APPL_VER_ID_CAPACITY = 16;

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
    char massCancelRequestType;
    int side;
    /// T-0181: the header's `ApplVerID (1128)`, copied in place; `applVerIdLength` 0 when absent. A
    /// longer value keeps its first bytes and `applVerIdTooLong` (it matches no dialect's).
    final byte[] applVerId = new byte[APPL_VER_ID_CAPACITY];
    int applVerIdLength;
    boolean applVerIdTooLong;
    /// T-0181: the message's `MsgSeqNum (34)`, 0 if not read: what a session reject of it refers to.
    int msgSeqNum;

    void reset() {
        clOrdId = null;
        origClOrdId = null;
        symbol = null;
        quoteReqId = null;
        quoteId = null;
        massCancelRequestType = 0;
        side = 0;
        possDup = false;
        replayedRepeat = false;
        expectedSender = null;
        senderMismatch = false;
        applVerIdLength = 0;
        applVerIdTooLong = false;
        msgSeqNum = 0;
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
        switch (tag) {
            case TAG_CL_ORD_ID, ArtioFixDecoders.TAG_QUOTE_RESP_ID -> clOrdId = readString(buffer, offset, length);
            case TAG_ORIG_CL_ORD_ID -> origClOrdId = readString(buffer, offset, length);
            case TAG_SYMBOL -> symbol = readString(buffer, offset, length);
            case TAG_QUOTE_REQ_ID -> quoteReqId = readString(buffer, offset, length);
            case TAG_QUOTE_ID -> quoteId = readString(buffer, offset, length);
            case TAG_MASS_CANCEL_REQUEST_TYPE -> {
                if (length > 0) {
                    massCancelRequestType = (char) buffer.getByte(offset);
                }
            }
            case TAG_POSS_DUP_FLAG -> possDup = length > 0 && buffer.getByte(offset) == 'Y';
            case TAG_SENDER_COMP_ID -> senderMismatch = !isExpectedSender(buffer, offset, length);
            case TAG_SIDE -> {
                if (length > 0) {
                    side = buffer.getByte(offset);
                }
            }
            case TAG_MSG_SEQ_NUM -> msgSeqNum = buffer.getNatural(offset, offset + length);
            case TAG_APPL_VER_ID -> {
                applVerIdLength = Math.min(length, APPL_VER_ID_CAPACITY);
                applVerIdTooLong = length > APPL_VER_ID_CAPACITY;
                buffer.getBytes(offset, applVerId, 0, applVerIdLength);
            }
            default -> { /* ignored */ }
        }
        return MessageControl.CONTINUE;
    }

    private boolean isExpectedSender(final AsciiBuffer buf, final int offset, final int length) {
        String expected = expectedSender;
        if (expected == null) {
            return true;
        }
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
