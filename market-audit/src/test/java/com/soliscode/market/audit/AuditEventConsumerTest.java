package com.soliscode.market.audit;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AuditEventConsumerTest {

    private Queue<MatchingEvent> eventQueue;
    private RecordingWriter writer;
    private NoOpWatermark watermark;
    private AuditMetrics metrics;

    @BeforeEach
    void setUp() {
        eventQueue = new LinkedList<>();
        writer = new RecordingWriter();
        watermark = new NoOpWatermark();
        metrics = new AuditMetrics();
    }

    private void runAndStop(final AuditEventConsumer consumer) throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        Thread runner = new Thread(() -> {
            started.countDown();
            consumer.run();
        });
        runner.setDaemon(true);
        runner.start();
        started.await(1, TimeUnit.SECONDS);
        // Give the consumer thread time to process queued events
        Thread.yield();
        consumer.stop();
        runner.join(5000);
        assertThat(runner.isAlive()).isFalse();
    }

    @Test
    void should_writeFillEvent_asTradeRecord() throws InterruptedException {
        eventQueue.add(fillEvent(ExecType.FILL.wireValue(), 42L, 10000L, 100L));
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.records).hasSize(1);
        assertThat(writer.records.get(0).orderId()).isEqualTo(42L);
        assertThat(writer.records.get(0).fillPrice()).isEqualTo(10000L);
    }

    @Test
    void should_writePartialFillEvent_asTradeRecord() throws InterruptedException {
        eventQueue.add(fillEvent(ExecType.PARTIAL_FILL.wireValue(), 43L, 9900L, 50L));
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.records).hasSize(1);
    }

    @Test
    void should_skipNonFillEvents() throws InterruptedException {
        eventQueue.add(fillEvent(ExecType.NEW.wireValue(), 1L, 0L, 0L));
        eventQueue.add(fillEvent(ExecType.CANCELLED.wireValue(), 2L, 0L, 0L));
        eventQueue.add(fillEvent(ExecType.REJECTED.wireValue(), 3L, 0L, 0L));
        eventQueue.add(fillEvent(ExecType.EXPIRED.wireValue(), 4L, 0L, 0L));
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.records).isEmpty();
    }

    @Test
    void should_skipVenueStateEvents_whoseExecTypeLooksLikeAFill() throws InterruptedException {
        // T-0190: PHASE_CHANGE reuses execType for the TradingState (2 = OPENING_AUCTION = FILL's
        // wire value), KILL_SWITCH_ACK for the scope (2 = FIRM); neither is a trade.
        eventQueue.add(event(EventType.PHASE_CHANGE.wireValue(), ExecType.FILL.wireValue(), 1L, 0L, 0L));
        eventQueue.add(event(EventType.KILL_SWITCH_ACK.wireValue(), ExecType.FILL.wireValue(), 7L, 1L, 0L));
        eventQueue.add(event(EventType.PRICE_REFERENCE.wireValue(), ExecType.PARTIAL_FILL.wireValue(), 1L,
                10000L, 0L));
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.records).isEmpty();
    }

    @Test
    void should_processMultipleFillEvents() throws InterruptedException {
        eventQueue.add(fillEvent(ExecType.FILL.wireValue(), 1L, 10000L, 100L));
        eventQueue.add(fillEvent(ExecType.PARTIAL_FILL.wireValue(), 2L, 9900L, 50L));
        eventQueue.add(fillEvent(ExecType.FILL.wireValue(), 3L, 10100L, 200L));
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.records).hasSize(3);
    }

    @Test
    void should_callCloseWriter_afterRun() throws InterruptedException {
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.closed).isTrue();
    }

    @Test
    void should_filterFillAndPartialFillOnly() throws InterruptedException {
        eventQueue.add(fillEvent(ExecType.NEW.wireValue(), 1L, 0L, 0L));
        eventQueue.add(fillEvent(ExecType.FILL.wireValue(), 2L, 10000L, 100L));
        eventQueue.add(fillEvent(ExecType.CANCELLED.wireValue(), 3L, 0L, 0L));
        eventQueue.add(fillEvent(ExecType.PARTIAL_FILL.wireValue(), 4L, 9900L, 50L));
        eventQueue.add(fillEvent(ExecType.REPLACE.wireValue(), 5L, 0L, 0L));
        AuditEventConsumer consumer = new AuditEventConsumer(
            eventQueue::poll, writer, watermark, metrics, 100);
        runAndStop(consumer);
        assertThat(writer.records).hasSize(2);
    }

    private MatchingEvent fillEvent(final int execType, final long orderId, final long fillPx, final long fillQty) {
        return event(1, execType, orderId, fillPx, fillQty);
    }

    private MatchingEvent event(final int eventType, final int execType, final long orderId, final long fillPx,
            final long fillQty) {
        return new MatchingEvent() {
            @Override public int eventType() { return eventType; }
            @Override public long orderId() { return orderId; }
            @Override public int execType() { return execType; }
            @Override public long fillPrice() { return fillPx; }
            @Override public long fillQuantity() { return fillQty; }
            @Override public long leavesQuantity() { return 0; }
            @Override public long cumulativeQuantity() { return fillQty; }
            @Override public long eventSeqNo() { return 0; }
            @Override public long receiptTimestampNs() { return 0; }
            @Override public long executionTimestampNs() { return 0; }
            @Override public String clOrdId() { return ""; }
        };
    }

    static class RecordingWriter implements TradeRecordWriterImpl {
        final List<TradeRecord> records = new ArrayList<>();
        int flushCount = 0;
        boolean closed = false;

        @Override public void write(final TradeRecord record) { records.add(record); }
        @Override public void flush() { flushCount++; }
        @Override public void close() { closed = true; }
    }

    static class NoOpWatermark implements AuditEventLogWatermark {
        @Override public long lastCommittedPosition() { return -1; }
        @Override public void advance(final long position) { }
        @Override public void flush() { }
    }
}
