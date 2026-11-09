package com.soliscode.market.test.fix;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.HeartbeatEncoder;
import com.soliscode.market.session.artiogen.builder.LogonEncoder;
import com.soliscode.market.session.artiogen.builder.LogoutEncoder;
import com.soliscode.market.session.artiogen.builder.ResendRequestEncoder;
import com.soliscode.market.session.artiogen.builder.SequenceResetEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// T-0269 — a FIX 4.4 order-entry client whose session outlives its connection, as a client of a
/// venue whose order-entry sessions survive a failover expects: it logs on again without
/// `ResetSeqNumFlag`, continuing its own sequence numbers.
///
/// It keeps both sides of the session:
///
/// - **The venue's numbers.** A message beyond the next expected one (the venue's Logon included)
///   makes it ask for the gap ([#resendRequests]); a `SequenceReset-GapFill` moves the next
///   expected number on ([#gapFills]). A message below the expected one that is not marked
///   `PossDupFlag=Y` is a sequence error ([#sequenceErrors]): the session did not resume.
/// - **Its own.** It keeps every application message it sent, and answers the venue's resend
///   request with them again (`PossDupFlag=Y`, `OrigSendingTime`), filling the gaps between them
///   (its heartbeats and logons) with `SequenceReset-GapFill`.
///
/// Every `ExecutionReport` is kept, with its sequence number and its `PossDupFlag` and
/// `PossResend` flags ([#executionReports]), so a test can check that each one arrived and that a
/// repeat of one is marked as such ([#unmarkedRepeats]).
///
/// Application messages are written once [#writeDelay] has passed after the venue's Logon (none by
/// default): until then they are numbered and kept. A message kept while the venue was gone is below
/// the number of the next Logon, and the venue asks for it.
///
/// Thread safety: [#connect] and the sends from any thread (serialised); the reader and a flusher
/// on their own.
public final class ResumingOrderEntryClient implements AutoCloseable {

    /// One `ExecutionReport` received.
    ///
    /// @param seqNum its `MsgSeqNum`
    /// @param execId its `ExecID`
    /// @param clOrdId its `ClOrdID`, or `""`
    /// @param execType its `ExecType`
    /// @param possDup whether it carried `PossDupFlag=Y`
    /// @param possResend whether it carried `PossResend=Y`
    /// @param view the message
    public record Report(int seqNum, String execId, String clOrdId, char execType, boolean possDup,
            boolean possResend, FixView view) {

        /// Whether the report is marked as one that may have been received before.
        ///
        /// @return whether `PossDupFlag` or `PossResend` is set
        public boolean marked() {
            return possDup || possResend;
        }
    }

    /// T-0306: one application message received (any type), as the venue sent it.
    ///
    /// @param msgType its `MsgType`
    /// @param seqNum its `MsgSeqNum`
    /// @param possDup whether it carried `PossDupFlag=Y` (sent again on a resend request)
    /// @param view the message
    public record Message(String msgType, int seqNum, boolean possDup, FixView view) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(ResumingOrderEntryClient.class);
    private static final byte SOH = 0x01;
    private static final int MSG_SEQ_NUM = 34;
    private static final int BEGIN_SEQ_NO = 7;
    private static final int END_SEQ_NO = 16;
    private static final int NEW_SEQ_NO = 36;
    private static final int GAP_FILL_FLAG = 123;
    private static final int POSS_DUP_FLAG = 43;
    private static final int POSS_RESEND = 97;
    private static final int TEST_REQ_ID = 112;
    private static final int EXEC_ID = 17;
    private static final DateTimeFormatter SENDING_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private final String senderCompId;
    private final String targetCompId;
    private final AtomicInteger outbound = new AtomicInteger(1);
    private final AtomicInteger expectedInbound = new AtomicInteger(1);
    private final AtomicInteger gapFills = new AtomicInteger();
    private final AtomicInteger resendRequests = new AtomicInteger();
    private final AtomicInteger venueResendRequests = new AtomicInteger();
    private final AtomicInteger sequenceErrors = new AtomicInteger();
    private final AtomicInteger logons = new AtomicInteger();
    private final List<Report> reports = new CopyOnWriteArrayList<>();
    private final List<Message> messages = new CopyOnWriteArrayList<>();
    private final Map<Integer, Sent> sent = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();
    private volatile @Nullable Socket socket;
    private volatile boolean connected;
    /// ADR 045: a slow client: while set, the connection is not read, and what the venue sends
    /// waits in the buffers between them.
    private volatile boolean readingStopped;
    /// The socket receive buffer of later connections, in bytes; 0 for the system's.
    private volatile int receiveBufferBytes;
    private volatile CountDownLatch logon = new CountDownLatch(1);
    private volatile int lastLogonSeqNum;
    /// Application messages are written once this time has passed after the venue's Logon; until
    /// then they are numbered and kept (and asked for by the venue if a later number arrives first).
    private volatile long writableAfterNanos = Long.MAX_VALUE;
    private volatile Duration writeDelay = Duration.ZERO;
    /// The highest number written on this connection.
    private int writtenThrough;
    private final Thread flusher;

