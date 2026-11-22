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
import java.util.function.IntSupplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.marketdata.fixmd.MdRequestedEntryTypes;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;
import uk.co.real_logic.artio.validation.SessionPersistenceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0121 — Step 1 smoke test for [MdArtioSessionHandler].
///
/// **What this exercises**: end-to-end FixEngine + FixLibrary acquire +
/// MdArtioSessionHandler over real TCP. A client connects, sends `35=A
/// Logon`, then sends `35=V MarketDataRequest`. We assert the test
/// receiver observed the dispatched subscribe with the correct symbol,
/// MDReqID, and incremental flag.
///
/// **Migration guarantee**: replaces the QFJ `fromApp` → `handleMarketDataRequest`
/// path on the inbound side; the OTF walk surfaces every standard tag
/// the legacy QFJ acceptor reads (`Symbol 55`, `MDReqID 262`,
/// `SubscriptionRequestType 263`, `MDUpdateType 265`).
@Tag("integration")
final class MdArtioSessionHandlerSmokeTest {

    private static final char SOH = '';
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS").withZone(ZoneOffset.UTC);
    private static final String ACCEPTOR_ID = "MD-HANDLER-ACCEPTOR";
    private static final String INITIATOR_ID = "MD-HANDLER-INITIATOR";

    // Different from MdArtioLibrarySmokeTest ports to avoid CI cohabitation.
    private static final String ARCHIVE_CONTROL_CHANNEL =
            "aeron:udp?endpoint=localhost:8011";
    private static final String ARCHIVE_CONTROL_RESPONSE_CHANNEL =
            "aeron:udp?endpoint=localhost:8021";
    private static final String ARCHIVE_REPLICATION_CHANNEL =
            "aeron:udp?endpoint=localhost:0";

    @Test
    void inbound35vDispatchesSubscribeViaReceiver() throws Exception {
        final int port = allocateEphemeralPort();
        final Path logDir = Files.createTempDirectory("artio-md-handler-");
        final Path archiveDir = Files.createTempDirectory("artio-md-handler-archive-");
        final CapturingReceiver receiver = new CapturingReceiver();

        ArchivingMediaDriver driver = null;
        FixEngine engine = null;
        FixLibrary library = null;
        Thread pollThread = null;
        try {
            driver = ArchivingMediaDriver.launch(
                    new MediaDriver.Context()
                            .threadingMode(ThreadingMode.SHARED)
                            .dirDeleteOnStart(true)
                            .dirDeleteOnShutdown(true),
                    new Archive.Context()
                            .archiveDir(archiveDir.toFile())
                            .threadingMode(ArchiveThreadingMode.SHARED)
                            .controlChannel(ARCHIVE_CONTROL_CHANNEL)
                            .replicationChannel(ARCHIVE_REPLICATION_CHANNEL)
                            .deleteArchiveOnStart(true));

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
                    .sessionPersistenceStrategy(SessionPersistenceStrategy.alwaysTransient());
            engineCfg.messageValidationStrategy(validation);
            engineCfg.authenticationStrategy(AuthenticationStrategy.of(validation));
            engineCfg.aeronContext().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName());
            engineCfg.aeronArchiveContext()
                    .controlRequestChannel(ARCHIVE_CONTROL_CHANNEL)
                    .controlResponseChannel(ARCHIVE_CONTROL_RESPONSE_CHANNEL);
            engine = FixEngine.launch(engineCfg);

            final AtomicReference<Long> existingSessionId = new AtomicReference<>();
            final AtomicReference<Session> acquiredSession = new AtomicReference<>();
            SessionAcquireHandler acquireHandler = (session, info) -> {
                acquiredSession.set(session);
                return new MdArtioSessionHandler(receiver);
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

            pollThread = startPoller(library);

            awaitLibraryConnected(library, Duration.ofSeconds(5));

            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port),
                        (int) Duration.ofSeconds(5).toMillis());
                socket.setSoTimeout(50);
                OutputStream out = socket.getOutputStream();

                // Logon (seq=1)
                out.write(buildLogonFrame());
                out.flush();
                awaitNonNull(existingSessionId, Duration.ofSeconds(10));
                drainSocket(socket);

