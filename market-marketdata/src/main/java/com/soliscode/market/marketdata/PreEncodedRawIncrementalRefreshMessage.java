package com.soliscode.market.marketdata;

import quickfix.fix44.MarketDataIncrementalRefresh;

/// Pre-encoded `35=X MarketDataIncrementalRefresh` that consumes plugin-emitted
/// FIX body bytes plus a splice offset, writing the bytes to QFJ's serialization
/// buffer with `262=<mdReqId><SOH>` spliced in at the offset (the substrate's
/// MDReqID injection mechanism — `substrate-refactor-design.md §3`).
///
/// The plugin's body bytes start with `35=<MsgType><SOH>`; the assembler strips
/// that prefix before writing to `calculateString` because QFJ writes
/// `35=<MsgType>` itself in the standard FIX header position. The MDReqID is
/// substrate-injected, not plugin-emitted, so each fan-out subscriber receives
/// the same plugin body re-spliced with their own MDReqID.
///
/// One instance is pre-allocated per `IoThread`; `buildBody` is called before
/// each `Session.sendToTarget`. Because the instance is reused, callers MUST
/// NOT retain a reference across calls — capture `message.toString()` if a
/// snapshot is needed.
///
/// **Thread safety**: not thread-safe; owned by the `IoThread` that drives
/// delivery.
public final class PreEncodedRawIncrementalRefreshMessage extends MarketDataIncrementalRefresh {

    private final PreEncodedRawBodyAssembler assembler;

    /// Creates a message with an internal buffer of the given capacity in chars.
    ///
    /// @param capacity maximum assembled body length (in chars / single-byte
    ///                 ISO-8859-1 characters)
    public PreEncodedRawIncrementalRefreshMessage(final int capacity) {
        this.assembler = new PreEncodedRawBodyAssembler(capacity);
    }

    /// Assembles the body bytes for one delivery.
    ///
    /// @param mdReqId       subscriber's MDReqID bytes (pre-encoded ASCII);
    ///                      ignored when `spliceOffset < 0`
    /// @param mdReqIdOffset start offset within `mdReqId`
    /// @param mdReqIdLength number of valid bytes
    /// @param body          plugin-emitted body bytes; MUST start with
    ///                      `35=X<SOH>`
    /// @param bodyOffset    start offset within `body`
    /// @param bodyLength    number of valid bytes
    /// @param spliceOffset  body-relative offset where `262=<mdReqId><SOH>` is
    ///                      spliced, or `-1` for the no-splice path
    public void buildBody(final byte[] mdReqId, final int mdReqIdOffset, final int mdReqIdLength,
                          final byte[] body, final int bodyOffset, final int bodyLength,
                          final int spliceOffset) {
        assembler.buildBody(mdReqId, mdReqIdOffset, mdReqIdLength,
                body, bodyOffset, bodyLength, spliceOffset);
    }

    @Override
    protected void calculateString(final StringBuilder buffer,
                                   final int[] preFields, final int[] postFields) {
        assembler.appendTo(buffer);
    }
}
