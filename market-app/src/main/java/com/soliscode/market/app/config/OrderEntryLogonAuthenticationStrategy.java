/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.BiPredicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.GatewayAssignment;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.fixoe.OeSessionDialects;
import com.soliscode.market.session.fixoe.OeSessionDialects.LogonRefusal;

import uk.co.real_logic.artio.builder.AbstractLogoutEncoder;
import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
import uk.co.real_logic.artio.fixt.decoder.LogonDecoder;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.validation.AuthenticationProxy;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;

/// T-0181 (Feature 040 Rules NEG-1, NEG-2): the order-entry engine's Logon authentication. It
/// composes the password strategy ([OrderEntryAuthenticationStrategy]) with the session's dialect
/// ([OeSessionDialects#onLogon]), in this order:
///   1. the credentials (a CompID configured for FIXP, a lockout, the password): a failure is refused
///      as before, with no `Logout`, so an unauthenticated client learns nothing of the dialects;
///   2. the dialect: with negotiation on, the resolver's checks (DIA-2 to DIA-5), refused with a
///      `Logout (35=5)` whose `Text (58)` is the resolver's reason; with it off, a `BeginString`
///      other than the default dialect's, refused with no `Logout`, as Artio's library does today;
///   3. on a matching cluster (T-0513, ADR 056 section 5), the gateway's own rule and the reports
///      that wait for the session ([GatewayLogons]): a first Logon since the gateway's start that
///      does not start at 1 is refused with a `Logout` that has a text, and the Logon is held, off
///      this thread, while the session's waiting reports are fetched from a replica.
///
/// The `Logout` is in the Logon's own `BeginString`: a FIXT.1.1 Logon is answered with the FIXT.1.1
/// session codecs, any other with FIX 4.4's under the Logon's `BeginString`; a client drops a Logout
/// with another unread. A new encoder each time: Artio's framer encodes it on
/// a later duty cycle.
///
/// The drop-copy engine keeps the password strategy alone.
///
/// Thread safety: called on the engine's framer thread; the delegates are thread-safe.
public final class OrderEntryLogonAuthenticationStrategy implements AuthenticationStrategy {

    /// How long the connection stays open after the `Logout`, so that the client reads it.
    static final long LOGOUT_LINGER_MS = 1_000;

    private static final Logger LOG = LoggerFactory.getLogger(OrderEntryLogonAuthenticationStrategy.class);

    private static final String FIXT_1_1 = "FIXT.1.1";

    private final OrderEntryAuthenticationStrategy credentials;
    private final OeSessionDialects dialects;
    private final BiPredicate<String, String> dropCopy;
    /// T-0513: the gateway's Logon handling on a matching cluster; `null` elsewhere.
    private volatile @Nullable GatewayLogons gatewayLogons;
    /// T-0522: the sessions this gateway serves, on a matching cluster; `null` elsewhere.
    private volatile @Nullable GatewayAssignment assignment;

    /// Creates the strategy.
    ///
    /// @param credentialsArg the password strategy
    /// @param dialectsArg the order-entry sessions' dialects
    /// @param dropCopyArg T-0182: whether the venue's CompID and a client's, in that order, are a
    ///        drop-copy session's. It is served on the drop-copy port only (Feature 017, DC-02).
    public OrderEntryLogonAuthenticationStrategy(final OrderEntryAuthenticationStrategy credentialsArg,
            final OeSessionDialects dialectsArg, final BiPredicate<String, String> dropCopyArg) {
        this.dropCopy = Objects.requireNonNull(dropCopyArg, "dropCopy");
        this.credentials = Objects.requireNonNull(credentialsArg, "credentials");
        this.dialects = Objects.requireNonNull(dialectsArg, "dialects");
    }