                // Library acquires the session so handler.onMessage fires.
                Reply<SessionReplyStatus> reply = library.requestSession(
                        existingSessionId.get(),
                        FixLibrary.NO_MESSAGE_REPLAY,
                        FixLibrary.NO_MESSAGE_REPLAY,
                        Duration.ofSeconds(5).toMillis());
                awaitReplyDone(reply, Duration.ofSeconds(5));
                assertThat(reply.hasCompleted()).isTrue();
                assertThat(reply.resultIfPresent()).isEqualTo(SessionReplyStatus.OK);
                awaitNonNull(acquiredSession, Duration.ofSeconds(3));

                // 35=V (seq=2) — subscribe with incremental MDUpdateType=1.
                out.write(buildMarketDataRequestFrame(2, "MDR-001", "AAPL", '1', '1'));
                out.flush();

                awaitDispatch(() -> receiver.subscribeCount, socket);

                assertThat(receiver.subscribeCount).as("subscribe dispatch count").isEqualTo(1);
                assertThat(receiver.lastSymbol).isEqualTo("AAPL");
                assertThat(receiver.lastMdReqId).isEqualTo("MDR-001");
                assertThat(receiver.lastIncremental).isTrue();

                // T-0169: a 35=V (seq=3) carrying ApplBegSeqNo(1182)/ApplEndSeqNo(1183)
                // routes to onReplayRequest, not onSubscribe.
                out.write(buildMarketDataReplayFrame(3, "MDR-002", "AAPL", 5L, 8L));
                out.flush();
                awaitDispatch(() -> receiver.replayCount, socket);
            }

            assertThat(receiver.subscribeCount).as("subscribe count unchanged by replay").isEqualTo(1);
            assertThat(receiver.lastEntryTypes).as("T-0216: the MDEntryType list reaches the receiver")
                    .isEqualTo(MdRequestedEntryTypes.BID | MdRequestedEntryTypes.TRADE);
            assertThat(receiver.replayCount).as("replay dispatch count").isEqualTo(1);
            assertThat(receiver.lastSymbol).isEqualTo("AAPL");
            assertThat(receiver.lastMdReqId).isEqualTo("MDR-002");
            assertThat(receiver.lastFromSeq).isEqualTo(5L);
            assertThat(receiver.lastToSeq).isEqualTo(8L);
        } finally {
            stopAll(pollThread, library, engine, driver);
        }
    }

    private static Thread startPoller(final FixLibrary lib) {
        final Thread pollThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted() && !lib.isClosed()) {
                int work = lib.poll(10);
                if (work == 0) {
                    LockSupport.parkNanos(1_000_000L);
                }
            }
        }, "md-handler-library-poller");
        pollThread.setDaemon(true);
        pollThread.start();
        return pollThread;
    }

    /// Drains the socket until the count is above zero, for up to 10 s.
    private static void awaitDispatch(final IntSupplier count, final Socket socket) throws IOException {
        long deadline = System.currentTimeMillis() + Duration.ofSeconds(10).toMillis();
        while (count.getAsInt() == 0 && System.currentTimeMillis() < deadline) {
            drainSocket(socket);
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

    private static void drainSocket(final Socket socket) throws IOException {
        byte[] buf = new byte[2048];
        int avail = socket.getInputStream().available();
        if (avail > 0) {
            socket.getInputStream().read(buf, 0, Math.min(buf.length, avail));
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
        assertThat(library.isConnected()).as("library connect within %s", timeout).isTrue();
    }

    private static <T> void awaitNonNull(final AtomicReference<T> ref, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (ref.get() == null && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
        }
        assertThat(ref.get()).as("ref populated within %s", timeout).isNotNull();
    }

    private static void awaitReplyDone(final Reply<?> reply, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (!reply.hasCompleted() && !reply.hasErrored() && !reply.hasTimedOut()
                && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(20_000_000L);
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
        return wrapWithHeaderAndChecksum(body);
    }

    private static byte[] buildMarketDataRequestFrame(final int seqNum, final String mdReqId,
                                                       final String symbol, final char subType,
                                                       final char mdUpdateType) {
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=V" + SOH
                + "34=" + seqNum + SOH
                + "49=" + INITIATOR_ID + SOH
                + "56=" + ACCEPTOR_ID + SOH
                + "52=" + sendingTime + SOH
                + "262=" + mdReqId + SOH
                + "263=" + subType + SOH
                + "264=10" + SOH
                + "265=" + mdUpdateType + SOH
                + "267=2" + SOH    // NoMDEntryTypes
                + "269=0" + SOH    // MDEntryType=Bid
                + "269=2" + SOH    // MDEntryType=Trade
                + "146=1" + SOH    // NoRelatedSym
                + "55=" + symbol + SOH;
        return wrapWithHeaderAndChecksum(body);
    }

    private static byte[] buildMarketDataReplayFrame(final int seqNum, final String mdReqId,
                                                     final String symbol,
                                                     final long fromSeq, final long toSeq) {
        final String sendingTime = SENDING_TIME_FMT.format(Instant.now());
        final String body =
                "35=V" + SOH
                + "34=" + seqNum + SOH
                + "49=" + INITIATOR_ID + SOH
                + "56=" + ACCEPTOR_ID + SOH
                + "52=" + sendingTime + SOH
                + "262=" + mdReqId + SOH
                + "263=1" + SOH    // SubscriptionRequestType=1
                + "264=10" + SOH
                + "265=1" + SOH    // MDUpdateType=incremental
                + "267=1" + SOH    // NoMDEntryTypes
                + "269=0" + SOH    // MDEntryType=Bid
                + "146=1" + SOH    // NoRelatedSym
                + "55=" + symbol + SOH
                + "1182=" + fromSeq + SOH   // ApplBegSeqNo
                + "1183=" + toSeq + SOH;    // ApplEndSeqNo
        return wrapWithHeaderAndChecksum(body);
    }

    private static byte[] wrapWithHeaderAndChecksum(final String body) {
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

    /// Test [MdRequestReceiver] that records every dispatch.
    private static final class CapturingReceiver implements MdRequestReceiver {

        volatile int subscribeCount;
        volatile int unsubscribeCount;
        volatile int disconnectCount;
        volatile int replayCount;
        volatile String lastSymbol;
        volatile String lastMdReqId;
        volatile boolean lastIncremental;
        volatile int lastNoRelatedSym;
        volatile long lastFromSeq;
        volatile long lastToSeq;
        volatile int lastEntryTypes;

        @Override
        public boolean onSubscribe(final Session session,
                                    final byte[] symbolAscii, final int symbolLength,
                                    final byte[] mdReqIdAscii, final int mdReqIdLength,
                                    final boolean incremental, final int noRelatedSym,
                                    final int entryTypes) {
            lastEntryTypes = entryTypes;
            return onSubscribe(session, symbolAscii, symbolLength, mdReqIdAscii, mdReqIdLength,
                    incremental, noRelatedSym);
        }

        @Override
        public boolean onSubscribe(final Session session,
                                    final byte[] symbolAscii, final int symbolLength,
                                    final byte[] mdReqIdAscii, final int mdReqIdLength,
                                    final boolean incremental, final int noRelatedSym) {
            lastSymbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
            lastMdReqId = new String(mdReqIdAscii, 0, mdReqIdLength, StandardCharsets.US_ASCII);
            lastIncremental = incremental;
            lastNoRelatedSym = noRelatedSym;
            subscribeCount++;
            return true;
        }

        @Override
        public void onUnsubscribe(final Session session,
                                   final byte[] symbolAscii, final int symbolLength,
                                   final byte[] mdReqIdAscii, final int mdReqIdLength) {
            lastSymbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
            lastMdReqId = new String(mdReqIdAscii, 0, mdReqIdLength, StandardCharsets.US_ASCII);
            unsubscribeCount++;
        }

        @Override
        public void onReplayRequest(final Session session,
                                    final byte[] symbolAscii, final int symbolLength,
                                    final byte[] mdReqIdAscii, final int mdReqIdLength,
                                    final long fromSeq, final long toSeq) {
            lastSymbol = new String(symbolAscii, 0, symbolLength, StandardCharsets.US_ASCII);
            lastMdReqId = new String(mdReqIdAscii, 0, mdReqIdLength, StandardCharsets.US_ASCII);
            lastFromSeq = fromSeq;
            lastToSeq = toSeq;
            replayCount++;
        }

        @Override
        public void onSessionDisconnect(final Session session) {
            disconnectCount++;
        }
    }
}
