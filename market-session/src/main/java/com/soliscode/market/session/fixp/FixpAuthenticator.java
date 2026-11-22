/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.charset.StandardCharsets;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.PasswordAuthenticator;

/// Authenticates a Negotiate's or Establish's credentials (Feature 042 FXS-4, FXS-7, design §3.2,
/// tech design decision 14) through the FIX path's [PasswordAuthenticator] and
/// [AuthFailureThrottler], keyed by the configured session's client CompID, so that a client has one
/// lockout whichever protocol it fails on.
///
/// Credentials are UTF-8, `<client-comp-id>[:<password>]`. A locked-out CompID is refused without
/// its password being checked, and that refusal is not counted; a failure is counted, a success
/// clears the count (as `OrderEntryAuthenticationStrategy` does for a FIX Logon).
///
/// Thread safety: as safe as the authenticator and the throttler, which are thread-safe.
public final class FixpAuthenticator {

    private static final Logger LOG = LoggerFactory.getLogger(FixpAuthenticator.class);

    private final PasswordAuthenticator authenticator;
    private final AuthFailureThrottler throttler;

    /// Creates an authenticator.
    ///
    /// @param authenticatorArg the passwords
    /// @param throttlerArg the failure lockout
    public FixpAuthenticator(final PasswordAuthenticator authenticatorArg, final AuthFailureThrottler throttlerArg) {
        this.authenticator = authenticatorArg;
        this.throttler = throttlerArg;
    }

    /// Checks credentials.
    ///
    /// @param credentials the credentials
    /// @return the outcome
    public Outcome check(final Credentials credentials) {
        String compId = credentials.compId();
        if (throttler.isLockedOut(compId)) {
            LOG.warn("FIXP: refusing {}: locked out after repeated authentication failures", compId);
            return Outcome.LOCKED_OUT;
        }
        if (!authenticator.authenticate(compId, credentials.password())) {
            throttler.recordFailure(compId);
            LOG.warn("FIXP: refusing {}: authentication failed", compId);
            return Outcome.FAILED;
        }
        throttler.recordSuccess(compId);
        return Outcome.ACCEPTED;
    }

    /// What a check found.
    public enum Outcome {
        /// The credentials are good.
        ACCEPTED,
        /// The password is wrong (counted).
        FAILED,
        /// The CompID is locked out.
        LOCKED_OUT
    }

    /// Credentials as a Negotiate or Establish carries them.
    ///
    /// @param compId the configured session's client CompID
    /// @param password the password, or `null` when none follows the CompID
    public record Credentials(String compId, @Nullable String password) {

        /// Parses credentials. Allocates (once per Negotiate or Establish).
        ///
        /// @param buffer holds them
        /// @param offset where they start
        /// @param length how many bytes they take
        /// @return the credentials, or `null` when the CompID is empty
        public static @Nullable Credentials parse(final DirectBuffer buffer, final int offset, final int length) {
            byte[] bytes = new byte[length];
            buffer.getBytes(offset, bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            int colon = text.indexOf(':');
            String compId = colon < 0 ? text : text.substring(0, colon);
            if (compId.isEmpty()) {
                return null;
            }
            return new Credentials(compId, colon < 0 ? null : text.substring(colon + 1));
        }

        /// Names the CompID only: the password never reaches a log.
        ///
        /// @return the text
        @Override
        public String toString() {
            return "Credentials[compId=" + compId + "]";
        }
    }
}
