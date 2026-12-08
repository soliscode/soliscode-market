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
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.send(event(1));
        stream.send("not an event");
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(2);
    }

    @Test
    @DisplayName("muted events get no number")
    void mutedEventsGetNoNumber() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.muted(true);
        stream.send(event(1));
        stream.muted(false);
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(1);
    }

    @Test
    @DisplayName("a follower offers nothing and a without publication leader counts its failures")
    void aFollowerOffersNothingAndAWithoutPublicationLeaderCountsItsFailures() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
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
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.restoreEventNumber(41);
        stream.send(event(1));
        assertThat(stream.eventNumber()).isEqualTo(42);
    }

    @Test
    @DisplayName("a followers replay request is ignored")
    void aFollowersReplayRequestIsIgnored() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.send(event(1));
        stream.replay(1, 1);
        assertThat(stream.doWork()).isZero();
    }

    @Test
    @DisplayName("T-0543: a replay from below the ring is refused whole with the ring's oldest record")
    void aReplayFromBelowTheRingIsRefused() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.leader(true);
        for (int i = 1; i <= 40; i++) {
            stream.send(event(i));
        }
        assertThat(stream.replay(1, 40)).as("the ring holds 25 to 40").isEqualTo(25L);
        assertThat(stream.replay(24, 30)).isEqualTo(25L);
        assertThat(stream.replay(24, Long.MAX_VALUE)).isEqualTo(25L);
        assertThat(stream.replay(25, 40)).as("the ring's oldest record: served").isZero();
        assertThat(stream.replay(40, 40)).isZero();
        assertThat(stream.replay(41, 50)).as("after the last record: nothing to do, and no refusal").isZero();
        assertThat(stream.replay(30, 20)).as("an empty range").isZero();

        stream.leader(false);
        assertThat(stream.replay(1, 40)).as("a follower refuses nothing: it does not answer").isZero();
    }

    @Test
    @DisplayName("T-0543: a member restored from a snapshot refuses a replay from before the snapshot")
    void aRestoredMemberRefusesAReplayFromBeforeItsSnapshot() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.restoreEventNumber(41);
        stream.leader(true);
        assertThat(stream.replay(41, 41)).as("the snapshot's own record is not in the ring").isEqualTo(42L);
        stream.send(event(1));
        stream.send(event(2));
        assertThat(stream.eventNumber()).isEqualTo(43);
        assertThat(stream.replay(1, 43)).as("the ring starts after the snapshot").isEqualTo(42L);
        assertThat(stream.replay(41, 43)).isEqualTo(42L);
        assertThat(stream.replay(42, 43)).isZero();
    }

    private static MutableMatchingEvent event(final long orderId) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(1);
        event.orderId(orderId);
        event.clOrdId("");
        return event;
    }
}
