package com.soliscode.market.test.fix;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import quickfix.Message;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionConfiguration;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;

/// Artio sibling of [FixTestClient]. T-0129 Slice 2 — preserves the
/// public API surface that ~111 system tests depend on (await /
/// correlate / capture / latency-tap shapes) while replacing the
/// QuickFIX/J `SocketInitiator` backend with Artio
/// `FixLibrary.initiate(SessionConfiguration)` per the test-support
/// coexistence design at
/// `docs/tech-design/artio-migration/test-support-coexistence.md` §3.
///
/// **Behavioural deltas from the QFJ-side [FixTestClient]:**
///
/// - **Inbound `Message` type** changes: methods that previously
///   returned `quickfix.Message` now return [FixView]. System tests
///   read tags via `view.getString(FixTags.X)` instead of
///   `msg.getString(X.FIELD)` — the same shape with a different type.
/// - **`disconnect()` does not auto-reconnect.** QFJ's `SocketInitiator`
///   reconnects every `ReconnectInterval` (1 s); Artio does not.
///   Tests that relied on the auto-reconnect call [#start] again
///   explicitly. Inventory in test-support-coexistence.md §5.
/// - **`stop()` is synchronous.** The 1 s settle-window in the QFJ
///   client retires — Artio's disconnect is synchronous via the poll
///   thread.
/// - **`send(quickfix.Message)` still accepts QFJ Messages** because
///   the existing builders (`NewOrderSingleBuilder`,
///   `OrderCancelRequestBuilder`, …) emit QFJ messages today. The
///   client serialises via `Message.toString()` and sends via
///   `session.trySend(DirectBuffer, ...)`. The builder migration is
///   deferred to T-0129 slice 4 per the phase-2-session.md "files to
///   rewrite" inventory.
///
/// **Thread safety.** Lifecycle methods (`start`, `stop`,
/// `disconnect`) are not safe for concurrent use; they're meant to
/// be called from the test thread. Send / await / capture methods
/// are safe for concurrent use. Inbound dispatch ([#onMessage]) runs
/// on the library poll thread.
public final class ArtioFixTestClient implements SessionHandler {

    /// Default heartbeat interval matching the QFJ-side test client.
    public static final int DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30;

    private static final Logger LOG = LoggerFactory.getLogger(ArtioFixTestClient.class);

    /// Polling fragment limit. Matches the
    /// [com.soliscode.market.app.config.MdArtioLibraryConfiguration]
    /// production value.
    private static final int POLL_FRAGMENT_LIMIT = 10;

    /// 32-slot bounded heartbeat-arrival ring; oldest entries are
    /// dropped beyond this size.
    private static final int HEARTBEAT_RING_SIZE = 32;

    private final String host;
    private final int port;
    private final String senderCompId;
    private final String targetCompId;
    // Heartbeat interval kept on the ctor signature for API parity with
    // the QFJ-side client; not currently applied to the Artio
    // SessionConfiguration builder (which uses Artio defaults).
    @SuppressWarnings("UnusedVariable")
    private final int heartbeatIntervalSeconds;
    private final @Nullable String aeronDirectory;
    /// Aeron stream ID for the library → engine direction. The session-layer
    /// OE Artio engine pins this to 13 (T-0129 slice 4c2b — disambiguation
    /// from the MD engine on the same MediaDriver); leave at the Artio
    /// default for engines that don't override.
    private int inboundLibraryStream = -1;
    /// Aeron stream ID for the engine → library direction (OE engine: 14).
    private int outboundLibraryStream = -1;

    // Inbound correlation + capture
    private final ConcurrentHashMap<String, LinkedBlockingQueue<FixView>> messageQueues =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, MultiReportCollector> multiRequests =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<FixView> capturedMessages = new CopyOnWriteArrayList<>();

    // Latency taps (T-0071 / T-0072 wiring; same semantics as the QFJ client)
    private final ConcurrentHashMap<String, Long> arrivalTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> firstFillArrivalTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> testRequestSendTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> testRequestArrivalTimesNs = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<Long> heartbeatArrivalsNs = new ConcurrentLinkedDeque<>();
    private volatile long logonSendTimeNs;
    private volatile long logonArrivalTimeNs;
    private volatile long logoutSendTimeNs;
    private volatile long logoutArrivalTimeNs;

