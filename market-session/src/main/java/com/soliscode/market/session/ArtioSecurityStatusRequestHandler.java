/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.session.artiogen.decoder.SecurityStatusRequestDecoder;

/// Artio sibling of the QFJ {@code SecurityStatusRequestHandler} — handles inbound
/// `SecurityStatusRequest (35=e)` from order-entry participant sessions
/// without depending on QuickFIX/J. Package-private new-class sibling
/// per `docs/tech-design/artio-migration/session-coexistence-shim.md`
/// §3.1; no production bean wiring during T-0133 (the QFJ
/// {@code SecurityStatusRequestHandler} remains the live dispatch handler
/// until T-0129's acceptor flip).
///
/// **Subscription semantics** (same as the QFJ-side handler):
///   - `SubscriptionRequestType=0` (snapshot): replies with a single
///     `35=f` for the requested instrument; opt-out state is unchanged.
///   - `SubscriptionRequestType=1` (snapshot + updates): clears the
///     session's opt-out flag and sends a one-shot `35=f` snapshot.
///   - `SubscriptionRequestType=2` (unsubscribe): sets the opt-out flag.
///     No `35=f` reply.
///
/// **Input shape.** Takes the populated
/// [SecurityStatusRequestDecoder]. The future `ArtioSessionHandler.onMessage`
/// will run the decoder over the inbound buffer and hand it here —
/// mirroring how QFJ's `Application.fromApp` hands a parsed
/// [QuickFIX/J Message].
public final class ArtioSecurityStatusRequestHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioSecurityStatusRequestHandler.class);

    /// SubscriptionRequestType FIX-char codes (mirrors
    /// `QuickFIX/J field.SubscriptionRequestType.{SNAPSHOT,SNAPSHOT_UPDATES,
    /// DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST}`).
    private static final char SNAPSHOT = '0';
    private static final char SNAPSHOT_UPDATES = '1';
    private static final char DISABLE_SUBSCRIPTION = '2';

    private final ArtioSecurityStatusBroadcaster broadcaster;
    private final SessionTradingStateCache stateCache;
    private final InstrumentService instrumentService;

    /// Constructs the handler.
    ///
    /// @param broadcasterArg       per-session opt-out + snapshot send target
    /// @param stateCacheArg        source of the current trading state
    /// @param instrumentServiceArg symbol → instrumentId resolver
    public ArtioSecurityStatusRequestHandler(
            final ArtioSecurityStatusBroadcaster broadcasterArg,
            final SessionTradingStateCache stateCacheArg,
            final InstrumentService instrumentServiceArg) {
        this.broadcaster = broadcasterArg;
        this.stateCache = stateCacheArg;
        this.instrumentService = instrumentServiceArg;
    }

    /// Processes a single decoded `SecurityStatusRequest` from the
    /// participant. Returns silently if the message references an
    /// unknown symbol — the broadcaster's silent-when-disabled posture
    /// (Rule R-05) extends to malformed subscription requests at this
    /// layer.
    ///
    /// **Required-fields gate.** Artio strict decoders enforce
    /// required-field presence at decode time, so any
    /// `SecurityStatusRequest` reaching here is guaranteed to have
    /// `SubscriptionRequestType (263)` (the field is `required="Y"` in
    /// the FIX 4.4 dictionary). The QFJ-side handler's
    /// `isSetField(SubscriptionRequestType.FIELD)` guard is therefore
    /// redundant on the Artio path but kept here as a defence in depth.
    ///
    /// @param decoder   the decoded `SecurityStatusRequest (35=e)`
    /// @param sessionId target session (string projection)
    void onSecurityStatusRequest(final SecurityStatusRequestDecoder decoder, final String sessionId) {
        final char subscriptionRequestType = decoder.subscriptionRequestType();

        switch (subscriptionRequestType) {
            case SNAPSHOT -> snapshot(decoder, sessionId);
            case SNAPSHOT_UPDATES -> {
                broadcaster.setOptOut(sessionId, false);
                snapshot(decoder, sessionId);
            }
            case DISABLE_SUBSCRIPTION -> broadcaster.setOptOut(sessionId, true);
            default -> LOG.debug("35=e ignored — unknown SubscriptionRequestType={} sessionId={}",
                    subscriptionRequestType, sessionId);
        }
    }

    private void snapshot(final SecurityStatusRequestDecoder decoder, final String sessionId) {
        // Symbol is required="Y" in the FIX 4.4 dictionary, so the
        // strict decoder rejects missing-Symbol inbound bytes before
        // reaching this method.
        final String symbol = decoder.symbolAsString();
        final int instrumentId = instrumentService.resolveInstrumentId(symbol);
        if (instrumentId < 0) {
            return;
        }
        final TradingState state = stateCache.getState(instrumentId);
        broadcaster.sendSnapshotTo(sessionId, instrumentId, state);
    }
}
