/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Objects;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.session.dialect.SessionDialectResolver;
import com.soliscode.market.session.dialect.SessionDialectResolver.ResolutionResult;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.fixt.decoder.LogonDecoder;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;

/// T-0034 / ADR-034 — market-data acceptor [AuthenticationStrategy] that
/// negotiates the FIX **application version** at Logon.
///
/// Runs synchronously on the MD engine's Logon-decode path (the analogue of the
/// order-entry [com.soliscode.market.session.OrderEntryAuthenticationStrategy],
/// but for the dialect/application-version concern rather than password auth).
/// It reads the inbound Logon's `BeginString (8)` and — when the session uses
/// the FIXT.1.1 session layer — its `DefaultApplVerID (1137)`, then defers to
/// [SessionDialectResolver#resolveAtLogon] for the F-038 negotiation checks
/// (Rule DIA-4 BeginString match, Rule DIA-5 ApplVerID-required-and-match for
/// FIXT.1.1). A [ResolutionResult.RejectLogout] result fails authentication, so
/// Artio emits a Logout reject and drops the connection; a
/// [ResolutionResult.BoundTo] result accepts the Logon.
///
/// **Gating.** The whole path is gated by [SessionLayerFeature#FIXT_1_1]: a
/// `BeginString=FIXT.1.1` Logon is rejected outright when the feature is not
/// implemented. FIX 4.4 Logons are unaffected by the gate and validated against
/// the resolver's existing FIX 4.4 dialect binding (preserving the prior
/// behaviour where the MD acceptor bound FIX 4.4 sessions via the configured
/// `default-dialect`).
///
/// **Scope.** Wired onto the **market-data** engine only (see
/// `ArtioInfrastructureConfiguration.artioFixEngine`). The order-entry and
/// drop-copy engines keep their own `OrderEntryAuthenticationStrategy`.
///
/// **Thread safety.** Stateless aside from the injected resolver, which is
/// thread-safe by contract.
public final class MdLogonAuthenticationStrategy implements AuthenticationStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(MdLogonAuthenticationStrategy.class);

    private static final String FIXT_1_1 = "FIXT.1.1";

    private final SessionDialectResolver resolver;
    /// T-0259: the other active market-data sessions, by the client's CompID; null = no limit.
    private final @Nullable ToIntFunction<String> otherActiveSessions;
    private final int maxSessions;
    /// T-0266: refuses a participant whose slot this process does not hold; `null` = none.
    private volatile @Nullable LogonGate gate;

    /// T-0266 — decides, at a market-data Logon, whether this process serves the participant.
    @FunctionalInterface
    public interface LogonGate {

        /// A Logon arrives.
        ///
        /// @param compId the client's CompID
        /// @param resetSeqNum whether the Logon resets the sequence numbers (`ResetSeqNumFlag=Y`)
        /// @return why it is refused, or `null` to accept it
        @Nullable String refusal(String compId, boolean resetSeqNum);
    }

    /// Creates the strategy, with no limit on sessions.
    ///
    /// @param resolverArg the session-layer dialect resolver
    public MdLogonAuthenticationStrategy(final SessionDialectResolver resolverArg) {
        this(resolverArg, null, 0);
    }

    /// Creates the strategy with the venue's limit on market-data sessions (T-0259).
    ///
    /// @param resolverArg the session-layer dialect resolver
    /// @param otherActiveSessionsArg the number of active market-data sessions other than a
    ///        client's own, by its CompID; `null` for no limit
    /// @param maxSessionsArg the limit (`market.market-data.max-sessions`); 0 for none
    public MdLogonAuthenticationStrategy(final SessionDialectResolver resolverArg,
            final @Nullable ToIntFunction<String> otherActiveSessionsArg, final int maxSessionsArg) {
        this.resolver = Objects.requireNonNull(resolverArg, "resolver");
        this.otherActiveSessions = otherActiveSessionsArg;
        this.maxSessions = Math.max(0, maxSessionsArg);
    }

    /// T-0266: sets what decides whether this process serves a participant (a market-data
    /// process of a scaled-out layer serves its slot's participants only).
    ///
    /// @param gateArg the gate
    public void gate(final LogonGate gateArg) {
        this.gate = gateArg;
    }

    @Override
    public boolean authenticate(final AbstractLogonDecoder logon) {
        final SessionHeaderDecoder header = logon.header();
        final String beginString =
                new String(header.beginString(), 0, header.beginStringLength());
        final String senderCompId =
                new String(header.senderCompID(), 0, header.senderCompIDLength());

        final boolean fixt = FIXT_1_1.equals(beginString);
        if (fixt && !SessionLayerFeature.FIXT_1_1.status().isImplemented()) {
            LOG.warn("Rejecting FIXT.1.1 Logon from {}: FIXT_1_1 feature not implemented",
                    senderCompId);
            return false;
        }
        final String defaultApplVerId = fixt ? defaultApplVerIdOf(logon) : null;
        if (refusedByGate(logon, senderCompId) || overSessionLimit(senderCompId)) {
            return false;
        }
        return negotiated(senderCompId, beginString, defaultApplVerId);
    }

    /// DefaultApplVerID (1137) lives only on the FIXT session-layer Logon decoder; a non-FIXT
    /// decoder never carries it. A zero-length value is treated as absent so the resolver surfaces
    /// a clear APPLVERID_MISMATCH (DIA-5) rather than a spurious empty match.
    private static @Nullable String defaultApplVerIdOf(final AbstractLogonDecoder logon) {
        if (logon instanceof LogonDecoder fixtLogon) {
            final int len = fixtLogon.defaultApplVerIDLength();
            if (len > 0) {
                return new String(fixtLogon.defaultApplVerID(), 0, len);
            }
        }
        return null;
    }

    /// T-0266: whether the slot gate, when set, refuses the participant.
    private boolean refusedByGate(final AbstractLogonDecoder logon, final String senderCompId) {
        final LogonGate slotGate = gate;
        if (slotGate == null) {
            return false;
        }
        final boolean reset = logon.hasResetSeqNumFlag() && logon.resetSeqNumFlag();
        final String refusal = slotGate.refusal(senderCompId, reset);
        if (refusal != null) {
            LOG.warn("Rejecting MD Logon from {}: {}", senderCompId, refusal);
            return true;
        }
        return false;
    }

    /// T-0259: the venue's limit on market-data sessions. A client logging on again (its old
    /// session not yet gone) does not count against itself.
    private boolean overSessionLimit(final String senderCompId) {
        final ToIntFunction<String> others = otherActiveSessions;
        if (maxSessions > 0 && others != null && others.applyAsInt(senderCompId) >= maxSessions) {
            LOG.warn("Rejecting MD Logon from {}: the venue's limit of {} market-data sessions is reached "
                    + "(market.market-data.max-sessions)", senderCompId, maxSessions);
            return true;
        }
        return false;
    }

    /// Resolves the session's dialect: a [ResolutionResult.RejectLogout] refuses the Logon.
    private boolean negotiated(final String senderCompId, final String beginString,
                               final @Nullable String defaultApplVerId) {
        final ResolutionResult result =
                resolver.resolveAtLogon(senderCompId, beginString, defaultApplVerId);
        final String applVerId = defaultApplVerId == null ? "<absent>" : defaultApplVerId;
        if (result instanceof ResolutionResult.RejectLogout reject) {
            LOG.warn("Rejecting MD Logon from {} (beginString={} defaultApplVerID={}): {}",
                    senderCompId, beginString, applVerId, reject.reasonText());
            return false;
        }
        LOG.info("MD Logon negotiated: sender={} beginString={} applVerID={}",
                senderCompId, beginString, defaultApplVerId == null ? "n/a" : defaultApplVerId);
        return true;
    }
}
