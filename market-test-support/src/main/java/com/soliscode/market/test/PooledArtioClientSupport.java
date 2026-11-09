package com.soliscode.market.test;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.NewSessionRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SessionType;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

/// T-0139 — shared helper for starting Artio test clients through the
/// {@link MemberIdLeasePool}, used by every topology base class.
///
/// Each call leases a **fresh, never-reused** CompID; on a transient logon
/// failure ("Disconnected before session active") it retries with another fresh
/// CompID, so a retry never collides with its own half-created engine session.
/// The clients are configured for a single internal attempt — the retry lives
/// here. Order-entry CompIDs are registered with the membership-enforcing venue
/// at runtime (idempotently, re-applied per context incarnation); market-data
/// CompIDs need no registration (the MD engine accepts any CompID).
public final class PooledArtioClientSupport {

    private static final int START_ATTEMPTS = 12;
    private static final long BACKOFF_MS = 400L;
    private static final Duration REGISTRATION_WAIT = Duration.ofSeconds(5);

    private static final Principal POOL_PRINCIPAL =
            new Principal("t0139-pool", Set.of("VENUE_OPERATOR"), "t0139:member-pool");

    private PooledArtioClientSupport() {
    }

    /// Starts a pooled Artio market-data client (no venue registration needed).
    ///
    /// @param host         acceptor host
    /// @param port         market-data port
    /// @param compIdPrefix topology-specific CompID prefix (e.g. {@code "ARTIOCMDPOOL"})
    /// @param targetCompId venue acceptor CompID (e.g. {@code "CMARKET"})
    /// @param aeronDir     shared MediaDriver aeron directory
    /// @return a started client
    public static ArtioMarketDataTestClient startMdClient(
            final String host, final int port, final String compIdPrefix,
            final String targetCompId, final String aeronDir) {
        return startMdClient(host, port, compIdPrefix, targetCompId, aeronDir, null);
    }

    /// Starts a pooled Artio market-data client and, T-0208, waits until the venue's MD library has
    /// acquired its session: a `35=V` sent before that is dropped (see
    /// [ArtioVenueSessions#awaitMdAcquired]).
    ///
    /// @param host         acceptor host
    /// @param port         market-data port
    /// @param compIdPrefix topology-specific CompID prefix (e.g. {@code "ARTIOCMDPOOL"})
    /// @param targetCompId venue acceptor CompID (e.g. {@code "CMARKET"})
    /// @param aeronDir     shared MediaDriver aeron directory
    /// @param mdContext    the Spring context running the venue's market-data acceptor, or
    ///                     {@code null} not to wait
    /// @return a started client whose session the venue has acquired
    public static ArtioMarketDataTestClient startMdClient(
            final String host, final int port, final String compIdPrefix,
            final String targetCompId, final String aeronDir,
            final @Nullable ConfigurableApplicationContext mdContext) {
        RuntimeException last = null;
        for (int i = 0; i < START_ATTEMPTS; i++) {
            MemberIdLeasePool.Lease lease =
                    MemberIdLeasePool.forRole(MemberIdLeasePool.Role.MARKET_DATA).acquire();
            ArtioMarketDataTestClient c = new ArtioMarketDataTestClient(
                    host, port, lease.compId(compIdPrefix), targetCompId,
                    ArtioMarketDataTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDir);
            c.setMaxStartAttempts(1);
            try {
                c.start();
                if (mdContext != null) {
                    ArtioVenueSessions.awaitMdAcquired(mdContext, targetCompId, lease.compId(compIdPrefix),
                            REGISTRATION_WAIT);
                }
                return c;
            } catch (final RuntimeException e) {
                last = e;
                stopQuietly(c);
                backoff();
            }
        }
        throw new IllegalStateException(
                "Pooled MD client failed to start after " + START_ATTEMPTS + " attempts", last);
    }

