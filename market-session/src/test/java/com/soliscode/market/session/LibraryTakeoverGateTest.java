/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.lang.ref.Reference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RealTime;

import io.aeron.Publication;
import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0469 — the venue's sends on the order-entry library's sessions wait while the engine may hold
/// those sessions ([LibraryTakeoverGate]).
@Tag("unit")
class LibraryTakeoverGateTest {

    private static final long START = 1_000_000_000L;
    private static final long EPOCH = 1_700_000_000_000L;
    private static final long STALL = LibraryStallHold.STALL_NANOS;

    private final Session one = session(1L);
    private final Session handedBack = session(1L);
    private final LibraryTakeoverGate gate = new LibraryTakeoverGate(s -> s == one ? handedBack : s);

    @Test
    @DisplayName("before the poller's first duty cycle, and while it keeps cycling, sends go")
    void sendsGoWhileThePollerCycles() {
        assertThat(gate.sendable(1L, START, EPOCH)).as("before the first duty cycle").isTrue();
        gate.dutyCycle(START, EPOCH, false);
        assertThat(gate.sendable(1L, START + STALL, epochAt(START + STALL))).as("up to the stall").isTrue();
    }

    @Test
    @DisplayName("once the poller has stalled sends wait, on either clock")
    void sendsWaitOnceThePollerHasStalled() {
        gate.dutyCycle(START, EPOCH, false);
        assertThat(gate.sendable(1L, START + STALL + 1, epochAt(START))).as("on the monotonic clock").isFalse();
        assertThat(gate.sendable(1L, START, EPOCH + TimeUnit.NANOSECONDS.toMillis(STALL) + 1))
                .as("on the wall clock only, as while the host sleeps").isFalse();
        gate.dutyCycle(START + STALL + 1, epochAt(START + STALL + 1), false);
        assertThat(gate.sendable(1L, START + STALL + 2, epochAt(START + STALL + 2))).as("cycling again").isTrue();
    }

    @Test
    @DisplayName("sends wait during a hold after a stall, and go when it ends")
    void sendsWaitDuringAHold() {
        gate.dutyCycle(START, EPOCH, true);
        assertThat(gate.sendable(1L, START + 1, EPOCH)).as("during the hold").isFalse();
        assertThat(gate.open(one)).as("checked now, during the hold").isFalse();
        gate.dutyCycle(START + 2, EPOCH, false);
        assertThat(gate.sendable(1L, START + 3, EPOCH)).as("after it").isTrue();
    }

    @Test
    @DisplayName("sends on a session taken back wait until it is handed back, and only on that session")
    void sendsOnASessionTakenBackWaitUntilItIsHandedBack() {
        gate.dutyCycle(START, EPOCH, false);
        gate.takenBack(1L, START);
        assertThat(gate.sendable(1L, START + 1, EPOCH)).as("the session taken back").isFalse();
        assertThat(gate.sendable(2L, START + 1, EPOCH)).as("another session").isTrue();
        assertThat(gate.isTaken(1L, START + 1)).isTrue();
        gate.handedBack(1L);
        assertThat(gate.sendable(1L, START + 2, EPOCH)).as("handed back").isTrue();
        assertThat(gate.isTaken(1L, START + 2)).isFalse();
    }

    @Test
    @DisplayName("a session taken back that disconnects, or is not handed back in time, is not waited for")
    void aSessionTakenBackThatDisconnectsOrIsNotHandedBackIsNotWaitedFor() {
        gate.dutyCycle(START, EPOCH, false);
        gate.takenBack(1L, START);
        gate.takenBack(2L, START);
        gate.released(1L);
        assertThat(gate.sendable(1L, START + 1, EPOCH)).as("disconnected").isTrue();
        assertThat(gate.isTaken(2L, START + LibraryTakeoverGate.WAIT_NANOS)).as("within the wait").isTrue();
        gate.released(3L);
        assertThat(gate.isTaken(2L, START + 1)).as("a release of another session").isTrue();
        assertThat(gate.isTaken(2L, START + LibraryTakeoverGate.WAIT_NANOS + 1)).as("past it").isFalse();
        assertThat(gate.isTaken(2L, START + 1)).as("forgotten once past it").isFalse();
    }

