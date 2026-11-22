/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.fix;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.HeartbeatEncoder;
import com.soliscode.market.session.artiogen.builder.LogonEncoder;
import com.soliscode.market.session.artiogen.builder.LogoutEncoder;
import com.soliscode.market.session.artiogen.builder.TestRequestEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// TCP-based FIX 4.4 initiator for system / perf / container tests.
///
/// **T-0131 closure** — this class replaces the previous QuickFIX/J-based
/// implementation. It speaks FIX 4.4 over raw TCP using Artio's encoders
/// to construct outbound bytes (including framing tags 8/9/10 and
/// checksum) and Artio's `OtfParser` (via [ArtioFixView]) to parse
/// inbound bytes. Zero `QuickFIX/J *` references.
///
/// **Why not [ArtioFixTestClient]?** That client uses Artio's
/// `FixLibrary` which requires a shared Aeron channel between the
/// library and the engine; for tests where the venue runs in a separate
/// process (Docker container, multi-JVM perf tests) the Aeron coupling
/// is impractical. This class talks plain FIX over TCP and is suitable
/// for any deployment where the venue exposes a FIX-over-TCP endpoint.
public class FixTestClient {

    /// Default heartbeat interval matching the QFJ-side client's
    /// historical setting. Tests can override with the 5-arg ctor.
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;

    private static final Logger LOG = LoggerFactory.getLogger(FixTestClient.class);
    private static final DateTimeFormatter SENDING_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");
    private static final int OUTBOUND_BUFFER_SIZE = 16 * 1024;
    private static final int HEARTBEAT_ARRIVAL_RING_SIZE = 32;

    private volatile String host;
    private volatile int port;
    private final String senderCompId;
    private final String targetCompId;
    private final int heartbeatIntervalSeconds;

    private final AtomicInteger outboundSeqNum = new AtomicInteger(1);
    private final ConcurrentHashMap<String, LinkedBlockingQueue<FixView>> messageQueues =
            new ConcurrentHashMap<>();
    // guarded by itself: an ArrayList, not a CopyOnWriteArrayList, whose every add copies all the
    // messages before it, so that a run of many messages does not slow the reader (T-0450)
    private final List<FixView> capturedMessages = new ArrayList<>();
    // how many times the captured messages were cleared, guarded by them: a scan of them restarts on a change
    private int clears;
    private final ConcurrentHashMap<String, Long> arrivalTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> firstFillArrivalTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> testRequestSendTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> testRequestArrivalTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Long> heartbeatArrivalsNs = new ConcurrentLinkedDeque<>();

    private volatile long logonSendTimeNs;
    private volatile long logonArrivalTimeNs;
    private volatile long logoutSendTimeNs;
    private volatile long logoutArrivalTimeNs;

    private volatile @Nullable Socket socket;
    private volatile @Nullable Thread readerThread;
    private volatile @Nullable Thread heartbeatThread;
    private volatile boolean running;
    private volatile CountDownLatch logonLatch = new CountDownLatch(1);
    private volatile CountDownLatch logoutLatch = new CountDownLatch(1);
    private final Object writeLock = new Object();
    // the outbound message's buffer, guarded by writeLock
    private final byte[] outboundBytes = new byte[OUTBOUND_BUFFER_SIZE];
    private final MutableAsciiBuffer outboundAscii = new MutableAsciiBuffer(new UnsafeBuffer(outboundBytes));

    /// Convenience constructor with [#DEFAULT_HEARTBEAT_INTERVAL_SECONDS].
    ///
    /// @param hostArg the venue order-entry host to connect to
    /// @param portArg the venue order-entry TCP port
    /// @param senderCompIdArg the client's FIX SenderCompID
    /// @param targetCompIdArg the venue's FIX TargetCompID
    public FixTestClient(final String hostArg, final int portArg,
                          final String senderCompIdArg, final String targetCompIdArg) {
        this(hostArg, portArg, senderCompIdArg, targetCompIdArg, DEFAULT_HEARTBEAT_INTERVAL_SECONDS);
    }

    /// Full constructor.
    ///
    /// @param hostArg the venue order-entry host to connect to
    /// @param portArg the venue order-entry TCP port
    /// @param senderCompIdArg the client's FIX SenderCompID
    /// @param targetCompIdArg the venue's FIX TargetCompID
    /// @param heartbeatSeconds the FIX heartbeat interval, in seconds
    public FixTestClient(final String hostArg, final int portArg,
                          final String senderCompIdArg, final String targetCompIdArg,
                          final int heartbeatSeconds) {
        this.host = hostArg;
        this.port = portArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        this.heartbeatIntervalSeconds = heartbeatSeconds;
    }

