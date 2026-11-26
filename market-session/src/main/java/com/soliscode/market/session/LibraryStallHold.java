/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.agrona.DirectBuffer;
import org.agrona.collections.Long2LongHashMap;
import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import uk.co.real_logic.artio.session.Session;

/// T-0456: the application messages the order-entry library reads just after it has stalled, held
/// until it is known whether the engine took their sessions back meanwhile.
///
/// When the library does not poll for the engine's reply timeout, the engine times it out and
/// takes its sessions back at the library's last outbound position: what the library sends on them
/// after that is never delivered. But the engine had forwarded messages to the library before it
/// did, and the library reads them when it polls again; taken then, their orders would go to
/// matching and their answers nowhere (#456). So the first application message read after a stall
/// ([#STALL_NANOS] since the poller's last duty cycle) starts a hold: it and those after it are
/// copied here, not taken. So does the duty cycle that sees the stall, when nothing was read
/// (T-0469): the venue's sends wait for the hold's end ([LibraryTakeoverGate]), by when the engine's
/// announcements of the sessions it took back have been read.
///
/// **The stall** is the larger of the gaps on the monotonic clock and on the wall clock: the engine
/// times the library out on the wall clock, and the monotonic clock does not advance while the host
/// sleeps (the report's cause), so a sleep is seen on the wall clock only.
///
/// **The hold ends** once [#HOLD_NANOS] has passed and a poll has read nothing (the messages the
/// engine forwarded before it took the sessions back are behind the library, and so is its
/// announcement of them, which follows them on the library's stream), or at [#MAX_HOLD_NANOS]
/// while messages keep coming (the engine kept the library, and is forwarding what the clients
/// send). Then, for each session:
///
/// - the engine announced it again meanwhile ([#takenBack]): it took the session back, and replays
///   what the library has not taken when it hands it over (from just after the last message taken,
///   [ReceivedSequenceNumbers]); the messages held before the announcement are dropped, so are taken
///   once, from the replay. Those held after it came once the engine had handed the session back
///   (it forwards nothing while it holds a session), and are taken: after a whole-process pause the
///   library sees its own timeout at once and reconnects, so the hand-back can come within the hold.
/// - otherwise the engine kept the library: the held messages are taken, in order.
///
/// The library ignores the engine's announcements while it reconnects, so it may not see one: on
/// its reconnect Artio times out each session the engine took instead (`SessionHandler.onTimeout`),
/// which counts as the announcement. So a hold does not end while the library is disconnected
/// ([#libraryConnected]); nothing arrives then, so it can wait for the reconnect.
///
/// A session's disconnect, read during the hold, comes after the messages held for it: they are
/// taken first ([#release]), so that the disconnect (cancel-on-disconnect among it) follows them as
/// it did on the wire. The engine sends a disconnect only to the library that holds the session.
///
/// Thread safety: the order-entry library's poll thread only.
final class LibraryStallHold {

    /// How long the poller may go without a duty cycle before what it reads next is held.
    static final long STALL_NANOS = TimeUnit.SECONDS.toNanos(2);
    /// How long a hold lasts at least.
    static final long HOLD_NANOS = TimeUnit.SECONDS.toNanos(1);
    /// How long a hold lasts at most, while messages keep coming.
    static final long MAX_HOLD_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static final Logger LOG = LoggerFactory.getLogger(LibraryStallHold.class);

    /// Takes a held message.
    @FunctionalInterface
    interface Taker {
        /// Takes the message, as the acceptor would have when it arrived.
        ///
        /// @param message the message
        void take(Held message);
    }

    /// A message held.
    ///
    /// @param session its session
    /// @param libraryId the library it came through
    /// @param sequenceIndex its sequence index
    /// @param messageType its type
    /// @param buffer a copy of the message, the whole buffer
    /// @param pastAGap whether Artio was waiting for the client to fill a gap before it when it
    ///        arrived (it is then the highest message taken, not the last: [ReceivedSequenceNumbers])
    /// @param ordinal its place among the messages held
    record Held(Session session, int libraryId, int sequenceIndex, long messageType, DirectBuffer buffer,
            boolean pastAGap, long ordinal) { }

    private final List<Held> held = new ArrayList<>();
    /// The sessions the engine announced during the hold, each with the ordinal of the next message
    /// held then: those held before it are dropped. Ordinals start at 1, so none is the map's
    /// missing value (which it refuses to store), and a session never announced drops nothing.
    private final Long2LongHashMap takenBackBefore = new Long2LongHashMap(0L);
    private long nextOrdinal = 1L;
    private long lastDutyCycleNanos;
    private long lastDutyCycleEpochMs;
    private long holdStartNanos;
    private boolean readSinceDutyCycle;
    private boolean holding;
    private boolean libraryDisconnected;