    /// An application message this client sent, kept to send again.
    private record Sent(Encoder encoder, String sendingTime) {
    }

    /// Creates the client, not yet connected.
    ///
    /// @param senderCompIdArg the client's CompID
    /// @param targetCompIdArg the venue's CompID
    public ResumingOrderEntryClient(final String senderCompIdArg, final String targetCompIdArg) {
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        this.flusher = new Thread(this::flushLoop, "resuming-oe-flusher-" + senderCompIdArg);
        flusher.setDaemon(true);
        flusher.start();
    }

    /// ADR 045: stops reading the connection, as a client too slow to take its messages does.
    public void stopReading() {
        readingStopped = true;
    }

    /// ADR 045: reads the connection again.
    public void resumeReading() {
        readingStopped = false;
    }

    /// The socket receive buffer of the connections made after this; small, it makes a client
    /// that stops reading fill the venue's side quickly.
    ///
    /// @param bytes the buffer size, or 0 for the system's
    public void receiveBufferBytes(final int bytes) {
        this.receiveBufferBytes = bytes;
    }

    /// How long after the venue's Logon application messages are first written (the session's
    /// per-logon window, T-0123); until then they are numbered and kept.
    ///
    /// @param delay the delay
    public void writeDelay(final Duration delay) {
        this.writeDelay = delay;
    }

    /// Connects and logs on: resetting the sequence numbers, or continuing them.
    ///
    /// @param host the venue's host
    /// @param port its order-entry port
    /// @param reset whether to log on with `ResetSeqNumFlag=Y`
    /// @param timeout how long to wait for the venue's Logon
    /// @return whether the venue answered the Logon in time
    public boolean connect(final String host, final int port, final boolean reset, final Duration timeout) {
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            if (receiveBufferBytes > 0) {
                s.setReceiveBufferSize(receiveBufferBytes);
            }
            s.connect(new InetSocketAddress(host, port), 2_000);
        } catch (final IOException e) {
            LOG.info("ResumingOrderEntryClient {}: no connection to {}:{} ({})", senderCompId, host, port,
                    e.toString());
            closeQuietly(s);
            return false;
        }
        synchronized (writeLock) {
            // Nothing is written on the connection before its Logon.
            this.writableAfterNanos = Long.MAX_VALUE;
            this.socket = s;
            this.connected = true;
            this.logon = new CountDownLatch(1);
            if (reset) {
                outbound.set(1);
                expectedInbound.set(1);
                sent.clear();
            }
            LogonEncoder encoder = new LogonEncoder();
            encoder.encryptMethod(0);
            encoder.heartBtInt(30);
            encoder.resetSeqNumFlag(reset);
            writtenThrough = outbound.get();
            sendAt(encoder, -1, false, null);
        }
        Thread reader = new Thread(() -> read(s), "resuming-oe-reader-" + senderCompId);
        reader.setDaemon(true);
        reader.start();
        try {
            boolean answered = logon.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!answered) {
                close();
            }
            return answered;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /// Connects and logs on without a reset, trying again until the venue answers.
    ///
    /// @param host the venue's host
    /// @param port its order-entry port
    /// @param timeout how long to keep trying
    /// @return whether the venue answered a Logon in time
    public boolean reconnect(final String host, final int port, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (connect(host, port, false, Duration.ofSeconds(5))) {
                return true;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
        }
        return false;
    }

    /// Sends an application message, numbered next; kept to be sent again if the venue asks.
    ///
    /// @param encoder the message (the client's own; not reused by the caller)
    public void send(final Encoder encoder) {
        synchronized (writeLock) {
            int seq = outbound.getAndIncrement();
            sent.put(seq, new Sent(encoder, now()));
            flush();
        }
    }

