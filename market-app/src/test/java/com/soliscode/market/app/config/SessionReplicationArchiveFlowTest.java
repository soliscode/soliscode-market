/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.OrderContext;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.ArtioMarketAcceptor;
import com.soliscode.market.session.ArtioOutboundEventPoller;
import com.soliscode.market.session.ExecIdGenerator;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.OrderEntryAuthenticationStrategy;
import com.soliscode.market.session.SessionJournal;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uk.co.real_logic.artio.Reply;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.messages.SessionReplyStatus;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.session.SessionWriter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0269 (ADR 043) — the session replication over two real Aeron Archives on one media driver:
/// the active writes its journal ([SessionJournalPublisher]) into its archive, the cold spare
/// replays it as it grows ([SessionJournalFollower]) into its own state, and, the active lost,
/// takes the sessions over ([SessionTakeover]) and writes a journal of its own. The FIX engines
/// are stood in for: what is checked is what crosses the archive.
@Tag("integration")
class SessionReplicationArchiveFlowTest {

    private static final long ORDER_ID = (2L << 48) | 5L;
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    @TempDir
    Path dir;

    private MediaDriver driver;
    private SessionReplicationArchive activeArchive;
    private SessionReplicationArchive spareArchive;
    private SessionReplication active;
    private SessionReplication spare;