    // Lifecycle state
    private volatile @Nullable FixLibrary library;
    private volatile @Nullable Session session;
    private volatile @Nullable Thread pollThread;
    private volatile boolean running;
    private volatile CountDownLatch logonLatch = new CountDownLatch(1);
    private volatile CountDownLatch logoutLatch = new CountDownLatch(1);

    /// Test-only ctor: no host/port (the test will inject the session
    /// directly via [#setSessionForTest]). All inbound callbacks
    /// remain exercisable.
    ///
    /// @param senderCompIdArg sender CompID (own side)
    /// @param targetCompIdArg target CompID (peer side)
    ArtioFixTestClient(final String senderCompIdArg, final String targetCompIdArg) {
        this("localhost", 0, senderCompIdArg, targetCompIdArg,
                DEFAULT_HEARTBEAT_INTERVAL_SECONDS, null);
    }

    /// Production ctor — five params matching the design in
    /// `docs/tech-design/artio-migration/test-support-coexistence.md` §3.
    ///
    /// @param hostArg                          remote host of the Artio acceptor
    /// @param portArg                          remote port
    /// @param senderCompIdArg                  sender CompID (own side)
    /// @param targetCompIdArg                  target CompID (peer side)
    /// @param heartbeatIntervalSecondsArg      heartbeat interval (FIX tag 108)
    /// @param aeronDirectoryArg                Aeron MediaDriver dir (must match the acceptor's
    ///                                          driver); `null` to use the system default
    public ArtioFixTestClient(final String hostArg, final int portArg,
                               final String senderCompIdArg, final String targetCompIdArg,
                               final int heartbeatIntervalSecondsArg,
                               final @Nullable String aeronDirectoryArg) {
        this.host = hostArg;
        this.port = portArg;
        this.senderCompId = senderCompIdArg;
        this.targetCompId = targetCompIdArg;
        this.heartbeatIntervalSeconds = heartbeatIntervalSecondsArg;
        this.aeronDirectory = aeronDirectoryArg;
    }

    /// Overrides the Aeron stream IDs the embedded `FixLibrary` uses to
    /// connect to its peer `FixEngine`. Required when the engine binds to
    /// non-default stream IDs — e.g. the session-layer OE engine pins to
    /// `inbound=13`/`outbound=14` (T-0129 slice 4c2b) so multiple `FixEngine`s
    /// on the same MediaDriver don't cross-talk. Must be called before
    /// [#start]; passing `-1` for either argument keeps the Artio default.
    ///
    /// @param inboundArg  inbound stream ID (library → engine); `-1` for default
    /// @param outboundArg outbound stream ID (engine → library); `-1` for default
    public void libraryStreamIds(final int inboundArg, final int outboundArg) {
        this.inboundLibraryStream = inboundArg;
        this.outboundLibraryStream = outboundArg;
    }

    // --- Lifecycle ---

    /// Boots the `FixLibrary` and initiates a FIX session. Blocks up
    /// to 20 s for the Logon round-trip to complete (matching the
    /// QFJ-side latch).
    public void start() {
        LibraryConfiguration cfg = new LibraryConfiguration();
        cfg.libraryAeronChannels(List.of("aeron:ipc"));
        cfg.sessionAcquireHandler((acquiredSession, info) -> this);
        if (aeronDirectory != null) {
            cfg.aeronContext().aeronDirectoryName(aeronDirectory);
        }
        if (inboundLibraryStream != -1) {
            cfg.inboundLibraryStream(inboundLibraryStream);
        }
        if (outboundLibraryStream != -1) {
            cfg.outboundLibraryStream(outboundLibraryStream);
        }

        FixLibrary lib = FixLibrary.connect(cfg);
        this.library = lib;
        startPollThread(lib);

        // Artio: the library must complete its handshake with the engine
        // (driven by the poll thread) before `initiate()` will succeed.
        // Without this wait, the Reply errors fast with
        // `FixGatewayException: Not connected to the Gateway`. Pattern
        // mirrors `MdArtioLibrarySmokeTest.awaitLibraryConnected`.
        awaitLibraryConnected(lib, Duration.ofSeconds(10));

        SessionConfiguration sessionCfg = SessionConfiguration.builder()
                .address(host, port)
                .senderCompId(senderCompId)
                .targetCompId(targetCompId)
                .build();

        long startNs = System.nanoTime();
        logonSendTimeNs = startNs;
        Reply<Session> reply = lib.initiate(sessionCfg);
        awaitReply(reply, Duration.ofSeconds(20));
        Session newSession = reply.resultIfPresent();
        if (newSession == null) {
            throw new IllegalStateException("Artio session initiate returned no session; state=" + reply.state());
        }
        this.session = newSession;
        // The Reply completes when the Logon round-trip succeeds; treat
        // that as the logon-arrival time for the latency tap.
        logonArrivalTimeNs = System.nanoTime();
        logonLatch.countDown();
    }

