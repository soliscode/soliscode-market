package com.soliscode.market.test.fix;

import java.math.BigDecimal;
import java.nio.file.Path;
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

import com.soliscode.market.session.SessionOutboundWriter;
import com.soliscode.market.test.TestWorkFiles;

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
/// **Behavioural deltas from the historical QFJ-side `FixTestClient`:**
///
/// - **Inbound type** is [FixView]. Tests read tags via
///   `view.getString(FixTags.X)` instead of `msg.getString(X.FIELD)`.
/// - **`disconnect()` does not auto-reconnect.** Tests that relied on
///   QFJ's auto-reconnect call [#start] again explicitly.
/// - **`stop()` is synchronous.** Artio's disconnect runs synchronously
///   on the poll thread; the historical 1 s QFJ settle-window is gone.
/// - **Outbound is Artio-native** via `send(Encoder, clOrdId)` — the
///   QFJ `Message` overload was retired with the T-0131 builder
///   migration; callers use {@code ArtioNewOrderSingleBuilder} (and siblings)
///   plus `Session.trySend(Encoder)`.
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
    /// T-0262: the library's monitoring file, removed on [#stop].
    private volatile @Nullable Path monitoringFile;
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
        // T-0262: removed when the client stops (Artio's default is never removed).
        final Path monitoring = TestWorkFiles.newMonitoringFile("artio-test-client");
        monitoringFile = monitoring;
        cfg.monitoringFile(monitoring.toString());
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
        // T-0255: under the library's send lock; the poll thread writes through the same publication.
        Reply<Session> reply = SessionOutboundWriter.initiate(lib, sessionCfg);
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
                SessionOutboundWriter.logoutAndDisconnect(s);
            } catch (final RuntimeException e) {
                LOG.warn("logoutAndDisconnect threw: {}", e.toString());
            }
        }
        stopPollThread();
        FixLibrary lib = library;
        if (lib != null) {
            try {
                lib.close();
            } catch (final RuntimeException e) {
                LOG.warn("FixLibrary.close threw: {}", e.toString());
            }
            library = null;
        }
        final Path monitoring = monitoringFile;
        if (monitoring != null) {
            TestWorkFiles.delete(monitoring);
            monitoringFile = null;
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
            SessionOutboundWriter.requestDisconnect(s);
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
        } catch (final InterruptedException e) {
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
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for logout", e);
        }
    }

    // --- Send ---

    /// Artio-native outbound: publishes the encoder directly via
    /// `Session.trySend(Encoder)` and registers a correlation queue for the
    /// supplied `clOrdId` so tests can [#awaitExecReport(String, Duration)]. The
    /// outbound half of T-0131's test-harness migration off `QuickFIX/J *`;
    /// callers build the encoder via {@code ArtioNewOrderSingleBuilder} (and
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
        final FixLibrary lib = library;
        final long sendResult;
        if (lib == null) {
            sendResult = SessionOutboundWriter.send(s, encoder); // a session given directly (unit tests)
        } else {
            // T-0269: under the library's send lock (the poll that may close the library holds it too):
            // not through a library that is closed or has lost its engine.
            final long[] result = new long[1];
            SessionOutboundWriter.locked(lib, () -> {
                result[0] = lib.isClosed() || !lib.isConnected() ? -1L : SessionOutboundWriter.send(s, encoder);
                return 0;
            });
            sendResult = result[0];
        }
        if (sendResult < 0) {
            throw new IllegalStateException(
                    "send(encoder) returned " + sendResult);
        }
    }

    /// T-0157 interim mitigation — business-path liveness canary. Sends a
    /// NewOrderSingle for a deliberately unknown symbol and awaits its
    /// reject ExecutionReport. This exercises the full inbound business
    /// path (engine → library → acceptor → translator → pre-trade →
    /// inline reject ER → client), which is exactly what dies in the
    /// #157 shared-bundle wedge — session-level heartbeats keep flowing
    /// during a wedge, so a TestRequest echo cannot detect it. Costs one
    /// round-trip (~ms) when healthy.
    ///
    /// @param timeout how long to wait for the reject before declaring
    ///                the business path dead
    /// @return true if the reject ER arrived (path healthy)
    public boolean probeBusinessPath(final Duration timeout) {
        final String id = "canary-" + senderCompId + "-" + System.nanoTime();
        try {
            send(com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id)
                    .symbol("ZZCANARY")
                    .side('1')
                    .orderType('2')
                    .quantity("1")
                    .price("1")
                    .build(), id);
            awaitExecReport(id, timeout);
            return true;
        } catch (final RuntimeException e) {
            LOG.warn("Business-path canary failed for {}: {}", senderCompId, e.toString());
            return false;
        }
    }

    /// Sends a FIX `TestRequest (35=1)` with the given `testReqId`.
    /// Captures the send timestamp for [#testRequestSendTimeNs] / the
    /// matching heartbeat-arrival tap.
    ///
    /// @param testReqId the TestReqID value (tag 112)
    public void sendTestRequest(final String testReqId) {
        testRequestSendTimesNs.put(testReqId, System.nanoTime());
        com.soliscode.market.session.artiogen.builder.TestRequestEncoder req =
                new com.soliscode.market.session.artiogen.builder.TestRequestEncoder();
        req.testReqID(testReqId);
        sendEncoderInternal(req);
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
        } catch (final InterruptedException e) {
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
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(
                    "Interrupted waiting for ExecReport(clOrdId=" + clOrdId + ")", e);
        }
    }

    /// Waits for the next message for the ClOrdID and requires it to be an
    /// `OrderCancelReject (35=9)`. (It arrives on the same queue as execution reports. Until
    /// T-0219 this accepted any message, which hid replaces that were confirmed instead of
    /// rejected.)
    ///
    /// @param clOrdId the ClOrdID to correlate on
    /// @param timeout maximum wait
    /// @return the captured `OrderCancelReject`
    /// @throws AssertionError if the next message for the ClOrdID is not a 35=9
    public FixView awaitOrderCancelReject(final String clOrdId, final Duration timeout) {
        FixView message = awaitExecReport(clOrdId, timeout);
        if (!"9".equals(message.msgType())) {
            throw new AssertionError("Expected OrderCancelReject (35=9) for ClOrdID " + clOrdId
                    + " but received MsgType=" + message.msgType());
        }
        return message;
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
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for " + count + " reports", e);
        } catch (final TimeoutException e) {
            throw new RuntimeException("Timed out waiting for " + count + " reports", e);
        } catch (final java.util.concurrent.ExecutionException e) {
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

    /// T-0237: forgets every order's queue of reports, the ones not yet awaited included: a test
    /// that sends many orders keeps the client's own memory flat.
    public void clearQueues() {
        messageQueues.clear();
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
            for (final FixView m : capturedMessages) {
                if (msgType.equals(m.msgType())) {
                    return m;
                }
            }
            LockSupport.parkNanos(50_000_000L);
        }
        return null;
    }

    /// T-0302 (ADR 047): the venue's QuoteID of a quote this requester was shown (35=S) on its RFQ.
    /// A requester names a quote only by that id; the dealer's own QuoteID names nothing to it.
    ///
    /// @param quoteReqId the requester's own QuoteReqID
    /// @param price the quote's bid or offer, as sent by the dealer; `null` for the first quote
    ///     shown on the RFQ
    /// @param timeout maximum wait
    /// @return the venue's QuoteID (`Q` and digits)
    public String awaitPresentedQuoteId(final String quoteReqId, final @Nullable String price,
            final Duration timeout) {
        BigDecimal wanted = price == null ? null : new BigDecimal(price);
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNs) {
            for (final FixView m : capturedMessages) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(131))
                        && (wanted == null || hasPrice(m, 132, wanted) || hasPrice(m, 133, wanted))) {
                    return m.getString(117);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new RuntimeException("Timed out waiting for a quote (35=S) on " + quoteReqId
                + (price == null ? "" : " at " + price) + " after " + timeout);
    }

    /// T-0302: the QuoteStatusReport (35=AI) with the given QuoteStatus (297) on an RFQ. The
    /// requester's first report is its acknowledgement (297=0); this waits for a later one.
    ///
    /// @param quoteReqId the QuoteReqID the report carries
    /// @param quoteStatus the QuoteStatus wanted
    /// @param timeout maximum wait
    /// @return the report
    public FixView awaitQuoteStatus(final String quoteReqId, final String quoteStatus, final Duration timeout) {
        long deadlineNs = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadlineNs) {
            for (final FixView m : capturedMessages) {
                // T-0363: a Quote Not Found answer to a QuoteStatusRequest may carry no QuoteReqID.
                if ("AI".equals(m.msgType()) && m.isSetField(131) && quoteReqId.equals(m.getString(131))
                        && quoteStatus.equals(m.getString(297))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new RuntimeException("Timed out waiting for QuoteStatus " + quoteStatus + " on " + quoteReqId
                + " after " + timeout);
    }

    private static boolean hasPrice(final FixView m, final int tag, final BigDecimal wanted) {
        return m.isSetField(tag) && new BigDecimal(m.getString(tag)).compareTo(wanted) == 0;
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

    /// T-0291: how many times the session's sequence numbers have been reset: Artio's sequence
    /// index, which a Logon with `ResetSeqNumFlag (141)=Y` moves on.
    ///
    /// @return the sequence index
    public int sequenceIndex() {
        return sessionOrThrow().sequenceIndex();
    }

    /// T-0291: the sequence number of the last message received from the venue.
    ///
    /// @return the last received `MsgSeqNum (34)`
    public int lastReceivedSequenceNumber() {
        return sessionOrThrow().lastReceivedMsgSeqNum();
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
        } catch (final RuntimeException e) {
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
                int work = SessionOutboundWriter.poll(lib, POLL_FRAGMENT_LIMIT);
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
            } catch (final InterruptedException e) {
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