    /// T-0469: whether a hold after a stall is in progress.
    ///
    /// @return whether one is
    boolean holding() {
        return holding;
    }

    /// The library has connected to its engine, or lost it.
    ///
    /// @param connected whether it is connected
    void libraryConnected(final boolean connected) {
        libraryDisconnected = !connected;
    }

    /// Whether a message read now is held: during a hold, or after a stall, which starts one.
    ///
    /// @param nowNanos the monotonic time
    /// @param nowEpochMs the wall-clock time
    /// @return whether to hold it
    boolean holds(final long nowNanos, final long nowEpochMs) {
        startOnStall(nowNanos, nowEpochMs);
        if (holding) {
            readSinceDutyCycle = true;
        }
        return holding;
    }

    /// Starts a hold if the poller has stalled since its last duty cycle.
    private void startOnStall(final long nowNanos, final long nowEpochMs) {
        if (!holding && lastDutyCycleNanos != 0L) {
            long stalled = Math.max(nowNanos - lastDutyCycleNanos,
                    TimeUnit.MILLISECONDS.toNanos(nowEpochMs - lastDutyCycleEpochMs));
            if (stalled > STALL_NANOS) {
                holding = true;
                holdStartNanos = nowNanos;
                LOG.warn("The order-entry library stalled for {} ms: what it reads now is held until it is known "
                        + "whether the engine took its sessions back", TimeUnit.NANOSECONDS.toMillis(stalled));
            }
        }
    }

    /// Holds a message.
    ///
    /// @param session its session
    /// @param libraryId the library it came through
    /// @param sequenceIndex its sequence index
    /// @param messageType its type
    /// @param buffer its buffer
    /// @param offset where it starts
    /// @param length its length
    /// @param pastAGap whether Artio is waiting for the client to fill a gap before it
    void hold(final Session session, final int libraryId, final int sequenceIndex, final long messageType,
            final DirectBuffer buffer, final int offset, final int length, final boolean pastAGap) {
        byte[] bytes = new byte[length];
        buffer.getBytes(offset, bytes);
        held.add(new Held(session, libraryId, sequenceIndex, messageType, new UnsafeBuffer(bytes), pastAGap,
                nextOrdinal++));
    }

    /// The engine has announced a session: during a hold, it took it back, and what was held for it
    /// so far is dropped.
    ///
    /// @param sessionId the session's id
    void takenBack(final long sessionId) {
        if (holding) {
            takenBackBefore.put(sessionId, nextOrdinal);
        }
    }

    /// Whether a held message is dropped: its session was announced after it was held.
    private boolean dropped(final Held message) {
        return message.ordinal() < takenBackBefore.get(message.session().id());
    }

    /// Takes the messages held for a session, in order, ahead of its disconnect (those held before
    /// an announcement of it are dropped: the engine's replay took them).
    ///
    /// @param sessionId the session's id
    /// @param taker takes a message
    /// @return the messages taken
    int release(final long sessionId, final Taker taker) {
        if (held.isEmpty()) {
            return 0;
        }
        int taken = 0;
        Iterator<Held> it = held.iterator();
        while (it.hasNext()) {
            Held message = it.next();
            if (message.session().id() == sessionId) {
                it.remove();
                if (!dropped(message)) {
                    taker.take(message);
                    taken++;
                }
            }
        }
        return taken;
    }

    /// The poller's duty cycle: once the hold has ended, takes or drops what it held.
    ///
    /// @param nowNanos the monotonic time
    /// @param nowEpochMs the wall-clock time
    /// @param taker takes a message
    /// @return the messages taken or dropped
    int dutyCycle(final long nowNanos, final long nowEpochMs, final Taker taker) {
        // T-0469: a stall starts a hold even when nothing was read: the venue's sends wait for its end
        // ([LibraryTakeoverGate]), by when the engine's announcements of what it took back are read.
        startOnStall(nowNanos, nowEpochMs);
        lastDutyCycleNanos = nowNanos;
        lastDutyCycleEpochMs = nowEpochMs;
        if (!holding) {
            return 0;
        }
        boolean drained = !readSinceDutyCycle;
        readSinceDutyCycle = false;
        long elapsed = nowNanos - holdStartNanos;
        if (libraryDisconnected || elapsed < HOLD_NANOS || (!drained && elapsed < MAX_HOLD_NANOS)) {
            return 0;
        }
        holding = false;
        int dropped = 0;
        int count = held.size();
        for (final Held message : held) {
            if (dropped(message)) {
                dropped++;
            } else {
                taker.take(message);
            }
        }
        LOG.warn("The order-entry library's hold after its stall ends: {} messages taken, {} dropped (the engine "
                + "took their sessions back, and replays them as it hands them over)", count - dropped, dropped);
        held.clear();
        takenBackBefore.clear();
        return count;
    }
}
