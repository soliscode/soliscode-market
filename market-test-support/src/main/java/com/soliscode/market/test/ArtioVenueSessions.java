/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.time.Duration;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.config.MdArtioSessions;
import com.soliscode.market.session.ArtioMarketAcceptor;

/// T-0199 — waits for the venue to take ownership of a client's order-entry session (and, T-0208,
/// market-data session).
///
/// A client's `start()` returns when its Logon is answered, but the venue's Artio engine answers
/// the Logon itself, before the venue's `FixLibrary` has acquired the session. On order entry, what
/// the client sends in between is replayed to the library as it takes the session (T-0325). A test
/// still calls [#awaitAcquired] between `start()` and its first send where it needs the venue to
/// hold the session (market data, which has no such replay in the in-JVM harness, and assertions
/// on the venue's session state).
public final class ArtioVenueSessions {

    private static final Duration POLL = Duration.ofMillis(5);

    private ArtioVenueSessions() {
    }

    /// Blocks until the venue in `venueContext` has acquired the session `acceptorCompId` →
    /// `clientCompId` (its `onSessionAcquired` registration has completed).
    ///
    /// @param venueContext the Spring context running the venue's order-entry acceptor
    /// @param acceptorCompId the venue's acceptor CompID
    /// @param clientCompId the client's CompID
    /// @param timeout how long to wait
    /// @throws IllegalStateException if the context has no Artio acceptor, or the session is not
    ///         acquired within `timeout`
    public static void awaitAcquired(final ConfigurableApplicationContext venueContext,
            final String acceptorCompId, final String clientCompId, final Duration timeout) {
        ArtioMarketAcceptor acceptor = venueContext.getBeanProvider(ArtioMarketAcceptor.class).getIfAvailable();
        if (acceptor == null) {
            throw new IllegalStateException("No ArtioMarketAcceptor in the venue context");
        }
        if (!Poller.awaitUntil(() -> acceptor.isSessionRegistered(acceptorCompId, clientCompId), timeout, POLL)) {
            throw new IllegalStateException("Venue did not acquire session " + acceptorCompId + "->"
                    + clientCompId + waitEnd(timeout));
        }
    }

    /// Waits, at most `timeout` and without failing, for the venue's order-entry acceptor to
    /// register the session `senderCompId` → `targetCompId`; returns at once if there is no
    /// acceptor. Where the wait runs out, the acceptor's lazy registration on the first inbound
    /// message is the safety net.
    ///
    /// @param acceptor the venue's acceptor, if it has one
    /// @param senderCompId the acceptor's side of the session, as the acceptor keys it
    /// @param targetCompId the client's side
    /// @param timeout how long to wait
    public static void awaitRegistered(final @Nullable ArtioMarketAcceptor acceptor, final String senderCompId,
            final String targetCompId, final Duration timeout) {
        if (acceptor != null) {
            Poller.awaitUntil(() -> acceptor.isSessionRegistered(senderCompId, targetCompId), timeout, POLL);
        }
    }

    /// T-0208: blocks until the venue in `venueContext` has acquired the market-data session
    /// `acceptorCompId` → `clientCompId` on its MD library — the market-data counterpart of
    /// [#awaitAcquired]. A `35=V` sent before that is dropped, and the client waits in vain for its
    /// snapshot.
    ///
    /// @param venueContext the Spring context running the venue's market-data acceptor
    /// @param acceptorCompId the venue's acceptor CompID
    /// @param clientCompId the client's CompID
    /// @param timeout how long to wait
    /// @throws IllegalStateException if the context has no MD Artio library, or the session is not
    ///         acquired within `timeout`
    public static void awaitMdAcquired(final ConfigurableApplicationContext venueContext,
            final String acceptorCompId, final String clientCompId, final Duration timeout) {
        MdArtioSessions sessions = venueContext.getBeanProvider(MdArtioSessions.class).getIfAvailable();
        if (sessions == null) {
            throw new IllegalStateException("No MD Artio library (MdArtioSessions) in the venue context");
        }
        if (!Poller.awaitUntil(() -> sessions.isAcquired(acceptorCompId, clientCompId), timeout, POLL)) {
            throw new IllegalStateException("Venue did not acquire market-data session " + acceptorCompId
                    + "->" + clientCompId + waitEnd(timeout));
        }
    }

    /// T-0455: waits for the venue in `venueContext` to hold no active market-data session
    /// `acceptorCompId` → `clientCompId`, as after the client disconnects, so a client logging on
    /// again with that CompID is not taken for the old session.
    ///
    /// @param venueContext the Spring context running the venue's market-data acceptor
    /// @param acceptorCompId the venue's acceptor CompID
    /// @param clientCompId the client's CompID
    /// @param timeout how long to wait
    /// @throws IllegalStateException if the context has no MD Artio library, or the session is
    ///         still active when the wait ends
    public static void awaitMdReleased(final ConfigurableApplicationContext venueContext,
            final String acceptorCompId, final String clientCompId, final Duration timeout) {
        MdArtioSessions sessions = venueContext.getBeanProvider(MdArtioSessions.class).getIfAvailable();
        if (sessions == null) {
            throw new IllegalStateException("No MD Artio library (MdArtioSessions) in the venue context");
        }
        if (!Poller.awaitUntil(() -> !sessions.isAcquired(acceptorCompId, clientCompId), timeout, POLL)) {
            throw new IllegalStateException("Venue still holds market-data session " + acceptorCompId
                    + "->" + clientCompId + waitEnd(timeout));
        }
    }

    /// How a wait that did not succeed ended: interrupted, or out of time.
    private static String waitEnd(final Duration timeout) {
        return Thread.currentThread().isInterrupted() ? " (interrupted while waiting)" : " within " + timeout;
    }

    /// T-0228: has the venue in `venueContext` log out and disconnect the market-data session
    /// `acceptorCompId` → `clientCompId`, as a venue dropping a client would.
    ///
    /// @param venueContext the Spring context running the venue's market-data acceptor
    /// @param acceptorCompId the venue's acceptor CompID
    /// @param clientCompId the client's CompID
    /// @param reason human-readable reason, for the venue's log
    /// @return `true` if the venue had an active session to drop
    /// @throws IllegalStateException if the context has no MD Artio library
    public static boolean disconnectMd(final ConfigurableApplicationContext venueContext,
            final String acceptorCompId, final String clientCompId, final String reason) {
        MdArtioSessions sessions = venueContext.getBeanProvider(MdArtioSessions.class).getIfAvailable();
        if (sessions == null) {
            throw new IllegalStateException("No MD Artio library (MdArtioSessions) in the venue context");
        }
        return sessions.disconnectSession(acceptorCompId, clientCompId, reason);
    }
}
