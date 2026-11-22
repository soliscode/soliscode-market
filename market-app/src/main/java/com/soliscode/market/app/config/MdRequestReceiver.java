/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;

import uk.co.real_logic.artio.session.Session;

/// T-0121 — narrow callback interface that [MdArtioSessionHandler] uses to
/// dispatch a decoded `35=V MarketDataRequest`. Decouples the Artio-side
/// session handler from the
/// [com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge] which still
/// uses QFJ `SessionID`. Once Step 3 of T-0121 rewires the bridge against
/// Artio's [Session], the bridge itself implements this interface and the
/// placeholder [LoggingMdRequestReceiver] is retired.
///
/// All `byte[]` parameters carry US-ASCII bytes copied out of the inbound
/// FIX frame; callers must NOT retain references after the call returns
/// — the caller (the OTF decoder) may reuse the arrays.
public interface MdRequestReceiver {

    /// Subscribe to market data for a symbol (`SubscriptionRequestType=1`).
    ///
    /// @param session       the acquired Artio session
    /// @param symbolAscii   `Symbol (55)` bytes (US-ASCII)
    /// @param symbolLength  valid bytes in `symbolAscii`
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    /// @param incremental   `true` if `MDUpdateType (265) == 1` (incremental refresh)
    /// @param noRelatedSym  decoded `NoRelatedSym (146)` value; `0` when
    ///                      the field was absent from the inbound message.
    ///                      The adapter applies the configured
    ///                      `maxSymbolsPerRequest` limit against this
    ///                      value when non-zero
    /// @return `true` if accepted; `false` if rejected and a reject was sent
    boolean onSubscribe(Session session,
                        byte[] symbolAscii, int symbolLength,
                        byte[] mdReqIdAscii, int mdReqIdLength,
                        boolean incremental, int noRelatedSym);

    /// Subscribe, with the request's `MDEntryType (269)` list (T-0216). The default ignores
    /// the list and delegates to the seven-argument form.
    ///
    /// @param session       the acquired Artio session
    /// @param symbolAscii   `Symbol (55)` bytes (US-ASCII)
    /// @param symbolLength  valid bytes in `symbolAscii`
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    /// @param incremental   `true` if `MDUpdateType (265) == 1`
    /// @param noRelatedSym  decoded `NoRelatedSym (146)` value, `0` when absent
    /// @param entryTypes    the listed entry types, a
    ///                      [com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes] bit set
    /// @return `true` if accepted; `false` if rejected and a reject was sent
    default boolean onSubscribe(final Session session,
                                final byte[] symbolAscii, final int symbolLength,
                                final byte[] mdReqIdAscii, final int mdReqIdLength,
                                final boolean incremental, final int noRelatedSym,
                                final int entryTypes) {
        return onSubscribe(session, symbolAscii, symbolLength, mdReqIdAscii, mdReqIdLength,
                incremental, noRelatedSym);
    }

    /// T-0231 — subscribe for a request that names several symbols. The request is one unit: it
    /// is served for every symbol or rejected whole, with one reject. The default serves the
    /// symbols one at a time, which is not all-or-nothing; the production adapter overrides it.
    ///
    /// @param session       the acquired Artio session
    /// @param symbols       the request's `Symbol (55)` values, in request order
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    /// @param incremental   `true` if `MDUpdateType (265) == 1`
    /// @param noRelatedSym  decoded `NoRelatedSym (146)` value, `0` when absent
    /// @param entryTypes    the listed entry types, a
    ///                      [com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes] bit set
    /// @return `true` if every symbol was subscribed; `false` if a reject was sent
    default boolean onSubscribeAll(final Session session, final String[] symbols,
                                   final byte[] mdReqIdAscii, final int mdReqIdLength,
                                   final boolean incremental, final int noRelatedSym,
                                   final int entryTypes) {
        boolean all = true;
        for (final String symbol : symbols) {
            byte[] ascii = symbol.getBytes(StandardCharsets.US_ASCII);
            all &= onSubscribe(session, ascii, ascii.length, mdReqIdAscii, mdReqIdLength,
                    incremental, noRelatedSym, entryTypes);
        }
        return all;
    }

    /// T-0231 — unsubscribe for a request that names several symbols: each is unsubscribed.
    ///
    /// @param session       the acquired Artio session
    /// @param symbols       the request's `Symbol (55)` values
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    default void onUnsubscribeAll(final Session session, final String[] symbols,
                                  final byte[] mdReqIdAscii, final int mdReqIdLength) {
        for (final String symbol : symbols) {
            byte[] ascii = symbol.getBytes(StandardCharsets.US_ASCII);
            onUnsubscribe(session, ascii, ascii.length, mdReqIdAscii, mdReqIdLength);
        }
    }

