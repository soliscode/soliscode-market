package com.soliscode.market.app.config;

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

    /// Session disconnect — drop all subscriptions for the session.
    ///
    /// @param session the disconnecting session
    void onSessionDisconnect(Session session);
}