    // --- Lifecycle ---

    /// Opens the TCP socket, sends Logon, awaits Logon ack, starts the
    /// reader + heartbeat threads.
    public void start() {
        connectAndLogon();
    }

    /// Re-points this client at a new FIX endpoint (e.g. a promoted
    /// warm-standby on a different host/port after a primary kill) and
    /// re-establishes the session: tears down the dead connection and its
    /// threads, resets the Logon/Logout latches and outbound sequence
    /// number, then connects + logs on to `newHost`/`newPort`.
    ///
    /// Used by HA failover tests to measure RTO across a real process kill,
    /// where the standby serves the same FIX session identity on a distinct
    /// socket (no virtual-IP — that zero-reconnect handoff is Path-B / T-0137).
    ///
    /// @param newHost the host of the new FIX endpoint to connect to
    /// @param newPort the port of the new FIX endpoint to connect to
    public void reconnect(final String newHost, final int newPort) {
        teardownConnection();
        this.host = newHost;
        this.port = newPort;
        this.logonLatch = new CountDownLatch(1);
        this.logoutLatch = new CountDownLatch(1);
        connectAndLogon();
    }

    private void connectAndLogon() {
        final Socket s;
        try {
            s = new Socket();
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(host, port), 5_000);
            s.setSoTimeout(0);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to connect to " + host + ":" + port, e);
        }
        this.socket = s;
        this.running = true;

        Thread reader = new Thread(this::readerLoop, "FixTestClient-reader-" + senderCompId);
        reader.setDaemon(true);
        reader.start();
        this.readerThread = reader;

        outboundSeqNum.set(1);
        LogonEncoder logon = new LogonEncoder();
        logon.encryptMethod(0);
        logon.heartBtInt(heartbeatIntervalSeconds);
        logon.resetSeqNumFlag(true);
        logonSendTimeNs = System.nanoTime();
        try {
            sendInternal(logon);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to send Logon", e);
        }

        try {
            if (!logonLatch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for Logon ack from " + targetCompId);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Logon", e);
        }

