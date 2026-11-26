/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

import org.agrona.collections.Long2LongHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

import uk.co.real_logic.artio.messages.SessionState;
import uk.co.real_logic.artio.session.Session;

/// T-0469: holds the venue's messages to the order-entry library's sessions while the engine may
/// hold those sessions, and lets them go once the library holds them again.
///
/// When the library does not poll for the engine's reply timeout, the engine times it out and takes
/// its sessions back until the library reconnects and asks for them (T-0456). What the library
/// sends on them meanwhile, the engine drops, and the session carries on from the engine's sequence
/// numbers, so the client sees no gap to ask it again by: a fill made then was never reported. So a
/// send on one of the library's sessions (`SessionOutboundWriter.send`,
/// [SessionOutboundWriter#sendNextInSequence]) first waits here, while:
///
/// - **the poller is stalled**: it has not run a duty cycle for [LibraryStallHold#STALL_NANOS], on
///   the monotonic or the wall clock (the engine times the library out on the wall clock, and the
///   monotonic one stops while the host sleeps). Whether the engine will time the library out is
///   not known yet, and a message sent now may reach the engine after it has.
/// - **a hold after a stall is in progress** ([LibraryStallHold]): until it ends, the engine's
///   announcements of the sessions it took back may still be behind the library.
/// - **the engine has taken the session back** ([#takenBack]: it announced a session the library
///   holds, or Artio timed the session out on the library's reconnect), until the engine hands it
///   to the library again ([#handedBack]), it disconnects ([#released]), or [#WAIT_NANOS] passes.
///
/// The messages then go, each sending thread's in the order it sent them (there is no order between
/// threads, as for any send: [SessionOutboundWriter]), with the sequence numbers of the session the
/// library holds again. Artio may hand it back as a new object, and disables the old one: a send on
/// a disabled object goes on the one registered now ([#await], and [#open] under the send lock).
///
/// A send waits [#WAIT_NANOS] at most, measured by the sender on the monotonic clock (a host that
/// sleeps does not use it up), and none waits once the library is closed or the sending thread is
/// interrupted. (The venue does not close its order-entry library at shutdown: its senders' pollers
/// interrupt them as they stop.) A session the engine answers it does not know of is not waited
/// for ([#released]): it was not handed back, and will not be. The thread polling the library never
/// waits ([SessionOutboundWriter]): the gate opens only through its polls, and it sends on a session
/// only once the session is the library's.
///
/// Thread safety: [#dutyCycle], [#takenBack], [#handedBack] and [#released] are the poll thread's;
/// [#await] is any sender's.
public final class LibraryTakeoverGate implements SessionOutboundWriter.SendGate {

    /// How long a send waits at most, and how long a session taken back is waited for.
    static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(60);

    private static final long PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long NONE = Long.MIN_VALUE;
    private static final Logger LOG = LoggerFactory.getLogger(LibraryTakeoverGate.class);

    private final UnaryOperator<Session> current;
    private final long waitNanos;
    /// The sessions the engine has taken back, each with when (monotonic). Guarded by `this`.
    private final Long2LongHashMap taken = new Long2LongHashMap(NONE);
    private volatile boolean anyTaken;
    private volatile boolean holding;
    private volatile long lastCycleNanos;
    private volatile long lastCycleEpochMs;
    private volatile BooleanSupplier closed = () -> false;

    /// Creates the gate.
    ///
    /// @param currentArg the object the library holds now for a session (the same one if it holds no
    ///        other)
    public LibraryTakeoverGate(final UnaryOperator<Session> currentArg) {
        this(currentArg, WAIT_NANOS);
    }

    LibraryTakeoverGate(final UnaryOperator<Session> currentArg, final long waitNanosArg) {
        this.current = currentArg;
        this.waitNanos = waitNanosArg;
    }

    /// Sets what tells that the library is closed: no send waits then.
    ///
    /// @param closedArg whether the library is closed
    public void closedWhen(final BooleanSupplier closedArg) {
        this.closed = closedArg;
    }

    /// The poller's duty cycle.
    ///
    /// @param nowNanos the monotonic time
    /// @param nowEpochMs the wall-clock time
    /// @param holdingArg whether a hold after a stall is in progress
    void dutyCycle(final long nowNanos, final long nowEpochMs, final boolean holdingArg) {
        // The hold first: a sender that sees this cycle's time sees its hold.
        holding = holdingArg;
        lastCycleEpochMs = nowEpochMs;
        lastCycleNanos = nowNanos;
    }

