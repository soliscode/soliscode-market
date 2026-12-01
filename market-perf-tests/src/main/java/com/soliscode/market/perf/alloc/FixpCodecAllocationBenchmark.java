/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.alloc;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.LogonGates;
import com.soliscode.market.session.OrderEntryCore;
import com.soliscode.market.session.OrderEntryOrigin;
import com.soliscode.market.session.OrderEntrySessions;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.QueuedRequest;
import com.soliscode.market.session.RejectSink;
import com.soliscode.market.session.SessionRateLimitContext;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.SessionRegistry.SessionType;
import com.soliscode.market.session.ThrottleHost;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.OeExecInsts;
import com.soliscode.market.session.fixp.FixpAcceptor;
import com.soliscode.market.session.fixp.FixpAuthenticator;
import com.soliscode.market.session.fixp.FixpEvictionListener;
import com.soliscode.market.session.fixp.FixpOrderEntry;
import com.soliscode.market.session.fixp.FixpOrderRequests;
import com.soliscode.market.session.fixp.FixpSession;
import com.soliscode.market.session.fixp.FixpSessionListener;
import com.soliscode.market.session.fixp.FixpSettings;
import com.soliscode.market.session.fixp.FixpStores;
import com.soliscode.market.session.fixp.RingFixpMessageStore;
import com.soliscode.market.session.fixp.SbeReportEncoder;
import com.soliscode.market.session.fixp.Sofh;
import com.soliscode.market.session.fixp.sbe.oe.generated.NewOrderSingleEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.EstablishEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;
import com.soliscode.market.session.fixp.sbe.session.generated.NegotiateEncoder;

/// Feature 042 PERF-1 (design §8, T-0433): the binary order-entry path allocates nothing per message
/// in the steady state. Each invocation is one round trip over loopback TCP to a real
/// [FixpAcceptor]: a client's SBE NewOrderSingle is read, framed, sequenced, gated by
/// [FixpOrderEntry] and decoded by [FixpOrderRequests] into the order-entry view, which a stand-in
/// core reads field by field; an ExecutionReport is encoded by the session's sink
/// ([SbeReportEncoder]) and appended to its store under the session's lock, then written to the
/// socket at the connection's cursor, and the client reads it. The shared core's own allocations
/// (an order context and a command per order, design §8, T-0437) are out of this gate: the stand-in
/// takes the view's place.
///
/// `HotPathAllocationProfilingIT` runs it under JMH's `gc` profiler and asserts
/// `gc.alloc.rate.norm < 1 B/op`. Connect, Negotiate and Establish happen in the setup, where
/// allocation is allowed.
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
// a round trip is ~45 µs, so JMH's own per-iteration allocation weighs more per op than in the
// matching benchmarks: longer iterations keep that floor well under the 1 B/op budget
@Warmup(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1)
public class FixpCodecAllocationBenchmark {

    private static final String VENUE = "VENUE";
    private static final String CLIENT = "CLIENT1";
    private static final long SESSION_HIGH = 0x0123_4567_89AB_CDEFL;
    private static final long SESSION_LOW = 0x0FED_CBA9_8765_4321L;
    private static final long KEEPALIVE_MILLIS = 30_000L;
    private static final int SPIN_LIMIT = 1_000_000;

    private final StandInCore core = new StandInCore();
    private final ByteBuffer request = ByteBuffer.allocateDirect(512);
    private final ByteBuffer received = ByteBuffer.allocateDirect(1 << 16);
    private final MutableOeExecReportView report = new MutableOeExecReportView();
    private @Nullable FixpAcceptor acceptor;
    private @Nullable SocketChannel client;
    private @Nullable OrderEntrySink sink;
    private int reportLength;

    /// Creates the benchmark; JMH calls [#setUp] next.
    public FixpCodecAllocationBenchmark() {
        // intentionally empty
    }

