/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0456 — the last inbound message the order-entry library has taken, per session
/// ([ReceivedSequenceNumbers]), and where a session handed back is replayed from.
@Tag("unit")
class ReceivedSequenceNumbersTest {

    private static final int OE = 7;
    private static final int DC = 8;

    private final ReceivedSequenceNumbers received = new ReceivedSequenceNumbers();

    @Test
    @DisplayName("only the named library's messages are recorded")
    void onlyTheNamedLibrarysMessagesAreRecorded() {
        received.received(OE, 1L, 0, 5);
        assertThat(received.lastReceived(1L, 0)).as("no library named yet").isEqualTo(ReceivedSequenceNumbers.NONE);

        received.library(OE);
        assertThat(received.tracks(OE)).isTrue();
        assertThat(received.tracks(DC)).isFalse();
        received.received(DC, 1L, 0, 9);
        received.received(OE, 1L, 0, 5);
        assertThat(received.lastReceived(1L, 0)).isEqualTo(5);
    }

    @Test
    @DisplayName("a message sent again below the last one leaves it, a later index replaces it")
    void aMessageSentAgainBelowTheLastLeavesItALaterIndexReplacesIt() {
        received.library(OE);
        received.received(OE, 1L, 0, 10);
        received.received(OE, 1L, 0, 4);
        received.received(OE, 1L, 0, 10);
        received.received(OE, 1L, 0, 0);
        assertThat(received.lastReceived(1L, 0)).isEqualTo(10);

        received.received(OE, 1L, 1, 2);
        assertThat(received.lastReceived(1L, 1)).as("after a sequence reset").isEqualTo(2);
        assertThat(received.lastReceived(1L, 0)).as("the earlier index").isEqualTo(ReceivedSequenceNumbers.NONE);
        received.received(OE, 1L, 0, 50);
        assertThat(received.lastReceived(1L, 1)).as("an earlier index does not replace it").isEqualTo(2);
        assertThat(received.lastReceived(2L, 1)).as("another session").isEqualTo(ReceivedSequenceNumbers.NONE);
    }

    @Test
    @DisplayName("a session is replayed from just after the last message taken, else from its logon")
    void aSessionHandedBackIsReplayedFromJustAfterTheLastMessageTakenElseFromItsLogon() {
        received.library(OE);
        assertThat(received.resendFrom(1L, 3, 0)).as("its first hand-over").isEqualTo(3);

        received.received(OE, 1L, 0, 40);
        assertThat(received.resendFrom(1L, 3, 0)).as("handed back").isEqualTo(41);
        assertThat(received.resendFrom(1L, 41, 0)).as("a logon just after the last message taken").isEqualTo(41);
        assertThat(received.resendFrom(1L, 50, 0)).as("a logon after messages the engine took and the library "
                + "did not").isEqualTo(41);
        assertThat(received.resendFrom(1L, 1, 1)).as("a logon in a later index").isEqualTo(1);
    }

    @Test
    @DisplayName("a message taken past a gap is the highest taken, not the last")
    void aMessageTakenPastAGapIsTheHighestTakenNotTheLast() {
        received.receivedPastAGap(OE, 1L, 0, 3);
        assertThat(received.highestTaken(1L, 0)).as("no library named yet").isEqualTo(ReceivedSequenceNumbers.NONE);
        received.library(OE);
        received.received(OE, 1L, 0, 4);
        received.receivedPastAGap(DC, 1L, 0, 30);
        received.receivedPastAGap(OE, 1L, 0, 0);
        received.receivedPastAGap(OE, 1L, 0, 9);
        assertThat(received.lastReceived(1L, 0)).isEqualTo(4);
        assertThat(received.highestTaken(1L, 0)).isEqualTo(9);
        assertThat(received.highestTaken(1L, 1)).isEqualTo(ReceivedSequenceNumbers.NONE);
        received.received(OE, 1L, 0, 12);
        assertThat(received.highestTaken(1L, 0)).isEqualTo(12);
    }

    @Test
    @DisplayName("a message taken from the engine's replay is the last replayed, a live one is not")
    void aMessageTakenFromTheEnginesReplayIsTheLastReplayedALiveOneIsNot() {
        received.receivedReplayed(OE, 1L, 0, 3);
        assertThat(received.lastReplayed(1L, 0)).as("no library named yet").isEqualTo(ReceivedSequenceNumbers.NONE);
        received.library(OE);
        received.receivedReplayed(OE, 1L, 0, 7);
        received.receivedReplayed(DC, 1L, 0, 70);
        received.receivedReplayed(OE, 1L, 0, 0);
        received.received(OE, 1L, 0, 9);
        assertThat(received.lastReplayed(1L, 0)).isEqualTo(7);
        assertThat(received.lastReceived(1L, 0)).isEqualTo(9);
        received.receivedReplayed(OE, 1L, 0, 8);
        assertThat(received.lastReceived(1L, 0)).as("a replay below the last taken leaves it").isEqualTo(9);
        assertThat(received.highestTaken(1L, 0)).isEqualTo(9);
        assertThat(received.lastReplayed(1L, 1)).isEqualTo(ReceivedSequenceNumbers.NONE);
    }

    @Test
    @DisplayName("a message's MsgSeqNum is read from its header")
    void aMessagesMsgSeqNumIsReadFromItsHeader() {
        assertThat(seqNum("8=FIX.4.4\u00019=60\u000135=D\u000134=1234\u000149=C\u0001")).isEqualTo(1234);
        assertThat(seqNum("34=7\u000135=0\u0001")).as("first field").isEqualTo(7);
        assertThat(seqNum("8=FIX.4.4\u0001134=5\u000134=6\u0001")).as("not a tag ending in 34").isEqualTo(6);
        assertThat(seqNum("8=FIX.4.4\u000135=0\u0001")).as("none").isEqualTo(ReceivedSequenceNumbers.NONE);
        assertThat(seqNum("8=FIX.4.4\u000134=\u0001")).as("empty").isEqualTo(ReceivedSequenceNumbers.NONE);
        assertThat(seqNum("8=FIX.4.4\u000134=12")).as("at the end").isEqualTo(12);
    }

    private static int seqNum(final String message) {
        byte[] bytes = ("XX" + message).getBytes(StandardCharsets.US_ASCII);
        return ReceivedSequenceNumbers.msgSeqNum(new UnsafeBuffer(bytes), 2, bytes.length - 2);
    }
}