    /// The engine has taken a session back: sends on it wait until it is handed back.
    ///
    /// @param sessionId the session's id
    /// @param nowNanos the monotonic time
    synchronized void takenBack(final long sessionId, final long nowNanos) {
        taken.put(sessionId, nowNanos);
        anyTaken = true;
    }

    /// The engine has handed a session to the library: sends on it go.
    ///
    /// @param sessionId the session's id
    void handedBack(final long sessionId) {
        released(sessionId);
    }

    /// A session has disconnected, or the engine will not hand it back: sends on it no longer wait
    /// for it.
    ///
    /// @param sessionId the session's id
    synchronized void released(final long sessionId) {
        if (taken.remove(sessionId) != NONE) {
            anyTaken = !taken.isEmpty();
        }
    }

    /// Whether the engine has taken a session back and not handed it to the library again.
    ///
    /// @param sessionId the session's id
    /// @param nowNanos the monotonic time
    /// @return whether it is taken
    boolean isTaken(final long sessionId, final long nowNanos) {
        if (!anyTaken) {
            return false;
        }
        synchronized (this) {
            long at = taken.get(sessionId);
            if (at == NONE) {
                return false;
            }
            if (nowNanos - at <= waitNanos) {
                return true;
            }
            // Waited for long enough: forgotten, so that sends need not look here again.
            LOG.warn("The order-entry engine has not handed session {} back to the library in {} ms: what the "
                    + "venue sends on it goes now, and may be lost", sessionId,
                    TimeUnit.NANOSECONDS.toMillis(nowNanos - at));
            taken.remove(sessionId);
            anyTaken = !taken.isEmpty();
            return false;
        }
    }

    /// Whether a message may be sent on a session now.
    ///
    /// @param sessionId the session's id
    /// @param nowNanos the monotonic time
    /// @param nowEpochMs the wall-clock time
    /// @return whether it may
    boolean sendable(final long sessionId, final long nowNanos, final long nowEpochMs) {
        // The cycle's time before its hold ([#dutyCycle] writes them the other way round).
        long cycleNanos = lastCycleNanos;
        long cycleEpochMs = lastCycleEpochMs;
        if (cycleNanos == 0L) {
            return true;
        }
        long stalled = Math.max(nowNanos - cycleNanos, TimeUnit.MILLISECONDS.toNanos(nowEpochMs - cycleEpochMs));
        if (stalled > LibraryStallHold.STALL_NANOS || holding) {
            return false;
        }
        return !isTaken(sessionId, nowNanos);
    }

    @Override
    public long waitBoundNanos() {
        return waitNanos;
    }

    @Override
    public boolean open(final Session session) {
        // Closed: no send waits ([#await] does not either), so none is refused.
        if (closed.getAsBoolean()) {
            return true;
        }
        // A session object Artio has disabled and a hand-back replaced: the send waits again, and goes
        // on the object registered now. One with no live replacement is sent on (and fails) at once.
        if (session.state() == SessionState.DISABLED && current.apply(session).state() != SessionState.DISABLED) {
            return false;
        }
        return sendable(session.id(), System.nanoTime(), RealTime.millis());
    }

    @Override
    public Session await(final Session session) {
        long id = session.id();
        long start = System.nanoTime();
        if (sendable(id, start, RealTime.millis())) {
            // The caller may hold the object a hand-back replaced (Artio disables it).
            return session.state() == SessionState.DISABLED ? current.apply(session) : session;
        }
        long now = start;
        while (!sendable(id, now, RealTime.millis())) {
            if (now - start > waitNanos || closed.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                LOG.warn("A message to session {} is sent after waiting {} ms for the order-entry library to hold "
                        + "the session again: it may be lost", id, TimeUnit.NANOSECONDS.toMillis(now - start));
                return current.apply(session);
            }
            LockSupport.parkNanos(PARK_NANOS);
            now = System.nanoTime();
        }
        LOG.info("A message to session {} waited {} ms for the order-entry library to hold the session again", id,
                TimeUnit.NANOSECONDS.toMillis(now - start));
        return current.apply(session);
    }
}