    /// Binds an acceptor on loopback, connects the client and establishes its FIXP session.
    ///
    /// @throws IOException if the loopback connection fails
    @Setup(Level.Trial)
    public void setUp() throws IOException {
        FixpSettings settings = new FixpSettings(4096, Duration.ofMillis(100), Duration.ofSeconds(60),
                Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30), 5_000, 4L << 20,
                Duration.ofSeconds(30), 16);
        FixpStores stores = FixpStores.inMemory(RingFixpMessageStore.Geometry.of(1_024, 1 << 20, 1),
                FixpEvictionListener.warning());
        SessionInfo info = new SessionInfo(VENUE, CLIENT, 7, SessionType.ORDER_ENTRY, Set.of(), false);
        List<FixpSession> sessions = List.of(FixpSession.open(info, stores, VenueClock.SYSTEM));
        FixpOrderRequests requests = new FixpOrderRequests(core);
        FixpOrderEntry entry = new FixpOrderEntry(new OneSession(), sessions, requests, requests,
                SbeReportEncoder::new);
        FixpAcceptor a = new FixpAcceptor(settings, sessions, new FixpAuthenticator(new PasswordAuthenticator(),
                new AuthFailureThrottler(3, Duration.ofMinutes(1), Duration.ofMinutes(5))),
                new LogonGates(true, new PendingCancelAllRegistry(), Map.of()), VenueClock.SYSTEM, System::nanoTime,
                entry, new FixpSessionListener() {
                    @Override
                    public void onEstablished(final FixpSession session) {
                        entry.onEstablished(session);
                    }

                    @Override
                    public void onDisconnected(final FixpSession session) {
                        entry.onDisconnected(session);
                    }
                });
        a.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        acceptor = a;
        SocketChannel c = SocketChannel.open(new InetSocketAddress(InetAddress.getLoopbackAddress(), a.localPort()));
        c.setOption(StandardSocketOptions.TCP_NODELAY, true);
        c.configureBlocking(false);
        client = c;
        establish(c, a);
        sink = entry.sink(CLIENT);
        newOrderFrame();
        report.orderId(281_474_976_710_657L);
        report.execId("1234567890");
        report.execType(OeExecType.NEW);
        report.ordStatus(OeOrdStatus.NEW);
        report.clOrdId("C1");
        report.symbol("AAPL");
        report.side(OeSide.BUY, 1);
        report.orderDetails(2, 100L, 0, 1_800_000_000_000L);
        report.price(10_000_000_000L);
        report.leavesQty(100L);
        reportLength = new SbeReportEncoder().executionReport(report, false, new UnsafeBuffer(new byte[4096]), 0);
    }

    private void establish(final SocketChannel c, final FixpAcceptor a) throws IOException {
        UnsafeBuffer scratch = new UnsafeBuffer(new byte[512]);
        MessageHeaderEncoder header = new MessageHeaderEncoder();
        byte[] credentials = CLIENT.getBytes(StandardCharsets.UTF_8);
        NegotiateEncoder negotiate = new NegotiateEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        sessionId(scratch, negotiate.offset() + NegotiateEncoder.sessionIdEncodingOffset());
        negotiate.timestamp(VenueClock.SYSTEM.nanos()).clientFlow(FlowType.Idempotent)
                .putCredentials(credentials, 0, credentials.length);
        send(c, scratch, Sofh.MIN_FRAME_LENGTH + negotiate.encodedLength());
        pollAndDrain(a, c);
        EstablishEncoder establish = new EstablishEncoder().wrapAndApplyHeader(scratch, Sofh.HEADER_LENGTH, header);
        sessionId(scratch, establish.offset() + EstablishEncoder.sessionIdEncodingOffset());
        establish.timestamp(VenueClock.SYSTEM.nanos()).keepaliveInterval(KEEPALIVE_MILLIS).nextSeqNo(1)
                .putCredentials(credentials, 0, credentials.length);
        send(c, scratch, Sofh.MIN_FRAME_LENGTH + establish.encodedLength());
        pollAndDrain(a, c);
        if (!sessionEstablished(a)) {
            throw new IllegalStateException("FIXP benchmark: the session did not establish");
        }
    }

    private static boolean sessionEstablished(final FixpAcceptor a) {
        FixpSession s = a.session(CLIENT);
        return s != null && s.isConnected();
    }

    private static void sessionId(final UnsafeBuffer scratch, final int at) {
        scratch.putLong(at, SESSION_HIGH, java.nio.ByteOrder.BIG_ENDIAN);
        scratch.putLong(at + Long.BYTES, SESSION_LOW, java.nio.ByteOrder.BIG_ENDIAN);
    }

    private static void send(final SocketChannel c, final UnsafeBuffer scratch, final int length) throws IOException {
        Sofh.write(scratch, 0, length);
        ByteBuffer b = ByteBuffer.wrap(scratch.byteArray(), 0, length);
        while (b.hasRemaining()) {
            c.write(b);
        }
    }

    private void pollAndDrain(final FixpAcceptor a, final SocketChannel c) throws IOException {
        for (int i = 0; i < 1_000; i++) {
            a.poll();
            received.clear();
            c.read(received);
            Thread.onSpinWait();
        }
        received.clear();
    }

    /// The NewOrderSingle the client sends, every time.
    private void newOrderFrame() {
        UnsafeBuffer frame = new UnsafeBuffer(request);
        NewOrderSingleEncoder e = new NewOrderSingleEncoder().wrapAndApplyHeader(frame, Sofh.HEADER_LENGTH,
                new com.soliscode.market.session.fixp.sbe.oe.generated.MessageHeaderEncoder());
        e.clOrdId("C1").account("ACCT1").symbol("AAPL").securityId("").securityIdSource((byte) 0)
                .side((byte) '1').ordType((byte) '2').timeInForce((byte) '0');
        e.price().mantissa(10_000_000_000L);
        e.stopPx().mantissa(Long.MIN_VALUE);
        e.orderQty(100L).maxFloor(Long.MIN_VALUE).minQty(Long.MIN_VALUE).execInst("G").pegPriceType((byte) 0)
                .pegOffsetValue(NewOrderSingleEncoder.pegOffsetValueNullValue());
        e.pegLimitPrice().mantissa(Long.MIN_VALUE);
        e.expireDate("").expireTime("").handlInst((byte) '1');
        Sofh.write(frame, 0, e.limit());
        request.limit(e.limit());
    }

    /// Closes the client and the acceptor.
    ///
    /// @throws IOException if the client does not close
    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        if (client != null) {
            client.close();
        }
        if (acceptor != null) {
            acceptor.close();
        }
    }

    /// One round trip: a request in, decoded to its view; a report encoded, stored and written; the
    /// client reads it.
    ///
    /// @return what the stand-in core read, so the work is not dead code
    @Benchmark
    public long roundTrip() {
        FixpAcceptor a = acceptor;
        SocketChannel c = client;
        OrderEntrySink s = sink;
        if (a == null || c == null || s == null) {
            throw new IllegalStateException("FIXP benchmark: not set up");
        }
        try {
            request.position(0);
            while (request.hasRemaining()) {
                c.write(request);
            }
            long before = core.requests;
            for (int i = 0; i < SPIN_LIMIT && core.requests == before; i++) {
                a.poll();
            }
            s.report(report, false, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
            int read = 0;
            for (int i = 0; i < SPIN_LIMIT && read < reportLength; i++) {
                a.poll();
                received.clear();
                read += c.read(received);
            }
            return core.touched + read;
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// The order-entry core's stand-in: it reads each new order's view, field by field, as the
    /// translator does, and keeps the session's origin.
    private static final class StandInCore implements OrderEntryCore {
        private long requests;
        private long touched;

        @Override
        public void newOrder(final OeNewOrderView v, final OrderEntryOrigin originArg, final RejectSink rejects) {
            requests++;
            touched += v.clOrdId().length() + v.clOrdId().charAt(0) + v.symbol().length() + v.account().length()
                    + OeExecInsts.flags(v) + (v.side() == OeSide.BUY ? 1 : 0) + v.rawSide()
                    + (v.orderType() == OeOrdType.LIMIT ? 1 : 0) + v.rawOrderType()
                    + (v.timeInForce() == OeTimeInForce.DAY ? 1 : 0) + v.rawTimeInForce() + v.handlInst()
                    + (v.problem() != null ? 1 : 0)
                    + v.price() + v.orderQty() + (v.hasStopPx() ? 1 : 0) + (v.hasDisplayQty() ? 1 : 0)
                    + (v.hasPegOffset() ? 1 : 0) + (v.hasExpireDate() ? 1 : 0) + v.securityId().length();
        }

        @Override
        public void cancel(final OeCancelView request, final OrderEntryOrigin originArg, final RejectSink rejects) {
            requests++;
        }

        @Override
        public void cancelReplace(final OeCancelReplaceView request, final OrderEntryOrigin originArg,
                final RejectSink rejects) {
            requests++;
        }

        @Override
        public boolean massCancel(final OeMassCancelView request, final OrderEntryOrigin originArg,
                final RejectSink rejects) {
            requests++;
            return true;
        }

        @Override
        public ThrottledReject rejectThrottled(final long messageType, final @Nullable CharSequence clOrdId,
                final @Nullable CharSequence origClOrdId, final char massCancelRequestType,
                final OrderEntryOrigin originArg, final RejectSink rejects, final String text) {
            return ThrottledReject.NONE;
        }
    }

    /// One session, registered with no throttle: every message passes.
    private static final class OneSession implements OrderEntrySessions {
        @Override
        public Registration register(final SessionInfo info, final String sessionKey, final ThrottleHost host) {
            return new Registration() {
                @Override public int sessionId() { return 1; }

                @Override public int participantId() { return 0; }

                @Override public @Nullable SessionRateLimitContext rateLimitContext() { return null; }

                @Override public Gate arrive(final QueuedRequest request) { return Gate.PASS; }

                @Override public long lowestQueuedSeqNumAbove(final long seqNum) { return QueuedRequest.NO_SEQ_NUM; }

                @Override public boolean afterMessage(final QueuedRequest request) { return false; }
            };
        }

        @Override
        public void disconnected(final Registration registration) {
            // nothing registered beyond the handle
        }

        @Override
        public @Nullable String catalogRefusal(final long messageType) {
            return null;
        }
    }
}
