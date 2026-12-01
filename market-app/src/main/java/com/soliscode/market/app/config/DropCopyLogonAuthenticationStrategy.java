/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Objects;
import java.util.function.BiPredicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.OrderEntryAuthenticationStrategy;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;

/// T-0182: the drop-copy engine's Logon authentication: the credentials, and then only a session that is
/// configured for drop copy. Both engines' sessions reach one acceptor, and their ids overlap. An
/// order-entry participant here could enter orders, and have another session's dialect. The order-entry
/// port's is [OrderEntryLogonAuthenticationStrategy], which refuses a drop-copy session.
public final class DropCopyLogonAuthenticationStrategy implements AuthenticationStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyLogonAuthenticationStrategy.class);

    private final OrderEntryAuthenticationStrategy credentials;
    private final BiPredicate<String, String> dropCopy;

    /// Creates the authentication.
    ///
    /// @param credentialsArg the password checks
    /// @param dropCopyArg    whether the venue's CompID and a client's are a drop-copy session's
    public DropCopyLogonAuthenticationStrategy(final OrderEntryAuthenticationStrategy credentialsArg,
            final BiPredicate<String, String> dropCopyArg) {
        this.credentials = Objects.requireNonNull(credentialsArg, "credentials");
        this.dropCopy = Objects.requireNonNull(dropCopyArg, "dropCopy");
    }

    /// Refuses with no `Logout`, as for bad credentials. The check is after the password, so that only
    /// the participant itself learns what its session is, and before the Logon is told of as accepted.
    @Override
    public boolean authenticate(final AbstractLogonDecoder logon) {
        if (!credentials.checkCredentials(logon)) {
            return false;
        }
        SessionHeaderDecoder header = logon.header();
        String compId = new String(header.senderCompID(), 0, header.senderCompIDLength());
        if (!dropCopy.test(new String(header.targetCompID(), 0, header.targetCompIDLength()), compId)) {
            LOG.warn("Rejecting drop-copy Logon from {}: the session is not configured for drop copy", compId);
            return false;
        }
        credentials.logonAccepted(logon);
        return true;
    }
}