    @Override
    public void authenticateAsync(final AbstractLogonDecoder logon, final AuthenticationProxy proxy) {
        if (!credentials.checkCredentials(logon)) {
            proxy.reject();
            return;
        }
        SessionHeaderDecoder header = logon.header();
        String beginString = new String(header.beginString(), 0, header.beginStringLength());
        String compId = new String(header.senderCompID(), 0, header.senderCompIDLength());
        if (dropCopy.test(new String(header.targetCompID(), 0, header.targetCompIDLength()), compId)) {
            // T-0182: as a FIXP client on this port is: no Logout. After the password, so that only the
            // participant itself learns what its session is.
            LOG.warn("Rejecting order-entry Logon from {}: the session is configured for drop copy, on the "
                    + "drop-copy port", compId);
            proxy.reject();
            return;
        }
        String applVerId = defaultApplVerIdOf(logon);
        LogonRefusal refusal = dialects.onLogon(compId, beginString, applVerId, proxy.connectionId());
        if (refusal != null) {
            if (refusal.isSilent()) {
                LOG.warn("Rejecting order-entry Logon from {}: BeginString {} is not the default dialect's "
                        + "(dialect negotiation is off)", compId, beginString);
                proxy.reject();
            } else {
                LOG.warn("Rejecting order-entry Logon from {} (beginString={} defaultApplVerID={}): {}", compId,
                        beginString, applVerId == null ? "<absent>" : applVerId, refusal.text());
                proxy.reject(logout(beginString, refusal.text()), LOGOUT_LINGER_MS);
            }
            return;
        }
        final GatewayAssignment assigned = assignment;
        final String elsewhere = assigned == null ? null : assigned.refusal(compId);
        if (elsewhere != null) {
            // T-0522 (ADR 057, section 5): another gateway serves the session.
            LOG.warn("Rejecting order-entry Logon from {}: {}", compId, elsewhere);
            proxy.reject(logout(beginString, elsewhere), LOGOUT_LINGER_MS);
            return;
        }
        final GatewayLogons logons = gatewayLogons;
        if (logons == null) {
            proxy.accept();
            return;
        }
        logons.onLogon(compId, header.msgSeqNum(), proxy.connectionId(), new GatewayLogons.Answer() {
            @Override
            public void accept() {
                proxy.accept();
            }

            @Override
            public void refuse(final String text) {
                proxy.reject(logout(beginString, text), LOGOUT_LINGER_MS);
            }
        });
    }

    /// T-0513 (ADR 056, section 5): on a matching cluster, sets the gateway's handling of a Logon
    /// that has passed the credentials and the dialect.
    ///
    /// @param logons the gateway's Logon handling
    void setGatewayLogons(final GatewayLogons logons) {
        this.gatewayLogons = logons;
    }

    /// T-0522 (ADR 057, section 5): on a matching cluster, sets the sessions this gateway serves; a
    /// Logon of another gateway's session is refused with a Logout that names it.
    ///
    /// @param assignmentArg the assignment
    void setGatewayAssignment(final GatewayAssignment assignmentArg) {
        this.assignment = assignmentArg;
    }

    /// Not called: Artio calls [#authenticateAsync], which this strategy overrides, and a Logon's
    /// dialect needs its connection id, which this method is not given.
    ///
    /// @throws UnsupportedOperationException always
    @Override
    public boolean authenticate(final AbstractLogonDecoder logon) {
        throw new UnsupportedOperationException("order-entry Logons are authenticated by authenticateAsync");
    }

    @Override
    public void onDisconnect(final long sessionId, final long connectionId, final DisconnectReason reason) {
        dialects.onConnectionClosed(connectionId);
        final GatewayLogons logons = gatewayLogons;
        if (logons != null) {
            logons.connectionClosed(connectionId);
        }
    }

    /// A `Logout` with the refusal's text, in the session codecs of `beginString`.
    static AbstractLogoutEncoder logout(final String beginString, final String text) {
        if (FIXT_1_1.equals(beginString)) {
            return new uk.co.real_logic.artio.fixt.builder.LogoutEncoder().text(text);
        }
        // A FIX 4.4 Logout with the Logon's BeginString: a FIX.4.2 client reads it (the same fields).
        uk.co.real_logic.artio.builder.LogoutEncoder logout = new uk.co.real_logic.artio.builder.LogoutEncoder();
        logout.header().beginString(beginString.getBytes(StandardCharsets.US_ASCII));
        return logout.text(text);
    }

    /// `DefaultApplVerID (1137)`, on a Logon decoded with the FIXT.1.1 session codecs; `null` if
    /// absent, empty or not FIXT.1.1.
    private static @Nullable String defaultApplVerIdOf(final AbstractLogonDecoder logon) {
        if (logon instanceof LogonDecoder fixtLogon) {
            int len = fixtLogon.defaultApplVerIDLength();
            if (len > 0) {
                return new String(fixtLogon.defaultApplVerID(), 0, len);
            }
        }
        return null;
    }
}