        Thread hb = new Thread(this::heartbeatLoop, "FixTestClient-heartbeat-" + senderCompId);
        hb.setDaemon(true);
        hb.start();
        this.heartbeatThread = hb;
    }

    private void teardownConnection() {
        running = false;
        Thread r = readerThread;
        if (r != null) {
            r.interrupt();
        }
        Thread hb = heartbeatThread;
        if (hb != null) {
            hb.interrupt();
        }
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (final IOException e) {
                // ignore
            }
        }
        socket = null;
        readerThread = null;
        heartbeatThread = null;
    }

    /// Sends Logout, awaits Logout ack (up to 5s), closes the socket.
    public void stop() {
        if (socket == null || !running) {
            return;
        }
        try {
            LogoutEncoder logout = new LogoutEncoder();
            logoutSendTimeNs = System.nanoTime();
            try {
                sendInternal(logout);
            } catch (final IOException e) {
                LOG.warn("Failed to send Logout: {}", e.toString());
            }
            try {
                logoutLatch.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } finally {
            teardownConnection();
        }
    }

    /// Drops the underlying connection without sending Logout.
    public void disconnect() {
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (final IOException e) {
                // ignore
            }
        }
        running = false;
    }

    /// Alias of [#disconnect] (QFJ-side API compatibility).
    public void simulateDisconnect() {
        disconnect();
    }

    /// Blocks until Logon ack arrives or `timeout` expires.
    ///
    /// @param timeout the maximum time to wait for the Logon ack
    public void awaitLogon(final Duration timeout) {
        try {
            if (!logonLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Timed out waiting for Logon after " + timeout);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Logon", e);
        }
    }

    /// Blocks until Logout ack arrives or `timeout` expires.
    ///
    /// @param timeout the maximum time to wait for the Logout ack
    public void awaitLogout(final Duration timeout) {
        try {
            if (!logoutLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IllegalStateException("Timed out waiting for Logout after " + timeout);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for Logout", e);
        }
    }

    // --- Send ---

    /// Sends a populated Artio encoder over the TCP socket. The session
    /// header (BeginString, SenderCompID, TargetCompID, MsgSeqNum,
    /// SendingTime) is injected per outbound message.
    ///
    /// @param encoder the populated Artio encoder to send
    public void send(final Encoder encoder) {
        try {
            sendInternal(encoder);
        } catch (final IOException e) {
            throw new UncheckedIOException("Send failed for MsgType=" + encoder.messageType(), e);
        }
    }

    /// Sends an Artio encoder and pre-registers a correlation queue for
    /// the supplied `clOrdId` so the test can [#awaitExecReport].
    ///
    /// @param encoder the populated Artio encoder to send
    /// @param clOrdId the `ClOrdID` to register a correlation queue for
    public void send(final Encoder encoder, final String clOrdId) {
        messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        send(encoder);
    }

    /// Sends a `TestRequest (35=1)` with the supplied TestReqID and
    /// records the send timestamp for [#testRequestSendTimeNs].
    ///
    /// @param testReqId the `TestReqID` to send
    public void sendTestRequest(final String testReqId) {
        testRequestSendTimesNs.put(testReqId, System.nanoTime());
        TestRequestEncoder req = new TestRequestEncoder();
        req.testReqID(testReqId);
        send(req);
    }

    private void sendInternal(final Encoder encoder) throws IOException {
        Socket s = socket;
        if (s == null) {
            throw new IOException("Socket not connected");
        }
        // numbered, encoded and written under one lock (T-0450): the heartbeat and reader threads send
        // too, and a number taken outside it could be written after a later one; and into one buffer,
        // not one allocated per message
        synchronized (writeLock) {
            SessionHeaderEncoder header = encoder.header();
            header.beginString("FIX.4.4");
            header.senderCompID(senderCompId);
            header.targetCompID(targetCompId);
            header.msgSeqNum(outboundSeqNum.getAndIncrement());
            header.sendingTime(SENDING_TIME_FMT.format(LocalDateTime.now(ZoneOffset.UTC))
                    .getBytes(StandardCharsets.US_ASCII));
            long result = encoder.encode(outboundAscii, 0);
            OutputStream out = s.getOutputStream();
            out.write(outboundBytes, Encoder.offset(result), Encoder.length(result));
            out.flush();
        }
    }

    // --- Await / correlate ---

    /// Blocks on the per-ClOrdID queue for the next ER / OCR FIX message.
    ///
    /// @param clOrdId the `ClOrdID` whose correlation queue to poll
    /// @param timeout the maximum time to wait
    /// @return the next execution report / cancel reject for the `ClOrdID`
    public FixView awaitExecReport(final String clOrdId, final Duration timeout) {
        LinkedBlockingQueue<FixView> queue =
                messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        try {
            FixView m = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (m == null) {
                throw new IllegalStateException("Timed out waiting for ExecReport(clOrdId=" + clOrdId
                        + ") after " + timeout);
            }
            return m;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for ExecReport(clOrdId=" + clOrdId + ")", e);
        }
    }

    /// Blocks on the per-ClOrdID queue filtered for a specific
    /// `ExecType` char. Re-queues non-matching messages.
    ///
    /// @param clOrdId the `ClOrdID` whose correlation queue to poll
    /// @param execType the `ExecType` char to match
    /// @param timeout the maximum time to wait
    /// @return the next matching execution report for the `ClOrdID`
    public FixView awaitExecReportWithType(final String clOrdId, final char execType,
                                            final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        LinkedBlockingQueue<FixView> queue =
                messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        try {
            while (System.currentTimeMillis() < deadline) {
                long remaining = deadline - System.currentTimeMillis();
                FixView m = queue.poll(remaining, TimeUnit.MILLISECONDS);
                if (m == null) {
                    break;
                }
                if (m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) == execType) {
                    return m;
                }
                queue.offer(m);
            }
            throw new IllegalStateException("Timed out waiting for ExecReport(clOrdId=" + clOrdId
                    + ", execType=" + execType + ") after " + timeout);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted waiting for ExecReport(clOrdId=" + clOrdId + ")", e);
        }
    }

    /// Blocks until any inbound message with the given MsgType arrives.
    ///
    /// @param msgType the FIX MsgType to wait for
    /// @param timeout the maximum time to wait
    /// @return the first captured message with the given MsgType
    public FixView awaitMessage(final String msgType, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        int scanned = 0;
        int seenClears;
        synchronized (capturedMessages) {
            seenClears = clears;
        }
        while (System.currentTimeMillis() < deadline) {
            // each poll scans only what arrived since the last, under the lock and without a copy
            synchronized (capturedMessages) {
                if (clears != seenClears) {
                    seenClears = clears;
                    scanned = 0;
                }
                for (; scanned < capturedMessages.size(); scanned++) {
                    FixView m = capturedMessages.get(scanned);
                    if (msgType.equals(m.msgType())) {
                        return m;
                    }
                }
            }
            LockSupport.parkNanos(5_000_000L);
        }
        throw new IllegalStateException("Timed out waiting for message(msgType=" + msgType + ") after " + timeout);
    }

    // --- Capture / introspection ---

    /// Snapshot of all captured inbound messages, in arrival order.
    ///
    /// @return a copy of the captured messages
    public List<FixView> capturedMessages() {
        synchronized (capturedMessages) {
            return new ArrayList<>(capturedMessages);
        }
    }

    /// The captured inbound messages from a position on, in arrival order.
    ///
    /// @param from how many to skip: the size of an earlier snapshot
    /// @return a copy of those after it
    public List<FixView> capturedMessages(final int from) {
        synchronized (capturedMessages) {
            return new ArrayList<>(capturedMessages.subList(Math.min(from, capturedMessages.size()),
                    capturedMessages.size()));
        }
    }

    /// Clears captured messages and the per-ClOrdID correlation queues.
    ///
    /// @return the messages cleared, in arrival order: taken under the same lock as the clear, so
    ///         that a caller sees every message captured, none arriving between a read and the clear
    public List<FixView> clearCaptured() {
        List<FixView> cleared;
        synchronized (capturedMessages) {
            cleared = new ArrayList<>(capturedMessages);
            capturedMessages.clear();
            clears++;
        }
        messageQueues.clear();
        return cleared;
    }

    /// Clears the per-ClOrdID arrival and first-fill arrival timestamps.
    public void clearArrivalTimes() {
        arrivalTimesNs.clear();
        firstFillArrivalTimesNs.clear();
    }

    /// Clears all session-lifecycle latency taps (logon/logout/test-request/heartbeat).
    public void clearLifecycleTaps() {
        logonSendTimeNs = 0;
        logonArrivalTimeNs = 0;
        logoutSendTimeNs = 0;
        logoutArrivalTimeNs = 0;
        testRequestSendTimesNs.clear();
        testRequestArrivalTimesNs.clear();
        heartbeatArrivalsNs.clear();
    }

    /// Arrival nanotime of the first response for the given `ClOrdID`.
    ///
    /// @param clOrdId the `ClOrdID` to look up
    /// @return the arrival nanotime, or 0 if none recorded
    public long arrivalTimeNs(final String clOrdId) {
        Long v = arrivalTimesNs.get(clOrdId);
        return v == null ? 0L : v;
    }

    /// Arrival nanotime of the first fill for the given `ClOrdID`.
    ///
    /// @param clOrdId the `ClOrdID` to look up
    /// @return the first-fill arrival nanotime, or 0 if none recorded
    public long firstFillArrivalNs(final String clOrdId) {
        Long v = firstFillArrivalTimesNs.get(clOrdId);
        return v == null ? 0L : v;
    }

    /// Send nanotime of the `TestRequest` with the given `TestReqID`.
    ///
    /// @param testReqId the `TestReqID` to look up
    /// @return the send nanotime, or 0 if none recorded
    public long testRequestSendTimeNs(final String testReqId) {
        Long v = testRequestSendTimesNs.get(testReqId);
        return v == null ? 0L : v;
    }

    /// Arrival nanotime of the `Heartbeat` answering the given `TestReqID`.
    ///
    /// @param testReqId the `TestReqID` to look up
    /// @return the arrival nanotime, or 0 if none recorded
    public long testRequestArrivalTimeNs(final String testReqId) {
        Long v = testRequestArrivalTimesNs.get(testReqId);
        return v == null ? 0L : v;
    }

    /// Nanotime at which the Logon was sent.
    ///
    /// @return the logon send nanotime, or 0 if not recorded
    public long logonSendTimeNs() {
        return logonSendTimeNs;
    }

    /// Nanotime at which the Logon ack arrived.
    ///
    /// @return the logon arrival nanotime, or 0 if not recorded
    public long logonArrivalTimeNs() {
        return logonArrivalTimeNs;
    }

    /// Nanotime at which the Logout was sent.
    ///
    /// @return the logout send nanotime, or 0 if not recorded
    public long logoutSendTimeNs() {
        return logoutSendTimeNs;
    }

    /// Nanotime at which the Logout ack arrived.
    ///
    /// @return the logout arrival nanotime, or 0 if not recorded
    public long logoutArrivalTimeNs() {
        return logoutArrivalTimeNs;
    }

    /// Number of inbound `Heartbeat` messages observed.
    ///
    /// @return the heartbeat arrival count
    public int heartbeatArrivalCount() {
        return heartbeatArrivalsNs.size();
    }

    /// Nanotime of the most recent inbound `Heartbeat`.
    ///
    /// @return the last heartbeat arrival nanotime, or 0 if none observed
    public long lastHeartbeatArrivalNs() {
        Long v = heartbeatArrivalsNs.peekLast();
        return v == null ? 0L : v;
    }

    /// Sender CompID configured at construction.
    ///
    /// @return the client's FIX SenderCompID
    public String senderCompId() {
        return senderCompId;
    }

    // --- Internal: reader + heartbeat loops ---

    private void readerLoop() {
        Socket s = socket;
        if (s == null) {
            return;
        }
        try {
            FixFraming.read(s.getInputStream(), 64 * 1024,
                    () -> running && !Thread.currentThread().isInterrupted(), this::onMessage);
        } catch (final IOException e) {
            if (running) {
                LOG.warn("Reader loop terminated: {}", e.toString());
            }
        } catch (final RuntimeException e) {
            LOG.warn("Reader loop terminated unexpectedly: {}", e.toString());
        }
    }

    private void onMessage(final byte[] bytes, final int offset, final int length) {
        long arrivalNs = System.nanoTime();
        FixView view;
        try {
            view = new ArtioFixView(bytes, offset, length);
        } catch (final RuntimeException e) {
            LOG.warn("Failed to decode inbound FIX message (len={}): {}", length, e.toString());
            return;
        }
        onSessionMessage(view, arrivalNs);
        captureInbound(view, arrivalNs);
    }

    private void onSessionMessage(final FixView view, final long arrivalNs) {
        switch (view.msgType()) {
            case "A" -> {
                logonArrivalTimeNs = arrivalNs;
                logonLatch.countDown();
            }
            case "5" -> {
                logoutArrivalTimeNs = arrivalNs;
                logoutLatch.countDown();
            }
            case "0" -> {
                recordHeartbeat(arrivalNs);
                if (view.isSetField(FixTags.TEST_REQ_ID)) {
                    testRequestArrivalTimesNs.putIfAbsent(view.getString(FixTags.TEST_REQ_ID), arrivalNs);
                }
            }
            case "1" -> answerTestRequest(view);
            default -> {
                // application message
            }
        }
    }

    private void answerTestRequest(final FixView view) {
        if (!view.isSetField(FixTags.TEST_REQ_ID)) {
            return;
        }
        HeartbeatEncoder hb = new HeartbeatEncoder();
        hb.testReqID(view.getString(FixTags.TEST_REQ_ID));
        try {
            sendInternal(hb);
        } catch (final IOException e) {
            LOG.warn("Failed to reply to TestRequest: {}", e.toString());
        }
    }

    private void captureInbound(final FixView view, final long nowNs) {
        String msgType = view.msgType();
        boolean orderReport = "8".equals(msgType) || "9".equals(msgType);
        String clOrdId = orderReport && view.isSetField(FixTags.CL_ORD_ID) ? view.getString(FixTags.CL_ORD_ID) : null;
        // stamped before the view is captured, so that a reader of the captured messages finds the
        // arrival time of each report it sees (T-0450)
        if (clOrdId != null) {
            arrivalTimesNs.putIfAbsent(clOrdId, nowNs);
            if (isFill(view)) {
                firstFillArrivalTimesNs.putIfAbsent(clOrdId, nowNs);
            }
        }
        synchronized (capturedMessages) {
            capturedMessages.add(view);
        }
        if (clOrdId != null) {
            messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>()).offer(view);
        }
    }

    private static boolean isFill(final FixView view) {
        return "8".equals(view.msgType()) && view.isSetField(FixTags.EXEC_TYPE)
                && view.getChar(FixTags.EXEC_TYPE) == 'F';
    }

    private void recordHeartbeat(final long nowNs) {
        heartbeatArrivalsNs.offer(nowNs);
        while (heartbeatArrivalsNs.size() > HEARTBEAT_ARRIVAL_RING_SIZE) {
            heartbeatArrivalsNs.pollFirst();
        }
    }

    private void heartbeatLoop() {
        long intervalNanos = (long) heartbeatIntervalSeconds * 1_000_000_000L;
        while (running && !Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(intervalNanos);
            if (!running) {
                break;
            }
            try {
                sendInternal(new HeartbeatEncoder());
            } catch (final IOException e) {
                LOG.warn("Failed to send Heartbeat: {}", e.toString());
                break;
            }
        }
    }
}
