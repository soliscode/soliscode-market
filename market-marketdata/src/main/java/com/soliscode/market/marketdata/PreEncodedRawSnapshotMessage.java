package com.soliscode.market.marketdata;

import quickfix.fix44.MarketDataSnapshotFullRefresh;

/// Pre-encoded `35=W MarketDataSnapshotFullRefresh` that consumes plugin-emitted
/// FIX body bytes plus a splice offset, writing the bytes to QFJ's serialization
/// buffer with `262=<mdReqId><SOH>` spliced in at the offset.
///
/// Sibling of [PreEncodedRawIncrementalRefreshMessage] for the snapshot path
/// (`substrate-refactor-design.md §3`). The two classes exist (rather than a
/// single generic one) because QFJ dispatches on the typed parent
/// `MarketDataSnapshotFullRefresh` / `MarketDataIncrementalRefresh` to locate
/// the dialect's MsgType and to apply the correct standard-header layout.
///
/// **Thread safety**: not thread-safe; owned by the `IoThread` that drives
/// delivery.
public final class PreEncodedRawSnapshotMessage extends MarketDataSnapshotFullRefresh {

    private final PreEncodedRawBodyAssembler assembler;

    /// Creates a message with an internal buffer of the given capacity in chars.
    ///
    /// @param capacity maximum assembled body length (in chars)
    public PreEncodedRawSnapshotMessage(final int capacity) {
        this.assembler = new PreEncodedRawBodyAssembler(capacity);
    }

    /// Assembles the body bytes for one delivery.
    ///
    /// @param mdReqId       subscriber's MDReqID bytes (pre-encoded ASCII);
    ///                      ignored when `spliceOffset < 0`
    /// @param mdReqIdOffset start offset within `mdReqId`
    /// @param mdReqIdLength number of valid bytes
    /// @param body          plugin-emitted body bytes; MUST start with
    ///                      `35=W<SOH>`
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