    /// Logs out, disconnects, and shuts down the poll thread + library.
    public void stop() {
        Session s = session;
        if (s != null) {
            logoutSendTimeNs = System.nanoTime();
            try {
                s.logoutAndDisconnect();
            } catch (RuntimeException e) {
                LOG.warn("logoutAndDisconnect threw: {}", e.toString());
            }
        }
        stopPollThread();
        FixLibrary lib = library;
        if (lib != null) {
            try {
                lib.close();
            } catch (RuntimeException e) {
                LOG.warn("FixLibrary.close threw: {}", e.toString());
            }
            library = null;
        }
        session = null;
        messageQueues.clear();
        multiRequests.clear();
    }

    /// Drops the underlying connection without sending Logout. Unlike
    /// the QFJ-side client, Artio does **not** auto-reconnect — call
    /// [#start] again to reconnect.
    public void disconnect() {
        Session s = session;
        if (s != null) {
            s.requestDisconnect();
        }
    }

    /// Alias of [#disconnect] preserved for QFJ-side test-call
    /// compatibility (cancel-on-disconnect tests).
    public void simulateDisconnect() {
        disconnect();
    }

    /// Blocks until logon completes or `timeout` expires.
    ///
    /// @param timeout maximum wait
    /// @throws RuntimeException on timeout
    public void awaitLogon(final Duration timeout) {
        try {
            if (!logonLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("Timed out waiting for logon after " + timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for logon", e);
        }
    }

    /// Blocks until logout completes or `timeout` expires.
    ///
    /// @param timeout maximum wait
    /// @throws RuntimeException on timeout
    public void awaitLogout(final Duration timeout) {
        try {
            if (!logoutLatch.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new RuntimeException("Timed out waiting for logout after " + timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for logout", e);
        }
    }

    // --- Send ---

    /// Sends a FIX message. Accepts QFJ [Message] for compatibility
    /// with the existing builders in `market-test-support`; serialises
    /// via `Message.toString()` and sends as raw bytes via
    /// [Session#trySend(DirectBuffer, int, int, int, long)].
    ///
    /// **Session-header injection.** Artio's buffer-taking `trySend`
    /// overload sends the caller's bytes verbatim — it does not prepend
    /// `BeginString` / `SenderCompID` / `TargetCompID` / `MsgSeqNum` /
    /// `SendingTime`. QFJ's `Session.sendToTarget` normally fills these
    /// in just before the wire write. Tests that build messages via the
    /// existing QFJ builders (which return fully-populated
    /// `quickfix.fix44.*` subclasses) already carry valid wire bytes via
    /// `toString()`. Tests that build raw via `new quickfix.Message()` +
    /// tag setters do not — without injection here the venue rejects
    /// such messages at session-level validation. This method therefore
    /// populates any missing session header field on the QFJ message
    /// in place before serialising. The artio session's
    /// `lastSentMsgSeqNum()` drives the injected `MsgSeqNum` so seqnums
    /// stay aligned with what the Artio session layer is tracking.
    ///
    /// @param message the QFJ-built FIX message to send
    public void send(final Message message) {
        Session s = sessionOrThrow();
        injectSessionHeaderIfMissing(message, s);
        // Register a correlation queue when a ClOrdID is present.
        try {
            if (message.isSetField(FixTags.CL_ORD_ID)) {
                String clOrdId = message.getString(FixTags.CL_ORD_ID);
                messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
            }
        } catch (quickfix.FieldNotFound e) {
            // No ClOrdID — no correlation queue. Continue.
        }
        byte[] wireBytes = message.toString().getBytes(StandardCharsets.US_ASCII);
        UnsafeBuffer buf = new UnsafeBuffer(wireBytes);
        long messageType = extractMessageType(message);
        // Pass the injected MsgSeqNum from the message header to Artio so its
        // session-state tracking stays aligned with what's on the wire — if
        // we pass 0 here, Artio's lastSentMsgSeqNum() is overwritten to 0
        // and subsequent Artio-sent messages (heartbeats, etc.) would
        // use a stale lower seqnum, causing seqnum violations.
        int wireSeqNum;
        try {
            wireSeqNum = message.getHeader().isSetField(quickfix.field.MsgSeqNum.FIELD)
                    ? message.getHeader().getInt(quickfix.field.MsgSeqNum.FIELD)
                    : 0;
        } catch (quickfix.FieldNotFound e) {
            wireSeqNum = 0;
        }
        long sendResult = s.trySend(buf, 0, wireBytes.length, wireSeqNum, messageType);
        if (sendResult < 0) {
            throw new IllegalStateException(
                    "Session.trySend returned " + sendResult + " for MsgType=" + messageType);
        }
    }

    private void injectSessionHeaderIfMissing(final Message message, final Session s) {
        final quickfix.Message.Header h = message.getHeader();
        if (!h.isSetField(quickfix.field.BeginString.FIELD)) {
            h.setField(new quickfix.field.BeginString("FIX.4.4"));
        }
        if (!h.isSetField(quickfix.field.SenderCompID.FIELD)) {
            h.setField(new quickfix.field.SenderCompID(senderCompId));
        }
        if (!h.isSetField(quickfix.field.TargetCompID.FIELD)) {
            h.setField(new quickfix.field.TargetCompID(targetCompId));
        }
        if (!h.isSetField(quickfix.field.MsgSeqNum.FIELD)) {
            // Artio's Session manages outbound seqnums; the next
            // application message goes out at lastSentMsgSeqNum() + 1.
            h.setField(new quickfix.field.MsgSeqNum(s.lastSentMsgSeqNum() + 1));
        }
        if (!h.isSetField(quickfix.field.SendingTime.FIELD)) {
            h.setField(new quickfix.field.SendingTime(
                    java.time.LocalDateTime.now(java.time.ZoneOffset.UTC)));
        }
    }

    /// Artio-native outbound: publishes the encoder directly via
    /// `Session.trySend(Encoder)` and registers a correlation queue for the
    /// supplied `clOrdId` so tests can [#awaitExecReport(String, Duration)]. The
    /// outbound half of T-0131's test-harness migration off `quickfix.*`;
    /// callers build the encoder via [ArtioNewOrderSingleBuilder] (and
    /// siblings) instead of the QFJ message builders.
    ///
    /// @param encoder Artio encoder ready to send (typically the result of
    ///                a `*Builder.build()` call)
    /// @param clOrdId the `ClOrdID` set on the encoder; used to register the
    ///                correlation queue tests await on
    public void send(final uk.co.real_logic.artio.builder.Encoder encoder, final String clOrdId) {
        messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        sendEncoderInternal(encoder);
    }

    /// Artio-native outbound without correlation-queue registration — for
    /// encoders that carry no `ClOrdID` (e.g. session-level admin messages).
    ///
    /// @param encoder Artio encoder ready to send
    public void send(final uk.co.real_logic.artio.builder.Encoder encoder) {
        sendEncoderInternal(encoder);
    }

    private void sendEncoderInternal(final uk.co.real_logic.artio.builder.Encoder encoder) {
        final Session s = sessionOrThrow();
        final long sendResult = s.trySend(encoder);
        if (sendResult < 0) {
            throw new IllegalStateException(
                    "Session.trySend(encoder) returned " + sendResult);
        }
    }

    /// Sends a FIX `TestRequest (35=1)` with the given `testReqId`.
    /// Captures the send timestamp for [#testRequestSendTimeNs] / the
    /// matching heartbeat-arrival tap.
    ///
    /// @param testReqId the TestReqID value (tag 112)
    public void sendTestRequest(final String testReqId) {
        testRequestSendTimesNs.put(testReqId, System.nanoTime());
        quickfix.fix44.TestRequest req = new quickfix.fix44.TestRequest(
                new quickfix.field.TestReqID(testReqId));
        send(req);
    }

    // --- Await / correlate ---

    /// Blocks on the per-ClOrdID queue for the next captured FIX
    /// message (ER `35=8` or OrderCancelReject `35=9`).
    ///
    /// @param clOrdId  the ClOrdID to correlate on
    /// @param timeout  maximum wait
    /// @return the captured message
    /// @throws RuntimeException if no message arrives before `timeout`
    public FixView awaitExecReport(final String clOrdId, final Duration timeout) {
        LinkedBlockingQueue<FixView> queue =
                messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        try {
            FixView m = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (m == null) {
                throw new RuntimeException("Timed out waiting for ExecReport(clOrdId=" + clOrdId
                        + ") after " + timeout);
            }
            return m;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for ExecReport(clOrdId=" + clOrdId + ")", e);
        }
    }

    /// Drains the per-ClOrdID queue and returns the first message
    /// matching `execType` (FIX 4.4 ExecType char). Re-queues any
    /// non-matching reports so they remain visible to subsequent
    /// `awaitExecReport*` calls.
    ///
    /// @param clOrdId  the ClOrdID to correlate on
    /// @param execType the FIX ExecType char to filter on
    /// @param timeout  maximum wait
    /// @return the first message with the given ExecType
    public FixView awaitExecReportWithType(final String clOrdId, final char execType,
                                            final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        List<FixView> requeue = new ArrayList<>();
        try {
            LinkedBlockingQueue<FixView> queue =
                    messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
            while (System.nanoTime() < deadlineNs) {
                long remainingMs = Math.max(0, (deadlineNs - System.nanoTime()) / 1_000_000L);
                FixView m = queue.poll(remainingMs, TimeUnit.MILLISECONDS);
                if (m == null) {
                    break;
                }
                if (m.isSetField(FixTags.EXEC_TYPE) && m.getChar(FixTags.EXEC_TYPE) == execType) {
                    queue.addAll(requeue);
                    return m;
                }
                requeue.add(m);
            }
            queue.addAll(requeue);
            throw new RuntimeException("Timed out waiting for ExecReport(clOrdId=" + clOrdId
                    + ", execType=" + execType + ") after " + timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(
                    "Interrupted waiting for ExecReport(clOrdId=" + clOrdId + ")", e);
        }
    }

    /// Alias of [#awaitExecReport] preserved for QFJ-side test-call
    /// compatibility — OrderCancelReject (35=9) lands on the same queue.
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param timeout maximum wait
    /// @return the captured message
    public FixView awaitOrderCancelReject(final String clOrdId, final Duration timeout) {
        return awaitExecReport(clOrdId, timeout);
    }

    /// Waits for `count` ER / OCR messages for the given ClOrdID and
    /// returns them in arrival order.
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param count   how many messages to collect
    /// @param timeout maximum wait
    /// @return list of `count` captured messages
    public List<FixView> awaitReports(final String clOrdId, final int count, final Duration timeout) {
        MultiReportCollector collector = new MultiReportCollector(count);
        multiRequests.put(clOrdId, collector);
        // Drain anything already queued.
        LinkedBlockingQueue<FixView> queue =
                messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        FixView pending;
        while ((pending = queue.poll()) != null && !collector.isComplete()) {
            collector.add(pending);
        }
        try {
            return collector.future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for " + count + " reports", e);
        } catch (TimeoutException e) {
            throw new RuntimeException("Timed out waiting for " + count + " reports", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new RuntimeException("Error waiting for reports", e);
        } finally {
            multiRequests.remove(clOrdId);
        }
    }

    // --- Capture ---

    /// Snapshot of all captured inbound messages (`fromApp` + admin
    /// 35=3/35=j in the QFJ-side semantics; all `SessionHandler.onMessage`
    /// callbacks in the Artio sense).
    ///
    /// @return immutable list of captured messages
    public List<FixView> capturedMessages() {
        return List.copyOf(capturedMessages);
    }

    /// Resets [#capturedMessages].
    public void clearCaptured() {
        capturedMessages.clear();
    }

    /// Resets all arrival-time taps.
    public void clearArrivalTimes() {
        arrivalTimesNs.clear();
        firstFillArrivalTimesNs.clear();
    }

    /// Resets logon/logout/testRequest/heartbeat lifecycle taps.
    public void clearLifecycleTaps() {
        logonSendTimeNs = 0;
        logonArrivalTimeNs = 0;
        logoutSendTimeNs = 0;
        logoutArrivalTimeNs = 0;
        testRequestSendTimesNs.clear();
        testRequestArrivalTimesNs.clear();
        heartbeatArrivalsNs.clear();
    }

    /// Polls [#capturedMessages] every 50 ms for the first message
    /// with `msgType`. Throws on timeout.
    ///
    /// @param msgType FIX MsgType to await
    /// @param timeout maximum wait
    /// @return the captured message
    public FixView awaitMessage(final String msgType, final Duration timeout) {
        FixView m = awaitMessageOrNull(msgType, timeout);
        if (m == null) {
            throw new RuntimeException(
                    "Timed out waiting for message(msgType=" + msgType + ") after " + timeout);
        }
        return m;
    }

    /// Same as [#awaitMessage] but returns `null` on timeout instead
    /// of throwing.
    ///
    /// @param msgType FIX MsgType to await
    /// @param timeout maximum wait
    /// @return the captured message, or `null` on timeout
    public @Nullable FixView awaitMessageOrNull(final String msgType, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNs) {
            for (FixView m : capturedMessages) {
                if (msgType.equals(m.msgType())) {
                    return m;
                }
            }
            LockSupport.parkNanos(50_000_000L);
        }
        return null;
    }

    // --- Latency taps ---

    /// First-arrival nanos for `35=8` or `35=9` for the given ClOrdID.
    ///
    /// @param clOrdId target ClOrdID
    /// @return arrival nanos, or `null` if no message arrived yet
    public @Nullable Long arrivalTimeNs(final String clOrdId) {
        return arrivalTimesNs.get(clOrdId);
    }

    /// First-fill (`ExecType='F'`) arrival nanos for the given ClOrdID.
    ///
    /// @param clOrdId target ClOrdID
    /// @return arrival nanos, or `null` if no fill yet
    public @Nullable Long firstFillArrivalNs(final String clOrdId) {
        return firstFillArrivalTimesNs.get(clOrdId);
    }

    /// Logon `35=A` send nanos.
    ///
    /// @return nanos (0 if not yet sent)
    public long logonSendTimeNs() {
        return logonSendTimeNs;
    }

    /// Logon arrival nanos.
    ///
    /// @return nanos (0 if not yet received)
    public long logonArrivalTimeNs() {
        return logonArrivalTimeNs;
    }

    /// Logout `35=5` send nanos.
    ///
    /// @return nanos (0 if not yet sent)
    public long logoutSendTimeNs() {
        return logoutSendTimeNs;
    }

    /// Logout arrival nanos.
    ///
    /// @return nanos (0 if not yet received)
    public long logoutArrivalTimeNs() {
        return logoutArrivalTimeNs;
    }

    /// TestRequest `35=1` send nanos for the given TestReqID.
    ///
    /// @param testReqId target TestReqID
    /// @return nanos, or `null` if not yet sent
    public @Nullable Long testRequestSendTimeNs(final String testReqId) {
        return testRequestSendTimesNs.get(testReqId);
    }

    /// Matching Heartbeat (`35=0` with this TestReqID) arrival nanos.
    ///
    /// @param testReqId target TestReqID
    /// @return nanos, or `null` if not yet received
    public @Nullable Long testRequestArrivalTimeNs(final String testReqId) {
        return testRequestArrivalTimesNs.get(testReqId);
    }

    /// Most recent heartbeat arrival nanos.
    ///
    /// @return nanos, or `null` if no heartbeat received
    public @Nullable Long lastHeartbeatArrivalNs() {
        return heartbeatArrivalsNs.peekLast();
    }

    /// Number of heartbeats observed (bounded by the 32-slot ring).
    ///
    /// @return ring count
    public int heartbeatArrivalCount() {
        return heartbeatArrivalsNs.size();
    }

    /// String-projection session id: `"FIX.4.4:senderCompId->targetCompId"`.
    /// Matches the projection used by the F-037 SBE control plane
    /// (T-0122) and the planned T-0129 `SessionRegistry` migration
    /// (per session-coexistence-shim.md §5).
    ///
    /// @return the string projection
    public String sessionId() {
        return "FIX.4.4:" + senderCompId + "->" + targetCompId;
    }

    /// Returns the sender CompID configured at construction.
    ///
    /// @return sender CompID
    public String senderCompId() {
        return senderCompId;
    }

    // --- SessionHandler (Artio inbound callbacks) ---

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length,
                             final int libraryId, final Session src, final int sequenceIndex,
                             final long messageType, final long timestampInNs, final long position,
                             final OnMessageInfo messageInfo) {
        // Copy the bytes into a FixView (Artio reuses its underlying
        // DirectBuffer for subsequent traffic).
        byte[] copy = new byte[length];
        buffer.getBytes(offset, copy);
        FixView view;
        try {
            view = new ArtioFixView(copy);
        } catch (RuntimeException e) {
            LOG.warn("Failed to decode inbound FIX message (len={}): {}", length, e.toString());
            return Action.CONTINUE;
        }
        captureInbound(view);
        // T-0131: an inbound Logout (35=5) from the venue is a definite
        // signal the session is winding down — release any awaiter
        // immediately rather than waiting for the subsequent IPC
        // disconnect callback. Onclient-initiated logout this also fires
        // off `onDisconnect` already (the latch is single-use).
        if ("5".equals(view.msgType())) {
            logoutArrivalTimeNs = System.nanoTime();
            logoutLatch.countDown();
        }
        return Action.CONTINUE;
    }

    @Override
    public void onTimeout(final int libraryId, final Session src) {
        // No-op for test client.
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session src, final boolean slow) {
        // No-op for test client.
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session src, final DisconnectReason reason) {
        logoutArrivalTimeNs = System.nanoTime();
        logoutLatch.countDown();
        // Reset logonLatch so a subsequent start() can re-block on it.
        logonLatch = new CountDownLatch(1);
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(final Session src) {
        // No-op — start() blocks on the initiate Reply, which already
        // signals when the session is usable.
    }

    // --- Test hooks ---

    /// Test-only: install a session directly without booting Artio.
    /// Used by unit tests to exercise [#send] and `onMessage`
    /// correlation without standing up a live `FixLibrary`.
    ///
    /// @param sessionArg the session to install
    void setSessionForTest(final Session sessionArg) {
        this.session = sessionArg;
    }

    /// Test-only: directly hand inbound bytes to the SessionHandler
    /// dispatch (the path Artio's poll thread would normally drive).
    /// Useful for verifying correlation queues + capture lists
    /// without a real Aeron MediaDriver. The `Session` arg passed to
    /// `onMessage` is not dereferenced by this client's
    /// implementation, so `null` is acceptable for test fixtures.
    ///
    /// @param wireBytes the raw FIX message bytes
    @SuppressWarnings("NullAway")
    void deliverInboundForTest(final byte[] wireBytes) {
        UnsafeBuffer buf = new UnsafeBuffer(wireBytes);
        onMessage(buf, 0, wireBytes.length, 0, session, 0, 0L, System.nanoTime(), 0L,
                new OnMessageInfo());
    }

    // --- private helpers ---

    private Session sessionOrThrow() {
        Session s = session;
        if (s == null) {
            throw new IllegalStateException("Artio session not initialised; call start() first");
        }
        return s;
    }

    private static long extractMessageType(final Message message) {
        try {
            String type = message.getHeader().getString(FixTags.MSG_TYPE);
            return packMessageType(type);
        } catch (quickfix.FieldNotFound e) {
            throw new IllegalArgumentException("FIX message missing MsgType (tag 35)", e);
        }
    }

    /// Packs a multi-char FIX MsgType into the long-encoded form
    /// Artio uses (little-endian char bytes). Single-char types fit
    /// in the low byte; two-char types occupy low + next byte.
    static long packMessageType(final String type) {
        long packed = 0;
        for (int i = 0; i < type.length(); i++) {
            packed |= ((long) type.charAt(i) & 0xFFL) << (i * 8);
        }
        return packed;
    }

    private void captureInbound(final FixView view) {
        capturedMessages.add(view);
        long nowNs = System.nanoTime();
        String msgType = view.msgType();
        // ER / OCR correlation
        if ("8".equals(msgType) || "9".equals(msgType)) {
            if (view.isSetField(FixTags.CL_ORD_ID)) {
                String clOrdId = view.getString(FixTags.CL_ORD_ID);
                arrivalTimesNs.putIfAbsent(clOrdId, nowNs);
                if ("8".equals(msgType) && view.isSetField(FixTags.EXEC_TYPE)
                        && view.getChar(FixTags.EXEC_TYPE) == 'F') {
                    firstFillArrivalTimesNs.putIfAbsent(clOrdId, nowNs);
                }
                routeToQueue(clOrdId, view);
            }
        }
        // Heartbeat ring + TestRequest correlation
        if ("0".equals(msgType)) {
            recordHeartbeat(nowNs);
            if (view.isSetField(FixTags.TEST_REQ_ID)) {
                testRequestArrivalTimesNs.putIfAbsent(view.getString(FixTags.TEST_REQ_ID), nowNs);
            }
        }
    }

    private void routeToQueue(final String clOrdId, final FixView view) {
        MultiReportCollector collector = multiRequests.get(clOrdId);
        if (collector != null && !collector.isComplete()) {
            collector.add(view);
            return;
        }
        LinkedBlockingQueue<FixView> queue =
                messageQueues.computeIfAbsent(clOrdId, k -> new LinkedBlockingQueue<>());
        queue.offer(view);
    }

    private void recordHeartbeat(final long nowNs) {
        heartbeatArrivalsNs.offer(nowNs);
        while (heartbeatArrivalsNs.size() > HEARTBEAT_RING_SIZE) {
            heartbeatArrivalsNs.pollFirst();
        }
    }

    private void startPollThread(final FixLibrary lib) {
        running = true;
        Thread t = new Thread(() -> {
            while (running && !lib.isClosed()) {
                int work = lib.poll(POLL_FRAGMENT_LIMIT);
                if (work == 0) {
                    LockSupport.parkNanos(1_000_000L);
                }
            }
        }, "artio-fix-test-client-poll-" + senderCompId);
        t.setDaemon(true);
        t.start();
        this.pollThread = t;
    }

    private void stopPollThread() {
        running = false;
        Thread t = pollThread;
        if (t != null) {
            try {
                t.join(Duration.ofSeconds(5).toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            pollThread = null;
        }
    }

    private static void awaitLibraryConnected(final FixLibrary lib, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (!lib.isConnected() && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(1_000_000L);
        }
        if (!lib.isConnected()) {
            throw new IllegalStateException(
                    "FixLibrary did not connect to the engine within " + timeout);
        }
    }

    private static void awaitReply(final Reply<?> reply, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (reply.isExecuting() && System.nanoTime() < deadlineNs) {
            LockSupport.parkNanos(1_000_000L);
        }
        if (!reply.hasCompleted()) {
            throw new IllegalStateException(
                    "Artio Reply did not complete within " + timeout
                            + "; state=" + reply.state()
                            + (reply.hasErrored() ? " error=" + reply.error() : ""));
        }
    }

    /// Collector backing [#awaitReports] — accumulates `n` FixView
    /// instances and resolves a `CompletableFuture` when full.
    private static final class MultiReportCollector {
        private final int target;
        private final List<FixView> collected = new ArrayList<>();
        private final CompletableFuture<List<FixView>> future = new CompletableFuture<>();

        MultiReportCollector(final int targetArg) {
            this.target = targetArg;
        }

        synchronized void add(final FixView view) {
            if (future.isDone()) {
                return;
            }
            collected.add(view);
            if (collected.size() >= target) {
                future.complete(List.copyOf(collected));
            }
        }

        synchronized boolean isComplete() {
            return future.isDone();
        }
    }
}
