package com.soliscode.market.marketdata;

/// Splices the per-subscriber `262=<mdReqId><SOH>` into a plugin-emitted FIX body
/// and strips the leading `35=<MsgType><SOH>` prefix, producing the bytes that
/// `PreEncodedRawIncrementalRefreshMessage` / `PreEncodedRawSnapshotMessage`
/// hand to QFJ via `calculateString`.
///
/// The plugin SPI body bytes begin with `35=<MsgType><SOH>` (so the plugin's
/// own `frameForSession` can find the MsgType end via SOH scan). QFJ, however,
/// writes `35=<MsgType><SOH>` itself as part of the standard FIX header before
/// invoking `calculateString` — so the assembler MUST strip that prefix to
/// avoid emitting `35=` twice on the wire.
///
/// **Splice semantics** (per
/// `substrate-refactor-design.md §2.3` and §3.3):
///
///   - `spliceOffset >= 0`: write `body[prefixLen..spliceOffset]` →
///     `262=<mdReqId><SOH>` → `body[spliceOffset..bodyLength]`. For the
///     `fix.4.4.standard` plugin, `spliceOffset` equals the MsgType-prefix
///     length, so the "between-prefix-and-splice" segment is zero bytes and
///     the assembler writes `262=<mdReqId><SOH>` immediately after stripping
///     `35=`. The mechanism still works correctly if a future plugin reserves
///     pre-262 bytes (e.g., a dialect with a mandatory pre-`MDReqID` header
///     tag).
///   - `spliceOffset == -1`: no-splice path. Write `body[prefixLen..bodyLength]`
///     verbatim, no `262=` inserted. Used for message types that do not carry
///     `MDReqID` (`35=h`) or that embed `MDReqID` inline (`35=Y`-style rejects).
///
/// **Allocation profile.** The instance holds a single pre-allocated `char[]`
/// sized at construction. `buildBody` overwrites the buffer in place; no
/// allocation per call. The byte→char copy is a 1-to-1 cast under ISO-8859-1
/// (default FIX charset), correctness-equivalent per
/// `CharsetSupport.isStringEquivalent()`.
///
/// **Thread safety**: not thread-safe; owned by a single `IoThread`.
final class PreEncodedRawBodyAssembler {

    private static final char SOH = '';
    private static final byte SOH_BYTE = 0x01;

    private final char[] buf;
    private int bufLen;

    PreEncodedRawBodyAssembler(final int capacity) {
        this.buf = new char[capacity];
    }

    /// Assembles the spliced body into the internal buffer. After return,
    /// `appendTo(StringBuilder)` writes the assembled bytes.
    ///
    /// `mdReqId` is taken as a pre-encoded ASCII byte slice (matching
    /// `SubscriberSnapshot.mdReqId()`) to avoid per-send `String` allocation on
    /// the writer thread.
    ///
    /// @param mdReqId       subscriber's MDReqID bytes; ignored when
    ///                      `spliceOffset < 0`
    /// @param mdReqIdOffset start offset within `mdReqId`
    /// @param mdReqIdLength number of valid bytes in `mdReqId`
    /// @param body          plugin-emitted body bytes; MUST start with
    ///                      `35=<MsgType><SOH>`
    /// @param bodyOffset    start offset within `body`
    /// @param bodyLength    number of valid bytes in `body` starting at
    ///                      `bodyOffset`
    /// @param spliceOffset  offset within the body slice (relative to
    ///                      `bodyOffset`) where `262=<mdReqId><SOH>` should be
    ///                      inserted, or `-1` for the no-splice path
    void buildBody(final byte[] mdReqId, final int mdReqIdOffset, final int mdReqIdLength,
                   final byte[] body, final int bodyOffset, final int bodyLength,
                   final int spliceOffset) {
        final int prefixLen = findMsgTypePrefixLength(body, bodyOffset, bodyLength);
        int pos = 0;

        if (spliceOffset < 0) {
            pos = copyBytes(buf, pos, body, bodyOffset + prefixLen, bodyLength - prefixLen);
            bufLen = pos;
            return;
        }

        // Pre-262 segment: between the stripped MsgType prefix and the splice
        // point. Typically zero bytes for fix.4.4.standard.
        final int preBytes = spliceOffset - prefixLen;
        if (preBytes > 0) {
            pos = copyBytes(buf, pos, body, bodyOffset + prefixLen, preBytes);
        }

        // 262=<mdReqId><SOH>
        buf[pos++] = '2';
        buf[pos++] = '6';
        buf[pos++] = '2';
        buf[pos++] = '=';
        pos = copyBytes(buf, pos, mdReqId, mdReqIdOffset, mdReqIdLength);
        buf[pos++] = SOH;

        // Post-splice remainder.
        final int postBytes = bodyLength - spliceOffset;
        pos = copyBytes(buf, pos, body, bodyOffset + spliceOffset, postBytes);

        bufLen = pos;
    }

    /// Appends the most recently assembled body to QFJ's serialization buffer.
    void appendTo(final StringBuilder buffer) {
        buffer.append(buf, 0, bufLen);
    }

    /// Test-only access to the assembled length.
    int assembledLength() {
        return bufLen;
    }

    /// Scans for the first SOH terminating the `35=<MsgType>` prefix and
    /// returns the prefix's total byte length (including the SOH).
    private static int findMsgTypePrefixLength(final byte[] body, final int bodyOffset, final int bodyLength) {
        final int end = bodyOffset + bodyLength;
        for (int i = bodyOffset; i < end; i++) {
            if (body[i] == SOH_BYTE) {
                return i - bodyOffset + 1;
            }
        }
        throw new IllegalStateException(
                "Plugin body must begin with `35=<MsgType><SOH>` — no SOH found");
    }

    private static int copyBytes(final char[] dest, final int destPosIn,
                                 final byte[] src, final int srcOffset, final int length) {
        int destPos = destPosIn;
        for (int i = 0; i < length; i++) {
            dest[destPos++] = (char) (src[srcOffset + i] & 0xFF);
        }
        return destPos;
    }
}
