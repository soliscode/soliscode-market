package com.soliscode.market.test.fix;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import quickfix.Application;
import quickfix.ConfigError;
import quickfix.DefaultMessageFactory;
import quickfix.DoNotSend;
import quickfix.FieldNotFound;
import quickfix.IncorrectDataFormat;
import quickfix.IncorrectTagValue;
import quickfix.MemoryStoreFactory;
import quickfix.Message;
import quickfix.RejectLogon;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionSettings;
import quickfix.SocketInitiator;
import quickfix.UnsupportedMessageType;
import quickfix.field.ClOrdID;
import quickfix.field.ExecType;
import quickfix.field.MsgType;
import quickfix.field.OrigClOrdID;

/// QuickFIX/J Initiator wrapper for order entry system tests.
///
/// Maintains a `ConcurrentHashMap<String, CompletableFuture<Message>>`
/// keyed on `ClOrdID` (tag 11). When `.send(Message)` is called, the client
/// extracts the ClOrdID and registers a new CompletableFuture before writing the message
/// to the QuickFIX/J session. The QFJ callback thread completes the future when an
/// ExecutionReport (35=8) or OrderCancelReject (35=9) with a matching ClOrdID arrives.
///
/// Thread safety: send/await methods are safe to call from the test thread.
/// The QFJ callback thread completes futures.
public class FixTestClient implements Application {

    private static final Logger log = LoggerFactory.getLogger(FixTestClient.class);

    private static final int HEARTBEAT_ARRIVAL_RING_SIZE = 32;

    private final SessionSettings settings;
    private final String senderCompId;
    private final String targetCompId;

    private final ConcurrentHashMap<String, java.util.concurrent.LinkedBlockingQueue<Message>>
        messageQueues = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, MultiReportCollector> multiRequests =
        new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Message> capturedMessages = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, Long> arrivalTimesNs = new ConcurrentHashMap<>();
    /// T-0071: first-fill arrival time per `clOrdId`. Records the moment
    /// the first `35=8 ExecutionReport` with `ExecType='F' (Trade)`
    /// arrives for the given clOrdId. The general `arrivalTimesNs` map
    /// records the *first* ER regardless of type, which for a crossing
    /// order is the `NEW` ack — not the FILL — so it doesn't measure
    /// "send → first fill". This map fills that gap.
    private final ConcurrentHashMap<String, Long> firstFillArrivalTimesNs = new ConcurrentHashMap<>();

    /// T-0072: session-lifecycle taps. Each `*SendTimeNs` field records
    /// the wall-clock nanos at which the client emitted the corresponding
    /// admin message (in `toAdmin`); each `*ArrivalTimeNs` field records
    /// the moment its counterpart from the venue arrived (in `fromAdmin`).
    /// All fields are 0 until a message of the given type is observed,
    /// and are reset by {@link #clearLifecycleTaps()}.
    private volatile long logonSendTimeNs;
    private volatile long logonArrivalTimeNs;
    private volatile long logoutSendTimeNs;
    private volatile long logoutArrivalTimeNs;
    /// Per-`TestReqID` send and arrival times for `35=1 TestRequest` →
    /// `35=0 Heartbeat (with TestReqID)` round-trip measurements.
    private final ConcurrentHashMap<String, Long> testRequestSendTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> testRequestArrivalTimesNs = new ConcurrentHashMap<>();
    /// All observed `35=0 Heartbeat` arrival nanos (most recent first).
    /// Used to derive heartbeat inter-arrival and to assert keepalive is
    /// flowing. Bounded to the last 32 arrivals so it does not grow
    /// without bound during long-running tests.
    private final java.util.concurrent.ConcurrentLinkedDeque<Long> heartbeatArrivalsNs =
        new java.util.concurrent.ConcurrentLinkedDeque<>();

    private volatile @Nullable SessionID sessionId;
    private volatile @Nullable SocketInitiator initiator;
    private volatile CountDownLatch logonLatch = new CountDownLatch(1);
    private volatile CountDownLatch logoutLatch = new CountDownLatch(1);

