/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0456 — what the order-entry library reads just after a stall is held until it is known
/// whether the engine took the session back ([LibraryStallHold]).
@Tag("unit")
class LibraryStallHoldTest {

    private static final long START = 1_000_000_000L;
    private static final long EPOCH = 1_700_000_000_000L;
    private static final long STALLED = START + LibraryStallHold.STALL_NANOS + 1;

    private final LibraryStallHold hold = new LibraryStallHold();
    private final List<String> taken = new ArrayList<>();
    private final Session one = session(1L);
    private final Session two = session(2L);

    @Test
    @DisplayName("without a stall nothing is held")
    void withoutAStallNothingIsHeld() {
        assertThat(hold.holds(START, EPOCH)).as("before the first duty cycle").isFalse();
        cycle(START);
        assertThat(hold.holds(START + LibraryStallHold.STALL_NANOS, epochAt(START + LibraryStallHold.STALL_NANOS)))
                .as("a pause up to the stall").isFalse();
        assertThat(cycle(START + LibraryStallHold.STALL_NANOS)).isZero();
    }

    @Test
    @DisplayName("a stall seen on the wall clock only, as while the host sleeps, starts a hold")
    void aStallSeenOnTheWallClockOnlyStartsAHold() {
        cycle(START);
        long wokenEpoch = EPOCH + TimeUnit.SECONDS.toMillis(17);
        assertThat(hold.holds(START + 1, wokenEpoch)).as("the monotonic clock stood still").isTrue();
    }

