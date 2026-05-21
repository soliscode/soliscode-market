package com.soliscode.market.marketdata;

import quickfix.fix44.TradingSessionStatus;

/// Pre-encoded `35=h TradingSessionStatus` that consumes plugin-emitted
/// FIX body bytes and writes them to QFJ's serialization buffer. Sibling
/// of [PreEncodedRawSecurityStatusMessage] for the venue-wide
/// system-event path (T-0117).
///
/// `TradingSessionStatus` does **not** carry `262 (MDReqID)` on the wire
/// — it is a broadcast message — so this class always takes the
/// no-splice path through [PreEncodedRawBodyAssembler]
/// (`spliceOffset = -1`). The `buildBody` signature still accepts an
/// `mdReqId` array for shape parity with the sibling classes, but the
/// value is ignored.
///
/// **Thread safety**: not thread-safe; owned by the `MdFixWriter` that
/// drives delivery.
public final class PreEncodedRawTradingSessionStatusMessage extends TradingSessionStatus {

    private final PreEncodedRawBodyAssembler assembler;

    /// Creates a message with an internal buffer of the given capacity in chars.
    ///
    /// @param capacity maximum assembled body length (in chars)
    public PreEncodedRawTradingSessionStatusMessage(final int capacity) {
        this.assembler = new PreEncodedRawBodyAssembler(capacity);
    }

    /// Assembles the body bytes for one delivery. `mdReqId*` and
    /// `spliceOffset` parameters are accepted for shape parity with the
    /// sibling typed messages but are ignored — `35=h` carries no
    /// `MDReqID`; this always invokes the assembler's no-splice path.
    ///
    /// @param mdReqId       ignored
    /// @param mdReqIdOffset ignored
    /// @param mdReqIdLength ignored
    /// @param body          plugin-emitted body bytes; MUST start with `35=h<SOH>`
    /// @param bodyOffset    start offset within `body`
    /// @param bodyLength    number of valid bytes
    /// @param spliceOffset  ignored (forced to `-1`)
    public void buildBody(final byte[] mdReqId, final int mdReqIdOffset, final int mdReqIdLength,
                          final byte[] body, final int bodyOffset, final int bodyLength,
                          final int spliceOffset) {
        assembler.buildBody(mdReqId, mdReqIdOffset, mdReqIdLength,
                body, bodyOffset, bodyLength, /*spliceOffset=*/ -1);
    }

    @Override
    protected void calculateString(final StringBuilder buffer,
                                   final int[] preFields, final int[] postFields) {
        assembler.appendTo(buffer);
    }
}
