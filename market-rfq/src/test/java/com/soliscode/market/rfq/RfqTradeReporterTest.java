package com.soliscode.market.rfq;

import java.nio.ByteBuffer;

import org.agrona.concurrent.AtomicBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.rfq.RfqTradeReporter.MutableFillEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqTradeReporterTest {

    private static AtomicBuffer counter() {
        return new UnsafeBuffer(ByteBuffer.allocateDirect(8));
    }

    private static MutableFillEvent[] pool(final int size) {
        MutableFillEvent[] p = new MutableFillEvent[size];
        for (int i = 0; i < size; i++) {
            p[i] = new MutableFillEvent();
        }
        return p;
    }

    @Test
    void reportTrade_isNoOp_whenQueueIsNull() {
        AtomicBuffer ctr = counter();
        RfqTradeReporter reporter = new RfqTradeReporter(null, pool(2), ctr);

        reporter.reportTrade(10, 100_0000L, 50L);

        assertThat(ctr.getLong(0)).isZero();
    }

    @Test
    void reportTrade_offersToQueue_whenPoolHasSlots() {
        AtomicBuffer ctr = counter();
        org.jctools.queues.MpscArrayQueue<MutableFillEvent> queue =
                new org.jctools.queues.MpscArrayQueue<>(8);
        RfqTradeReporter reporter = new RfqTradeReporter(queue, pool(2), ctr);

        reporter.reportTrade(7, 200_0000L, 100L);

        MutableFillEvent event = queue.poll();
        assertThat(event).isNotNull();
        assertThat(event.instrumentId()).isEqualTo(7);
        assertThat(event.price()).isEqualTo(200_0000L);
        assertThat(event.quantity()).isEqualTo(100L);
        assertThat(event.source()).isEqualTo(1); // RFQ source
        assertThat(ctr.getLong(0)).isZero();
    }

    @Test
    void reportTrade_incrementsDropCounter_whenQueueFull() {
        AtomicBuffer ctr = counter();
        // Queue capacity 1, fill it first
        org.jctools.queues.MpscArrayQueue<MutableFillEvent> queue =
                new org.jctools.queues.MpscArrayQueue<>(1);
        queue.offer(new MutableFillEvent()); // occupy the slot
        MutableFillEvent[] p = pool(2);
        RfqTradeReporter reporter = new RfqTradeReporter(queue, p, ctr);

        reporter.reportTrade(3, 50_0000L, 10L);

        assertThat(ctr.getLong(0)).isEqualTo(1L);
        // Pool top should have been restored (event returned)
        // reportTrade a second time should succeed now that we've returned the event
        // (queue still has 1 item in it — poll it)
        queue.poll();
        queue.poll(); // clear returned item too
        reporter.reportTrade(3, 50_0000L, 10L);
        assertThat(queue.poll()).isNotNull();
    }

    @Test
    void reportTrade_incrementsDropCounter_whenPoolExhausted() {
        AtomicBuffer ctr = counter();
        org.jctools.queues.MpscArrayQueue<MutableFillEvent> queue =
                new org.jctools.queues.MpscArrayQueue<>(8);
        MutableFillEvent[] emptyPool = new MutableFillEvent[0];
        RfqTradeReporter reporter = new RfqTradeReporter(queue, emptyPool, ctr);

        reporter.reportTrade(5, 10_0000L, 25L);

        assertThat(ctr.getLong(0)).isEqualTo(1L);
        assertThat(queue.isEmpty()).isTrue();
    }

    @Test
    void returnToPool_makesEventAvailableForNextReport() {
        AtomicBuffer ctr = counter();
        org.jctools.queues.MpscArrayQueue<MutableFillEvent> queue =
                new org.jctools.queues.MpscArrayQueue<>(8);
        MutableFillEvent[] p = pool(1);
        RfqTradeReporter reporter = new RfqTradeReporter(queue, p, ctr);

        reporter.reportTrade(1, 10_0000L, 1L);
        MutableFillEvent event = queue.poll();
        assertThat(event).isNotNull();

        // Pool is now empty — a second report would normally drop.
        // Return the event and report again.
        reporter.returnToPool(event);
        reporter.reportTrade(2, 20_0000L, 2L);

        MutableFillEvent second = queue.poll();
        assertThat(second).isNotNull();
        assertThat(second.instrumentId()).isEqualTo(2);
        assertThat(ctr.getLong(0)).isZero();
    }

    @Test
    void mutableFillEvent_setAndGetters() {
        MutableFillEvent e = new MutableFillEvent();
        e.set(42, 999_0000L, 75L, 0);
        assertThat(e.instrumentId()).isEqualTo(42);
        assertThat(e.price()).isEqualTo(999_0000L);
        assertThat(e.quantity()).isEqualTo(75L);
        assertThat(e.source()).isEqualTo(0);
    }
}