    /// T-0469: the venue's sends wait for the hold's end, by when the engine's announcements of the
    /// sessions it took back are read, so a stall starts a hold even when nothing is read.
    @Test
    @DisplayName("a stall starts a hold at the duty cycle even when nothing was read")
    void aStallStartsAHoldAtTheDutyCycleEvenWhenNothingWasRead() {
        cycle(START);
        assertThat(hold.holding()).isFalse();
        assertThat(cycle(STALLED)).isZero();
        assertThat(hold.holding()).as("the stall seen at the duty cycle").isTrue();
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS - 1)).isZero();
        assertThat(hold.holding()).as("not before the hold's least").isTrue();
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS)).isZero();
        assertThat(hold.holding()).as("nothing read: the hold ends").isFalse();
    }

    @Test
    @DisplayName("after a stall the messages are held until the backlog has drained, then taken in order")
    void afterAStallTheMessagesAreHeldUntilTheBacklogHasDrainedThenTakenInOrder() {
        cycle(START);
        read(STALLED, one, "A");
        read(STALLED + 1, two, "B");
        read(STALLED + 2, one, "C");

        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS - 1)).as("not before the hold's least").isZero();
        read(STALLED + LibraryStallHold.HOLD_NANOS, two, "D");
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS + 1)).as("a poll read a message").isZero();
        assertThat(taken).isEmpty();
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS + 2)).as("drained").isEqualTo(4);
        assertThat(taken).containsExactly("1:A", "2:B", "1:C", "2:D");
        assertThat(hold.holds(STALLED + LibraryStallHold.HOLD_NANOS + 3, epochAt(STALLED)))
                .as("the hold is over").isFalse();
    }

    @Test
    @DisplayName("while messages keep coming the hold ends at its most")
    void whileMessagesKeepComingTheHoldEndsAtItsMost() {
        cycle(START);
        long t = STALLED;
        while (t - STALLED < LibraryStallHold.MAX_HOLD_NANOS - LibraryStallHold.HOLD_NANOS) {
            read(t, one, "A");
            assertThat(cycle(t + 1)).isZero();
            t += LibraryStallHold.HOLD_NANOS;
        }
        read(STALLED + LibraryStallHold.MAX_HOLD_NANOS, one, "Z");
        assertThat(cycle(STALLED + LibraryStallHold.MAX_HOLD_NANOS)).isPositive();
        assertThat(taken).last().isEqualTo("1:Z");
    }

    @Test
    @DisplayName("a session the engine announces during the hold has its messages dropped")
    void aSessionTheEngineAnnouncesDuringTheHoldHasItsMessagesDropped() {
        hold.takenBack(1L);
        cycle(START);
        read(STALLED, one, "A");
        read(STALLED, two, "B");
        hold.takenBack(1L);

        assertThat(cycle(STALLED + 1)).isZero();
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS)).isEqualTo(2);
        assertThat(taken).as("an announcement before the hold counts for nothing").containsExactly("2:B");

        // The next hold starts afresh.
        long again = STALLED + LibraryStallHold.HOLD_NANOS + LibraryStallHold.STALL_NANOS + 1;
        read(again, one, "C");
        cycle(again + 1);
        cycle(again + LibraryStallHold.HOLD_NANOS);
        assertThat(taken).containsExactly("2:B", "1:C");
    }

    @Test
    @DisplayName("what is held after the announcement came after the hand-back, and is taken")
    void whatIsHeldAfterTheAnnouncementCameAfterTheHandBackAndIsTaken() {
        cycle(START);
        read(STALLED, one, "A");
        read(STALLED, two, "B");
        hold.takenBack(1L);
        read(STALLED + 1, one, "C");
        read(STALLED + 1, two, "D");

        cycle(STALLED + 2);
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS)).isEqualTo(4);
        assertThat(taken).containsExactly("2:B", "1:C", "2:D");
    }

    @Test
    @DisplayName("an announcement during a hold before anything is held drops nothing")
    void anAnnouncementDuringAHoldBeforeAnythingIsHeldDropsNothing() {
        cycle(START);
        assertThat(hold.holds(STALLED, epochAt(STALLED))).as("a heartbeat starts the hold").isTrue();
        hold.takenBack(1L);
        read(STALLED + 1, one, "A");
        cycle(STALLED + 2);
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS)).isEqualTo(1);
        assertThat(taken).containsExactly("1:A");
    }

    @Test
    @DisplayName("a disconnect after a hand-back takes only what was held after the announcement")
    void aDisconnectAfterAHandBackTakesOnlyWhatWasHeldAfterTheAnnouncement() {
        cycle(START);
        read(STALLED, one, "A");
        hold.takenBack(1L);
        read(STALLED, one, "B");
        assertThat(hold.release(1L, this::take)).isEqualTo(1);
        assertThat(taken).containsExactly("1:B");
        cycle(STALLED + 1);
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS)).as("nothing left").isZero();
    }

    @Test
    @DisplayName("a hold does not end while the library is disconnected")
    void aHoldDoesNotEndWhileTheLibraryIsDisconnected() {
        cycle(START);
        read(STALLED, one, "A");
        read(STALLED, two, "B");
        hold.libraryConnected(false);
        cycle(STALLED + 1);
        assertThat(cycle(STALLED + 2 * LibraryStallHold.MAX_HOLD_NANOS)).as("disconnected").isZero();
        // Reconnected, Artio times out the session the engine took (the announcement it missed).
        hold.takenBack(1L);
        hold.libraryConnected(true);
        assertThat(cycle(STALLED + 2 * LibraryStallHold.MAX_HOLD_NANOS + 1)).isEqualTo(2);
        assertThat(taken).containsExactly("2:B");
    }

    @Test
    @DisplayName("a session's held messages are taken ahead of its disconnect")
    void aSessionsHeldMessagesAreTakenAheadOfItsDisconnect() {
        assertThat(hold.release(1L, this::take)).as("nothing held").isZero();
        cycle(START);
        read(STALLED, one, "A");
        read(STALLED, two, "B");
        read(STALLED, one, "C");

        assertThat(hold.release(1L, this::take)).isEqualTo(2);
        assertThat(taken).containsExactly("1:A", "1:C");
        hold.takenBack(1L);
        assertThat(cycle(STALLED + 1)).isZero();
        assertThat(cycle(STALLED + LibraryStallHold.HOLD_NANOS)).isEqualTo(1);
        assertThat(taken).containsExactly("1:A", "1:C", "2:B");
    }

    private void read(final long nanos, final Session session, final String body) {
        assertThat(hold.holds(nanos, epochAt(nanos))).isTrue();
        byte[] bytes = ("x" + body).getBytes(StandardCharsets.US_ASCII);
        hold.hold(session, 7, 0, 'D', new UnsafeBuffer(bytes), 1, bytes.length - 1, body.equals("G"));
    }

    private int cycle(final long nanos) {
        return hold.dutyCycle(nanos, epochAt(nanos), this::take);
    }

    private static long epochAt(final long nanos) {
        return EPOCH + TimeUnit.NANOSECONDS.toMillis(nanos - START);
    }

    private void take(final LibraryStallHold.Held message) {
        assertThat(message.libraryId()).isEqualTo(7);
        assertThat(message.messageType()).isEqualTo('D');
        assertThat(message.pastAGap()).isEqualTo(message.buffer().getByte(0) == 'G');
        taken.add(message.session().id() + ":" + message.buffer().getStringWithoutLengthAscii(0,
                message.buffer().capacity()));
    }

    private static Session session(final long id) {
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        return session;
    }
}