    @Test
    @DisplayName("a send that waited goes on the session the library holds now")
    void aSendThatWaitedGoesOnTheSessionTheLibraryHoldsNow() throws Exception {
        long now = System.nanoTime();
        gate.dutyCycle(now, RealTime.millis(), false);
        gate.takenBack(1L, now);
        assertThat(gate.await(session(2L))).as("another session goes at once").isNotNull();
        CompletableFuture<Session> sent = CompletableFuture.supplyAsync(() -> gate.await(one));
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        assertThat(sent).as("waiting for the hand-back").isNotDone();
        gate.dutyCycle(System.nanoTime(), RealTime.millis(), false);
        gate.handedBack(1L);
        assertThat(sent.get(5, TimeUnit.SECONDS)).isSameAs(handedBack);
    }

    /// Codex's review: a sender may hold the object a hand-back replaced (Artio disables it) and find
    /// the gate open: the send goes on the object registered now, waited or not.
    @Test
    @DisplayName("a send on a session object Artio disabled goes on the one registered now")
    void aSendOnADisabledSessionGoesOnTheOneRegisteredNow() {
        when(one.state()).thenReturn(SessionState.DISABLED);
        gate.dutyCycle(System.nanoTime(), RealTime.millis(), false);
        assertThat(gate.open(one)).as("checked under the send lock").isFalse();
        assertThat(gate.await(one)).isSameAs(handedBack);
        Session live = session(2L);
        when(live.state()).thenReturn(SessionState.ACTIVE);
        assertThat(gate.open(live)).isTrue();
        assertThat(gate.await(live)).isSameAs(live);
    }

    /// Round 8: a disabled object with no live replacement (the session was not handed back) is not
    /// refused, so a send on it is made, and fails, at once rather than spin out the bound.
    @Test
    @DisplayName("a disabled session with no live replacement is not refused")
    void aDisabledSessionWithNoLiveReplacementIsNotRefused() throws Exception {
        Session gone = session(3L);
        when(gone.state()).thenReturn(SessionState.DISABLED);
        LibraryTakeoverGate noReplacement = new LibraryTakeoverGate(s -> s);
        noReplacement.dutyCycle(System.nanoTime(), RealTime.millis(), false);
        assertThat(noReplacement.open(gone)).isTrue();

        Encoder encoder = mock(Encoder.class);
        when(gone.trySend(any(Encoder.class))).thenReturn(Publication.NOT_CONNECTED);
        SessionOutboundWriter.gatePublication(gone, noReplacement);
        long start = System.nanoTime();
        assertThat(SessionOutboundWriter.send(gone, encoder)).isEqualTo(Publication.NOT_CONNECTED);
        assertThat(System.nanoTime() - start).as("at once").isLessThan(TimeUnit.SECONDS.toNanos(1));
        Reference.reachabilityFence(noReplacement);
    }

    @Test
    @DisplayName("a send waits no longer than the bound, nor once the library is closed")
    void aSendWaitsNoLongerThanTheBoundNorOnceTheLibraryIsClosed() throws Exception {
        LibraryTakeoverGate bounded = new LibraryTakeoverGate(s -> handedBack, TimeUnit.MILLISECONDS.toNanos(20));
        long now = System.nanoTime();
        bounded.dutyCycle(now, RealTime.millis(), true);
        assertThat(CompletableFuture.supplyAsync(() -> bounded.await(one)).get(5, TimeUnit.SECONDS))
                .as("past the bound, on the session held now").isSameAs(handedBack);

        gate.dutyCycle(now, RealTime.millis(), true);
        gate.closedWhen(() -> true);
        assertThat(CompletableFuture.supplyAsync(() -> gate.await(two())).get(5, TimeUnit.SECONDS))
                .as("the library closed").isNotNull();
    }

    @Test
    @DisplayName("an interrupted sender does not wait")
    void anInterruptedSenderDoesNotWait() throws Exception {
        gate.dutyCycle(System.nanoTime(), RealTime.millis(), true);
        CompletableFuture<Session> sent = CompletableFuture.supplyAsync(() -> {
            Thread.currentThread().interrupt();
            try {
                return gate.await(one);
            } finally {
                Thread.interrupted();
            }
        });
        assertThat(sent.get(5, TimeUnit.SECONDS)).as("on the session held now").isSameAs(handedBack);
    }

    private static Session two() {
        return session(2L);
    }

    private static long epochAt(final long nanos) {
        return EPOCH + TimeUnit.NANOSECONDS.toMillis(nanos - START);
    }

    private static Session session(final long id) {
        Session session = mock(Session.class);
        when(session.id()).thenReturn(id);
        return session;
    }
}
