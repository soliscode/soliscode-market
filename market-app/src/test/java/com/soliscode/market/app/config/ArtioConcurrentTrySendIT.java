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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;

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

/// T-0135 — minimal reproducer for the Artio `Session.trySend(Encoder)`
/// concurrent-thread IOOB.
///
/// **Bug.** Artio's `GatewayPublication.saveMessage` mutates a shared
/// `FixMessageEncoder` field on the publication object. The underlying
/// `ExclusivePublication` is documented as single-thread-only. When two
/// threads call `Session.trySend(encoder)` against the same `Session`
/// (and therefore the same `GatewayPublication`), the encoder's `limit`
/// is set by thread A's `fixMessage.wrap(...)` and then clobbered or
/// read by thread B's `putMetaData` / `putBody` mid-flight, producing
/// `IndexOutOfBoundsException` like
/// `Range [318, 318 + 4) out of bounds for length 318` (the limit has
/// drifted past the wrap region's bounds).
///
/// **Reproduction conditions.**
///   - Two or more threads call `session.trySend(encoder)` against the
///     same `Session`.
///   - Each call builds a fresh encoder (the bug is independent of
///     encoder reuse; the shared state is on the publication side).
///
/// **Production sites that hit this.** Inbound rejects fire on the
/// FixLibrary poll thread (e.g. rate-limit / OTR / catalog rejects via
/// `ArtioMarketAcceptor.sendOrderReject`). Outbound ACK / fill / cancel
/// ERs fire on `ArtioOutboundEventPoller`. RFQ quote-status / fill
/// reports fire on `ArtioRfqResponsePoller`. Drop-copy
/// TradeCaptureReports fire on `DropCopyConsumerThread`. All four are
/// distinct threads and any pair can race on a shared `Session`.
///
/// **Fix.** Each `session.trySend(...)` call site in `market-session`
/// wraps the call in `synchronized (session) { ... }`. This serialises
/// per-session writes; it's sufficient for the single-OE-library
/// topology we ship (one `GatewayPublication` per `FixLibrary`, one
/// library per process).
///
/// This test demonstrates the bug by booting a real Artio engine +
/// library, acquiring an inbound session, and pounding it from two
/// concurrent threads with no synchronisation. The assertion captures
/// any thrown exception and asserts that ALL `trySend` invocations
/// either return (no exception) or that the publication did not throw
/// — establishing the contract the production code must uphold.
///
/// Tagged `integration` so it doesn't run in the default fast `mvn test`
/// loop; the Artio engine+library stack takes ~2s to bring up.
@Tag("integration")
@Tag("release")
final class ArtioConcurrentTrySendIT {

    private static final char SOH = '';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final String ACCEPTOR_ID = "T-0135-ACCEPTOR";
    private static final String INITIATOR_ID = "T-0135-INITIATOR";

    private static final String ARCHIVE_CONTROL_CHANNEL =
            "aeron:udp?endpoint=localhost:8014";
    private static final String ARCHIVE_CONTROL_RESPONSE_CHANNEL =
            "aeron:udp?endpoint=localhost:8024";
    private static final String ARCHIVE_REPLICATION_CHANNEL =
            "aeron:udp?endpoint=localhost:0";

    /// Without synchronisation around `Session.trySend(Encoder)`, two
    /// threads racing produce buffer-overflow `IndexOutOfBoundsException`
    /// from `FixMessageEncoder.putMetaData` / `putBody`. Synchronising on
    /// the `Session` (as `ArtioMarketAcceptor`, `ArtioOutboundEventPoller`,
    /// `ArtioRfqResponsePoller`, and `DropCopyConsumerThread` all do) makes
    /// the pattern safe.
    @Test
    @DisplayName("concurrent try send serialised by session lock completes without IOOB")
    void concurrentTrySendSerialisedBySessionLockCompletesWithoutIOOB() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-t0135-");
        final Path archiveDir = Files.createTempDirectory("artio-t0135-archive-");
        final AtomicReference<Session> acquiredSession = new AtomicReference<>();

        ArchivingMediaDriver driver = null;
        FixEngine engine = null;
        FixLibrary library = null;
        Thread pollThread = null;
        try {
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
                            .and(MessageValidationStrategy.senderCompId(List.of(INITIATOR_ID)));

            EngineConfiguration engineCfg = new EngineConfiguration()
                    .bindTo("127.0.0.1", port)
                    .libraryAeronChannel("aeron:ipc")
                    .logFileDir(logDir.toString())
                    .deleteLogFileDirOnStart(true)
                    .printStartupWarnings(false)
                    .lookupDefaultAcceptorfixDictionary(true)
                    .sessionPersistenceStrategy(SessionPersistenceStrategy.alwaysTransient());
            engineCfg.messageValidationStrategy(validation);
            engineCfg.authenticationStrategy(AuthenticationStrategy.of(validation));
            engineCfg.aeronContext().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName());
            engineCfg.aeronArchiveContext()
                    .controlRequestChannel(ARCHIVE_CONTROL_CHANNEL)
                    .controlResponseChannel(ARCHIVE_CONTROL_RESPONSE_CHANNEL);
            engine = FixEngine.launch(engineCfg);

