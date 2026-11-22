/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.session.artiogen.builder.ExecutionReportEncoder;
import com.soliscode.market.session.artiogen.builder.HeaderEncoder;

import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionWriter;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;
import uk.co.real_logic.artio.validation.SessionPersistenceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0269 — the Artio contract the order-entry spare's session store rests on: an engine that
/// logs its outbound messages, filled through `FixLibrary.followerSession` with messages another
/// engine sent, answers a client's ResendRequest with those messages (`PossDupFlag=Y`) and
/// gap-fills the numbers it holds nothing for; the client logs on without a reset and its
/// numbers continue.
final class ArtioFollowerSessionResendTest {

    private static final java.util.Queue<String> DIAG = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final String VENUE = "VENUE";
    private static final String CLIENT = "CLIENT1";
    private static final int ARCHIVE_LOCAL_CONTROL_STREAM = 7010;

    @Test
    void replicatedMessagesAreResentAndTheMarginIsGapFilled() throws Exception {
        Path dir = Files.createTempDirectory("artio-follower-");
        int port = freePort();
        int archivePort = freePort();
        MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(dir.resolve("aeron").toString())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        Archive archive = Archive.launch(new Archive.Context()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .archiveDir(dir.resolve("archive").toFile())
                .threadingMode(ArchiveThreadingMode.SHARED)
                .controlChannel("aeron:udp?endpoint=localhost:" + archivePort)
                .localControlStreamId(ARCHIVE_LOCAL_CONTROL_STREAM)
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false)
                .archiveId(77)
                .deleteArchiveOnStart(true));
        EngineConfiguration engineCfg = new EngineConfiguration()
                .bindTo("127.0.0.1", port)
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(dir.resolve("artio").toString())
                .deleteLogFileDirOnStart(true)
                .logInboundMessages(true)
                .logOutboundMessages(true)
                .printStartupWarnings(false)
                .lookupDefaultAcceptorfixDictionary(true)
                .messageValidationStrategy(MessageValidationStrategy.none())
                .authenticationStrategy(AuthenticationStrategy.none())
                .sessionPersistenceStrategy(SessionPersistenceStrategy.alwaysPersistent());
        engineCfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
        engineCfg.errorHandlerFactory(errorBuffer -> throwable -> DIAG.add("engine error: " + throwable));
        engineCfg.aeronArchiveContext()
                .aeronDirectoryName(driver.aeronDirectoryName())
                .controlRequestChannel("aeron:ipc")
                .controlRequestStreamId(ARCHIVE_LOCAL_CONTROL_STREAM)
                .controlResponseChannel("aeron:ipc");
        FixEngine engine = FixEngine.launch(engineCfg);
        AtomicReference<Session> acquired = new AtomicReference<>();
        AtomicInteger margin = new AtomicInteger();
        LibraryConfiguration libCfg = new LibraryConfiguration()
                .libraryAeronChannels(List.of("aeron:ipc"))
                .sessionAcquireHandler((session, info) -> {
                    DIAG.add("acquired " + session.compositeKey() + " sent=" + session.lastSentMsgSeqNum()
                            + " recv=" + session.lastReceivedMsgSeqNum() + " state=" + session.state());
                    if (margin.get() > 0) {
                        // The spare takes the session over, before the client is back and again when it
                        // is: the last number it holds a message for (3) plus the margin, and the last one
                        // received (1). The offline session does not carry the received number over.
                        if (session.lastSentMsgSeqNum() < 3 + margin.get()) {
                            session.lastSentMsgSeqNum(3 + margin.get());
                        }
                        if (session.lastReceivedMsgSeqNum() < 1) {
                            session.lastReceivedMsgSeqNum(1);
                        }
                    }
                    acquired.set(session);
                    return new Handler();
                })
                .sessionExistsHandler((lib, sessionId, lc, ls, ll, rc, rs, rl, seq, index) -> {
                    DIAG.add("exists " + sessionId + " " + lc + "->" + rc + " seq=" + seq);
                    lib.requestSession(sessionId, FixLibrary.NO_MESSAGE_REPLAY, FixLibrary.NO_MESSAGE_REPLAY,
                                5_000L);
                });
        libCfg.aeronContext().aeronDirectoryName(driver.aeronDirectoryName());
        libCfg.errorHandlerFactory(errorBuffer -> throwable -> DIAG.add("library error: " + throwable));
        FixLibrary library = FixLibrary.connect(libCfg);
        Thread poller = new Thread(() -> {
            while (!library.isClosed()) {
                if (SessionOutboundWriter.poll(library, 10) == 0) {
                    LockSupport.parkNanos(500_000L);
                }
            }
        }, "follower-test-poller");
        poller.setDaemon(true);
        poller.start();
        ResumingOrderEntryClient client = new ResumingOrderEntryClient(CLIENT, VENUE);
        try {
            awaitTrue(library::isConnected, "library connected");

            // The active engine sent three reports; the spare is given them.
            HeaderEncoder followerHeader = new HeaderEncoder();
            followerHeader.senderCompID(CLIENT).targetCompID(VENUE); // keyed as the client's Logon is
            Reply<SessionWriter> reply = SessionOutboundWriter.followerSession(library, followerHeader, 5_000L);
            awaitTrue(() -> !reply.isExecuting(), "follower session");
            SessionWriter writer = reply.resultIfPresent();
            assertThat(writer).as("follower session: %s", reply.state()).isNotNull();
            for (int seq = 1; seq <= 3; seq++) {
                byte[] message = report(seq, "E" + seq);
                long position = SessionOutboundWriter.followerSend(library, writer,
                        new UnsafeBuffer(message), 0, message.length, seq, new ExecutionReportEncoder().messageType());
                assertThat(position).isPositive();
            }

            // The client had received only the first, and logs on without a reset (its own next number 2).
            ResumingOrderEntryClient resumed = client;
            margin.set(10);
            AtomicReference<Reply<SessionReplyStatus>> offline = new AtomicReference<>();
            SessionOutboundWriter.locked(library, () -> {
                offline.set(library.requestSession(writer.id(), FixLibrary.NO_MESSAGE_REPLAY,
                        FixLibrary.NO_MESSAGE_REPLAY, 5_000L));
                return 0;
            });
            awaitTrue(() -> !offline.get().isExecuting(), "offline session");
            DIAG.add("offline reply " + offline.get().state() + " " + offline.get().resultIfPresent());
            resumed.sequenceNumbers(2, 2);
            assertThat(resumed.connect("127.0.0.1", port, false, Duration.ofSeconds(10)))
                    .as("logon: %s, reports %s, connected %s", DIAG, resumed.executionReports(), resumed.connected())
                    .isTrue();
            awaitTrue(() -> resumed.executionReports().size() >= 2, "resent reports");
            awaitTrue(() -> resumed.expectedInbound() > 14, "gap filled to the logon");
            assertThat(resumed.lastLogonSeqNum()).as("%s", DIAG).isEqualTo(14);
            assertThat(resumed.venueResendRequests()).as("%s", DIAG).isZero();
            assertThat(resumed.executionReports()).extracting(ResumingOrderEntryClient.Report::execId)
                    .containsExactly("E2", "E3");
            assertThat(resumed.executionReports()).allMatch(ResumingOrderEntryClient.Report::possDup);
            assertThat(resumed.gapFills()).isPositive();
            assertThat(resumed.sequenceErrors()).isZero();
            resumed.close();
        } finally {
            client.close();
            // Under the send lock the poller holds while it polls: Artio refuses a close in the middle of a poll.
            SessionOutboundWriter.locked(library, () -> {
                library.close();
                return 0;
            });
            engine.close();
            archive.close();
            driver.close();
        }
    }

    private static byte[] report(final int seq, final String execId) {
        ExecutionReportEncoder er = new ExecutionReportEncoder();
        er.header().senderCompID(VENUE).targetCompID(CLIENT).msgSeqNum(seq)
                .sendingTime("20261021-12:00:00.000".getBytes(StandardCharsets.US_ASCII));
        er.orderID("1").execID(execId).execType('0').ordStatus('0').side('1').leavesQty(1, 0).cumQty(0, 0).avgPx(0, 0)
                .clOrdID("C" + seq);
        er.instrument().symbol("AAPL");
        byte[] backing = new byte[4096];
        MutableAsciiBuffer ascii = new MutableAsciiBuffer(new UnsafeBuffer(backing));
        long result = er.encode(ascii, 0);
        byte[] message = new byte[uk.co.real_logic.artio.builder.Encoder.length(result)];
        System.arraycopy(backing, uk.co.real_logic.artio.builder.Encoder.offset(result), message, 0, message.length);
        return message;
    }

    private static void awaitTrue(final java.util.function.BooleanSupplier condition, final String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static final class Handler implements SessionHandler {
        @Override
        public Action onMessage(final org.agrona.DirectBuffer buffer, final int offset, final int length,
                final int libraryId, final Session session, final int sequenceIndex, final long messageType,
                final long timestampInNs, final long position, final OnMessageInfo messageInfo) {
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
            return Action.CONTINUE;
        }

        @Override
        public void onSessionStart(final Session session) {
        }
    }
}