    /// T-0231 — a request the venue cannot serve for a reason found while decoding it: it names
    /// more symbols than the venue reads from one request, or it is a replay request naming
    /// more than one instrument. The default does nothing; the production adapter answers with
    /// a `MarketDataRequestReject (35=Y)`.
    ///
    /// @param session       the acquired Artio session
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    /// @param tooManySymbols `true` if the cause is the number of symbols (a limit)
    /// @param text          the reason, for `Text (58)`
    default void onUnservableRequest(final Session session,
                                     final byte[] mdReqIdAscii, final int mdReqIdLength,
                                     final boolean tooManySymbols, final String text) {
    }

    /// Feature 041 RD-4 — a request naming an instrument by `SecurityID (48)` and
    /// `SecurityIDSource (22)` that the venue cannot resolve: the pair is unknown, or it and the
    /// entry's `Symbol (55)` name different instruments (`unknownInstrument`), or one of the two
    /// tags is given without the other. The default does nothing; the production adapter answers
    /// with a `MarketDataRequestReject (35=Y)`.
    ///
    /// @param session           the acquired Artio session
    /// @param mdReqIdAscii      `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength     valid bytes in `mdReqIdAscii`
    /// @param unknownInstrument `true` for an unknown or mismatched instrument (the unknown-symbol
    ///                          reason), `false` for a malformed pair
    /// @param text              the reason, for `Text (58)`
    default void onInstrumentRefused(final Session session,
                                     final byte[] mdReqIdAscii, final int mdReqIdLength,
                                     final boolean unknownInstrument, final String text) {
    }

    /// Unsubscribe (`SubscriptionRequestType=2`).
    ///
    /// @param session       the acquired Artio session
    /// @param symbolAscii   `Symbol (55)` bytes (US-ASCII)
    /// @param symbolLength  valid bytes in `symbolAscii`
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    void onUnsubscribe(Session session,
                       byte[] symbolAscii, int symbolLength,
                       byte[] mdReqIdAscii, int mdReqIdLength);

    /// T-0169 — REPLAY recovery request (`SubscriptionRequestType=1` carrying an
    /// `ApplBegSeqNo (1182)` / `ApplEndSeqNo (1183)` range). The client detected a
    /// sequence gap and asks the venue to re-stream the missed `[fromSeq,toSeq]`
    /// incrementals. Routed to the replay engine, which streams the retained
    /// `35=X` in `RptSeq` order or falls back to a fresh snapshot when aged out.
    ///
    /// @param session       the acquired Artio session
    /// @param symbolAscii   `Symbol (55)` bytes (US-ASCII)
    /// @param symbolLength  valid bytes in `symbolAscii`
    /// @param mdReqIdAscii  `MDReqID (262)` bytes (US-ASCII)
    /// @param mdReqIdLength valid bytes in `mdReqIdAscii`
    /// @param fromSeq       `ApplBegSeqNo (1182)` — first `RptSeq` of the range
    /// @param toSeq         `ApplEndSeqNo (1183)` — last `RptSeq` of the range
    void onReplayRequest(Session session,
                         byte[] symbolAscii, int symbolLength,
                         byte[] mdReqIdAscii, int mdReqIdLength,
                         long fromSeq, long toSeq);

    /// T-0175 — FIX 5.0 REPLAY recovery request via `ApplicationMessageRequest
    /// (35=BW)` (the FIXT.1.1 carrier; counterpart of [#onReplayRequest]'s `35=V`
    /// range). The venue dialect carries `Symbol (55)` (the instrument),
    /// `ApplBegSeqNum (1182)` / `ApplEndSeqNum (1183)` (the `RptSeq` range), and
    /// `ApplReqID (1346)` (echoed on the `35=BX` `ApplicationMessageRequestAck`).
    /// Routes to the same replay engine as [#onReplayRequest]; the implementor
    /// emits the `35=BX` ack and re-streams the retained `35=X`.
    ///
    /// Default is a no-op so non-Artio / logging receivers need not implement it.
    ///
    /// @param session        the acquired Artio session
    /// @param symbolAscii    `Symbol (55)` bytes (US-ASCII)
    /// @param symbolLength   valid bytes in `symbolAscii`
    /// @param applReqIdAscii `ApplReqID (1346)` bytes (US-ASCII)
    /// @param applReqIdLength valid bytes in `applReqIdAscii`
    /// @param fromSeq        `ApplBegSeqNum (1182)` — first `RptSeq` of the range
    /// @param toSeq          `ApplEndSeqNum (1183)` — last `RptSeq` of the range
    default void onApplicationMessageRequest(final Session session,
                                             final byte[] symbolAscii, final int symbolLength,
                                             final byte[] applReqIdAscii, final int applReqIdLength,
                                             final long fromSeq, final long toSeq) {
        // No-op by default.
    }

    /// Session disconnect — drop all subscriptions for the session.
    ///
    /// @param session the disconnecting session
    void onSessionDisconnect(Session session);
}
