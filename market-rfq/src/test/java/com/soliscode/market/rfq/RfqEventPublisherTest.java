package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.List;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RfqEventPublisherTest {

    private static final long RFQ_ID = 77L;
    private static final int SESSION_ID = 5;
    private static final int INSTRUMENT_ID = 42;

    private MpscArrayQueue<RfqEvent> queue;
    private RfqEventPublisher publisher;

    @BeforeEach
    void setUp() {
        queue = new MpscArrayQueue<>(64);
        publisher = new RfqEventPublisher(queue, new RfqEngineTestSupport.AlwaysHeldLeaseManager());
    }

    private List<RfqEvent> drain() {
        List<RfqEvent> events = new ArrayList<>();
        RfqEvent e;
        while ((e = queue.poll()) != null) {
            events.add(e);
        }
        return events;
    }

    @Test
    void should_enqueueQuoteRequestBroadcast_withCorrectEventType() {
        publisher.publishQuoteRequestBroadcast(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 0, 1000L);

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(1);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(event.side()).isEqualTo(0);
        assertThat(event.quantity()).isEqualTo(1000L);
        assertThat(event.targetSessionId()).isEqualTo(SESSION_ID);
    }

    @Test
    void should_enqueueQuoteStatusUpdate_withCorrectFields() {
        long quoteId = 200L;
        publisher.publishQuoteStatusUpdate(SESSION_ID, RFQ_ID, quoteId, 5, "Rejected");

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(2);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.quoteId()).isEqualTo(quoteId);
        assertThat(event.status()).isEqualTo(5);
        assertThat(event.targetSessionId()).isEqualTo(SESSION_ID);
    }

    @Test
    void should_enqueueTradeExecuted_withCorrectFields() {
        publisher.publishTradeExecuted(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 1, 10050L, 500L);

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(4);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.instrumentId()).isEqualTo(INSTRUMENT_ID);
        assertThat(event.side()).isEqualTo(1);
        assertThat(event.price()).isEqualTo(10050L);
        assertThat(event.quantity()).isEqualTo(500L);
    }

    @Test
    void should_enqueueRfqExpired_withCorrectFields() {
        publisher.publishRfqExpired(SESSION_ID, RFQ_ID, "Selection timeout");

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(5);
        assertThat(event.status()).isEqualTo(2);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
    }

    @Test
    void should_enqueueQuoteExpired_withCorrectFields() {
        long quoteId = 300L;
        publisher.publishQuoteExpired(SESSION_ID, RFQ_ID, quoteId);

        List<RfqEvent> events = drain();
        assertThat(events).hasSize(1);
        RfqEvent event = events.get(0);
        assertThat(event.eventType()).isEqualTo(6);
        assertThat(event.rfqId()).isEqualTo(RFQ_ID);
        assertThat(event.quoteId()).isEqualTo(quoteId);
    }

    @Test
    void should_suppressPublish_whenLeaseNotHeld() {
        LeaseManager neverHeld = new NeverHeldLeaseManager();
        RfqEventPublisher standbyPublisher = new RfqEventPublisher(queue, neverHeld);

        standbyPublisher.publishQuoteRequestBroadcast(SESSION_ID, RFQ_ID, INSTRUMENT_ID, 0, 1000L);

        assertThat(queue.poll()).isNull();
    }

    @Test
    void should_logWarning_whenQueueFull() {
        MpscArrayQueue<RfqEvent> tinyQueue = new MpscArrayQueue<>(4);
        RfqEventPublisher fullPublisher = new RfqEventPublisher(
            tinyQueue, new RfqEngineTestSupport.AlwaysHeldLeaseManager());

        // Fill queue to capacity
        for (int i = 0; i < 4; i++) {
            fullPublisher.publishQuoteRequestBroadcast(SESSION_ID, RFQ_ID + i, INSTRUMENT_ID, 0, 100L);
        }

        // Next publish to a full queue should not throw
        fullPublisher.publishQuoteRequestBroadcast(SESSION_ID, RFQ_ID + 99, INSTRUMENT_ID, 0, 100L);
    }

    static final class NeverHeldLeaseManager implements LeaseManager {
        @Override public long tryAcquire() { return -1L; }
        @Override public void heartbeat(final long fencingToken) {}
        @Override public void release(final long fencingToken) {}
        @Override public boolean isHeld() { return false; }
        @Override public long currentFencingToken() { return -1L; }
    }
}