    /// Writes the kept messages numbered above the last written, in order, once writable.
    private void flush() {
        synchronized (writeLock) {
            if (socket == null || System.nanoTime() < writableAfterNanos) {
                return;
            }
            int last = outbound.get() - 1;
            for (int seq = writtenThrough + 1; seq <= last; seq++) {
                Sent message = sent.get(seq);
                if (message != null) {
                    sendAt(message.encoder(), seq, false, null);
                }
            }
            writtenThrough = Math.max(writtenThrough, last);
        }
    }

    private void flushLoop() {
        while (true) {
            try {
                flush();
            } catch (final RuntimeException e) {
                LOG.debug("ResumingOrderEntryClient {}: flush failed ({})", senderCompId, e.toString());
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    /// Sets the session's numbers, as if this client had sent and received what came before them
    /// (a test of a session that resumes).
    ///
    /// @param nextOutboundArg this client's next sequence number
    /// @param expectedInboundArg the venue's next expected sequence number
    public void sequenceNumbers(final int nextOutboundArg, final int expectedInboundArg) {
        outbound.set(nextOutboundArg);
        expectedInbound.set(expectedInboundArg);
    }

    /// The `ExecutionReport`s received, in arrival order.
    ///
    /// @return the reports
    public List<Report> executionReports() {
        return List.copyOf(reports);
    }

    /// The reports of an order, in arrival order.
    ///
    /// @param clOrdId the order's `ClOrdID`
    /// @return its reports
    public List<Report> reportsOf(final String clOrdId) {
        List<Report> of = new ArrayList<>();
        for (final Report report : reports) {
            if (report.clOrdId().equals(clOrdId)) {
                of.add(report);
            }
        }
        return of;
    }

    /// Waits for a report of an order with the given `ExecType`.
    ///
    /// @param clOrdId the order's `ClOrdID`
    /// @param execType the `ExecType`
    /// @param timeout how long to wait
    /// @return the first such report, or `null` if none arrived
    public @Nullable Report awaitReport(final String clOrdId, final char execType, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            for (final Report report : reports) {
                if (report.clOrdId().equals(clOrdId) && report.execType() == execType) {
                    return report;
                }
            }
            if (System.nanoTime() > deadline) {
                return null;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
    }

    /// ExecIDs received more than once where a copy after the first carried neither
    /// `PossDupFlag=Y` nor `PossResend=Y`: reports delivered twice as new.
    ///
    /// @return the ExecIDs
    public List<String> unmarkedRepeats() {
        Map<String, Integer> seen = new HashMap<>();
        List<String> repeats = new ArrayList<>();
        for (final Report report : reports) {
            int count = seen.merge(report.execId(), 1, Integer::sum);
            if (count > 1 && !report.marked()) {
                repeats.add(report.execId());
            }
        }
        return repeats;
    }

    /// Whether the connection is up.
    ///
    /// @return whether connected
    public boolean connected() {
        return connected;
    }

    /// The `MsgSeqNum` of the venue's last Logon.
    ///
    /// @return the number
    public int lastLogonSeqNum() {
        return lastLogonSeqNum;
    }

    /// The venue's next expected sequence number, as this client follows it.
    ///
    /// @return the number
    public int expectedInbound() {
        return expectedInbound.get();
    }

    /// This client's next sequence number.
    ///
    /// @return the number
    public int nextOutbound() {
        return outbound.get();
    }

    /// How many `SequenceReset-GapFill`s the venue sent.
    ///
    /// @return the count
    public int gapFills() {
        return gapFills.get();
    }

    /// How many resend requests this client sent.
    ///
    /// @return the count
    public int resendRequests() {
        return resendRequests.get();
    }

    /// How many resend requests the venue sent this client.
    ///
    /// @return the count
    public int venueResendRequests() {
        return venueResendRequests.get();
    }

    /// Whether the connection is open.
    ///
    /// @return whether it is
    public boolean isConnected() {
        return connected;
    }

    /// How many messages arrived below the next expected number without `PossDupFlag=Y`.
    ///
    /// @return the count
    public int sequenceErrors() {
        return sequenceErrors.get();
    }

    /// How many Logons the venue answered.
    ///
    /// @return the count
    public int logons() {
        return logons.get();
    }

    /// Logs out and closes the connection; the session's numbers are kept for the next [#connect].
    public void logout() {
        if (connected) {
            sendAt(new LogoutEncoder(), -1, false, null);
        }
        close();
    }

    @Override
    public void close() {
        connected = false;
        Socket s = socket;
        socket = null;
        if (s != null) {
            closeQuietly(s);
        }
    }

    private void read(final Socket s) {
        try {
            InputStream in = s.getInputStream();
            byte[] buffer = new byte[256 * 1024];
            int filled = 0;
            while (true) {
                while (readingStopped && !s.isClosed()) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                int read = in.read(buffer, filled, buffer.length - filled);
                if (read < 0) {
                    break;
                }
                filled += read;
                int consumed = 0;
                int end;
                while ((end = messageEnd(buffer, consumed, filled)) >= 0) {
                    onMessage(buffer, consumed, end - consumed);
                    consumed = end;
                }
                System.arraycopy(buffer, consumed, buffer, 0, filled - consumed);
                filled -= consumed;
            }
        } catch (final IOException | RuntimeException e) {
            if (connected) {
                LOG.info("ResumingOrderEntryClient {}: connection lost ({})", senderCompId, e.toString());
            }
        } finally {
            if (s.equals(socket)) {
                connected = false;
            }
        }
    }

    private void onMessage(final byte[] bytes, final int offset, final int length) {
        FixView view;
        try {
            view = new ArtioFixView(bytes, offset, length);
        } catch (final RuntimeException e) {
            return;
        }
        String type = view.msgType();
        if (type == null) {
            return;
        }
        int seq = view.isSetField(MSG_SEQ_NUM) ? view.getInt(MSG_SEQ_NUM) : 0;
        boolean possDup = flag(view, POSS_DUP_FLAG);
        if ("4".equals(type)) {
            boolean gapFill = flag(view, GAP_FILL_FLAG);
            if (gapFill) {
                gapFills.incrementAndGet();
            }
            LOG.info("ResumingOrderEntryClient {}: SequenceReset {} at {}: next {}", senderCompId,
                    gapFill ? "GapFill" : "Reset", seq, view.getInt(NEW_SEQ_NO));
            expectedInbound.accumulateAndGet(view.getInt(NEW_SEQ_NO), Math::max);
            return;
        }
        int expected = expectedInbound.get();
        if (seq > expected && !possDup) {
            resendRequests.incrementAndGet();
            LOG.info("ResumingOrderEntryClient {}: {} at {}, {} expected: asking for {} onwards", senderCompId,
                    type, seq, expected, expected);
            ResendRequestEncoder resend = new ResendRequestEncoder();
            resend.beginSeqNo(expected);
            resend.endSeqNo(0);
            sendAt(resend, -1, false, null);
            // The gap is filled by the venue's answer; this message counts as received.
            expectedInbound.set(seq + 1);
        } else if (seq < expected) {
            if (!possDup) {
                sequenceErrors.incrementAndGet();
                LOG.warn("ResumingOrderEntryClient {}: {} with MsgSeqNum {} below the expected {}", senderCompId,
                        type, seq, expected);
                return;
            }
        } else if (seq == expected) {
            expectedInbound.set(seq + 1);
        }
        if (!"A".equals(type) && !"0".equals(type) && !"1".equals(type) && !"2".equals(type)
                && !"5".equals(type)) {
            messages.add(new Message(type, seq, possDup, view));
        }
        switch (type) {
            case "A" -> {
                lastLogonSeqNum = seq;
                logons.incrementAndGet();
                writableAfterNanos = System.nanoTime() + writeDelay.toNanos();
                logon.countDown();
            }
            case "1" -> {
                HeartbeatEncoder heartbeat = new HeartbeatEncoder();
                if (view.isSetField(TEST_REQ_ID)) {
                    heartbeat.testReqID(view.getString(TEST_REQ_ID));
                }
                sendAt(heartbeat, -1, false, null);
            }
            case "2" -> answerResend(view.getInt(BEGIN_SEQ_NO),
                    view.isSetField(END_SEQ_NO) ? view.getInt(END_SEQ_NO) : 0);
            case "8" -> {
                Report report = new Report(seq, view.isSetField(EXEC_ID) ? view.getString(EXEC_ID) : "",
                        view.isSetField(FixTags.CL_ORD_ID) ? view.getString(FixTags.CL_ORD_ID) : "",
                        view.isSetField(FixTags.EXEC_TYPE) ? view.getChar(FixTags.EXEC_TYPE) : '?', possDup,
                        flag(view, POSS_RESEND), view);
                reports.add(report);
                LOG.info("ResumingOrderEntryClient {}: ER {} at {} ExecID {} ClOrdID {} ExecType {}{}{}", senderCompId,
                        type, seq, report.execId(), report.clOrdId(), report.execType(),
                        possDup ? " PossDup" : "", report.possResend() ? " PossResend" : "");
            }
            default -> {
                // heartbeats, logouts, rejects
            }
        }
    }

    /// T-0306: every application message received, of any type, in order (resent ones again).
    ///
    /// @return the messages
    public List<Message> messages() {
        return List.copyOf(messages);
    }

    /// T-0306: waits for an application message.
    ///
    /// @param match which message
    /// @param timeout how long to wait
    /// @return the first message that matches, or `null` if none came in time
    public @Nullable Message awaitMessage(final Predicate<Message> match, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            for (final Message m : messages) {
                if (match.test(m)) {
                    return m;
                }
            }
            if (System.nanoTime() > deadline) {
                return null;
            }
            LockSupport.parkNanos(10_000_000L);
        }
    }

    /// Answers the venue's resend request: the application messages in the range again, the rest
    /// gap-filled.
    private void answerResend(final int begin, final int end) {
        venueResendRequests.incrementAndGet();
        synchronized (writeLock) {
            // Only what was written, or numbered before this connection's Logon: a message kept since is
            // written in order by the flush.
            int last = end == 0 ? writtenThrough : Math.min(end, writtenThrough);
            LOG.info("ResumingOrderEntryClient {}: venue asks for {} to {}", senderCompId, begin, last);
            int gapFrom = -1;
            for (int seq = begin; seq <= last; seq++) {
                Sent message = sent.get(seq);
                if (message == null) {
                    if (gapFrom < 0) {
                        gapFrom = seq;
                    }
                    continue;
                }
                if (gapFrom >= 0) {
                    gapFill(gapFrom, seq);
                    gapFrom = -1;
                }
                sendAt(message.encoder(), seq, true, message.sendingTime());
            }
            if (gapFrom >= 0) {
                gapFill(gapFrom, last + 1);
            }
        }
    }

    private void gapFill(final int from, final int next) {
        SequenceResetEncoder reset = new SequenceResetEncoder();
        reset.gapFillFlag(true);
        reset.newSeqNo(next);
        sendAt(reset, from, true, now());
    }

    private void sendAt(final Encoder encoder, final int seqNum, final boolean possDup,
            final @Nullable String origSendingTime) {
        synchronized (writeLock) {
            SessionHeaderEncoder header = encoder.header();
            header.beginString("FIX.4.4");
            header.senderCompID(senderCompId);
            header.targetCompID(targetCompId);
            int number = seqNum > 0 ? seqNum : outbound.getAndIncrement();
            header.msgSeqNum(number);
            if (seqNum <= 0) {
                writtenThrough = Math.max(writtenThrough, number);
            }
            header.possDupFlag(possDup);
            String sendingTime = now();
            header.sendingTime(sendingTime.getBytes(StandardCharsets.US_ASCII));
            if (possDup && origSendingTime != null) {
                header.origSendingTime(origSendingTime.getBytes(StandardCharsets.US_ASCII));
            }
            byte[] backing = new byte[16 * 1024];
            MutableAsciiBuffer ascii = new MutableAsciiBuffer(new UnsafeBuffer(backing));
            long result = encoder.encode(ascii, 0);
            Socket s = socket;
            if (s == null) {
                return;
            }
            try {
                OutputStream out = s.getOutputStream();
                out.write(backing, Encoder.offset(result), Encoder.length(result));
                out.flush();
            } catch (final IOException e) {
                LOG.info("ResumingOrderEntryClient {}: send failed ({})", senderCompId, e.toString());
            }
        }
    }

    private static String now() {
        return SENDING_TIME.format(LocalDateTime.now(ZoneOffset.UTC));
    }

    private static boolean flag(final FixView view, final int tag) {
        return view.isSetField(tag) && view.getChar(tag) == 'Y';
    }

    private static int messageEnd(final byte[] buffer, final int from, final int to) {
        for (int i = from; i + 4 < to; i++) {
            if (buffer[i] == SOH && buffer[i + 1] == '1' && buffer[i + 2] == '0' && buffer[i + 3] == '=') {
                for (int j = i + 4; j < to; j++) {
                    if (buffer[j] == SOH) {
                        return j + 1;
                    }
                }
                return -1;
            }
        }
        return -1;
    }

    private static void closeQuietly(final Socket s) {
        try {
            s.close();
        } catch (final IOException e) {
            // closing
        }
    }
}
