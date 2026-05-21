package com.soliscode.market.app.config;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.LibraryConnectHandler;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;

/// T-0121 — `FixLibrary` infrastructure for the market-data role.
///
/// Only active when `market.artio.market-data.enabled=true`. Provides:
///   - a `FixLibrary` bean connected to the venue's Artio engine via the
///     `aeron:ipc` channel,
///   - a no-op `SessionAcquireHandler` skeleton that accepts inbound
///     sessions (logs the acquisition; doesn't process application
///     messages yet — `35=V MarketDataRequest` handling lands in a later
///     T-0121 commit),
///   - a managed background thread that drives `library.poll(...)` so
///     Artio can process inbound traffic.
///
/// **Migration shape.** This configuration runs in parallel with the
/// legacy QFJ `MarketDataFIXAcceptor` (on the same `market.market-data.port`
/// in production until the swap-over). Today's wiring keeps QFJ on while
/// Artio is in development; future commits on the T-0121 branch wire the
/// MD-specific session handler, retire the QFJ acceptor, and migrate
/// `MdFixWriter` / `MdFixWriterPool` / `MdFixAcceptorBridge` against
/// Artio's `Session.trySend(DirectBuffer)` outbound path.
@Configuration
@ConditionalOnProperty(name = "market.artio.market-data.enabled", havingValue = "true")
public class MdArtioLibraryConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(MdArtioLibraryConfiguration.class);

    /// Creates the configuration class. Bean methods do the actual wiring.
    public MdArtioLibraryConfiguration() { }

    /// `SessionAcquireHandler` that logs every acquired session and
    /// returns a no-op `SessionHandler`. Future T-0121 work replaces this
    /// with the real MD message handler (decodes `35=V`, dispatches via
    /// `MdFixAcceptorBridge`, etc.).
    ///
    /// @return the placeholder session-acquire handler
    @Bean
    public SessionAcquireHandler mdArtioSessionAcquireHandler() {
        return (session, acquiredInfo) -> {
            LOG.info("MD Artio session acquired: id={} compId={}/{}",
                    session.id(), session.compositeKey().localCompId(), session.compositeKey().remoteCompId());
            return new NoOpSessionHandler();
        };
    }

    /// `FixLibrary` connected to the venue's `FixEngine` over `aeron:ipc`.
    /// Library poll happens on the [LibraryPoller] background thread; the
    /// library itself is lifecycle-managed (close on Spring destroy).
    ///
    /// **Inbound session acquisition pattern.** Artio's engine fires
    /// `sessionExistsHandler.onSessionExists` on every connected library
    /// when an inbound Logon completes. The library must then explicitly
    /// call `library.requestSession(sessionId, ...)` to take ownership —
    /// `sessionAcquireHandler.onSessionAcquired` fires once the request
    /// completes. The session-exists handler here issues that request
    /// directly so all inbound MD sessions land at this library.
    ///
    /// @param engine               the venue's Artio engine
    /// @param acquireHandler       session-acquire handler bean
    /// @return the connected library
    @Bean(destroyMethod = "close")
    public FixLibrary mdArtioFixLibrary(
            final FixEngine engine,
            final SessionAcquireHandler acquireHandler) {
        final FixLibrary[] libRef = new FixLibrary[1];
        SessionExistsHandler existsHandler = (lib, sessionId, localCompId, localSubId, localLocId,
                                              remoteCompId, remoteSubId, remoteLocId,
                                              usernamePassword, logonReceivedSequenceNumber) -> {
            LOG.info("MD Artio session exists at engine: id={} localCompId={} remoteCompId={}",
                    sessionId, localCompId, remoteCompId);
            FixLibrary current = libRef[0];
            if (current != null) {
                current.requestSession(
                        sessionId,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        5_000L);
            }
        };
        LibraryConfiguration cfg = new LibraryConfiguration()
                .libraryAeronChannels(List.of("aeron:ipc"))
                .sessionAcquireHandler(acquireHandler)
                .sessionExistsHandler(existsHandler)
                .libraryConnectHandler(new LibraryConnectHandler() {
                    @Override
                    public void onConnect(final FixLibrary library) {
                        LOG.info("MD Artio FixLibrary connected: libraryId={}", library.libraryId());
                    }

                    @Override
                    public void onDisconnect(final FixLibrary library) {
                        LOG.info("MD Artio FixLibrary disconnected: libraryId={}", library.libraryId());
                    }
                });
        cfg.aeronContext().aeronDirectoryName(engine.configuration().aeronContext().aeronDirectoryName());

        FixLibrary library = FixLibrary.connect(cfg);
        libRef[0] = library;
        LOG.info("MD Artio FixLibrary launched: libraryId={}", library.libraryId());
        return library;
    }

    /// Background thread that drives `library.poll(...)` so Artio can
    /// process inbound traffic. Without this poll the library will time
    /// out from the engine's perspective.
    ///
    /// @param library    library to poll
    /// @param properties config for the idle-park duration
    /// @return the running poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    public LibraryPoller mdArtioLibraryPoller(
            final FixLibrary library,
            final ArtioProperties properties) {
        return new LibraryPoller(library, properties.marketData().libraryPollIdleMs());
    }

    /// No-op `SessionHandler` used by the placeholder acquire handler.
    /// Future commits replace this with the real MD message handler.
    private static final class NoOpSessionHandler implements SessionHandler {

        @Override
        public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                                final int libraryId, final Session session,
                                final int sequenceIndex, final long messageType,
                                final long timestampInNs, final long position,
                                final OnMessageInfo messageInfo) {
            return Action.CONTINUE;
        }

        @Override
        public void onTimeout(final int libraryId, final Session session) {
            LOG.debug("MD Artio session timeout: libraryId={} session={}", libraryId, session.id());
        }

        @Override
        public void onSlowStatus(final int libraryId, final Session session, final boolean hasBecomeSlow) {
            LOG.debug("MD Artio session slow-status change: libraryId={} session={} slow={}",
                    libraryId, session.id(), hasBecomeSlow);
        }

        @Override
        public Action onDisconnect(final int libraryId, final Session session,
                                   final DisconnectReason reason) {
            LOG.info("MD Artio session disconnect: libraryId={} session={} reason={}",
                    libraryId, session.id(), reason);
            return Action.CONTINUE;
        }

        @Override
        public void onSessionStart(final Session session) {
            LOG.info("MD Artio session start: id={} compId={}/{}",
                    session.id(), session.compositeKey().localCompId(), session.compositeKey().remoteCompId());
        }
    }

    /// Background-thread driver for `library.poll(int)`. Polls until the
    /// library closes; managed lifecycle via Spring's
    /// `initMethod="start"` / `destroyMethod="stop"`.
    public static final class LibraryPoller {

        private static final int POLL_FRAGMENT_LIMIT = 10;

        private final FixLibrary library;
        private final long idleParkNanos;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private volatile @Nullable Thread thread;

        LibraryPoller(final FixLibrary libraryArg, final int idleMs) {
            this.library = libraryArg;
            this.idleParkNanos = idleMs * 1_000_000L;
        }

        /// Starts the poll thread. Called by Spring on bean init.
        public void start() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            thread = new Thread(this::pollLoop, "md-artio-library-poller");
            thread.setDaemon(true);
            thread.start();
            LOG.info("MD Artio library poller started: idleParkNanos={}", idleParkNanos);
        }

        /// Signals the poll thread to stop and waits briefly for it to
        /// exit. Called by Spring on bean destroy.
        public void stop() {
            running.set(false);
            Thread t = thread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(2_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            LOG.info("MD Artio library poller stopped");
        }

        private void pollLoop() {
            while (running.get() && !library.isClosed()) {
                int work = library.poll(POLL_FRAGMENT_LIMIT);
                if (work == 0) {
                    LockSupport.parkNanos(idleParkNanos);
                }
            }
        }
    }
}
