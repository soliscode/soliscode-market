/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.util.Optional;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Session;

/// Production wiring for {@link FixControlPlane.Entitlements} that delegates
/// to {@link MembershipService}. Replaces the permissive
/// {@link FixControlPlane.Entitlements#ALLOW_ALL} default in deployments where
/// firm/session entitlements are configured (T-0103, F-037 Phase 1 follow-up).
///
/// **Deny rules** — `isAuthorised` returns `false` when:
/// 1. The `sessionId` string cannot be parsed (malformed FIX session id).
/// 2. No `Session` is registered under the parsed `(sender, target)` pair.
/// 3. The session is soft-removed (`Session.removed() == true`).
/// 4. The owning firm is unknown or suspended.
/// 5. The session has a non-empty `allowedInstrumentIds` set that does not
///    contain the requested instrument.
///
/// An empty `allowedInstrumentIds` set means "all instruments allowed"
/// (matches the existing `Session` contract and Feature 026 semantics).
///
/// **Session id format.** Parses QuickFIX/J's
/// `SessionID.toString()` shape — `BeginString:SenderCompID->TargetCompID`,
/// with optional `/SubID/LocationID` suffixes on either side. SubID and
/// LocationID are stripped before the lookup because
/// {@link MembershipService#findSession(String, String)} keys on the bare
/// CompID pair.
///
/// **Threading.** All reads delegate to `MembershipService`, which guarantees
/// lock-free thread-safe reads. This adapter holds no mutable state.
public final class MembershipServiceEntitlements
        implements FixControlPlane.Entitlements {

    private static final Logger LOG =
            LoggerFactory.getLogger(MembershipServiceEntitlements.class);

    private final MembershipService membership;

    /// Constructs the adapter.
    ///
    /// @param membershipArg the membership service to delegate to
    public MembershipServiceEntitlements(final MembershipService membershipArg) {
        this.membership = membershipArg;
    }

    @Override
    public boolean isAuthorised(final String sessionId, final int instrumentId) {
        SessionKey key = parseSessionId(sessionId);
        if (key == null) {
            LOG.debug("entitlements deny (unparseable sessionId): {}", sessionId);
            return false;
        }
        Optional<Session> sessionOpt =
                membership.findSession(key.senderCompId(), key.targetCompId());
        if (sessionOpt.isEmpty()) {
            LOG.debug("entitlements deny (unknown session): sender={} target={}",
                    key.senderCompId(), key.targetCompId());
            return false;
        }
        Session session = sessionOpt.get();
        if (session.removed()) {
            LOG.debug("entitlements deny (removed session): {}", sessionId);
            return false;
        }
        Optional<Firm> firmOpt = membership.findFirm(session.firmId());
        if (firmOpt.isEmpty()) {
            LOG.debug("entitlements deny (unknown firm): sessionId={} firmId={}",
                    sessionId, session.firmId());
            return false;
        }
        if (firmOpt.get().suspended()) {
            LOG.debug("entitlements deny (firm suspended): sessionId={} firmId={}",
                    sessionId, session.firmId());
            return false;
        }
        Set<Integer> allowed = session.allowedInstrumentIds();
        if (!allowed.isEmpty() && !allowed.contains(instrumentId)) {
            LOG.debug("entitlements deny (instrument not in allow-list): "
                            + "sessionId={} instrumentId={}",
                    sessionId, instrumentId);
            return false;
        }
        return true;
    }

    /// Parses a FIX SessionID string in QuickFIX/J's
    /// `BeginString:Sender[/SubID][/Loc]->Target[/SubID][/Loc]` format.
    /// Returns `null` if the string is not in the expected shape, or if
    /// either CompID is empty after stripping. The `BeginString` is ignored
    /// — `MembershipService.findSession` keys on `(senderCompId, targetCompId)`.
    ///
    /// Package-private for direct unit-test coverage of the parser.
    ///
    /// @param sessionId the session id string
    /// @return the parsed key, or null if unparseable
    static @Nullable SessionKey parseSessionId(final String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        int arrow = sessionId.indexOf("->");
        if (arrow < 0) {
            return null;
        }
        int colon = sessionId.lastIndexOf(':', arrow);
        String senderSide = colon < 0
                ? sessionId.substring(0, arrow)
                : sessionId.substring(colon + 1, arrow);
        String targetSide = sessionId.substring(arrow + 2);
        String sender = stripQualifiers(senderSide);
        String target = stripQualifiers(targetSide);
        if (sender.isEmpty() || target.isEmpty()) {
            return null;
        }
        return new SessionKey(sender, target);
    }

    private static String stripQualifiers(final String compIdAndQualifiers) {
        int slash = compIdAndQualifiers.indexOf('/');
        return slash < 0 ? compIdAndQualifiers : compIdAndQualifiers.substring(0, slash);
    }

    /// Parsed `(senderCompId, targetCompId)` key used to look up a
    /// `Session` in `MembershipService`.
    record SessionKey(String senderCompId, String targetCompId) { }
}
