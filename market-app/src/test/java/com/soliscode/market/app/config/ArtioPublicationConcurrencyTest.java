/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.artiogen.builder.SecurityStatusEncoder;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0204 — concurrent sends to several sessions of ONE Artio library, from several threads, while
/// the library's poller runs (Artio's own heartbeats and session management).
///
/// All of a library's sessions share one outbound publication (one encoder, one single-thread
/// `ExclusivePublication`). Serialized per session only (T-0152), this corrupted the encoder
/// (`IndexOutOfBoundsException` in `FixMessageEncoder.putBody`) and wedged the session.
/// `SessionOutboundWriter` now locks the publication for every send and around `library.poll()`.
@Tag("integration")
final class ArtioPublicationConcurrencyTest {

    private static final String ACCEPTOR = "PUBRACE-ACC";
    private static final int SESSIONS = 4;
    private static final int SENDER_THREADS = 4;
    private static final int MESSAGES_PER_THREAD = 5_000;
    private static final int POLL_LIMIT = 10;
    /// Initiator engine on its own library streams: engines sharing a MediaDriver cross-talk on
    /// the same streams (T-0199).
    private static final int INITIATOR_INBOUND_STREAM = 31;
    private static final int INITIATOR_OUTBOUND_STREAM = 32;

    @Test
    @DisplayName("concurrent sends to sessions of one library neither corrupt nor wedge")
    void concurrentSendsToSessionsOfOneLibraryNeitherCorruptNorWedge() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        AtomicBoolean running = new AtomicBoolean(true);
        List<Session> acceptorSessions = new CopyOnWriteArrayList<>();
        ConcurrentHashMap<Long, AtomicLong> received = new ConcurrentHashMap<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();

        MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        FixEngine acceptorEngine = null;
        FixEngine initiatorEngine = null;
        FixLibrary acceptorLibrary = null;
        FixLibrary initiatorLibrary = null;
        Thread acceptorPoller = null;
        Thread initiatorPoller = null;
        try {
            acceptorEngine = FixEngine.launch(engineConfig(driver, "pubrace-acc-")
                    .bindTo("127.0.0.1", port));
            initiatorEngine = FixEngine.launch(engineConfig(driver, "pubrace-init-")
                    .inboundLibraryStream(INITIATOR_INBOUND_STREAM)
                    .outboundLibraryStream(INITIATOR_OUTBOUND_STREAM));

            FixLibrary[] acceptorRef = new FixLibrary[1];
            LibraryConfiguration acceptorConfig = new LibraryConfiguration()
                    .libraryAeronChannels(List.of("aeron:ipc"))
                    .sessionExistsHandler((lib, sessionId, lc, ls, ll, rc, rs, rl, username, password) ->
                            lib.requestSession(sessionId, FixLibrary.NO_MESSAGE_REPLAY,
                                    FixLibrary.NO_MESSAGE_REPLAY, 5_000L))
                    .sessionAcquireHandler((session, info) -> {
                        acceptorSessions.add(session);
                        return new CountingHandler(null);
                    });
            acceptorConfig.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
            acceptorLibrary = FixLibrary.connect(acceptorConfig);
            acceptorRef[0] = acceptorLibrary;
            acceptorPoller = pollerThread(acceptorLibrary, running, failures, "pubrace-acc-poller");

            LibraryConfiguration initiatorConfig = new LibraryConfiguration()
                    .libraryAeronChannels(List.of("aeron:ipc"))
                    .sessionAcquireHandler((session, info) -> new CountingHandler(received));
            initiatorConfig.inboundLibraryStream(INITIATOR_INBOUND_STREAM);
            initiatorConfig.outboundLibraryStream(INITIATOR_OUTBOUND_STREAM);
            initiatorConfig.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
            initiatorLibrary = FixLibrary.connect(initiatorConfig);
            initiatorPoller = pollerThread(initiatorLibrary, running, failures, "pubrace-init-poller");

            awaitConnected(acceptorLibrary);
            awaitConnected(initiatorLibrary);
            for (int i = 0; i < SESSIONS; i++) {
                Reply<Session> reply = initiatorLibrary.initiate(SessionConfiguration.builder()
                        .address("127.0.0.1", port)
                        .senderCompId("PUBRACE-INIT-" + i)
                        .targetCompId(ACCEPTOR)
                        .build());
                awaitReply(reply);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (acceptorSessions.size() < SESSIONS && System.nanoTime() < deadline) {
                LockSupport.parkNanos(1_000_000L);
            }
            assertThat(acceptorSessions).hasSize(SESSIONS);
            for (final Session session : acceptorSessions) {
                assertThat(SessionOutboundWriter.publicationLock(session))
                        .as("every session of a library shares the library's publication lock")
                        .isSameAs(SessionOutboundWriter.publicationLock(acceptorRef[0]));
            }

            CountDownLatch done = new CountDownLatch(SENDER_THREADS);
            for (int t = 0; t < SENDER_THREADS; t++) {
                startSender(t, acceptorSessions, failures, done);
            }
            assertThat(done.await(60, TimeUnit.SECONDS)).as("senders finished").isTrue();
            assertThat(failures).as("no sender or poller failed (encoder corruption)").isEmpty();

            long expected = (long) SENDER_THREADS * MESSAGES_PER_THREAD;
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (total(received) < expected && System.nanoTime() < deadline) {
                LockSupport.parkNanos(5_000_000L);
            }
            assertThat(total(received)).as("every message reached its initiator (disconnects: %s)",
                    CountingHandler.DISCONNECTS + " other: " + CountingHandler.OTHER).isEqualTo(expected);
            for (final Session session : acceptorSessions) {
                assertThat(session.isActive()).as("session %s still active", session.compositeKey()).isTrue();
            }
        } finally {
            running.set(false);
            join(acceptorPoller);
            join(initiatorPoller);
            close(initiatorLibrary);
            close(acceptorLibrary);
            close(initiatorEngine);
            close(acceptorEngine);
            driver.close();
        }
    }

