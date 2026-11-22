/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.session.artiogen.builder.TradeCaptureReportEncoder;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0425: one round of the drop-copy drain ([DropCopyConsumerThread#drainOnce]): a record leaves
/// its queue only once sent, or when it cannot be built; a disconnected subscription, a refused send
/// or a failing one keeps it for the next round.
@Tag("unit")
class DropCopyConsumerThreadTest {

    private final DropCopyDispatcher dispatcher = new DropCopyDispatcher(16);
    private final ArtioTradeCaptureReportBuilder builder = mock(ArtioTradeCaptureReportBuilder.class);
    private final DropCopyConsumerThread consumer = new DropCopyConsumerThread(dispatcher, builder);
    private final Session session = mock(Session.class);
    private final DropCopyTradeRecord record = mock(DropCopyTradeRecord.class);

    @Test
    @DisplayName("a sent record leaves its queue")
    void aSentRecordLeavesItsQueue() {
        DropCopySessionState dc = subscription();
        when(builder.build(record, 1)).thenReturn(new TradeCaptureReportEncoder());
        when(session.trySend(any(Encoder.class))).thenReturn(100L);

        assertThat(consumer.drainOnce()).isTrue();
        assertThat(dc.queue().isEmpty()).isTrue();
        assertThat(consumer.drainOnce()).as("nothing left").isFalse();
    }

    @Test
    @DisplayName("a record the session refuses or fails to send stays queued")
    void aRecordTheSessionRefusesStaysQueued() {
        DropCopySessionState dc = subscription();
        when(builder.build(record, 1)).thenReturn(new TradeCaptureReportEncoder());
        when(session.trySend(any(Encoder.class))).thenReturn(-1L).thenThrow(new IllegalStateException("gone"));

        assertThat(consumer.drainOnce()).as("not connected").isFalse();
        assertThat(consumer.drainOnce()).as("send failed").isFalse();
        assertThat(dc.queue().peek()).isSameAs(record);
    }

    @Test
    @DisplayName("a record that cannot be built is dropped")
    void aRecordThatCannotBeBuiltIsDropped() {
        DropCopySessionState dc = subscription();
        when(builder.build(record, 1)).thenThrow(new IllegalArgumentException("bad record"));

        assertThat(consumer.drainOnce()).isTrue();
        assertThat(dc.queue().isEmpty()).isTrue();
        verify(session, never()).trySend(any(Encoder.class));
    }

    @Test
    @DisplayName("a disconnected subscription keeps its records for its reconnect")
    void aDisconnectedSubscriptionKeepsItsRecords() {
        DropCopySessionState dc = subscription();
        dispatcher.markDisconnected("K1");

        assertThat(consumer.drainOnce()).isFalse();
        assertThat(dc.queue().peek()).isSameAs(record);
        verify(builder, never()).build(any(), anyInt());
    }

    @Test
    @DisplayName("the thread drains until stopped")
    void theThreadDrainsUntilStopped() {
        DropCopySessionState dc = subscription();
        when(builder.build(record, 1)).thenReturn(new TradeCaptureReportEncoder());
        when(session.trySend(any(Encoder.class))).thenReturn(100L);

        consumer.start();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!dc.queue().isEmpty() && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        consumer.stop();

        assertThat(dc.queue().isEmpty()).isTrue();
    }

    private DropCopySessionState subscription() {
        dispatcher.register("K1", session, 1);
        DropCopySessionState dc = dispatcher.allSessions().get(0);
        dc.queue().offer(record);
        return dc;
    }
}
