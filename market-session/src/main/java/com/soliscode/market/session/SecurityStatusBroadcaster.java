package com.soliscode.market.session;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;

import quickfix.IntField;
import quickfix.Message;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.field.SecurityTradingStatus;
import quickfix.field.Symbol;
import quickfix.fix44.SecurityStatus;

/// T-0035 — broadcaster that fans `SecurityStatus (35=f)` out to every
/// logged-in FIX session whenever the [SessionTradingStateCache]
/// transitions an instrument's [TradingState]. Reaches order-entry
/// sessions that have no MD subscription (the F-038 broker path only
/// reaches MD subscribers).
///
/// **Broadcast model — push-to-all-logged-in-sessions.** US-equities
/// convention. The `SecurityStatusRequest (35=e)` subscription mechanism
/// is opt-out: every session starts subscribed; a session that sends
/// `35=e SubscriptionRequestType=2` (unsubscribe) sets a per-session
/// opt-out flag, suppressing future broadcasts until `=1` (re-subscribe)
/// clears it.
///
/// **Feature gate.** Reads `featureSet.supports(SECURITY_STATUS)` once at
/// construction. Silent-when-disabled per Rule R-05 — no
/// participant-visible reject; absence is the signal.
///
/// **Threading.** `onTransition` runs on whatever thread fired the
/// cache write (typically `TradingScheduler` or the admin
/// command-listener thread). Sends are synchronous via QFJ's
/// `Session.sendToTarget`. Opt-out state is `ConcurrentHashMap`-backed
/// and safe for concurrent reads.
public final class SecurityStatusBroadcaster
        implements SessionTradingStateCache.TransitionListener {

    private static final Logger log = LoggerFactory.getLogger(SecurityStatusBroadcaster.class);

    /// FIX `HaltReasonInt (327)` — emitted as a raw int field because
    /// QFJ's `quickfix-messages-fix44` jar ships only `HaltReason` (char),
    /// not the modern numeric `HaltReasonInt`. The tag is the standard
    /// FIX-4.4 tag number; setting it via `IntField` keeps the on-wire
    /// payload numeric per the F-038 convention.
    private static final int TAG_HALT_REASON_INT = 327;

    private final InstrumentService instrumentService;
    private final LoggedInSessionSource loggedInSessions;
    private final MessageSender sender;
    private final boolean featureEnabled;

    /// Per-session opt-out flags. Default state for a missing key is
    /// `subscribed` (i.e. broadcast); an entry with `Boolean.TRUE`
    /// suppresses broadcasts. Maintained by
    /// [SecurityStatusRequestHandler] via [#setOptOut(SessionID, boolean)].
    private final ConcurrentHashMap<SessionID, Boolean> optedOut = new ConcurrentHashMap<>();

    /// Creates the broadcaster and registers it as a transition listener
    /// on the supplied cache.
    ///
    /// @param cache               trading-state cache whose transitions drive broadcasts
    /// @param instrumentServiceArg lookup for instrument symbols by id
    /// @param loggedInSessionsArg  iterable of logged-in session ids
    /// @param featureSet           venue feature catalog (silent-disable gate)
    /// @param senderArg            FIX `Session.sendToTarget` adapter (test-injectable)
    public SecurityStatusBroadcaster(
            final SessionTradingStateCache cache,
            final InstrumentService instrumentServiceArg,
            final LoggedInSessionSource loggedInSessionsArg,
            final MarketFeatureSet featureSet,
            final MessageSender senderArg) {
        this.instrumentService = instrumentServiceArg;
        this.loggedInSessions = loggedInSessionsArg;
        this.sender = senderArg;
        this.featureEnabled = featureSet.supports(MarketDataFeature.SECURITY_STATUS);
        cache.addTransitionListener(this);
        log.info("SecurityStatusBroadcaster registered (featureEnabled={})", featureEnabled);
    }

    /// Sets a session's `SecurityStatus` opt-out flag. Called by
    /// [SecurityStatusRequestHandler] on `35=e SubscriptionRequestType=2`
    /// (unsubscribe, `true`) and `=1` (re-subscribe, `false`).
    ///
    /// @param sessionId target session
    /// @param optedOutArg `true` to suppress broadcasts; `false` to resume
    public void setOptOut(final SessionID sessionId, final boolean optedOutArg) {
        if (optedOutArg) {
            optedOut.put(sessionId, true);
        } else {
            optedOut.remove(sessionId);
        }
    }

    /// Returns the session's opt-out state. Default for an unseen
    /// session is `false` (subscribed).
    ///
    /// @param sessionId target session
    /// @return `true` if the session has opted out
    public boolean isOptedOut(final SessionID sessionId) {
        return Boolean.TRUE.equals(optedOut.get(sessionId));
    }

    /// Sends a single `35=f` snapshot to the given session reflecting the
    /// current cache state. Called by [SecurityStatusRequestHandler] on
    /// `SubscriptionRequestType=0` (snapshot) and on `=1` (re-subscribe)
    /// per US-equities convention.
    ///
    /// @param sessionId    target session
    /// @param instrumentId instrument to report
    /// @param state        current trading state
    public void sendSnapshotTo(final SessionID sessionId, final int instrumentId,
                                final TradingState state) {
        if (!featureEnabled) {
            return;
        }
        final Optional<Instrument> inst = instrumentService.findInstrument(instrumentId);
        if (inst.isEmpty()) {
            return;
        }
        final SecurityStatus msg = buildMessage(inst.get().symbol(), state, 0);
        deliver(msg, sessionId);
    }

    @Override
    public void onTransition(final int instrumentId, final TradingState newState,
                              final int reasonCode, final long eventTimeNanos) {
        if (!featureEnabled) {
            return;
        }
        final Optional<Instrument> inst = instrumentService.findInstrument(instrumentId);
        if (inst.isEmpty()) {
            log.debug("Suppressing 35=f for unknown instrumentId={}", instrumentId);
            return;
        }
        final String symbol = inst.get().symbol();
        for (final SessionID sessionId : loggedInSessions.loggedInSessionIds()) {
            if (isOptedOut(sessionId)) {
                continue;
            }
            final SecurityStatus msg = buildMessage(symbol, newState, reasonCode);
            deliver(msg, sessionId);
        }
    }

    private static SecurityStatus buildMessage(final String symbol, final TradingState state,
                                                final int reasonCode) {
        final SecurityStatus msg = new SecurityStatus();
        msg.set(new Symbol(symbol));
        msg.set(new SecurityTradingStatus(tradingStateTo326(state)));
        if (reasonCode != 0) {
            msg.setField(new IntField(TAG_HALT_REASON_INT, reasonCode));
        }
        return msg;
    }

    private void deliver(final SecurityStatus msg, final SessionID sessionId) {
        try {
            sender.send(msg, sessionId);
        } catch (SessionNotFound e) {
            log.debug("SecurityStatus skipped — session {} not connected", sessionId);
        }
    }

    /// FIX 326 mapping — locked per T-0035 handoff §3. Mirrors
    /// [com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge#tradingStateTo326]
    /// to keep the broadcaster and broker-pipeline emitters in sync.
    ///
    /// @param state matching-layer trading state
    /// @return FIX `SecurityTradingStatus (326)` numeric code
    static int tradingStateTo326(final TradingState state) {
        return switch (state) {
            case CLOSED            -> 2;
            case PRE_OPEN          -> 20;
            case OPENING_AUCTION   -> 21;
            case CONTINUOUS        -> 17;
            case INTRADAY_AUCTION  -> 21;
            case PRE_CLOSE         -> 20;
            case CLOSING_AUCTION   -> 22;
            case POST_CLOSE        -> 18;
            case HALTED            -> 2;
            case SUSPENDED         -> 9;
        };
    }

    /// Supplier of logged-in QFJ session IDs. Implemented in production
    /// by `MarketAcceptor.loggedInSessionIds()`; unit tests inject a
    /// snapshot list.
    @FunctionalInterface
    public interface LoggedInSessionSource {
        /// @return iterable of currently-logged-in session ids
        Iterable<SessionID> loggedInSessionIds();
    }

    /// QFJ send adapter. Production wires
    /// `Session::sendToTarget`; tests inject a capture stub.
    @FunctionalInterface
    public interface MessageSender {
        /// @param msg       FIX message to send
        /// @param sessionId target session
        /// @return `true` on successful enqueue (QFJ contract)
        /// @throws SessionNotFound if the target session is not active
        boolean send(Message msg, SessionID sessionId) throws SessionNotFound;

        /// Default production sender backed by QFJ's static dispatch.
        ///
        /// @return a sender that calls `Session.sendToTarget`
        static MessageSender qfjDefault() {
            return Session::sendToTarget;
        }
    }
}
