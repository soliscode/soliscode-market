package com.soliscode.market.session;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.TradingState;

import quickfix.FieldNotFound;
import quickfix.Message;
import quickfix.SessionID;
import quickfix.field.SubscriptionRequestType;
import quickfix.field.Symbol;

/// T-0035 — handler for inbound `SecurityStatusRequest (35=e)` from
/// order-entry participant sessions. Updates per-session opt-out state on
/// [SecurityStatusBroadcaster] and (for snapshot requests) sends a one-shot
/// `35=f` reply reflecting the current cached state.
///
/// **Subscription semantics** (US-equities convention, locked in T-0035 §2 #1):
///   - `SubscriptionRequestType=0` (snapshot): replies with a single
///     `35=f` for the requested instrument; opt-out state is unchanged.
///   - `SubscriptionRequestType=1` (snapshot + updates): clears the
///     session's opt-out flag and sends a one-shot `35=f` snapshot.
///   - `SubscriptionRequestType=2` (unsubscribe): sets the opt-out flag.
///     No `35=f` reply.
///
/// Sessions are subscribed by default — they start receiving 35=f
/// broadcasts on logon without needing to send a `35=e =1`. The
/// subscription request mechanism is documented opt-out, not opt-in.
public final class SecurityStatusRequestHandler {

    private static final Logger log = LoggerFactory.getLogger(SecurityStatusRequestHandler.class);

    private final SecurityStatusBroadcaster broadcaster;
    private final SessionTradingStateCache stateCache;
    private final InstrumentService instrumentService;

    /// Constructs the handler.
    ///
    /// @param broadcasterArg       per-session opt-out + snapshot send target
    /// @param stateCacheArg        source of the current trading state
    /// @param instrumentServiceArg symbol → instrumentId resolver
    public SecurityStatusRequestHandler(
            final SecurityStatusBroadcaster broadcasterArg,
            final SessionTradingStateCache stateCacheArg,
            final InstrumentService instrumentServiceArg) {
        this.broadcaster = broadcasterArg;
        this.stateCache = stateCacheArg;
        this.instrumentService = instrumentServiceArg;
    }

    /// Processes a single `SecurityStatusRequest` from the participant.
    /// Returns silently if the message is missing required fields or
    /// references an unknown symbol — the broadcaster's
    /// silent-when-disabled posture (Rule R-05) extends to malformed
    /// subscription requests at this layer.
    ///
    /// @param message   inbound `SecurityStatusRequest` (35=e)
    /// @param sessionId target QFJ session
    public void onSecurityStatusRequest(final Message message, final SessionID sessionId) {
        final char subscriptionRequestType;
        try {
            if (!message.isSetField(SubscriptionRequestType.FIELD)) {
                log.debug("35=e ignored — missing SubscriptionRequestType sessionId={}", sessionId);
                return;
            }
            subscriptionRequestType = message.getChar(SubscriptionRequestType.FIELD);
        } catch (FieldNotFound e) {
            log.debug("35=e SubscriptionRequestType parse error sessionId={}", sessionId);
            return;
        }

        switch (subscriptionRequestType) {
            case SubscriptionRequestType.SNAPSHOT -> snapshot(message, sessionId);
            case SubscriptionRequestType.SNAPSHOT_UPDATES -> {
                broadcaster.setOptOut(sessionId, false);
                snapshot(message, sessionId);
            }
            case SubscriptionRequestType.DISABLE_PREVIOUS_SNAPSHOT_UPDATE_REQUEST ->
                    broadcaster.setOptOut(sessionId, true);
            default -> log.debug("35=e ignored — unknown SubscriptionRequestType={} sessionId={}",
                    subscriptionRequestType, sessionId);
        }
    }

    private void snapshot(final Message message, final SessionID sessionId) {
        if (!message.isSetField(Symbol.FIELD)) {
            return;
        }
        final String symbol;
        try {
            symbol = message.getString(Symbol.FIELD);
        } catch (FieldNotFound e) {
            return;
        }
        final int instrumentId = instrumentService.resolveInstrumentId(symbol);
        if (instrumentId < 0) {
            return;
        }
        final TradingState state = stateCache.getState(instrumentId);
        broadcaster.sendSnapshotTo(sessionId, instrumentId, state);
    }
}
