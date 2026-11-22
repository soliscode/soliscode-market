/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;
import uk.co.real_logic.artio.validation.SessionPersistenceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0121 — smoke tests for the Artio MD acceptor path.
///
/// **engineAtMdPortAcceptsLogonWithValidationStrategy**: validates an
/// Artio engine bound to the MD port + canonical
/// `MessageValidationStrategy` + `AuthenticationStrategy` pair accepts
/// a FIX 4.4 Logon over raw TCP and responds with `35=A`. No FixLibrary
/// attached; Logon round-trip at engine's session-protocol layer.
///
/// **inboundLogonIsAcquiredByLibrary**: validates the full
/// `ArchivingMediaDriver` + Aeron Archive + engine + library + acquire
/// path — the foundation T-0121's MD session handler will plug into.
/// Uses the canonical Artio sample-server Archive setup
/// (controlChannel + controlResponseChannel + replicationChannel) and
/// the canonical library setup (sessionAcquireHandler +
/// sessionExistsHandler).
@Tag("integration")
final class MdArtioLibrarySmokeTest {

    private static final char SOH = '';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final String ACCEPTOR_ID = "MD-SMOKE-ACCEPTOR";
    private static final String INITIATOR_ID = "MD-SMOKE-INITIATOR";

    // Canonical Artio sample-server Archive channels. Fixed ports rather
    // than ephemeral — `controlChannel` must be known so the engine's
    // archive-client can connect to it. Port collisions in CI are
    // mitigated by surefire forking + the rare cohabitation of these
    // smoke tests; if a collision shows up, bump the base port.
    private static final String ARCHIVE_CONTROL_CHANNEL =
            "aeron:udp?endpoint=localhost:8010";
    private static final String ARCHIVE_CONTROL_RESPONSE_CHANNEL =
            "aeron:udp?endpoint=localhost:8020";
    private static final String ARCHIVE_REPLICATION_CHANNEL =
            "aeron:udp?endpoint=localhost:0";

    @Test
    void engineAtMdPortAcceptsLogonWithValidationStrategy() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-md-smoke-");

        MediaDriver driver = null;
        FixEngine engine = null;
        try {
            driver = MediaDriver.launch(new MediaDriver.Context()
                    .threadingMode(ThreadingMode.SHARED)
                    .dirDeleteOnStart(true)
                    .dirDeleteOnShutdown(true));

            MessageValidationStrategy validation =
                    MessageValidationStrategy.targetCompId(ACCEPTOR_ID)
                            .and(MessageValidationStrategy.senderCompId(
                                    List.of(INITIATOR_ID)));

            EngineConfiguration cfg = new EngineConfiguration()
                    .bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc")
                    .logFileDir(logDir.toString())
                    .deleteLogFileDirOnStart(true)
                    .logInboundMessages(false)
                    .logOutboundMessages(false)
                    .printStartupWarnings(false)
                    .lookupDefaultAcceptorfixDictionary(true);
            cfg.messageValidationStrategy(validation);
            cfg.authenticationStrategy(AuthenticationStrategy.of(validation));
            cfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());

            engine = FixEngine.launch(cfg);

            byte[] response = sendLogonAndReadResponse(port);
            String responseString = new String(response, StandardCharsets.US_ASCII);