    private static EngineConfiguration engineConfig(final MediaDriver driver, final String prefix)
            throws IOException {
        Path logDir = Files.createTempDirectory(prefix);
        EngineConfiguration cfg = new EngineConfiguration()
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir.toString())
                .deleteLogFileDirOnStart(true)
                .monitoringFile(logDir.resolve("monitoring").toString())
                .logInboundMessages(false)
                .logOutboundMessages(false)
                .printStartupWarnings(false)
                .lookupDefaultAcceptorfixDictionary(true);
        cfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
        return cfg;
    }

    /// Starts one sender thread: [#MESSAGES_PER_THREAD] SecurityStatus messages, round-robin over the
    /// sessions.
    private static void startSender(final int threadIndex, final List<Session> acceptorSessions,
            final List<Throwable> failures, final CountDownLatch done) {
        Thread sender = new Thread(() -> {
            try {
                sendAll(threadIndex, acceptorSessions);
            } catch (final Throwable e) {
                failures.add(e);
            } finally {
                done.countDown();
            }
        }, "pubrace-sender-" + threadIndex);
        sender.start();
    }

    private static void sendAll(final int threadIndex, final List<Session> acceptorSessions) {
        // One encoder per target session: Artio stamps the session's header
        // (49/56) into the encoder, so an encoder must not hop between sessions.
        SecurityStatusEncoder[] encoders = new SecurityStatusEncoder[SESSIONS];
        for (int i = 0; i < SESSIONS; i++) {
            encoders[i] = new SecurityStatusEncoder();
            encoders[i].instrument().symbol("SYM" + threadIndex);
        }
        for (int m = 0; m < MESSAGES_PER_THREAD; m++) {
            int sessionIndex = (threadIndex + m) % SESSIONS;
            Session target = acceptorSessions.get(sessionIndex);
            SecurityStatusEncoder encoder = encoders[sessionIndex];
            encoder.securityTradingStatus(17);
            while (SessionOutboundWriter.send(target, encoder) < 0) {
                LockSupport.parkNanos(10_000L);
            }
        }
    }

    private static Thread pollerThread(final FixLibrary library, final AtomicBoolean running,
            final List<Throwable> failures, final String name) {
        Thread thread = new Thread(() -> {
            try {
                while (running.get() && !library.isClosed()) {
                    if (SessionOutboundWriter.poll(library, POLL_LIMIT) == 0) {
                        LockSupport.parkNanos(100_000L);
                    }
                }
            } catch (final Throwable e) {
                failures.add(e);
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void awaitConnected(final FixLibrary library) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!library.isConnected() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        assertThat(library.isConnected()).as("library connected").isTrue();
    }

    private static void awaitReply(final Reply<Session> reply) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (reply.isExecuting() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
        assertThat(reply.hasCompleted()).as("initiate completed: %s", reply.state()).isTrue();
    }

    private static long total(final ConcurrentHashMap<Long, AtomicLong> received) {
        long sum = 0;
        for (final AtomicLong count : received.values()) {
            sum += count.get();
        }
        return sum;
    }

    private static void join(final Thread thread) throws InterruptedException {
        if (thread != null) {
            thread.join(5_000L);
        }
    }

    private static void close(final AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (final Exception ignored) {
                // teardown
            }
        }
    }

    /// Counts inbound SecurityStatus (35=f) messages per session.
    private static final class CountingHandler implements SessionHandler {
        static final List<String> DISCONNECTS = new CopyOnWriteArrayList<>();
        static final List<String> OTHER = new CopyOnWriteArrayList<>();
        private static final long SECURITY_STATUS = 'f';
        private final ConcurrentHashMap<Long, AtomicLong> received;

        CountingHandler(final ConcurrentHashMap<Long, AtomicLong> receivedArg) {
            this.received = receivedArg;
        }

        @Override
        public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                final int libraryId, final Session session, final int sequenceIndex,
                final long messageType, final long timestampInNs, final long position,
                final OnMessageInfo messageInfo) {
            if (received != null && messageType == SECURITY_STATUS) {
                received.computeIfAbsent(session.id(), id -> new AtomicLong()).incrementAndGet();
            } else if (messageType != '0' && OTHER.size() < 20) {
                OTHER.add(buffer.getStringWithoutLengthAscii(offset, length).replace('\u0001', '|'));
            }
            return Action.CONTINUE;
        }

        @Override
        public void onTimeout(final int libraryId, final Session session) {
        }

        @Override
        public void onSlowStatus(final int libraryId, final Session session, final boolean hasBecomeSlow) {
        }

        @Override
        public Action onDisconnect(final int libraryId, final Session session, final DisconnectReason reason) {
            DISCONNECTS.add(session.compositeKey() + " " + reason);
            return Action.CONTINUE;
        }

        @Override
        public void onSessionStart(final Session session) {
        }
    }
}