    @BeforeEach
    void launch() throws IOException {
        driver = MediaDriver.launchEmbedded(new MediaDriver.Context()
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
        int activePort = freeUdpPort();
        int sparePort = freeUdpPort();
        activeArchive = new SessionReplicationArchive(settings("active", activePort, sparePort, 7410),
                driver.aeronDirectoryName());
        spareArchive = new SessionReplicationArchive(settings("spare", sparePort, activePort, 7411),
                driver.aeronDirectoryName());
    }

    @AfterEach
    void close() {
        closeQuietly(spare);
        closeQuietly(active);
        closeQuietly(spareArchive);
        closeQuietly(activeArchive);
        driver.close();
    }

    @Test
    @DisplayName("the spare copies its active's journal as it grows, and takes the sessions over")
    @SuppressWarnings("unchecked")
    void theSpareCopiesTheJournalAndTakesOver() {
        // The active's side.
        FixLibrary activeLibrary = mock(FixLibrary.class);
        Session client = session("VENUE", "CLIENT1", 9, 4);
        ArtioMarketAcceptor activeAcceptor = mock(ArtioMarketAcceptor.class);
        when(activeAcceptor.idToSessionMap()).thenReturn(Map.of(1, client));
        ArtioOutboundEventPoller activePoller = mock(ArtioOutboundEventPoller.class);
        OrderContextStore activeStore = new OrderContextStore();
        AtomicLong acknowledged = new AtomicLong();
        ClusterSessionTransport activeShard = mock(ClusterSessionTransport.class);
        when(activeShard.requestNumber()).thenReturn(1L);
        when(activeShard.acknowledgedThrough()).thenAnswer(invocation -> acknowledged.get());
        SimpleMeterRegistry activeMetrics = new SimpleMeterRegistry();

        // The spare's side.
        FixLibrary spareLibrary = mock(FixLibrary.class);
        SessionWriter writer = mock(SessionWriter.class);
        when(writer.id()).thenReturn(77L);
        when(writer.send(any(), anyInt(), anyInt(), anyInt(), anyLong())).thenReturn(1L);
        Reply<SessionWriter> held = reply(writer);
        when(spareLibrary.followerSession(any(), anyLong())).thenReturn(held);
        Reply<SessionReplyStatus> acquired = reply(SessionReplyStatus.OK);
        when(spareLibrary.requestSession(eq(77L), anyInt(), anyInt(), anyLong())).thenReturn(acquired);
        ArtioMarketAcceptor spareAcceptor = mock(ArtioMarketAcceptor.class);
        when(spareAcceptor.idToSessionMap()).thenReturn(Map.of());
        ArtioOutboundEventPoller sparePoller = mock(ArtioOutboundEventPoller.class);
        OrderContextStore spareStore = new OrderContextStore();
        ClusterSessionTransport spareShard = mock(ClusterSessionTransport.class);
        when(spareShard.openEpoch(anyLong())).thenReturn(1);
        when(spareShard.fenceRecord()).thenReturn(1L);
        when(spareShard.drainedThrough(anyLong())).thenReturn(true);
        FollowingRouting routing = new FollowingRouting(List.of(spareShard));
        SimpleMeterRegistry spareMetrics = new SimpleMeterRegistry();

        // The spare starts first: the active has no journal yet.
        spare = new SessionReplication(spareArchive, true, spareLibrary, spareAcceptor, sparePoller, spareStore,
                List.of(spareShard), 7, routing, null, new ExecIdGenerator(1L),
                mock(OrderEntryAuthenticationStrategy.class), spareMetrics);
        spare.start();
        assertThat(spare.connected()).isFalse();
        assertThat(gauge(spareMetrics, "session.replication.lag.bytes")).isEqualTo(-1.0);
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(700));

        active = new SessionReplication(activeArchive, false, activeLibrary, activeAcceptor, activePoller,
                activeStore, List.of(activeShard), 7, null, null, new ExecIdGenerator(1L),
                mock(OrderEntryAuthenticationStrategy.class), activeMetrics);
        active.start();
        assertThat(active.connected()).isTrue();
        assertThat(active.lagBytes()).isZero();
        assertThat(active.lagMillis()).isZero();
        ArgumentCaptor<SessionJournal> journal = ArgumentCaptor.forClass(SessionJournal.class);
        verify(activePoller).setJournal(journal.capture());

        activeStore.put(order("ORD-1"));
        activeStore.updateClOrdId(ORDER_ID, "ORD-2");
        journal.getValue().onRouted((1L << 48) | 3L);
        UnsafeBuffer message = new UnsafeBuffer("8=FIX.4.4|35=8|".getBytes(StandardCharsets.US_ASCII));
        journal.getValue().onSent(client, message, 0, message.capacity(), 10, '8');

        awaitTrue(() -> spareStore.get(ORDER_ID) != null && "ORD-2".equals(spareStore.get(ORDER_ID).clOrdId()),
                "the context and its new ClOrdID reach the spare");
        awaitTrue(() -> routing.reportedThrough(0) == 3L, "the routed event reaches the spare");
        awaitTrue(() -> spare.connected(), "the spare replays the active's journal");
        verify(writer, org.mockito.Mockito.timeout(10_000)).send(any(), anyInt(), eq(message.capacity()), eq(10),
                eq((long) '8'));

        // The numbers are recorded only once the cluster has acknowledged the requests sent before.
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        assertThat(spareParticipantLastSent()).as("not yet acknowledged").isZero();
        acknowledged.set(1L);
        awaitTrue(() -> spareParticipantLastSent() == 9, "the session's numbers reach the spare");
        awaitTrue(() -> spare.lagBytes() == 0L, "the spare catches up");
        assertThat(spare.lagMillis()).isZero();
        assertThat(spare.records()).isGreaterThanOrEqualTo(5L);
        assertThat(active.records()).isGreaterThanOrEqualTo(5L);
        assertThat(gauge(activeMetrics, "session.replication.connected")).isEqualTo(1.0);
        assertThat(gauge(spareMetrics, "session.replication.records")).isGreaterThanOrEqualTo(5.0);

        // The active is lost.
        active.close();
        active = null;
        activeArchive.close();
        activeArchive = null;
        awaitTrue(() -> !spare.connected(), "the spare sees its active gone");

        AtomicBoolean polling = new AtomicBoolean(true);
        Thread poller = new Thread(() -> {
            while (polling.get()) {
                routing.onPolled();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
        }, "test-poller");
        poller.start();
        try {
            spare.takeOver();
        } finally {
            polling.set(false);
        }
        verify(spareLibrary).requestSession(eq(77L), eq(FixLibrary.NO_MESSAGE_REPLAY),
                eq(FixLibrary.NO_MESSAGE_REPLAY), anyLong());
        verify(spareShard).openEpoch(anyLong());
        verify(spareAcceptor).raiseOrderIdFloor(anyLong());
        verify(sparePoller, atLeastOnce()).setJournal(any());
        assertThat(spare.connected()).as("it writes a journal of its own").isTrue();
        assertThat(spare.lagBytes()).isZero();
        assertThat(spare.records()).as("its snapshot: the context and the routed event").isGreaterThanOrEqualTo(2L);
        spare.takeOver();
    }

    private long spareParticipantLastSent() {
        return spare == null ? -1 : participantLastSent(spare);
    }

    private static long participantLastSent(final SessionReplication replication) {
        SessionJournalFollower.Participant p = replication.follower() == null ? null
                : replication.follower().participant("CLIENT1");
        return p == null ? 0 : p.lastSent();
    }

    private static double gauge(final SimpleMeterRegistry registry, final String name) {
        return registry.get(name).gauge().value();
    }

    private SessionReplicationSettings settings(final String name, final int port, final int peerPort,
            final int localControlStreamId) throws IOException {
        return new SessionReplicationSettings(true, dir.resolve(name).toString(), "localhost:" + port,
                "localhost:" + peerPort, "localhost:" + freeUdpPort(), port, 7401, 7402, localControlStreamId,
                100, 20L);
    }

    private static int freeUdpPort() throws IOException {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static Session session(final String local, final String remote, final int lastSent,
            final int lastReceived) {
        Session session = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn(local);
        when(key.remoteCompId()).thenReturn(remote);
        when(session.compositeKey()).thenReturn(key);
        when(session.lastSentMsgSeqNum()).thenReturn(lastSent);
        when(session.lastReceivedMsgSeqNum()).thenReturn(lastReceived);
        when(session.sequenceIndex()).thenReturn(0);
        return session;
    }

    @SuppressWarnings("unchecked")
    private static <T> Reply<T> reply(final T result) {
        Reply<T> reply = mock(Reply.class);
        when(reply.isExecuting()).thenReturn(false);
        when(reply.resultIfPresent()).thenReturn(result);
        when(reply.state()).thenReturn(Reply.State.COMPLETED);
        return reply;
    }

    private static MutableOrderContext order(final String clOrdId) {
        return new MutableOrderContext(new OrderContext(ORDER_ID, clOrdId, 1, 2, 0, 2, 0, 1_000_000L, 100L, 0L,
                0L, 1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0), "AAPL", "ACCT1", "CLIENT1");
    }

    private static void awaitTrue(final BooleanSupplier condition, final String what) {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for: %s", what).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (final Exception ignored) {
            // teardown
        }
    }
}
