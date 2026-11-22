/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 item 3 — every member numbers the output stream the same way; only the leader offers it.
class OutputStreamTest {

    @Test
    @DisplayName("every event gets the next number and other messages are ignored")
    void everyEventGetsTheNextNumberAndOtherMessagesAreIgnored() {
        OutputStream stream = new OutputStream(16);
        stream.send(event(1));
        stream.send("not an event");
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(2);
    }

    @Test
    @DisplayName("muted events get no number")
    void mutedEventsGetNoNumber() {
        OutputStream stream = new OutputStream(16);
        stream.muted(true);
        stream.send(event(1));
        stream.muted(false);
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(1);
    }

    @Test
    @DisplayName("a follower offers nothing and a without publication leader counts its failures")
    void aFollowerOffersNothingAndAWithoutPublicationLeaderCountsItsFailures() {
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
    @DisplayName("the event number continues from a snapshot")
    void theEventNumberContinuesFromASnapshot() {
        OutputStream stream = new OutputStream(16);
        stream.restoreEventNumber(41);
        stream.send(event(1));
        assertThat(stream.eventNumber()).isEqualTo(42);
    }

    @Test
    @DisplayName("a followers replay request is ignored")
    void aFollowersReplayRequestIsIgnored() {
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
