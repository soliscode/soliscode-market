/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.AuthFailureThrottler;
import com.soliscode.market.session.LogonGates;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.PasswordAuthenticator;
import com.soliscode.market.session.PendingCancelAllRegistry;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.SessionRegistry.SessionType;
import com.soliscode.market.session.fixp.RingFixpMessageStore.Geometry;
import com.soliscode.market.session.fixp.sbe.session.generated.FlowType;
import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderEncoder;

/// An acceptor over [FakeChannel]s, on a fake monotonic clock and a fixed venue clock, with two
/// configured sessions: [#CLIENT] (no password registered) and [#SECURE] (password [#PASSWORD]).
final class FixpFixture implements AutoCloseable {

    static final String VENUE = "VENUE";
    static final String CLIENT = "CLIENT1";
    static final String SECURE = "CLIENT2";
    static final String PASSWORD = "secret";
    static final long HIGH = 0x0123_4567_89AB_CDEFL;
    static final long LOW = 0x0FED_CBA9_8765_4321L;
    static final long VENUE_MILLIS = 1_800_000_000_000L;
    static final long TIMESTAMP = VENUE_MILLIS * 1_000_000L;
    static final long KEEPALIVE_MILLIS = 1_000L;
    static final int REPORT_TEMPLATE = 10;
    static final int REPORT_LENGTH = FixpOutboundHeader.MIN_LENGTH + Long.BYTES;
    static final int BIG_LENGTH = 3_000;

