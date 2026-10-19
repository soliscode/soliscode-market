package com.soliscode.market.cluster;

import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 item 3 — every member numbers the output stream the same way; only the leader offers it.
class OutputStreamTest {

    @Test
    void everyEvent_getsTheNextNumber_andOtherMessagesAreIgnored() {
        OutputStream stream = new OutputStream(16);
        stream.send(event(1));
        stream.send("not an event");
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(2);
    }

    @Test
    void mutedEvents_getNoNumber() {
        OutputStream stream = new OutputStream(16);
        stream.muted(true);
        stream.send(event(1));
        stream.muted(false);
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(1);
    }

    @Test
    void aFollower_offersNothing_andAWithoutPublicationLeader_countsItsFailures() {
        OutputStream stream = new OutputStream(16);
        stream.send(event(1));
        assertThat(stream.offerFailures()).isZero();
        stream.leader(true);
        stream.send(event(2));
        assertThat(stream.offerFailures()).isZero(); // no publication yet: nothing to offer to
        stream.replay(1, 2);
        assertThat(stream.doWork()).isZero();
    }

    @Test
    void theEventNumber_continuesFromASnapshot() {
        OutputStream stream = new OutputStream(16);
        stream.restoreEventNumber(41);
        stream.send(event(1));
        assertThat(stream.eventNumber()).isEqualTo(42);
    }

    @Test
    void aFollowersReplayRequest_isIgnored() {
        OutputStream stream = new OutputStream(16);
        stream.send(event(1));
        stream.replay(1, 1);
        assertThat(stream.doWork()).isZero();
    }

    private static MutableMatchingEvent event(final long orderId) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(1);
        event.orderId(orderId);
        event.clOrdId("");
        return event;
    }
}