    /// Creates a FIX test client with the given session configuration.
    ///
    /// @param settingsArg QuickFIX/J session settings for the initiator
    /// @param senderCompIdArg SenderCompID for the test session
    /// @param targetCompIdArg TargetCompID (the market acceptor)
    public FixTestClient(final SessionSettings settingsArg, final String senderCompIdArg,
                         final String targetCompIdArg) {
        this.settings = settingsArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
    }

    /// Starts the QFJ initiator and blocks until Logon is confirmed (up to 20 s).
    ///
    /// @throws RuntimeException if logon does not complete within 20 seconds
    public void start() {
        log.info("FixTestClient starting: sender={}, target={}", senderCompId, targetCompId);
        try {
            initiator = new SocketInitiator(this, new MemoryStoreFactory(),
                    settings, new DefaultMessageFactory());
            initiator.start();
            awaitLogon(Duration.ofSeconds(20));
            log.info("FixTestClient logon complete: sender={}", senderCompId);
        } catch (ConfigError e) {
            throw new RuntimeException("QFJ config error for sender=" + senderCompId, e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to start FixTestClient sender=" + senderCompId, e);
        }
    }

    /// Drops the TCP layer without destroying the QFJ session or MemoryStore.
    /// The SocketInitiator will automatically reconnect after ReconnectInterval (1 s).
    /// Use this for reconnect-scenario tests where seqnums must be preserved; call
    /// {@link #awaitLogon(Duration)} afterwards to wait for re-establishment.
    public void disconnect() {
        Session session = Session.lookupSession(sessionId);
        if (session != null) {
            try {
                session.disconnect("test-initiated disconnect", false);
            } catch (java.io.IOException e) {
                log.warn("Error disconnecting session {}: {}", sessionId, e.getMessage());
            }
        }
    }

    /// Sends Logout and tears down the initiator.
    public void stop() {
        log.info("FixTestClient stopping: sender={}", senderCompId);
        try {
            if (initiator != null) {
                initiator.stop(true); // force stop with logout
                initiator = null;
                // Pause to let the acceptor fully process the logout and
                // release the session for reuse by a subsequent test
                Thread.sleep(1000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Error stopping FixTestClient: {}", e.getMessage());
        }
        messageQueues.clear();
        multiRequests.clear();
    }

    /// Sends a FIX message. If the message contains a ClOrdID (tag 11),
    /// registers a CompletableFuture for correlation.
    ///
    /// @param message the FIX message to send
    public void send(final Message message) {
        try {
            if (message.isSetField(ClOrdID.FIELD)) {
                String clOrdId = message.getString(ClOrdID.FIELD);
                messageQueues.putIfAbsent(clOrdId,
                        new java.util.concurrent.LinkedBlockingQueue<>());
            }
        } catch (FieldNotFound ignored) {
            // No ClOrdID — send without correlation
        }
        try {
            Session.sendToTarget(message, sessionId);
        } catch (Exception e) {
            throw new RuntimeException("Failed to send FIX message", e);
        }
    }

    /// Blocks until an ExecutionReport for the given ClOrdID arrives.
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param timeout maximum wait duration
    /// @return the received ExecutionReport message
    public Message awaitExecReport(final String clOrdId, final Duration timeout) {
        java.util.concurrent.LinkedBlockingQueue<Message> queue =
                messageQueues.computeIfAbsent(clOrdId,
                        k -> new java.util.concurrent.LinkedBlockingQueue<>());
        try {
            Message msg = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (msg == null) {
                throw new AssertionError(
                    "No ExecutionReport received for ClOrdID=" + clOrdId
                    + " within " + timeout);
            }
            return msg;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted awaiting report for " + clOrdId, e);
        }
    }

    /// Blocks until an ExecutionReport with the specified ExecType arrives.
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param execType the expected ExecType character
    /// @param timeout maximum wait duration
    /// @return the matching ExecutionReport message
    public Message awaitExecReportWithType(final String clOrdId, final char execType, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            Message msg = awaitExecReport(clOrdId, Duration.ofMillis(remaining));
            try {
                if (msg.isSetField(ExecType.FIELD)
                        && msg.getChar(ExecType.FIELD) == execType) {
                    return msg;
                }
            } catch (FieldNotFound ignored) {
                // fall through
            }
            // Wrong ExecType — keep waiting for the right one
        }
        throw new AssertionError("No ExecutionReport with ExecType=" + execType
                + " received for ClOrdID=" + clOrdId + " within " + timeout);
    }

    /// Blocks until an OrderCancelReject (35=9) for the given ClOrdID arrives.
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param timeout maximum wait duration
    /// @return the received OrderCancelReject message
    public Message awaitOrderCancelReject(final String clOrdId, final Duration timeout) {
        return awaitExecReport(clOrdId, timeout);
    }

    /// Blocks until exactly `count` ExecutionReports for the given ClOrdID arrive.
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param count number of reports to collect
    /// @param timeout maximum wait duration for all reports
    /// @return list of received ExecutionReport messages
    public List<Message> awaitReports(final String clOrdId, final int count, final Duration timeout) {
        MultiReportCollector collector = multiRequests.computeIfAbsent(
            clOrdId, k -> new MultiReportCollector(count));
        // Seed the collector with any reports that arrived before awaitReports was
        // invoked. Without this, if all N reports arrive before the collector is
        // registered (fast matching + small message counts), awaitReports would
        // hang until timeout even though the messages were already delivered.
        for (Message prior : capturedMessages) {
            try {
                String msgType = prior.getHeader().getString(MsgType.FIELD);
                if (!("8".equals(msgType) || "9".equals(msgType))) {
                    continue;
                }
                String id = resolveCorrelationId(prior);
                if (clOrdId.equals(id) && !collector.collected.contains(prior)) {
                    collector.add(prior);
                }
            } catch (FieldNotFound ignored) {
                // skip
            }
        }
        try {
            return collector.future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("Did not receive " + count
                + " reports for ClOrdID=" + clOrdId + " within " + timeout
                + " (received " + collector.collected.size() + ")", e);
        } catch (Exception e) {
            throw new RuntimeException("Error awaiting reports for " + clOrdId, e);
        }
    }

    /// Returns all messages received since last `clearCaptured()` call.
    ///
    /// @return an immutable copy of captured messages
    public List<Message> capturedMessages() {
        return List.copyOf(capturedMessages);
    }

    /// Resets the captured message list.
    public void clearArrivalTimes() {
        arrivalTimesNs.clear();
        firstFillArrivalTimesNs.clear();
    }

    public void clearCaptured() {
        capturedMessages.clear();
    }

    /// Waits for a message with the given MsgType to appear in the captured list.
    /// Polls every 50 ms until the timeout elapses.
    ///
    /// @param msgType the FIX MsgType to wait for
    /// @param timeout maximum wait duration
    /// @return the first matching message, or throws if none arrives
    public Message awaitMessage(final String msgType, final Duration timeout) {
        Message result = awaitMessageOrNull(msgType, timeout);
        if (result == null) {
            throw new AssertionError("No message with MsgType=" + msgType
                    + " received within " + timeout);
        }
        return result;
    }

    /// Waits for a message with the given MsgType. Returns null if none arrives.
    ///
    /// @param msgType the FIX MsgType to wait for
    /// @param timeout maximum wait duration
    /// @return the first matching message, or null if none arrives
    public @Nullable Message awaitMessageOrNull(final String msgType, final Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        int lastChecked = 0;
        while (System.currentTimeMillis() < deadline) {
            List<Message> snapshot = capturedMessages();
            for (int i = lastChecked; i < snapshot.size(); i++) {
                try {
                    String mt = snapshot.get(i).getHeader().getString(MsgType.FIELD);
                    if (msgType.equals(mt)) {
                        return snapshot.get(i);
                    }
                } catch (Exception e) {
                    // skip
                }
            }
            lastChecked = snapshot.size();
            java.util.concurrent.locks.LockSupport.parkNanos(50_000_000L); // 50ms
        }
        return null;
    }

    /// Drops the TCP connection without sending Logout.
    /// Used for cancel-on-disconnect tests.
    public void simulateDisconnect() {
        log.info("Simulating disconnect for sender={}", senderCompId);
        if (sessionId != null) {
            Session session = Session.lookupSession(sessionId);
            if (session != null) {
                try {
                    session.disconnect("Simulated disconnect", false);
                } catch (java.io.IOException e) {
                    log.warn("Error during simulated disconnect: {}", e.getMessage());
                }
            }
        }
    }

    /// Returns the QFJ SessionID for this client.
    ///
    /// @return the session ID
    public @Nullable SessionID getSessionId() {
        return sessionId;
    }

    /// Returns the SenderCompID for this client.
    ///
    /// @return the sender comp ID
    public String getSenderCompId() {
        return senderCompId;
    }

    /// -------------------------------------------------------------------------
    /// QuickFIX/J Application callbacks
    /// -------------------------------------------------------------------------

    @Override
    public void onCreate(final SessionID sessionIdArg) {
        this.sessionId = sessionIdArg;
    }

    @Override
    public void onLogon(final SessionID sessionIdArg) {
        log.info("Logon confirmed: {}", sessionIdArg);
        logonLatch.countDown();
    }

    @Override
    public void onLogout(final SessionID sessionIdArg) {
        log.info("Logout: {}", sessionIdArg);
        logoutLatch.countDown();
        logonLatch = new CountDownLatch(1); // reset for next reconnect cycle
    }

    /// Blocks until the FIX session reaches Logon state or the timeout elapses.
    /// Safe to call multiple times across reconnect cycles — each Logout resets
    /// the latch so the next Logon decrements a fresh one.
    ///
    /// @param timeout maximum wait duration
    /// @throws AssertionError if Logon is not confirmed within {@code timeout}
    public void awaitLogon(final Duration timeout) {
        try {
            boolean signalled = logonLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!signalled) {
                throw new AssertionError(
                    "FIX Logon not confirmed within " + timeout
                    + " for sender=" + senderCompId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(
                "Interrupted awaiting Logon for sender=" + senderCompId, e);
        }
    }

    /// Blocks until the server-side forces a logout (or the timeout elapses).
    /// Useful for testing operator-initiated session removal: add a session,
    /// log in, remove the session via the admin API, then call this to confirm
    /// the connection was torn down.
    ///
    /// @param timeout maximum wait duration
    /// @throws AssertionError if the session is not logged out within {@code timeout}
    public void awaitLogout(final java.time.Duration timeout) {
        try {
            boolean signalled = logoutLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!signalled) {
                throw new AssertionError(
                        "Session was not logged out within " + timeout
                        + " for sender=" + senderCompId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted awaiting logout for sender=" + senderCompId, e);
        }
    }

    @Override
    public void toAdmin(final Message message, final SessionID sessionIdArg) {
        // T-0072: capture send timestamps for session-lifecycle messages.
        // QFJ owns Logon/Logout/Heartbeat/TestRequest message construction,
        // so `toAdmin` is the only point at which the client can timestamp
        // the *send* of these admin messages.
        try {
            String msgType = message.getHeader().getString(MsgType.FIELD);
            long now = System.nanoTime();
            switch (msgType) {
                case "A" -> logonSendTimeNs = now;
                case "5" -> logoutSendTimeNs = now;
                case "1" -> {
                    if (message.isSetField(quickfix.field.TestReqID.FIELD)) {
                        testRequestSendTimesNs.put(
                            message.getString(quickfix.field.TestReqID.FIELD), now);
                    }
                }
                default -> { /* not a tap'd type */ }
            }
        } catch (FieldNotFound ignored) {
            // ignore — non-fatal for tap capture
        }
    }

    @Override
    public void fromAdmin(final Message message, final SessionID sessionIdArg)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue, RejectLogon {
        // Capture admin messages (Reject, BusinessMessageReject, etc.)
        String msgType = message.getHeader().getString(MsgType.FIELD);
        if ("3".equals(msgType) || "j".equals(msgType)) {
            capturedMessages.add(message);
        }
        // T-0072: capture arrival timestamps for session-lifecycle messages.
        long now = System.nanoTime();
        switch (msgType) {
            case "A" -> logonArrivalTimeNs = now;
            case "5" -> logoutArrivalTimeNs = now;
            case "0" -> {
                // Heartbeat — may carry TestReqID when emitted in response
                // to a 35=1 TestRequest, in which case it is the response
                // side of the TestRequest RTT measurement.
                heartbeatArrivalsNs.addFirst(now);
                while (heartbeatArrivalsNs.size() > HEARTBEAT_ARRIVAL_RING_SIZE) {
                    heartbeatArrivalsNs.pollLast();
                }
                try {
                    if (message.isSetField(quickfix.field.TestReqID.FIELD)) {
                        testRequestArrivalTimesNs.put(
                            message.getString(quickfix.field.TestReqID.FIELD), now);
                    }
                } catch (FieldNotFound ignored) {
                    // ignore — heartbeat without TestReqID is the regular keepalive
                }
            }
            default -> { /* not a tap'd type */ }
        }
    }

    @Override
    public void toApp(final Message message, final SessionID sessionIdArg) throws DoNotSend {
        // No-op
    }

    @Override
    public void fromApp(final Message message, final SessionID sessionIdArg)
            throws FieldNotFound, IncorrectDataFormat, IncorrectTagValue,
                   UnsupportedMessageType {
        capturedMessages.add(message);

        String msgType = message.getHeader().getString(MsgType.FIELD);
        // T-0071: also capture arrival of session-layer response messages
        // that carry a ClOrdID — 35=r OrderMassCancelReport (mass-cancel
        // ack) so latency tests can read the arrival time directly out
        // of the in-band callback rather than polling `awaitMessage`
        // (which has 50 ms poll jitter).
        if ("r".equals(msgType) && message.isSetField(ClOrdID.FIELD)) {
            try {
                arrivalTimesNs.putIfAbsent(message.getString(ClOrdID.FIELD), System.nanoTime());
            } catch (FieldNotFound ignored) {
                // ignore
            }
        }
        if ("8".equals(msgType) || "9".equals(msgType)) {
            // ExecutionReport or OrderCancelReject — correlate on ClOrdID
            String clOrdId = resolveCorrelationId(message);
            if (clOrdId != null) {
                arrivalTimesNs.putIfAbsent(clOrdId, System.nanoTime());
                // T-0071: record first-fill arrival separately. For a
                // crossing order the first ER is NEW (a separate ack
                // from the FILL); the SLI for "NewOrder (crossing) →
                // first fill" specifically measures the FILL arrival.
                if ("8".equals(msgType)) {
                    try {
                        if (message.isSetField(quickfix.field.ExecType.FIELD)
                                && message.getChar(quickfix.field.ExecType.FIELD) == 'F') {
                            firstFillArrivalTimesNs.putIfAbsent(clOrdId, System.nanoTime());
                        }
                    } catch (FieldNotFound ignored) {
                        // fall through — non-fatal for arrival capture
                    }
                }

                // Check multi-report collectors first
                MultiReportCollector collector = multiRequests.get(clOrdId);
                if (collector != null) {
                    collector.add(message);
                }

                // Enqueue for awaitExecReport / awaitExecReportWithType
                java.util.concurrent.LinkedBlockingQueue<Message> queue =
                        messageQueues.computeIfAbsent(clOrdId,
                                k -> new java.util.concurrent.LinkedBlockingQueue<>());
                queue.offer(message);
            }
        }
    }

    /// Returns `System.nanoTime()` recorded at the moment the first ExecutionReport
    /// or OrderCancelReject for the given ClOrdID arrived at this client, or
    /// {@code null} if none has been observed yet. Used by latency benchmarks
    /// that need true arrival timing rather than the time at which a test thread
    /// later calls `awaitExecReport`.
    public @Nullable Long arrivalTimeNs(final String clOrdId) {
        return arrivalTimesNs.get(clOrdId);
    }

    /// T-0071: returns the `System.nanoTime()` recorded at the moment
    /// the first `ExecType='F' (Trade)` ER for the given ClOrdID arrived
    /// at this client, or `null` if no fill has been observed. Used by
    /// the §4.3 "NewOrder (crossing) → first fill" measurement.
    public @Nullable Long firstFillArrivalNs(final String clOrdId) {
        return firstFillArrivalTimesNs.get(clOrdId);
    }

    // -------------------------------------------------------------------------
    // T-0072: session-lifecycle accessors
    // -------------------------------------------------------------------------

    /// `System.nanoTime()` at which the client last emitted a `35=A Logon`
    /// (captured in `toAdmin`), or 0 if none has been emitted since the
    /// last {@link #clearLifecycleTaps()}.
    public long logonSendTimeNs() {
        return logonSendTimeNs;
    }

    /// `System.nanoTime()` at which the client last received a `35=A Logon`
    /// from the venue, or 0 if none has been received since the last
    /// {@link #clearLifecycleTaps()}.
    public long logonArrivalTimeNs() {
        return logonArrivalTimeNs;
    }

    /// `System.nanoTime()` at which the client last emitted a `35=5 Logout`.
    public long logoutSendTimeNs() {
        return logoutSendTimeNs;
    }

    /// `System.nanoTime()` at which the client last received a `35=5 Logout`
    /// echo from the venue.
    public long logoutArrivalTimeNs() {
        return logoutArrivalTimeNs;
    }

    /// Returns the `System.nanoTime()` at which the client sent the
    /// `35=1 TestRequest` carrying the given `TestReqID`, or `null` if
    /// none was emitted.
    public @Nullable Long testRequestSendTimeNs(final String testReqId) {
        return testRequestSendTimesNs.get(testReqId);
    }

    /// Returns the `System.nanoTime()` at which the venue's `35=0
    /// Heartbeat` echoing the given `TestReqID` arrived, or `null` if
    /// no such heartbeat has arrived yet.
    public @Nullable Long testRequestArrivalTimeNs(final String testReqId) {
        return testRequestArrivalTimesNs.get(testReqId);
    }

    /// Returns the most recent `35=0 Heartbeat` arrival `System.nanoTime()`,
    /// or `null` if none has been observed.
    public @Nullable Long lastHeartbeatArrivalNs() {
        return heartbeatArrivalsNs.peekFirst();
    }

    /// Returns the number of `35=0 Heartbeat` messages observed since the
    /// last {@link #clearLifecycleTaps()} call (bounded by the ring buffer).
    public int heartbeatArrivalCount() {
        return heartbeatArrivalsNs.size();
    }

    /// Resets all T-0072 session-lifecycle tap state. Call between
    /// measurement iterations to ensure the next observed Logon /
    /// Logout / Heartbeat / TestRequest writes fresh timestamps.
    public void clearLifecycleTaps() {
        logonSendTimeNs = 0L;
        logonArrivalTimeNs = 0L;
        logoutSendTimeNs = 0L;
        logoutArrivalTimeNs = 0L;
        testRequestSendTimesNs.clear();
        testRequestArrivalTimesNs.clear();
        heartbeatArrivalsNs.clear();
    }

    /// Sends a `35=1 TestRequest` with the given `TestReqID`. The venue
    /// is required to reply with a `35=0 Heartbeat` echoing the same
    /// `TestReqID`; the round-trip is observable via
    /// {@link #testRequestSendTimeNs(String)} /
    /// {@link #testRequestArrivalTimeNs(String)}.
    public void sendTestRequest(final String testReqId) {
        quickfix.fix44.TestRequest tr =
            new quickfix.fix44.TestRequest(new quickfix.field.TestReqID(testReqId));
        try {
            Session.sendToTarget(tr, sessionId);
        } catch (Exception e) {
            throw new RuntimeException("Failed to send TestRequest", e);
        }
    }

    /// Resolves the correlation ID from a message. Tries ClOrdID first,
    /// then OrigClOrdID for cancel-related messages.
    private @Nullable String resolveCorrelationId(final Message message) {
        try {
            if (message.isSetField(ClOrdID.FIELD)) {
                return message.getString(ClOrdID.FIELD);
            }
        } catch (FieldNotFound ignored) {}
        try {
            if (message.isSetField(OrigClOrdID.FIELD)) {
                return message.getString(OrigClOrdID.FIELD);
            }
        } catch (FieldNotFound ignored) {}
        return null;
    }

    /// -------------------------------------------------------------------------
    /// Multi-report collector
    /// -------------------------------------------------------------------------

    private static class MultiReportCollector {
        final int expected;
        final CopyOnWriteArrayList<Message> collected = new CopyOnWriteArrayList<>();
        final CompletableFuture<List<Message>> future = new CompletableFuture<>();

        MultiReportCollector(final int expectedArg) {
            this.expected = expectedArg;
        }

        void add(final Message msg) {
            collected.add(msg);
            if (collected.size() >= expected) {
                future.complete(new ArrayList<>(collected));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Static factory for building initiator SessionSettings
    // -------------------------------------------------------------------------

    /// Builds QFJ SessionSettings for a test initiator connecting to the given port
    /// with `ResetOnLogon=Y`.
    ///
    /// @param port the acceptor port to connect to
    /// @param senderCompId the test client's SenderCompID
    /// @param targetCompId the market acceptor's TargetCompID
    /// @return configured SessionSettings
    public static SessionSettings buildInitiatorSettings(final int port, final String senderCompId,
                                                          final String targetCompId) {
        return buildInitiatorSettings(port, senderCompId, targetCompId, true);
    }

    /// Variant that lets a caller disable `ResetOnLogon` -- needed for the
    /// drop-copy reconnect/resend scenario where the client must preserve
    /// seqnums across a disconnect so the server (backed by `FileStore`)
    /// can replay missed messages via standard FIX ResendRequest / GapFill.
    ///
    /// @param port the acceptor port to connect to
    /// @param senderCompId the test client's SenderCompID
    /// @param targetCompId the market acceptor's TargetCompID
    /// @param resetOnLogon whether to reset sequence numbers on logon
    /// @return configured SessionSettings
    public static SessionSettings buildInitiatorSettings(final int port, final String senderCompId,
                                                          final String targetCompId,
                                                          final boolean resetOnLogon) {
        try {
            SessionSettings settings = new SessionSettings();

            String resetFlag = resetOnLogon ? "Y" : "N";
            quickfix.Dictionary defaults = new quickfix.Dictionary();
            defaults.setString("ConnectionType", "initiator");
            defaults.setString("HeartBtInt", "30");
            defaults.setString("ReconnectInterval", "1");
            defaults.setString("StartTime", "00:00:00");
            defaults.setString("EndTime", "00:00:00");
            defaults.setString("UseDataDictionary", "N");
            defaults.setString("ResetOnLogon", resetFlag);
            // T-0037: TCP_NODELAY explicitly on. QFJ default is `true`
            // but make it explicit so loopback latency tests aren't at
            // the mercy of version-default drift.
            defaults.setString("SocketTcpNoDelay", "Y");
            settings.set(defaults);

            SessionID sid = new SessionID("FIX.4.4", senderCompId, targetCompId);
            quickfix.Dictionary sessionDict = new quickfix.Dictionary();
            sessionDict.setString("ConnectionType", "initiator");
            sessionDict.setString("SocketConnectHost", "localhost");
            sessionDict.setString("SocketConnectPort", String.valueOf(port));
            sessionDict.setString("HeartBtInt", "30");
            sessionDict.setString("StartTime", "00:00:00");
            sessionDict.setString("EndTime", "00:00:00");
            sessionDict.setString("BeginString", "FIX.4.4");
            sessionDict.setString("SenderCompID", senderCompId);
            sessionDict.setString("TargetCompID", targetCompId);
            sessionDict.setString("UseDataDictionary", "N");
            sessionDict.setString("ResetOnLogon", resetFlag);
            settings.set(sid, sessionDict);

            return settings;
        } catch (ConfigError e) {
            throw new RuntimeException("Failed to build initiator settings", e);
        }
    }
}