    /// Small limits, so that the tests reach them: 10 messages a retransmission, a 1,000-byte backlog
    /// for 1 s.
    static final FixpSettings SETTINGS = new FixpSettings(4096, Duration.ofMillis(100), Duration.ofSeconds(60),
            Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30), 10, 1_000,
            Duration.ofSeconds(1), 16);

    /// Eight messages kept, up to 1 MiB.
    static final Geometry GEOMETRY = Geometry.of(8, 1 << 20, 2);

    final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    final VenueClock clock = VenueClock.of(Clock.fixed(Instant.ofEpochMilli(VENUE_MILLIS), ZoneOffset.UTC));
    final PendingCancelAllRegistry pendingCancelAll = new PendingCancelAllRegistry();
    final LogonGates gates;
    final AuthFailureThrottler throttler = new AuthFailureThrottler(3, Duration.ofMinutes(1), Duration.ofMinutes(5),
            nanos::get);
    final List<String> events = new ArrayList<>();
    final FixpAcceptor acceptor;
    /// The order entry in front of the handler, when the fixture was made with one.
    final @Nullable FixpOrderEntry orderEntry;
    private final UnsafeBuffer report = new UnsafeBuffer(new byte[REPORT_LENGTH]);
    private final UnsafeBuffer bigReport = new UnsafeBuffer(new byte[BIG_LENGTH]);
    private final UnsafeBuffer sizedReport = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);

    FixpFixture() {
        this(SETTINGS, FixpStores.inMemory(GEOMETRY, FixpEvictionListener.warning()));
    }

    FixpFixture(final FixpSettings settings, final FixpStores stores) {
        this(settings, stores, new UnsupportedMessageReject());
    }

    FixpFixture(final FixpSettings settings, final FixpStores stores, final FixpApplicationHandler handler) {
        this(settings, stores, handler, true);
    }

    FixpFixture(final FixpSettings settings, final FixpStores stores, final FixpApplicationHandler handler,
            final boolean recovered) {
        this(settings, stores, recovered, sessions -> null, handler);
    }

    /// An acceptor whose handler and listener are a [FixpOrderEntry] over its sessions (T-0443).
    ///
    /// @param orderEntryArg makes the order entry from the configured sessions
    FixpFixture(final Function<List<FixpSession>, FixpOrderEntry> orderEntryArg) {
        this(SETTINGS, FixpStores.inMemory(GEOMETRY, FixpEvictionListener.warning()), true, orderEntryArg,
                new UnsupportedMessageReject());
    }

    private FixpFixture(final FixpSettings settings, final FixpStores stores, final boolean recovered,
            final Function<List<FixpSession>, @Nullable FixpOrderEntry> orderEntryArg,
            final FixpApplicationHandler handler) {
        gates = new LogonGates(recovered, pendingCancelAll, Map.of());
        PasswordAuthenticator passwords = new PasswordAuthenticator();
        passwords.register(SECURE, PASSWORD);
        List<FixpSession> sessions = List.of(FixpSession.open(info(CLIENT), stores, clock),
                FixpSession.open(info(SECURE), stores, clock));
        FixpOrderEntry entry = orderEntryArg.apply(sessions);
        orderEntry = entry;
        acceptor = new FixpAcceptor(settings, sessions, new FixpAuthenticator(passwords, throttler), gates, clock,
                nanos::get, entry != null ? entry : handler, new FixpSessionListener() {
                    @Override
                    public void onEstablished(final FixpSession session) {
                        events.add("established " + session.compId());
                        if (entry != null) {
                            entry.onEstablished(session);
                        }
                    }

                    @Override
                    public void onDisconnected(final FixpSession session) {
                        events.add("disconnected " + session.compId());
                        if (entry != null) {
                            entry.onDisconnected(session);
                        }
                    }
                });
        frame(report, REPORT_LENGTH);
        frame(bigReport, BIG_LENGTH);
    }

    private static void frame(final UnsafeBuffer buffer, final int length) {
        Sofh.write(buffer, 0, length);
        new MessageHeaderEncoder().wrap(buffer, Sofh.HEADER_LENGTH).blockLength(length - Sofh.MIN_FRAME_LENGTH)
                .templateId(REPORT_TEMPLATE).schemaId(FixpOutboundHeader.APPLICATION_SCHEMA_ID).version(1);
    }

    static SessionInfo info(final String compId) {
        return new SessionInfo(VENUE, compId, 7, SessionType.ORDER_ENTRY, Set.of(), true);
    }

    FixpSession session(final String compId) {
        FixpSession session = acceptor.session(compId);
        if (session == null) {
            throw new AssertionError("no session " + compId);
        }
        return session;
    }

    TestClient connect() {
        FakeChannel channel = new FakeChannel();
        acceptor.attach(channel);
        return new TestClient(channel);
    }

    void poll() {
        acceptor.poll();
    }

    void advance(final Duration duration) {
        nanos.addAndGet(duration.toNanos());
    }

    /// A new connection that negotiates and establishes [#CLIENT] with [#HIGH] and [#LOW].
    TestClient established() {
        TestClient client = connect();
        client.negotiate(HIGH, LOW, TIMESTAMP, FlowType.Idempotent, CLIENT);
        client.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, 1, CLIENT);
        poll();
        client.negotiationResponse();
        client.establishmentAck();
        return client;
    }

    /// A connection that establishes [#CLIENT]'s current FIXP session again.
    TestClient reestablished(final long nextSeqNo) {
        TestClient client = connect();
        client.establish(HIGH, LOW, TIMESTAMP, KEEPALIVE_MILLIS, nextSeqNo, CLIENT);
        poll();
        return client;
    }

    /// Stores a report for a session, its body a marker.
    long report(final String compId, final long marker) {
        report.putLong(FixpOutboundHeader.MIN_LENGTH, marker, ByteOrder.LITTLE_ENDIAN);
        return session(compId).append(report, 0, REPORT_LENGTH, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }

    /// Stores a report of [#BIG_LENGTH] bytes for a session, its body a marker.
    long bigReport(final String compId, final long marker) {
        bigReport.putLong(FixpOutboundHeader.MIN_LENGTH, marker, ByteOrder.LITTLE_ENDIAN);
        return session(compId).append(bigReport, 0, BIG_LENGTH, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }

    /// Stores a report of `length` bytes for a session, its body a marker.
    long sizedReport(final String compId, final long marker, final int length) {
        frame(sizedReport, length);
        sizedReport.putLong(FixpOutboundHeader.MIN_LENGTH, marker, ByteOrder.LITTLE_ENDIAN);
        return session(compId).append(sizedReport, 0, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION);
    }

    /// A session's store, which it has once negotiated.
    FixpMessageStore store(final String compId) {
        FixpMessageStore store = session(compId).store();
        if (store == null) {
            throw new AssertionError("no store for " + compId);
        }
        return store;
    }

    static long marker(final TestClient.Frame frame) {
        return frame.buffer().getLong(frame.offset() + FixpOutboundHeader.MIN_LENGTH, ByteOrder.LITTLE_ENDIAN);
    }

    @Override
    public void close() {
        acceptor.close();
    }
}
