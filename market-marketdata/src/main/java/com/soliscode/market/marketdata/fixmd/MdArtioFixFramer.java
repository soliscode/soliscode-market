package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;

import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import uk.co.real_logic.artio.fields.UtcTimestampEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// T-0121 — assembles a fully-framed FIX 4.4 message into a pooled
/// `DirectBuffer` for [uk.co.real_logic.artio.session.Session#trySend].
///
/// **Wire shape produced**:
///
/// ```
/// 8=FIX.4.4 <SOH>
/// 9=<bodyLen> <SOH>
/// 35=<msgType> <SOH>      ← copied verbatim from the plugin's body prefix
/// 34=<seqNum> <SOH>
/// 49=<senderCompID> <SOH>
/// 56=<targetCompID> <SOH>
/// 52=<sendingTime> <SOH>
/// <plugin body bytes after `35=<msgType><SOH>`, with `262=<mdReqId><SOH>` spliced at `spliceOffset`>
/// 10=<checksum> <SOH>
/// ```
///
/// The plugin SPI emits body bytes that start with `35=<MsgType><SOH>`; this
/// framer reads `<MsgType>` from those bytes, copies the bytes after the
/// MsgType prefix into the output, and prepends the standard session header
/// (`34/49/56/52`) in the canonical FIX 4.4 order between `35=` and the
/// first plugin-emitted application field. The `262=<mdReqId>` splice is
/// performed at the offset the plugin recorded.
///
/// **Replaces** the QFJ `Session.sendToTarget(Message)` framing path used
/// by the legacy `PreEncodedRawSnapshotMessage`
/// family — the framer's caller decides the output buffer offset and the
/// caller hands the wire bytes to
/// [uk.co.real_logic.artio.session.Session#trySend(org.agrona.DirectBuffer, int, int, int, long)].
///
/// **Threading**: not thread-safe; one instance per writer thread.
public final class MdArtioFixFramer {

