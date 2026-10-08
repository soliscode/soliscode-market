package com.soliscode.market.test;

import java.time.Duration;
import java.util.concurrent.locks.LockSupport;

import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.config.MdArtioSessions;
import com.soliscode.market.session.ArtioMarketAcceptor;

/// T-0199 — waits for the venue to take ownership of a client's order-entry session (and, T-0208,
/// market-data session).
///
/// A client's `start()` returns when its Logon is answered, but the venue's Artio engine answers
/// the Logon itself, before the venue's `FixLibrary` has acquired the session. Anything the client
/// sends in between reaches an engine-managed session and is dropped: the engines run without an
/// inbound archive, so the library acquires with `NO_MESSAGE_REPLAY` (see
/// `SessionArtioLibraryConfiguration`, #155). A test that sends its first business message right
/// after `start()` therefore loses it under load and times out waiting for the reply, on every
/// rerun. Tests call [#awaitAcquired] between `start()` and their first send.
public final class ArtioVenueSessions {

    private static final long POLL_NANOS = 5_000_000L;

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
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!acceptor.isSessionRegistered(acceptorCompId, clientCompId)) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("Venue did not acquire session " + acceptorCompId + "->"
                        + clientCompId + " within " + timeout);
            }
            LockSupport.parkNanos(POLL_NANOS);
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
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!sessions.isAcquired(acceptorCompId, clientCompId)) {
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("Venue did not acquire market-data session " + acceptorCompId
                        + "->" + clientCompId + " within " + timeout);
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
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