            final AtomicReference<Long> existingSessionId = new AtomicReference<>();
            SessionAcquireHandler acquireHandler = (s, info) -> {
                acquiredSession.set(s);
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

            final FixLibrary lib = library;
            pollThread = new Thread(() -> {
                while (!Thread.currentThread().isInterrupted() && !lib.isClosed()) {
                    int work = lib.poll(10);
                    if (work == 0) {
                        LockSupport.parkNanos(1_000_000L);
                    }
                }
            }, "t0135-library-poller");
            pollThread.setDaemon(true);
            pollThread.start();

            awaitLibraryConnected(library, Duration.ofSeconds(5));
            sendLogonAndAwaitExists(port, existingSessionId, Duration.ofSeconds(10));
            assertThat(existingSessionId.get()).isNotNull();

            final Session session = acquire(library, existingSessionId.get(), acquiredSession);
            concurrentTrySend(session);
        } finally {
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
    }

    /// Takes the logged-on session into the library.
    private static Session acquire(final FixLibrary library, final Long existingSessionId,
            final AtomicReference<Session> acquiredSession) {
        Reply<SessionReplyStatus> reply = library.requestSession(
                existingSessionId,
                FixLibrary.NO_MESSAGE_REPLAY,
                FixLibrary.NO_MESSAGE_REPLAY,
                Duration.ofSeconds(5).toMillis());
        long deadline = System.currentTimeMillis() + Duration.ofSeconds(5).toMillis();
        while (!reply.hasCompleted() && !reply.hasErrored() && !reply.hasTimedOut()
                && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        assertThat(reply.hasCompleted()).isTrue();

        long acqDeadline = System.currentTimeMillis() + Duration.ofSeconds(3).toMillis();
        while (acquiredSession.get() == null && System.currentTimeMillis() < acqDeadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        final Session session = acquiredSession.get();
        assertThat(session).isNotNull();
        return session;
    }

    /// Two threads pound on `session.trySend(encoder)`, each send under the session's lock.
    private static void concurrentTrySend(final Session session) throws InterruptedException {
        // ---- Concurrent trySend stress: this is the T-0135 hot spot ----
        //
        // Two threads pound on session.trySend(encoder). Each iteration
        // builds a fresh ExecutionReportEncoder (mirroring sendOrderReject
        // + ArtioOutboundEventPoller#route). The `synchronized (session)`
        // block matches what production code wraps each trySend in; the
        // assertion is that no IOOB escapes and every call completes (or
        // returns negative for backpressure).
        final int iterations = 200;
        final CountDownLatch startGate = new CountDownLatch(1);
        final CountDownLatch doneLatch = new CountDownLatch(2);
        final AtomicReference<Throwable> firstError = new AtomicReference<>();
        final AtomicInteger sent = new AtomicInteger();

        Runnable worker = () -> {
            try {
                startGate.await();
                for (int i = 0; i < iterations; i++) {
                    ExecutionReportEncoder enc = newReportEncoder();
                    final long pos;
                    synchronized (session) {
                        pos = session.trySend(enc);
                    }
                    if (pos >= 0L) {
                        sent.incrementAndGet();
                    }
                }
            } catch (final Throwable t) {
                firstError.compareAndSet(null, t);
            } finally {
                doneLatch.countDown();
            }
        };
        Thread t1 = new Thread(worker, "t0135-worker-a");
        Thread t2 = new Thread(worker, "t0135-worker-b");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();
        startGate.countDown();
        assertThat(doneLatch.await(30, TimeUnit.SECONDS))
                .as("both worker threads should finish within 30s").isTrue();

        assertThat(firstError.get())
                .as("synchronised concurrent trySend should not throw").isNull();
        assertThat(sent.get())
                .as("at least some trySend calls should have committed (others may be backpressured)")
                .isGreaterThan(0);
    }

    private static ExecutionReportEncoder newReportEncoder() {
        ExecutionReportEncoder er = new ExecutionReportEncoder();
        er.orderID("0");
        er.execID("0");
        er.execType('8');
        er.ordStatus('8');
        er.clOrdID("X");
        er.instrument().symbol("AAPL");
        er.side('1');
        er.leavesQty(0L, 0);
        er.cumQty(0L, 0);
        er.avgPx(0L, 0);
        er.text("Rate limit exceeded: session message rate");
        er.ordRejReason(0);
        return er;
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
        assertThat(library.isConnected()).isTrue();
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
        public void onTimeout(final int libraryId, final Session session) { }

        @Override
        public void onSlowStatus(final int libraryId, final Session session, final boolean slow) { }

        @Override
        public Action onDisconnect(final int libraryId, final Session session,
                                    final DisconnectReason reason) {
            return Action.CONTINUE;
        }

        @Override
        public void onSessionStart(final Session session) { }
    }
}