            assertThat(responseString)
                    .as("Artio engine FIX response on Logon (MD acceptor with validation)")
                    .startsWith("8=FIX.4.4" + SOH)
                    .contains(SOH + "35=A" + SOH)
                    .contains(SOH + "49=" + ACCEPTOR_ID + SOH)
                    .contains(SOH + "56=" + INITIATOR_ID + SOH);
        } finally {
            if (engine != null) {
                engine.close();
            }
            if (driver != null) {
                driver.close();
            }
        }
    }

    /// T-0121 — full library-acquire smoke test.
    ///
    /// **The handoff pattern**: in Artio, `sessionAcquireHandler` does
    /// NOT fire automatically on inbound Logon. The engine holds the
    /// session and fires `sessionExistsHandler.onSessionExists` to
    /// notify libraries that a session is available. A library must
    /// then call `library.requestSession(sessionId, ...)` to acquire
    /// it — at which point `sessionAcquireHandler.onSessionAcquired`
    /// fires for that library.
    ///
    /// This is the pattern Artio's own
    /// `AbstractGatewayToGatewaySystemTest.acquireAcceptingSession`
    /// uses: await sessionExists → call requestSession → assert
    /// acquire.
    @Test
    void inboundLogonIsAcquiredByLibrary() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-md-acquire-");
        final Path archiveDir = Files.createTempDirectory("artio-md-acquire-archive-");
        final AtomicReference<Session> acquiredSession = new AtomicReference<>();

        ArchivingMediaDriver driver = null;
        FixEngine engine = null;
        FixLibrary library = null;
        Thread pollThread = null;
        try {
            // Canonical sample-server pattern: ArchivingMediaDriver
            // bundles the Aeron Media Driver + Archive. Required for
            // Artio's engine⟷library protocol; plain MediaDriver isn't
            // enough.
            MediaDriver.Context driverCtx = new MediaDriver.Context()
                    .threadingMode(ThreadingMode.SHARED)
                    .dirDeleteOnStart(true)
                    .dirDeleteOnShutdown(true);
            Archive.Context archiveCtx = new Archive.Context()
                    .archiveDir(archiveDir.toFile())
                    .threadingMode(ArchiveThreadingMode.SHARED)
                    .controlChannel(ARCHIVE_CONTROL_CHANNEL)
                    .replicationChannel(ARCHIVE_REPLICATION_CHANNEL)
                    .deleteArchiveOnStart(true);
            driver = ArchivingMediaDriver.launch(driverCtx, archiveCtx);

            MessageValidationStrategy validation =
                    MessageValidationStrategy.targetCompId(ACCEPTOR_ID)
                            .and(MessageValidationStrategy.senderCompId(
                                    List.of(INITIATOR_ID)));

            EngineConfiguration engineCfg = new EngineConfiguration()
                    .bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc")
                    .logFileDir(logDir.toString())
                    .deleteLogFileDirOnStart(true)
                    .printStartupWarnings(false)
                    .lookupDefaultAcceptorfixDictionary(true)
                    // Transient persistence — sessions live only as long
                    // as the engine; no replay index needed. Aligns with
                    // ADR 032 Q2 (in-memory store).
                    .sessionPersistenceStrategy(SessionPersistenceStrategy.alwaysTransient());
            engineCfg.messageValidationStrategy(validation);
            engineCfg.authenticationStrategy(AuthenticationStrategy.of(validation));
            engineCfg.aeronContext().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName());
            // Wire the engine's archive client to the Archive's control
            // channels (canonical sample-server pattern).
            engineCfg.aeronArchiveContext()
                    .controlRequestChannel(ARCHIVE_CONTROL_CHANNEL)
                    .controlResponseChannel(ARCHIVE_CONTROL_RESPONSE_CHANNEL);
            engine = FixEngine.launch(engineCfg);

            // Capture session ID when engine signals it exists.
            final AtomicReference<Long> existingSessionId = new AtomicReference<>();
            SessionAcquireHandler acquireHandler = (session, info) -> {
                acquiredSession.set(session);
                return new NoOpSessionHandler();
            };
            SessionExistsHandler existsHandler =
                    (lib, sid, lc, ls, ll, rc, rs, rl, ucp, lo) -> existingSessionId.set(sid);
            LibraryConfiguration libCfg = new LibraryConfiguration()
                    .libraryAeronChannels(List.of("aeron:ipc"))
                    .sessionAcquireHandler(acquireHandler)
                    .sessionExistsHandler(existsHandler);
            libCfg.messageValidationStrategy(validation);
            libCfg.aeronContext().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName());
            library = FixLibrary.connect(libCfg);

            pollThread = startPoller(library, "md-acquire-library-poller");

            awaitLibraryConnected(library, Duration.ofSeconds(5));

            // Send Logon; engine accepts, fires sessionExistsHandler.
            sendLogonAndAwaitExists(port, existingSessionId, Duration.ofSeconds(10));

            assertThat(existingSessionId.get())
                    .as("Engine should signal session exists after inbound Logon")
                    .isNotNull();

            // Now request the session — sessionAcquireHandler fires
            // synchronously when the request completes successfully.
            Reply<SessionReplyStatus> reply = library.requestSession(
                    existingSessionId.get(),
                    FixLibrary.NO_MESSAGE_REPLAY,
                    FixLibrary.NO_MESSAGE_REPLAY,
                    Duration.ofSeconds(5).toMillis());
            awaitReply(reply, Duration.ofSeconds(5));

            assertThat(reply.hasCompleted())
                    .as("requestSession reply (status=%s)",
                            reply.hasCompleted() ? reply.resultIfPresent() : reply)
                    .isTrue();
            assertThat(reply.resultIfPresent()).isEqualTo(SessionReplyStatus.OK);

            // Wait briefly for the acquire callback to fire after the
            // reply completes. May be the same poll cycle.
            awaitAcquired(acquiredSession, Duration.ofSeconds(3));

            assertThat(acquiredSession.get())
                    .as("sessionAcquireHandler should fire after requestSession completes")
                    .isNotNull();
        } finally {
            stopAll(pollThread, library, engine, driver);
        }
    }

    private static Thread startPoller(final FixLibrary lib, final String name) {
        final Thread pollThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted() && !lib.isClosed()) {
                int work = lib.poll(10);
                if (work == 0) {
                    LockSupport.parkNanos(1_000_000L);
                }
            }
        }, name);
        pollThread.setDaemon(true);
        pollThread.start();
        return pollThread;
    }

    /// Waits while the reply executes (EXECUTING → COMPLETED|ERRORED|TIMED_OUT), up to `timeout`.
    private static void awaitReply(final Reply<?> reply, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (reply.isExecuting()) {
            if (reply.hasCompleted() || reply.hasErrored() || reply.hasTimedOut()) {
                break;
            }
            if (System.currentTimeMillis() > deadline) {
                break;
            }
            LockSupport.parkNanos(20_000_000L);
        }
    }

    private static void awaitAcquired(final AtomicReference<Session> acquiredSession, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (acquiredSession.get() == null && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
    }

    private static void stopAll(final @Nullable Thread pollThread, final @Nullable FixLibrary library,
                                final @Nullable FixEngine engine, final @Nullable ArchivingMediaDriver driver)
            throws InterruptedException {
        if (pollThread != null) {
            pollThread.interrupt();
            pollThread.join(2_000L);
        }
        if (library != null) {
            library.close();
        }
        if (engine != null) {
            engine.close();
        }
        if (driver != null) {
            driver.close();
        }
    }

    private static int allocateEphemeralPort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void awaitLibraryConnected(final FixLibrary library, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!library.isConnected() && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        assertThat(library.isConnected())
                .as("Library failed to connect to engine within %s", timeout)
                .isTrue();
    }

    private static byte[] sendLogonAndReadResponse(final int port) throws IOException {
        final byte[] frame = buildLogonFrame();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port),
                    (int) Duration.ofSeconds(5).toMillis());
            socket.setSoTimeout((int) Duration.ofSeconds(5).toMillis());

            OutputStream out = socket.getOutputStream();
            out.write(frame);
            out.flush();

            byte[] buf = new byte[2048];
            long deadline = System.currentTimeMillis() + Duration.ofSeconds(5).toMillis();
            int total = 0;
            while (total == 0 && System.currentTimeMillis() < deadline) {
                int avail = socket.getInputStream().available();
                if (avail > 0) {
                    total = socket.getInputStream().read(buf, 0, Math.min(buf.length, avail));
                    break;
                }
                LockSupport.parkNanos(50_000_000L);
            }
            if (total <= 0) {
                throw new IOException("No FIX response received within 5s");
            }
            final byte[] response = new byte[total];
            System.arraycopy(buf, 0, response, 0, total);
            return response;
        }
    }

    private static void sendLogonAndAwaitExists(final int port,
                                                 final AtomicReference<Long> ref,
                                                 final Duration timeout) throws IOException {
        final byte[] frame = buildLogonFrame();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port),
                    (int) Duration.ofSeconds(5).toMillis());
            socket.setSoTimeout(50);

            OutputStream out = socket.getOutputStream();
            out.write(frame);
            out.flush();

            byte[] buf = new byte[2048];
            long deadline = System.currentTimeMillis() + timeout.toMillis();
            while (ref.get() == null && System.currentTimeMillis() < deadline) {
                int avail = socket.getInputStream().available();
                if (avail > 0) {
                    socket.getInputStream().read(buf, 0, Math.min(buf.length, avail));
                } else {
                    LockSupport.parkNanos(20_000_000L);
                }
            }
        }
    }

    private static byte[] buildLogonFrame() {
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=A" + SOH
                + "34=1" + SOH
                + "49=" + INITIATOR_ID + SOH
                + "56=" + ACCEPTOR_ID + SOH
                + "52=" + sendingTime + SOH
                + "98=0" + SOH
                + "108=30" + SOH
                + "141=Y" + SOH;
        final String beginAndLen = "8=FIX.4.4" + SOH + "9=" + body.length() + SOH;
        final String unchecked = beginAndLen + body;
        final int checksum = computeChecksum(unchecked.getBytes(StandardCharsets.US_ASCII));
        final String frame = unchecked + "10=" + String.format("%03d", checksum) + SOH;
        return frame.getBytes(StandardCharsets.US_ASCII);
    }

    private static int computeChecksum(final byte[] frameBytes) {
        int sum = 0;
        for (final byte b : frameBytes) {
            sum += b & 0xFF;
        }
        return sum & 0xFF;
    }

    /// No-op `SessionHandler` for the acquire smoke test. Future T-0121
    /// commits replace this with the real MD message handler that
    /// decodes `35=V` and dispatches via `MdFixAcceptorBridge`.
    private static final class NoOpSessionHandler implements SessionHandler {

        @Override
        public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                                final int libraryId, final Session session,
                                final int sequenceIndex, final long messageType,
                                final long timestampInNs, final long position,
                                final OnMessageInfo messageInfo) {
            return Action.CONTINUE;
        }

        @Override public void onTimeout(final int libraryId, final Session session) { }
        @Override public void onSlowStatus(final int libraryId, final Session session, final boolean s) { }

        @Override
        public Action onDisconnect(final int libraryId, final Session session,
                                   final DisconnectReason reason) {
            return Action.CONTINUE;
        }

        @Override public void onSessionStart(final Session session) { }
    }
}