    private static final byte SOH = 0x01;
    /// Default `BeginString (8)` field bytes — FIX 4.4. Used by the
    /// back-compatible [#frame] overload that pre-dates T-0034 dialect framing.
    private static final byte[] BEGIN_STRING = "8=FIX.4.4".getBytes(StandardCharsets.US_ASCII);
    /// Empty `ApplVerID (1128)` value — the back-compatible [#frame] overload
    /// emits no `1128` field (FIX 4.4 has no application-version negotiation).
    private static final byte[] NO_APPL_VER_ID = new byte[0];
    private static final byte[] BODY_LENGTH_PREFIX = "9=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SEQ_NUM_PREFIX = "34=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SENDER_COMP_PREFIX = "49=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TARGET_COMP_PREFIX = "56=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] SENDING_TIME_PREFIX = "52=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] MD_REQ_ID_PREFIX = "262=".getBytes(StandardCharsets.US_ASCII);
    /// T-0034 / ADR-034: `ApplVerID (1128)` tag prefix for the FIXT.1.1 header.
    private static final byte[] APPL_VER_ID_PREFIX = "1128=".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CHECKSUM_PREFIX = "10=".getBytes(StandardCharsets.US_ASCII);

    /// Reserve enough leading bytes to accommodate the longest `BeginString` we
    /// frame plus the body-length field: `8=FIXT.1.1<SOH>9=<bodyLen up to 6
    /// digits><SOH>` = 10 + 1 + 2 + 6 + 1 = 20 bytes. Round to 24 (also fits
    /// the shorter `8=FIX.4.4<SOH>9=…` = 19).
    private static final int HEADER_RESERVE = 24;

    /// Length of the `10=<3 digits><SOH>` trailer.
    private static final int TRAILER_LENGTH = 7;

    private final MutableDirectBuffer buffer;
    private final MutableAsciiBuffer ascii;
    private final UtcTimestampEncoder timestampEncoder = new UtcTimestampEncoder();
    private final int capacity;
    private int frameStart;
    private int frameLength;

    /// Creates a framer with an internal buffer of the given capacity in
    /// bytes. Must be at least `HEADER_RESERVE + body + TRAILER_LENGTH`.
    ///
    /// @param capacityBytes the buffer capacity in bytes
    public MdArtioFixFramer(final int capacityBytes) {
        if (capacityBytes < HEADER_RESERVE + TRAILER_LENGTH) {
            throw new IllegalArgumentException(
                    "capacity too small: " + capacityBytes);
        }
        this.buffer = new UnsafeBuffer(new byte[capacityBytes]);
        this.ascii = new MutableAsciiBuffer(this.buffer);
        this.capacity = capacityBytes;
    }

    /// Assembles a fully-framed **FIX 4.4** message and returns its length —
    /// the back-compatible overload that frames `8=FIX.4.4` with no `ApplVerID
    /// (1128)`. Delegates to the dialect-aware `frame(...)` overload below,
    /// passing the FIX 4.4 `BeginString` and an empty `ApplVerID`.
    ///
    /// @param pluginBody      plugin-emitted body bytes; MUST start with
    ///                        `35=<MsgType><SOH>`
    /// @param bodyOffset      start offset within `pluginBody`
    /// @param bodyLength      number of valid bytes in `pluginBody`
    /// @param mdReqIdAscii    subscriber's `MDReqID` bytes (US-ASCII);
    ///                        ignored when `spliceOffset < 0`
    /// @param mdReqIdOffset   start offset within `mdReqIdAscii`
    /// @param mdReqIdLength   valid bytes in `mdReqIdAscii`
    /// @param spliceOffset    body-relative offset where `262=<mdReqId><SOH>`
    ///                        is inserted, or `-1` for no splice
    /// @param senderCompIdAscii    `49=` value bytes (US-ASCII text)
    /// @param senderCompIdOffset   start offset within `senderCompIdAscii`
    /// @param senderCompIdLength   valid bytes in `senderCompIdAscii`
    /// @param targetCompIdAscii    `56=` value bytes (US-ASCII text)
    /// @param targetCompIdOffset   start offset within `targetCompIdAscii`
    /// @param targetCompIdLength   valid bytes in `targetCompIdAscii`
    /// @param seqNum          message sequence number for `34=`
    /// @param sendingTimeEpochMillis  `52=` epoch millis (UTC); rendered as
    ///                                `YYYYMMDD-HH:MM:SS.sss`
    /// @return total framed length in bytes
    public int frame(final byte[] pluginBody, final int bodyOffset, final int bodyLength,
                     final byte[] mdReqIdAscii, final int mdReqIdOffset, final int mdReqIdLength,
                     final int spliceOffset,
                     final byte[] senderCompIdAscii,
                     final int senderCompIdOffset, final int senderCompIdLength,
                     final byte[] targetCompIdAscii,
                     final int targetCompIdOffset, final int targetCompIdLength,
                     final int seqNum, final long sendingTimeEpochMillis) {
        return frame(pluginBody, bodyOffset, bodyLength,
                mdReqIdAscii, mdReqIdOffset, mdReqIdLength, spliceOffset,
                senderCompIdAscii, senderCompIdOffset, senderCompIdLength,
                targetCompIdAscii, targetCompIdOffset, targetCompIdLength,
                BEGIN_STRING, NO_APPL_VER_ID, 0, NO_APPL_VER_ID.length,
                seqNum, sendingTimeEpochMillis);
    }

    /// T-0034 / ADR-034 — assembles a fully-framed message for an arbitrary
    /// FIX dialect and returns its length. After return, [#buffer],
    /// [#frameOffset], [#frameLength] describe the wire bytes ready for
    /// [uk.co.real_logic.artio.session.Session#trySend(org.agrona.DirectBuffer, int, int, int, long)].
    ///
    /// The `beginStringPrefix` selects the `BeginString (8)` field
    /// (`8=FIX.4.4` / `8=FIXT.1.1`); when `applVerIdLength > 0` a
    /// `1128=<applVerId><SOH>` field is injected into the header immediately
    /// after the `56=` field (the FIXT.1.1 / FIX 5.0 SP2 application-version
    /// tag). When `applVerIdLength == 0` no `1128` is emitted, reproducing the
    /// FIX 4.4 wire shape exactly.
    ///
    /// @param pluginBody      plugin-emitted body bytes; MUST start with
    ///                        `35=<MsgType><SOH>`
    /// @param bodyOffset      start offset within `pluginBody`
    /// @param bodyLength      number of valid bytes in `pluginBody`
    /// @param mdReqIdAscii    subscriber's `MDReqID` bytes (US-ASCII);
    ///                        ignored when `spliceOffset < 0`
    /// @param mdReqIdOffset   start offset within `mdReqIdAscii`
    /// @param mdReqIdLength   valid bytes in `mdReqIdAscii`
    /// @param spliceOffset    body-relative offset where `262=<mdReqId><SOH>`
    ///                        is inserted, or `-1` for no splice
    /// @param senderCompIdAscii    `49=` value bytes (US-ASCII text)
    /// @param senderCompIdOffset   start offset within `senderCompIdAscii`
    /// @param senderCompIdLength   valid bytes in `senderCompIdAscii`
    /// @param targetCompIdAscii    `56=` value bytes (US-ASCII text)
    /// @param targetCompIdOffset   start offset within `targetCompIdAscii`
    /// @param targetCompIdLength   valid bytes in `targetCompIdAscii`
    /// @param beginStringPrefix    pre-encoded `BeginString (8)` field bytes
    ///                             (e.g. `"8=FIX.4.4"` / `"8=FIXT.1.1"`),
    ///                             without the trailing `SOH`
    /// @param applVerIdAscii  `ApplVerID (1128)` value bytes; injected after
    ///                        `56=` when `applVerIdLength > 0`
    /// @param applVerIdOffset start offset within `applVerIdAscii`
    /// @param applVerIdLength valid bytes in `applVerIdAscii`; `0` suppresses
    ///                        the `1128` field
    /// @param seqNum          message sequence number for `34=`
    /// @param sendingTimeEpochMillis  `52=` epoch millis (UTC); rendered as
    ///                                `YYYYMMDD-HH:MM:SS.sss`
    /// @return total framed length in bytes
    public int frame(final byte[] pluginBody, final int bodyOffset, final int bodyLength,
                     final byte[] mdReqIdAscii, final int mdReqIdOffset, final int mdReqIdLength,
                     final int spliceOffset,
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

        // 34=<seqNum><SOH> — in-place ASCII encode via Agrona's putIntAscii.
        buffer.putBytes(pos, SEQ_NUM_PREFIX);
        pos += SEQ_NUM_PREFIX.length;
        pos += ascii.putIntAscii(pos, seqNum);
        buffer.putByte(pos++, SOH);

        // 49=<senderCompId><SOH> — bulk putBytes of pre-encoded ASCII bytes
        // cached on SubscriberSnapshot per T-0126 tuning tip 2 (replaces the
        // per-char `CharSequence.charAt` loop that triggered UTF-16 lookups
        // on Java 9+ compact Strings).
        buffer.putBytes(pos, SENDER_COMP_PREFIX);
        pos += SENDER_COMP_PREFIX.length;
        buffer.putBytes(pos, senderCompIdAscii, senderCompIdOffset, senderCompIdLength);
        pos += senderCompIdLength;
        buffer.putByte(pos++, SOH);

        // 52=<sendingTime><SOH> — QFJ's serializer emits 52 before 56, so
        // the framer mirrors that ordering for wire-byte parity (see
        // ArtioQfjFieldParityTest).
        buffer.putBytes(pos, SENDING_TIME_PREFIX);
        pos += SENDING_TIME_PREFIX.length;
        final int timestampLen = timestampEncoder.encode(sendingTimeEpochMillis);
        buffer.putBytes(pos, timestampEncoder.buffer(), 0, timestampLen);
        pos += timestampLen;
        buffer.putByte(pos++, SOH);

        // 56=<targetCompId><SOH> — same bulk putBytes treatment.
        buffer.putBytes(pos, TARGET_COMP_PREFIX);
        pos += TARGET_COMP_PREFIX.length;
        buffer.putBytes(pos, targetCompIdAscii, targetCompIdOffset, targetCompIdLength);
        pos += targetCompIdLength;
        buffer.putByte(pos++, SOH);

        // T-0034 / ADR-034: 1128=<applVerId><SOH> — the FIXT.1.1 / FIX 5.0 SP2
        // application-version tag. Injected after 56= for FIXT dialects;
        // suppressed (zero-length) for FIX 4.4 so the wire shape is unchanged.
        if (applVerIdLength > 0) {
            buffer.putBytes(pos, APPL_VER_ID_PREFIX);
            pos += APPL_VER_ID_PREFIX.length;
            buffer.putBytes(pos, applVerIdAscii, applVerIdOffset, applVerIdLength);
            pos += applVerIdLength;
            buffer.putByte(pos++, SOH);
        }

        // Plugin body after the stripped `35=<MsgType><SOH>` prefix,
        // with `262=<mdReqId><SOH>` spliced at `spliceOffset` (if any).
        pos = writePluginBodyWithSplice(pos, pluginBody, bodyOffset, bodyLength,
                msgTypePrefixLen, mdReqIdAscii, mdReqIdOffset, mdReqIdLength, spliceOffset);

        final int bodyEnd = pos;
        final int bodyLen = bodyEnd - bodyStart;

        // Build header in reverse so 9=<bodyLen><SOH> lands flush against
        // the body. Header width depends on the digit count of bodyLen.
        final int bodyLenDigits = digitCount(bodyLen);
        final int headerLen = beginStringPrefix.length + 1 + BODY_LENGTH_PREFIX.length + bodyLenDigits + 1;
        final int headerStart = bodyStart - headerLen;
        if (headerStart < 0) {
            throw new IllegalStateException(
                    "HEADER_RESERVE too small for bodyLen=" + bodyLen);
        }

        int hp = headerStart;
        buffer.putBytes(hp, beginStringPrefix);
        hp += beginStringPrefix.length;
        buffer.putByte(hp++, SOH);
        buffer.putBytes(hp, BODY_LENGTH_PREFIX);
        hp += BODY_LENGTH_PREFIX.length;
        hp += ascii.putIntAscii(hp, bodyLen);
        buffer.putByte(hp++, SOH);
        assert hp == bodyStart;

        // Checksum is sum of every byte from headerStart..bodyEnd, mod 256.
        final int checksum = computeChecksum(buffer, headerStart, bodyEnd);
        if (bodyEnd + TRAILER_LENGTH > capacity) {
            throw new IllegalStateException("frame buffer overflow");
        }
        buffer.putBytes(bodyEnd, CHECKSUM_PREFIX);
        int cp = bodyEnd + CHECKSUM_PREFIX.length;
        buffer.putByte(cp++, (byte) ('0' + (checksum / 100) % 10));
        buffer.putByte(cp++, (byte) ('0' + (checksum / 10) % 10));
        buffer.putByte(cp++, (byte) ('0' + checksum % 10));
        buffer.putByte(cp++, SOH);
        assert cp == bodyEnd + TRAILER_LENGTH;

        frameStart = headerStart;
        frameLength = headerLen + bodyLen + TRAILER_LENGTH;
        return frameLength;
    }

    /// Backing buffer of the most recently framed message.
    ///
    /// @return the buffer holding the most recently framed message
    public MutableDirectBuffer buffer() { return buffer; }

    /// Start offset within [#buffer] of the most recently framed message.
    ///
    /// @return the start offset of the most recently framed message
    public int frameOffset() { return frameStart; }

    /// Length in bytes of the most recently framed message.
    ///
    /// @return the length in bytes of the most recently framed message
    public int frameLength() { return frameLength; }

    private int writePluginBodyWithSplice(final int posIn, final byte[] pluginBody,
                                          final int bodyOffset, final int bodyLength,
                                          final int msgTypePrefixLen,
                                          final byte[] mdReqIdAscii, final int mdReqIdOffset,
                                          final int mdReqIdLength, final int spliceOffset) {
        int pos = posIn;
        final int srcStart = bodyOffset + msgTypePrefixLen;
        final int srcEnd = bodyOffset + bodyLength;
        if (spliceOffset < 0) {
            final int n = srcEnd - srcStart;
            buffer.putBytes(pos, pluginBody, srcStart, n);
            return pos + n;
        }
        final int spliceAbsolute = bodyOffset + spliceOffset;
        // Pre-splice segment (between stripped MsgType prefix and splice point).
        if (spliceAbsolute > srcStart) {
            final int n = spliceAbsolute - srcStart;
            buffer.putBytes(pos, pluginBody, srcStart, n);
            pos += n;
        }
        // 262=<mdReqId><SOH>
        buffer.putBytes(pos, MD_REQ_ID_PREFIX);
        pos += MD_REQ_ID_PREFIX.length;
        buffer.putBytes(pos, mdReqIdAscii, mdReqIdOffset, mdReqIdLength);
        pos += mdReqIdLength;
        buffer.putByte(pos++, SOH);
        // Post-splice remainder.
        if (srcEnd > spliceAbsolute) {
            final int n = srcEnd - spliceAbsolute;
            buffer.putBytes(pos, pluginBody, spliceAbsolute, n);
            pos += n;
        }
        return pos;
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