    /// Starts a pooled Artio order-entry client, registering the leased CompID
    /// at runtime on {@code oeContext} (the membership-enforcing session process).
    ///
    /// @param host         acceptor host
    /// @param port         order-entry port
    /// @param compIdPrefix topology-specific CompID prefix (e.g. {@code "ARTIOCPOOLOE"})
    /// @param targetCompId venue acceptor CompID (e.g. {@code "CMARKET"})
    /// @param aeronDir     shared MediaDriver aeron directory
    /// @param inStream     OE engine inbound stream id
    /// @param outStream    OE engine outbound stream id
    /// @param oeContext    the Spring context running the OE/session layer
    /// @return a started client
    public static ArtioFixTestClient startOeClient(
            final String host, final int port, final String compIdPrefix,
            final String targetCompId, final String aeronDir,
            final int inStream, final int outStream,
            final ConfigurableApplicationContext oeContext) {
        RuntimeException last = null;
        for (int i = 0; i < START_ATTEMPTS; i++) {
            MemberIdLeasePool.Lease lease =
                    MemberIdLeasePool.forRole(MemberIdLeasePool.Role.ORDER_ENTRY).acquire();
            String compId = lease.compId(compIdPrefix);
            registerOeSession(oeContext, targetCompId, compId);
            ArtioFixTestClient c = new ArtioFixTestClient(
                    host, port, compId, targetCompId,
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, aeronDir);
            c.libraryStreamIds(inStream, outStream);
            try {
                c.start();
                return c;
            } catch (final RuntimeException e) {
                last = e;
                stopQuietly(c);
                backoff();
            }
        }
        throw new IllegalStateException(
                "Pooled OE client failed to start after " + START_ATTEMPTS + " attempts", last);
    }

    /// Registers an order-entry CompID with the running venue at runtime so the
    /// membership-enforcing OE acceptor accepts the logon. Idempotent within a
    /// context incarnation; re-applied after a context reboot (fresh registry).
    ///
    /// @param oeContext the venue order-entry Spring context to register against
    /// @param acceptorCompId the venue's acceptor CompID
    /// @param clientCompId the client CompID to register as a member
    public static void registerOeSession(final ConfigurableApplicationContext oeContext,
                                         final String acceptorCompId, final String clientCompId) {
        MembershipService svc = oeContext.getBeanProvider(MembershipService.class).getIfAvailable();
        if (svc == null) {
            return;
        }
        if (svc.findSession(acceptorCompId, clientCompId).isPresent()) {
            return;
        }
        try {
            svc.addSession(new NewSessionRequest(
                            clientCompId, acceptorCompId, /*firmIdArg=*/ 1,
                            SessionType.ORDER_ENTRY, Set.of(), /*cancelOnDisconnectArg=*/ false),
                    POOL_PRINCIPAL, "T-0139 pooled OE session").get();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted registering " + clientCompId, e);
        } catch (final ExecutionException e) {
            throw new IllegalStateException("Failed to register pooled OE session "
                    + clientCompId, e.getCause());
        }
        waitForOeSessionRegistered(oeContext, acceptorCompId, clientCompId);
    }

    private static void waitForOeSessionRegistered(final ConfigurableApplicationContext oeContext,
                                                   final String acceptorCompId,
                                                   final String clientCompId) {
        ArtioMarketAcceptor acceptor = oeContext.getBeanProvider(ArtioMarketAcceptor.class)
                .getIfAvailable();
        if (acceptor == null) {
            return;
        }
        long deadline = System.nanoTime() + REGISTRATION_WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (acceptor.isSessionRegistered(clientCompId, acceptorCompId)) {
                return;
            }
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static void stopQuietly(final ArtioMarketDataTestClient c) {
        try {
            c.stop();
        } catch (final RuntimeException ignore) {
            // half-session — abandoned; the next attempt uses a fresh CompID
        }
    }

    private static void stopQuietly(final ArtioFixTestClient c) {
        try {
            c.stop();
        } catch (final RuntimeException ignore) {
            // half-session — abandoned; the next attempt uses a fresh CompID
        }
    }

    private static void backoff() {
        LockSupport.parkNanos(BACKOFF_MS * 1_000_000L);
    }
}
