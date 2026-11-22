/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
import com.soliscode.market.session.artiogen.builder.SecurityStatusEncoder;

import uk.co.real_logic.artio.builder.Encoder;

/// Artio sibling of the QFJ {@code SecurityStatusBroadcaster} — fans
/// `SecurityStatus (35=f)` out to every logged-in FIX session whenever
/// the [SessionTradingStateCache] transitions an instrument's
/// [TradingState], without depending on QuickFIX/J. Package-private
/// new-class sibling per
/// `docs/tech-design/artio-migration/session-coexistence-shim.md` §3.1;
/// no production bean wiring during T-0133 (the QFJ
/// {@code SecurityStatusBroadcaster} remains the live broadcaster until
/// T-0129's acceptor flip).
///
/// **Behavioural parity with the QFJ-side.** Same broadcast model
/// (push-to-all-logged-in-sessions per US-equities convention); same
/// opt-out semantics (per-session); same feature-catalog gate
/// ([MarketDataFeature#SECURITY_STATUS]); same full FIX 326
/// (`SecurityTradingStatus`) vocabulary mapping (see
/// [#tradingStateTo326]).
///
/// **Session identity.** Per `session-coexistence-shim.md` §5,
/// sessions are identified by the string projection
/// (`"FIX.4.4:SENDER->TARGET"`) rather than [QuickFIX/J SessionID]; the
/// per-session opt-out map keys on String.
///
/// **HaltReason.** FIX 327 is char-typed in the FIX 4.4 dictionary. The
/// QFJ-side sets `327=<int>` via `IntField` (non-standard
/// `HaltReasonInt`); the Artio strict encoder uses the standard char
/// type. For reason codes 0–9 the wire bytes are identical (`327=4`
/// either way). Reason codes ≥ 10 are not in the FIX 4.4 spec for
/// tag 327 and are skipped here.
public final class ArtioSecurityStatusBroadcaster
        implements SessionTradingStateCache.TransitionListener {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioSecurityStatusBroadcaster.class);

    private final InstrumentService instrumentService;
    private final LoggedInSessionSource loggedInSessions;
    private final ArtioMessageSender sender;
    private final boolean featureEnabled;

    /// Per-session opt-out flags. Default state for a missing key is
    /// `subscribed` (i.e. broadcast); an entry with `Boolean.TRUE`
    /// suppresses broadcasts. Maintained by
    /// [ArtioSecurityStatusRequestHandler] via [#setOptOut(String, boolean)].
    private final ConcurrentHashMap<String, Boolean> optedOut = new ConcurrentHashMap<>();

    /// Creates the broadcaster and registers it as a transition listener
    /// on the supplied cache.
    ///
    /// @param cache                 trading-state cache whose transitions drive broadcasts
    /// @param instrumentServiceArg  lookup for instrument symbols by id
    /// @param loggedInSessionsArg   source of logged-in session ids (string projection)
    /// @param featureSet            venue feature catalog (silent-disable gate)
    /// @param senderArg             Artio session adapter (test-injectable)
    public ArtioSecurityStatusBroadcaster(
            final SessionTradingStateCache cache,
            final InstrumentService instrumentServiceArg,
            final LoggedInSessionSource loggedInSessionsArg,
            final MarketFeatureSet featureSet,
            final ArtioMessageSender senderArg) {
        this.instrumentService = instrumentServiceArg;
        this.loggedInSessions = loggedInSessionsArg;
        this.sender = senderArg;
        this.featureEnabled = featureSet.supports(MarketDataFeature.SECURITY_STATUS);
        cache.addTransitionListener(this);
        LOG.info("ArtioSecurityStatusBroadcaster registered (featureEnabled={})", featureEnabled);
    }

    /// Sets a session's `SecurityStatus` opt-out flag.
    ///
    /// @param sessionId target session (string projection)
    /// @param optedOutArg `true` to suppress broadcasts; `false` to resume
    public void setOptOut(final String sessionId, final boolean optedOutArg) {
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
    boolean isOptedOut(final String sessionId) {
        return Boolean.TRUE.equals(optedOut.get(sessionId));
    }

    /// Sends a single `35=f` snapshot to the given session reflecting
    /// the current cache state.
    ///
    /// @param sessionId    target session (string projection)
    /// @param instrumentId instrument to report
    /// @param state        current trading state
    public void sendSnapshotTo(final String sessionId, final int instrumentId,
                        final TradingState state) {
        if (!featureEnabled) {
            return;
        }
        final Optional<Instrument> inst = instrumentService.findInstrument(instrumentId);
        if (inst.isEmpty()) {
            return;
        }
        final SecurityStatusEncoder encoder = buildMessage(inst.get(), state, 0);
        deliver(encoder, sessionId);
    }

    @Override
    public void onTransition(final int instrumentId, final TradingState newState,
                              final int reasonCode, final long eventTimeNanos) {
        if (!featureEnabled) {
            return;
        }
        final Optional<Instrument> inst = instrumentService.findInstrument(instrumentId);
        if (inst.isEmpty()) {
            LOG.debug("Suppressing 35=f for unknown instrumentId={}", instrumentId);
            return;
        }
        for (final String sessionId : loggedInSessions.loggedInSessionIds()) {
            if (isOptedOut(sessionId)) {
                continue;
            }
            final SecurityStatusEncoder encoder = buildMessage(inst.get(), newState, reasonCode);
            deliver(encoder, sessionId);
        }
    }

    private static SecurityStatusEncoder buildMessage(final Instrument instrument, final TradingState state,
                                                       final int reasonCode) {
        final SecurityStatusEncoder encoder = new SecurityStatusEncoder();
        encoder.instrument().symbol(instrument.symbol());
        // Feature 041: the reference fields; this message allocates its encoder anyway.
        new FixInstrumentFields().reference(encoder.instrument(), instrument.reference());
        encoder.securityTradingStatus(tradingStateTo326(state));
        // FIX 327 HaltReason — single-character standard type. Maps
        // reason codes 0–9 by ASCII offset (the QFJ-side writes them
        // as a numeric int via `IntField`; the wire bytes match for
        // single-digit codes).
        if (reasonCode > 0 && reasonCode <= 9) {
            encoder.haltReason((char) ('0' + reasonCode));
        }
        return encoder;
    }

    private void deliver(final SecurityStatusEncoder encoder, final String sessionId) {
        if (!sender.send(encoder, sessionId)) {
            LOG.debug("SecurityStatus skipped — session {} not connected", sessionId);
        }
    }

    /// FIX 326 mapping — locked per T-0035 handoff §3. Mirrors
    /// [SecurityStatusBroadcaster#tradingStateTo326] byte-for-byte.
    ///
    /// @param state matching-layer trading state
    /// @return FIX `SecurityTradingStatus (326)` numeric code
    static int tradingStateTo326(final TradingState state) {
        return switch (state) {
            // T-0291: FIX values for the closed and pre-open states (they were 2 "Trading halt" and
            // 20 "Unknown or invalid").
            case CLOSED            -> 18;
            case PRE_OPEN          -> 21;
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

    /// Supplier of logged-in Artio session ids (string projection).
    /// Production wires the Artio `MarketAcceptor` equivalent; tests
    /// inject a snapshot list.
    @FunctionalInterface
    public interface LoggedInSessionSource {
        /// Returns the currently-logged-in session ids.
        ///
        /// @return iterable of currently-logged-in session ids (string projection)
        Iterable<String> loggedInSessionIds();
    }

    /// Artio session sender — sibling of QFJ's `Session::sendToTarget`.
    /// Same shape as [ArtioKillSwitchNotifier.ArtioMessageSender]; kept
    /// as a distinct interface here so production wiring can route
    /// SecurityStatus through the broker pipeline (35=f is broadcast
    /// at MD-snapshot scope, not session-thread scope).
    @FunctionalInterface
    public interface ArtioMessageSender {
        /// Sends a populated Artio encoder to the named session.
        ///
        /// @param encoder   populated Artio encoder
        /// @param sessionId target session (string projection)
        /// @return `true` on successful enqueue; `false` if session is unreachable
        boolean send(Encoder encoder, String sessionId);
    }
}
