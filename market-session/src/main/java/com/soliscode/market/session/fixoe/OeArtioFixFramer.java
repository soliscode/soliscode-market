/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import java.nio.charset.StandardCharsets;

import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import uk.co.real_logic.artio.fields.UtcTimestampEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Frames an order-entry plugin-emitted application body into a complete FIX
/// message ready for
/// [uk.co.real_logic.artio.session.Session#trySend(org.agrona.DirectBuffer, int, int, int, long)]
/// (F-040 / ADR-036). The order-entry analogue of `MdArtioFixFramer`, minus the
/// `MDReqID` splice (order-entry reports carry no `MDReqID`).
///
/// The plugin body starts with `35=<MsgType><SOH>` (e.g. `35=8` ExecutionReport);
/// this framer copies the bytes after that prefix and prepends the standard FIX
/// session header (`34/49/52/56`, plus `1128` for FIXT.1.1) between `35=` and the
/// first application field, then appends `10=<checksum><SOH>`. The platform owns
/// framing + seq-num; the plugin owns only the application bytes.
///
/// **Threading**: not thread-safe; one instance per outbound writer.
public final class OeArtioFixFramer {

    private static final byte SOH = 0x01;
    private static final byte[] BEGIN_STRING_FIX44 = "8=FIX.4.4".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NO_APPL_VER_ID = new byte[0];
    private static final byte[] BODY_LENGTH_PREFIX = "9=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SEQ_NUM_PREFIX = "34=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SENDER_COMP_PREFIX = "49=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TARGET_COMP_PREFIX = "56=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SENDING_TIME_PREFIX = "52=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] APPL_VER_ID_PREFIX = "1128=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] POSS_RESEND_FIELD = "97=Y".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHECKSUM_PREFIX = "10=".getBytes(StandardCharsets.US_ASCII);

    /// `8=FIXT.1.1<SOH>9=<6 digits><SOH>` = 10 + 1 + 2 + 6 + 1 = 20; round to 24.
    private static final int HEADER_RESERVE = 24;
    private static final int TRAILER_LENGTH = 7;

    private final MutableDirectBuffer buffer;
    private final MutableAsciiBuffer ascii;
    private final UtcTimestampEncoder timestampEncoder = new UtcTimestampEncoder();
    private final int capacity;
    private int frameStart;
    private int frameLength;
    private boolean possResend;

    /// Creates a framer with an internal buffer of the given capacity in bytes.
    ///
    /// @param capacityBytes the buffer capacity in bytes
    public OeArtioFixFramer(final int capacityBytes) {
        if (capacityBytes < HEADER_RESERVE + TRAILER_LENGTH) {
            throw new IllegalArgumentException("capacity too small: " + capacityBytes);
        }
        this.buffer = new UnsafeBuffer(new byte[capacityBytes]);
        this.ascii = new MutableAsciiBuffer(this.buffer);
        this.capacity = capacityBytes;
    }

    /// T-0269: whether the messages framed from now on carry `PossResend=Y` (97): the message may
    /// have been sent before under another sequence number (ADR 043, an order-entry spare's report
    /// of an event its predecessor may have reported).
    ///
    /// @param possResendArg whether to set the flag
    public void possResend(final boolean possResendArg) {
        this.possResend = possResendArg;
    }

    /// Frames a FIX 4.4 message (no `ApplVerID`) — the back-compatible overload.
    ///
    /// @param pluginBody  body bytes; MUST start with `35=<MsgType><SOH>`
    /// @param bodyOffset  start offset within `pluginBody`
    /// @param bodyLength  valid bytes in `pluginBody`
    /// @param senderCompIdAscii  `49=` value bytes
    /// @param senderCompIdOffset start offset within `senderCompIdAscii`
    /// @param senderCompIdLength valid bytes in `senderCompIdAscii`
    /// @param targetCompIdAscii  `56=` value bytes
    /// @param targetCompIdOffset start offset within `targetCompIdAscii`
    /// @param targetCompIdLength valid bytes in `targetCompIdAscii`
    /// @param seqNum             `34=` sequence number
    /// @param sendingTimeEpochMillis `52=` epoch millis (UTC)
    /// @return total framed length in bytes
    public int frame(final byte[] pluginBody, final int bodyOffset, final int bodyLength,
                     final byte[] senderCompIdAscii,
                     final int senderCompIdOffset, final int senderCompIdLength,
                     final byte[] targetCompIdAscii,
                     final int targetCompIdOffset, final int targetCompIdLength,
                     final int seqNum, final long sendingTimeEpochMillis) {
        return frame(pluginBody, bodyOffset, bodyLength,
                senderCompIdAscii, senderCompIdOffset, senderCompIdLength,
                targetCompIdAscii, targetCompIdOffset, targetCompIdLength,
                BEGIN_STRING_FIX44, NO_APPL_VER_ID, 0, NO_APPL_VER_ID.length,
                seqNum, sendingTimeEpochMillis);
    }

    /// Frames a message for an arbitrary dialect; injects `1128=<applVerId><SOH>`
    /// after `56=` when `applVerIdLength > 0` (FIXT.1.1 / FIX 5.0 SP2).
    ///
    /// @param pluginBody  body bytes; MUST start with `35=<MsgType><SOH>`
    /// @param bodyOffset  start offset within `pluginBody`
    /// @param bodyLength  valid bytes in `pluginBody`
    /// @param senderCompIdAscii  `49=` value bytes
    /// @param senderCompIdOffset start offset within `senderCompIdAscii`
    /// @param senderCompIdLength valid bytes in `senderCompIdAscii`
    /// @param targetCompIdAscii  `56=` value bytes
    /// @param targetCompIdOffset start offset within `targetCompIdAscii`
    /// @param targetCompIdLength valid bytes in `targetCompIdAscii`
    /// @param beginStringPrefix  pre-encoded `BeginString (8)` field bytes (no SOH)
    /// @param applVerIdAscii     `1128=` value bytes; injected when length > 0
    /// @param applVerIdOffset    start offset within `applVerIdAscii`
    /// @param applVerIdLength    valid bytes; `0` suppresses `1128`
    /// @param seqNum             `34=` sequence number
    /// @param sendingTimeEpochMillis `52=` epoch millis (UTC)
    /// @return total framed length in bytes
    public int frame(final byte[] pluginBody, final int bodyOffset, final int bodyLength,
                     final byte[] senderCompIdAscii,
                     final int senderCompIdOffset, final int senderCompIdLength,
                     final byte[] targetCompIdAscii,
                     final int targetCompIdOffset, final int targetCompIdLength,
                     final byte[] beginStringPrefix,
                     final byte[] applVerIdAscii,
                     final int applVerIdOffset, final int applVerIdLength,
                     final int seqNum, final long sendingTimeEpochMillis) {

        final int msgTypePrefixLen = findMsgTypePrefixLength(pluginBody, bodyOffset, bodyLength);

        int pos = HEADER_RESERVE;
        final int bodyStart = pos;

        // 35=<MsgType><SOH> — copied verbatim from the plugin body's prefix.
        buffer.putBytes(pos, pluginBody, bodyOffset, msgTypePrefixLen);
        pos += msgTypePrefixLen;

        // Header field order is Artio's (35, 49, 56, 34, 52), so a framed message equals what
        // the generated session header produced before the plugin (Rule MIG-2).
        // 49=<senderCompId><SOH>
        buffer.putBytes(pos, SENDER_COMP_PREFIX);
        pos += SENDER_COMP_PREFIX.length;
        buffer.putBytes(pos, senderCompIdAscii, senderCompIdOffset, senderCompIdLength);
        pos += senderCompIdLength;
        buffer.putByte(pos++, SOH);

        // 56=<targetCompId><SOH>
        buffer.putBytes(pos, TARGET_COMP_PREFIX);
        pos += TARGET_COMP_PREFIX.length;
        buffer.putBytes(pos, targetCompIdAscii, targetCompIdOffset, targetCompIdLength);
        pos += targetCompIdLength;
        buffer.putByte(pos++, SOH);

        // 34=<seqNum><SOH>
        buffer.putBytes(pos, SEQ_NUM_PREFIX);
        pos += SEQ_NUM_PREFIX.length;
        pos += ascii.putIntAscii(pos, seqNum);
        buffer.putByte(pos++, SOH);

        // 52=<sendingTime><SOH>
        buffer.putBytes(pos, SENDING_TIME_PREFIX);
        pos += SENDING_TIME_PREFIX.length;
        final int timestampLen = timestampEncoder.encode(sendingTimeEpochMillis);
        buffer.putBytes(pos, timestampEncoder.buffer(), 0, timestampLen);
        pos += timestampLen;
        buffer.putByte(pos++, SOH);

        // 97=Y<SOH> (T-0269)
        if (possResend) {
            buffer.putBytes(pos, POSS_RESEND_FIELD);
            pos += POSS_RESEND_FIELD.length;
            buffer.putByte(pos++, SOH);
        }

        // 1128=<applVerId><SOH> for FIXT dialects; suppressed for FIX 4.4.
        if (applVerIdLength > 0) {
            buffer.putBytes(pos, APPL_VER_ID_PREFIX);
            pos += APPL_VER_ID_PREFIX.length;
            buffer.putBytes(pos, applVerIdAscii, applVerIdOffset, applVerIdLength);
            pos += applVerIdLength;
            buffer.putByte(pos++, SOH);
        }

        // Plugin body after the stripped `35=<MsgType><SOH>` prefix (verbatim).
        final int srcStart = bodyOffset + msgTypePrefixLen;
        final int srcLen = bodyLength - msgTypePrefixLen;
        buffer.putBytes(pos, pluginBody, srcStart, srcLen);
        pos += srcLen;

        final int bodyEnd = pos;
        final int bodyLen = bodyEnd - bodyStart;

        // Header is built in reverse so 9=<bodyLen><SOH> lands flush against the body.
        final int bodyLenDigits = digitCount(bodyLen);
        final int headerLen = beginStringPrefix.length + 1 + BODY_LENGTH_PREFIX.length + bodyLenDigits + 1;
        final int headerStart = bodyStart - headerLen;
        if (headerStart < 0) {
            throw new IllegalStateException("HEADER_RESERVE too small for bodyLen=" + bodyLen);
        }

        writeHeader(headerStart, bodyStart, beginStringPrefix, bodyLen);

        final int checksum = computeChecksum(buffer, headerStart, bodyEnd);
        if (bodyEnd + TRAILER_LENGTH > capacity) {
            throw new IllegalStateException("frame buffer overflow");
        }
        writeTrailer(bodyEnd, checksum);

        frameStart = headerStart;
        frameLength = headerLen + bodyLen + TRAILER_LENGTH;
        return frameLength;
    }

    /// Writes `8=<BeginString><SOH>9=<bodyLen><SOH>` from `headerStart`, ending flush at `bodyStart`.
    private void writeHeader(final int headerStart, final int bodyStart, final byte[] beginStringPrefix,
            final int bodyLen) {
        int hp = headerStart;
        buffer.putBytes(hp, beginStringPrefix);
        hp += beginStringPrefix.length;
        buffer.putByte(hp++, SOH);
        buffer.putBytes(hp, BODY_LENGTH_PREFIX);
        hp += BODY_LENGTH_PREFIX.length;
        hp += ascii.putIntAscii(hp, bodyLen);
        buffer.putByte(hp++, SOH);
        assert hp == bodyStart;
    }

    /// Writes `10=<checksum><SOH>` at `bodyEnd`.
    private void writeTrailer(final int bodyEnd, final int checksum) {
        buffer.putBytes(bodyEnd, CHECKSUM_PREFIX);
        int cp = bodyEnd + CHECKSUM_PREFIX.length;
        buffer.putByte(cp++, (byte) ('0' + (checksum / 100) % 10));
        buffer.putByte(cp++, (byte) ('0' + (checksum / 10) % 10));
        buffer.putByte(cp++, (byte) ('0' + checksum % 10));
        buffer.putByte(cp++, SOH);
        assert cp == bodyEnd + TRAILER_LENGTH;
    }

    /// Backing buffer of the most recently framed message.
    ///
    /// @return the buffer holding the most recently framed message
    public MutableDirectBuffer buffer() {
        return buffer;
    }

    /// Start offset within [#buffer] of the most recently framed message.
    ///
    /// @return the start offset of the most recently framed message
    public int frameOffset() {
        return frameStart;
    }

    /// Length in bytes of the most recently framed message.
    ///
    /// @return the length in bytes of the most recently framed message
    public int frameLength() {
        return frameLength;
    }

    private static int findMsgTypePrefixLength(final byte[] body, final int bodyOffset,
                                               final int bodyLength) {
        final int end = bodyOffset + bodyLength;
        for (int i = bodyOffset; i < end; i++) {
            if (body[i] == SOH) {
                return i - bodyOffset + 1;
            }
        }
        throw new IllegalArgumentException(
                "Plugin body must begin with `35=<MsgType><SOH>` — no SOH found");
    }

    private static int computeChecksum(final MutableDirectBuffer buf, final int offset, final int end) {
        int sum = 0;
        for (int i = offset; i < end; i++) {
            sum += buf.getByte(i) & 0xFF;
        }
        return sum & 0xFF;
    }

    private static int digitCount(final int n) {
        if (n < 10) {
            return 1;
        }
        if (n < 100) {
            return 2;
        }
        if (n < 1000) {
            return 3;
        }
        if (n < 10_000) {
            return 4;
        }
        if (n < 100_000) {
            return 5;
        }
        return 6;
    }
}
