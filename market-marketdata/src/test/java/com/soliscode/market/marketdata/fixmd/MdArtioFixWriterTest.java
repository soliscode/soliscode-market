/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.fixmd;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.Session;
import com.soliscode.market.api.SessionType;

import io.aeron.Publication;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import uk.co.real_logic.artio.session.CompositeKey;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/// T-0121 — unit tests for [MdArtioFixWriter] covering body routing,
/// wire-byte assembly via [MdArtioFixFramer], `Session.trySend` invocation,
/// back-pressure / disconnect handling, and the initial-snapshot
/// `PENDING_SNAPSHOT → ACTIVE` transition.
final class MdArtioFixWriterTest {

    private static final byte SOH = 0x01;

    private static final Session F038_SESSION =
            new Session("CLIENT-A", "MARKET", 1, SessionType.MARKET_DATA, Set.of(),
                    false, false, 0L, 0L);

    private uk.co.real_logic.artio.session.Session artioSession;
    private CompositeKey compositeKey;
    private FrameSlotPool slotPool;
    private MdArtioFixWriter writer;
    private SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        artioSession = mock(uk.co.real_logic.artio.session.Session.class);
        compositeKey = mock(CompositeKey.class);
        when(compositeKey.localCompId()).thenReturn("MARKET");
        when(compositeKey.remoteCompId()).thenReturn("CLIENT-A");
        when(artioSession.compositeKey()).thenReturn(compositeKey);
        when(artioSession.isActive()).thenReturn(true);
        when(artioSession.lastSentMsgSeqNum()).thenReturn(41);
        when(artioSession.id()).thenReturn(7L);
        when(artioSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(),
                anyInt(), anyLong())).thenReturn(1024L);

        slotPool = new FrameSlotPool(4, 1024);
        meters = new SimpleMeterRegistry();
        writer = new MdArtioFixWriter(
                0, 8, slotPool, s -> artioSession,
                meters.counter("md.artio.missed-frames"),
                /*frameBufferCapacity=*/ 1024, TestArtioFrameSenders.UNSERIALISED);
    }

    @Test
    void incrementalRefreshSendsSplicedWireBytes() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=X" + (char) SOH + "83=42" + (char) SOH
                + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 42L);

        writer.processSlot(slot);

        final ArgumentCaptor<DirectBuffer> bufCap = ArgumentCaptor.forClass(DirectBuffer.class);
        final ArgumentCaptor<Integer> offsetCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Integer> lengthCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Integer> seqCap = ArgumentCaptor.forClass(Integer.class);
        final ArgumentCaptor<Long> typeCap = ArgumentCaptor.forClass(Long.class);
        verify(artioSession).trySend(bufCap.capture(), offsetCap.capture(),
                lengthCap.capture(), seqCap.capture(), typeCap.capture());

        final String wire = readWire(bufCap.getValue(), offsetCap.getValue(), lengthCap.getValue());
        assertThat(wire).startsWith("8=FIX.4.4" + (char) SOH);
        assertThat(wire).contains((char) SOH + "35=X" + (char) SOH);
        assertThat(wire).contains((char) SOH + "49=MARKET" + (char) SOH);
        assertThat(wire).contains((char) SOH + "56=CLIENT-A" + (char) SOH);
        assertThat(wire).contains((char) SOH + "262=MD" + (char) SOH);
        assertThat(wire).contains((char) SOH + "83=42" + (char) SOH);
        assertThat(wire).contains((char) SOH + "55=INST" + (char) SOH);
        assertThat(seqCap.getValue()).as("seqNum = lastSent + 1").isEqualTo(42);
        assertThat(typeCap.getValue()).as("messageType = ASCII 'X'")
                .isEqualTo((long) 'X');
        assertThat(subscription.pendingFrames().get())
                .as("pendingFrames decremented after send").isEqualTo(-1);
    }

    @Test
    void initialSnapshotTransitionsStateToActive() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH
                + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, /*initialSnapshot=*/ true, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 0L);

        writer.processSlot(slot);

        assertThat(subscription.stateHolder().state()).isEqualTo(SessionState.ACTIVE);
    }

    @Test
    void securityStatusSendsWithoutMdReqIdSplice() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=f" + (char) SOH + "55=INST" + (char) SOH
                + "326=17" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ -1, FrameSlot.MSG_TYPE_SECURITY_STATUS, 0L);

        writer.processSlot(slot);

        final ArgumentCaptor<DirectBuffer> bufCap = ArgumentCaptor.forClass(DirectBuffer.class);
        verify(artioSession).trySend(bufCap.capture(), anyInt(), anyInt(),
                anyInt(), anyLong());
        final String wire = bufToString(bufCap.getValue());
        assertThat(wire).contains((char) SOH + "35=f" + (char) SOH);
        assertThat(wire).doesNotContain("262=");
    }

    @Test
    void inactiveSessionDropsFrame() {
        when(artioSession.isActive()).thenReturn(false);
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=X" + (char) SOH + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 0L);
        subscription.pendingFrames().incrementAndGet();

        writer.processSlot(slot);

        verify(artioSession, times(0)).trySend(any(DirectBuffer.class),
                anyInt(), anyInt(), anyInt(), anyLong());
        assertThat(subscription.pendingFrames().get())
                .as("pendingFrames still decremented on drop").isZero();
    }

    @Test
    void backPressuredSendIncrementsMissedFramesCounter() {
        when(artioSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(),
                anyInt(), anyLong())).thenReturn(Publication.BACK_PRESSURED);
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, /*initialSnapshot=*/ true, 0,
                5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 0L);

        writer.processSlot(slot);

        assertThat(meters.counter("md.artio.missed-frames").count())
                .as("BACK_PRESSURED increments missed-frames").isEqualTo(1.0d);
        assertThat(subscription.stateHolder().state())
                .as("state stays PENDING_SNAPSHOT on send failure")
                .isEqualTo(SessionState.PENDING_SNAPSHOT);
    }

    @Test
    void adminActionCountsAsAMissedFrameAndMarksTheFrameDropped() {
        when(artioSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(),
                anyInt(), anyLong())).thenReturn(Publication.ADMIN_ACTION);
        final SubscriberSnapshot subscription = newSubscription();
        final FrameSlot slot = incrementalSlot(subscription);

        writer.processSlot(slot);

        assertThat(meters.counter("md.artio.missed-frames").count()).isEqualTo(1.0d);
        assertThat(subscription.hasDroppedFrames()).isTrue();
        assertThat(subscription.pendingFrames().get()).isEqualTo(-1);
    }

    @Test
    void aSendToADisconnectedSessionMarksTheFrameDroppedWithoutCountingAMissedFrame() {
        when(artioSession.trySend(any(DirectBuffer.class), anyInt(), anyInt(),
                anyInt(), anyLong())).thenReturn(Publication.NOT_CONNECTED);
        final SubscriberSnapshot subscription = newSubscription();
        final FrameSlot slot = incrementalSlot(subscription);

        writer.processSlot(slot);

        assertThat(meters.counter("md.artio.missed-frames").count())
                .as("only BACK_PRESSURED and ADMIN_ACTION are missed frames").isZero();
        assertThat(subscription.hasDroppedFrames()).isTrue();
    }

    @Test
    void aSubscriberWithNoSessionHasItsFrameDropped() {
        final MdArtioFixWriter unresolved = new MdArtioFixWriter(
                0, 8, slotPool, s -> null,
                meters.counter("md.artio.missed-frames"),
                /*frameBufferCapacity=*/ 1024, TestArtioFrameSenders.UNSERIALISED);
        final SubscriberSnapshot subscription = newSubscription();
        subscription.pendingFrames().incrementAndGet();

        unresolved.processSlot(incrementalSlot(subscription));

        verifyNoInteractions(artioSession);
        assertThat(subscription.pendingFrames().get()).isZero();
        assertThat(subscription.hasDroppedFrames()).as("not a slow consumer").isFalse();
    }

    @Test
    void applicationMessageReportIsSentAsMsgTypeByWithoutAnMdReqId() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=BY" + (char) SOH + "1347=1" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ -1, FrameSlot.MSG_TYPE_APPL_MSG_REPORT, 0L);

        writer.processSlot(slot);

        final ArgumentCaptor<DirectBuffer> bufCap = ArgumentCaptor.forClass(DirectBuffer.class);
        final ArgumentCaptor<Long> typeCap = ArgumentCaptor.forClass(Long.class);
        verify(artioSession).trySend(bufCap.capture(), anyInt(), anyInt(), anyInt(), typeCap.capture());
        assertThat(typeCap.getValue()).as("'B' | ('Y' << 8)").isEqualTo((long) ('B' | ('Y' << 8)));
        final String wire = bufToString(bufCap.getValue());
        assertThat(wire).contains((char) SOH + "35=BY" + (char) SOH);
        assertThat(wire).doesNotContain("262=");
    }

    @Test
    void aSlotOfAnUnknownMsgTypeIsDroppedUnsent() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=Z" + (char) SOH + "55=INST" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0, -1, (byte) 'Z', 0L);
        subscription.pendingFrames().incrementAndGet();

        writer.processSlot(slot);

        verify(artioSession, times(0)).trySend(any(DirectBuffer.class),
                anyInt(), anyInt(), anyInt(), anyLong());
        assertThat(subscription.pendingFrames().get()).isZero();
    }

    @Test
    void anEmptyBodyIsNotSent() {
        final SubscriberSnapshot subscription = newSubscription();
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, new byte[0], 0, 0, false, 0, -1, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 0L);

        writer.processSlot(slot);

        verifyNoInteractions(artioSession);
        assertThat(subscription.pendingFrames().get()).isZero();
    }

    private FrameSlot incrementalSlot(final SubscriberSnapshot subscription) {
        final byte[] body = ascii("35=X" + (char) SOH + "55=INST" + (char) SOH + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_INCREMENTAL_REFRESH, 1L);
        return slot;
    }

    @Test
    void nullSubscriberDoesNotInvokeSession() {
        final FrameSlot slot = acquireSlot();
        // No populate — subscriber is null.

        writer.processSlot(slot);

        verifyNoInteractions(artioSession);
    }

    // ------------------------------------------------------------------
    // T-0168 — latency injection (per-frame not-before head-of-line hold)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("drain pending holds head until due and does not reorder around a due successor")
    void drainPendingHoldsHeadUntilDueAndDoesNotReorderAroundADueSuccessor() {
        // A uniform per-venue latency keeps frames FIFO: a held head blocks
        // even a successor whose not-before has already elapsed (no reorder).
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH
                + "268=0" + (char) SOH);

        final FrameSlot head = acquireSlot();
        head.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 1L);
        head.setNotBeforeNanos(System.nanoTime() + 60L * 1_000_000_000L); // far future

        final FrameSlot successor = acquireSlot();
        successor.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 2L);
        successor.setNotBeforeNanos(System.nanoTime() - 1L); // already due

        assertThat(writer.offer(head)).isTrue();
        assertThat(writer.offer(successor)).isTrue();

        final int drained = writer.drainPending();

        assertThat(drained).as("head not yet due → nothing drained").isZero();
        verify(artioSession, times(0)).trySend(any(DirectBuffer.class),
                anyInt(), anyInt(), anyInt(), anyLong());
        assertThat(writer.queueSize()).as("both frames remain queued, in order").isEqualTo(2);
    }

    @Test
    void drainPendingDeliversFrameOnceNotBeforeHasElapsed() {
        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH
                + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 1L);
        slot.setNotBeforeNanos(System.nanoTime() - 1L); // already due

        assertThat(writer.offer(slot)).isTrue();
        final int drained = writer.drainPending();

        assertThat(drained).isEqualTo(1);
        verify(artioSession).trySend(any(DirectBuffer.class),
                anyInt(), anyInt(), anyInt(), anyLong());
    }

    @Test
    void writerThreadDelaysDeliveryUntilNotBefore() throws InterruptedException {
        // Drives the production daemon drain loop ([#run]): an offered frame is
        // held until its not-before, then sent. Timing-tolerant — asserts only
        // the lower bound (delivered no sooner than the configured latency).
        final long latencyNanos = 80L * 1_000_000L; // 80 ms
        final AtomicLong sendNanos = new AtomicLong();
        final CountDownLatch sent = new CountDownLatch(1);
        doAnswer(inv -> {
            sendNanos.compareAndSet(0L, System.nanoTime());
            sent.countDown();
            return 1024L;
        }).when(artioSession).trySend(any(DirectBuffer.class), anyInt(), anyInt(), anyInt(), anyLong());

        final SubscriberSnapshot subscription = newSubscription();
        final byte[] body = ascii("35=W" + (char) SOH + "55=INST" + (char) SOH
                + "268=0" + (char) SOH);
        final FrameSlot slot = acquireSlot();
        slot.populate(subscription, body, 0, body.length, false, 0,
                /*spliceOffset=*/ 5, FrameSlot.MSG_TYPE_SNAPSHOT_FULL_REFRESH, 1L);
        final long t0 = System.nanoTime();
        slot.setNotBeforeNanos(t0 + latencyNanos);

        writer.start();
        try {
            assertThat(writer.offer(slot)).isTrue();
            assertThat(sent.await(5L, TimeUnit.SECONDS))
                    .as("frame eventually delivered").isTrue();
            assertThat(sendNanos.get() - t0)
                    .as("delivered no sooner than the configured latency")
                    .isGreaterThanOrEqualTo(latencyNanos);
        } finally {
            writer.stop();
        }
    }

    private SubscriberSnapshot newSubscription() {
        return new SubscriberSnapshot(F038_SESSION, 0,
                new SessionStateHolder(SessionState.PENDING_SNAPSHOT),
                /*pluginLocalState=*/ null,
                "MD".getBytes(StandardCharsets.US_ASCII),
                /*subscriptionEpoch=*/ 1L);
    }

    private FrameSlot acquireSlot() {
        final FrameSlot slot = slotPool.acquire();
        assertThat(slot).isNotNull();
        return slot;
    }

    private static byte[] ascii(final String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static String readWire(final DirectBuffer buf, final int offset, final int length) {
        final byte[] bytes = new byte[length];
        buf.getBytes(offset, bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    private static String bufToString(final DirectBuffer buf) {
        final byte[] bytes = new byte[buf.capacity()];
        buf.getBytes(0, bytes);
        return new String(bytes, StandardCharsets.US_ASCII);
    }
}
