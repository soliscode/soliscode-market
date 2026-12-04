/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongUnaryOperator;

import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.session.OrderEntryOrigin;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.SessionRegistry.SessionInfo;
import com.soliscode.market.session.fixp.FixpSessionState.Status;

/// A configured session on the binary port (Feature 042 design §3.1): what the rest of the venue
/// knows ([#info]), its FIXP state ([#state]), the current FIXP session's store and, while one is
/// attached, its connection. A configured session has at most one FIXP session at a time and at
/// most one connection (FXS-5, FXS-8).
///
/// **Sending (design §3.4, tech design decision 12).** [#append] numbers a message with the next
/// outbound number, writes the venue's header ([FixpOutboundHeader]) and stores it, under [#lock],
/// held for that one append. The outbound poller ([FixpSessionSink]) and the acceptor's thread both append;
/// only the acceptor writes to a socket, from the store, at its connection's cursor.
///
/// **Superseding (design §3.1).** [#negotiate] starts a new FIXP session. Every application message
/// the old one stored and no connection wrote becomes the new one's first, renumbered from 1, with
/// its shard and journal position (a NotApplied, which answers the old session's numbers, is not
/// carried); the old id joins the used ids and its store is removed. The new store
/// is created and filled before the state names it, so that a process stopping part way leaves the
/// old FIXP session in place, its store whole.
///
/// Thread safety: [#append], [#appendedBytes] and the store under [#lock]; everything else on the
/// acceptor's thread.
public final class FixpSession implements AutoCloseable {

    /// [#append]'s result when nothing was stored: no FIXP session yet, or the store failed.
    public static final long NOT_APPENDED = OrderEntrySink.NOT_STORED;

    /// [#append]'s result for a journal event the store already holds (design §3.6): not stored again.
    public static final long ALREADY_HELD = 0L;

    private static final Logger LOG = LoggerFactory.getLogger(FixpSession.class);

    private final SessionInfo info;
    private final FixpSessionState state;
    private final FixpStores stores;
    private final VenueClock clock;
    private volatile boolean removed;
    private final ReentrantLock lock = new ReentrantLock();
    private @Nullable FixpMessageStore store;
    private @Nullable FixpConnection connection;
    private long appendedBytes;
    /// What the stores before the current one evicted unwritten; guarded by `lock`.
    private long evictedBefore;
    private long storeIdHigh;
    private long storeIdLow;
    private volatile boolean storeFailed;
    /// The highest client number applied, rejected or dropped (design §3.3), which the state keeps
    /// only below the oldest one queued; acceptor's thread only.
    private long highestTaken;
    /// The highest client number the throttle holds queued, 0 when none: accepted, not yet applied or
    /// rejected; acceptor's thread only.
    private long highestQueued;
    /// The client number last refused as the session was being ended, 0 when none.
    private long refused;
    /// The oldest number the throttle holds queued, while a connection is established.
    private @Nullable LongUnaryOperator lowestQueued;
    /// The session as the order-entry core knows it, while a connection is established and registered
    /// (T-0433); acceptor's thread only.
    private @Nullable OrderEntryOrigin origin;

    private FixpSession(final SessionInfo infoArg, final FixpSessionState stateArg, final FixpStores storesArg,
            final VenueClock clockArg, final @Nullable FixpMessageStore storeArg) {
        this.info = infoArg;
        this.state = stateArg;
        this.stores = storesArg;
        this.clock = clockArg;
        this.store = storeArg;
        this.highestTaken = stateArg.highestAccepted();
    }

    /// Opens a configured session as a start-up finds it: its state, and the store of its FIXP
    /// session if it has one (RTX-6). Any other store file of the configured session, left by a
    /// process stopped part way through a Negotiate, is removed. A process stopped inside
    /// [FixpSessionState#begin], with the status fallen to `NONE`, leaves the store of the id the
    /// state names (the old one, or the new one already filled with the old one's unwritten
    /// messages): it is kept, though no Establish can take it, and the next Negotiate carries its
    /// unwritten messages over. Stopped between the id's two halves, the state names an id with no
    /// store: the store file left beside it (the old one, or the new one filled from it, either
    /// holding the unwritten messages and the positions) is kept in its place.
    ///
    /// @param info the configured session
    /// @param stores where its state and stores are kept
    /// @param clock the venue clock, for each message's sending time
    /// @return the session
    public static FixpSession open(final SessionInfo info, final FixpStores stores, final VenueClock clock) {
        String compId = info.targetCompId();
        FixpSessionState state = stores.state(compId);
        long high = state.sessionIdHigh();
        long low = state.sessionIdLow();
        boolean keep = state.status() != Status.NONE || stores.exists(compId, high, low);
        if (!keep && (high != 0 || low != 0)) {
            UUID left = stores.find(compId);
            if (left != null) {
                LOG.warn("FIXP {}: the state names {} with no store; keeping the store {} left beside it",
                        compId, new UUID(high, low), left);
                high = left.getMostSignificantBits();
                low = left.getLeastSignificantBits();
                keep = true;
            }
        }
        FixpMessageStore store = keep ? stores.open(compId, high, low) : null;
        stores.prune(compId, keep, high, low);
        FixpSession session = new FixpSession(info, state, stores, clock, store);
        session.storeIdHigh = high;
        session.storeIdLow = low;
        return session;
    }

    /// T-0439: marks the session removed by an operator (on any thread): its Negotiates and
    /// Establishes are refused from then on, as an unknown CompID's are, and the acceptor ends its
    /// connection ([FixpAcceptor#remove]). Its state and store stay, so that reports already stored
    /// are kept; a session is not configured again until a restart.
    void markRemoved() {
        removed = true;
    }

    /// Whether an operator has removed the session.
    ///
    /// @return whether it has
    public boolean isRemoved() {
        return removed;
    }

    /// Returns the configured session.
    ///
    /// @return its settings
    public SessionInfo info() {
        return info;
    }

    /// Returns the client CompID, which names the configured session.
    ///
    /// @return the CompID
    public String compId() {
        return info.targetCompId();
    }

    /// Returns the configured session's FIXP state.
    ///
    /// @return the state
    public FixpSessionState state() {
        return state;
    }

    /// Returns whether a Negotiate may not take a session id (FXS-5): the current one or one used in
    /// the trading day, or the id of a store kept after a stop inside a supersession (the status
    /// fallen to `NONE`), whose messages the next Negotiate carries over.
    ///
    /// @param sessionIdHigh the id's high 64 bits
    /// @param sessionIdLow the id's low 64 bits
    /// @return whether it is taken
    public boolean isTaken(final long sessionIdHigh, final long sessionIdLow) {
        return state.isUsed(sessionIdHigh, sessionIdLow) || (store != null
                && sessionIdHigh == storeIdHigh && sessionIdLow == storeIdLow);
    }

    /// Returns the highest client number accepted (design §3.3): applied, rejected or queued by the
    /// throttle; a number at or below it is a duplicate (SEQ-3).
    ///
    /// @return the number, 0 before any
    public long highestAccepted() {
        return Math.max(highestTaken, highestQueued);
    }

    /// Returns the session as the order-entry core knows it.
    ///
    /// @return the origin of the established connection's registration, or `null` without one
    @Nullable OrderEntryOrigin origin() {
        return origin;
    }

    /// Sets the session as the order-entry core knows it, at a registration, or clears it at its end.
    ///
    /// @param originArg the origin, or `null`
    void origin(final @Nullable OrderEntryOrigin originArg) {
        this.origin = originArg;
    }

    /// Sets where the queued numbers are read while a connection is established, or clears it.
    ///
    /// @param lowestQueuedArg the FIXP number of the oldest message the throttle queue holds above a
    ///     number, 0 or less for none; `null` when no connection is established
    void lowestQueued(final @Nullable LongUnaryOperator lowestQueuedArg) {
        this.lowestQueued = lowestQueuedArg;
    }

    /// The throttle has queued a client message (Rule THR-2): accepted, to be applied later.
    ///
    /// @param seqNo the message's FIXP number
    void queued(final long seqNo) {
        highestQueued = Math.max(highestQueued, seqNo);
    }

    /// The application handler has returned from a client message: applied or rejected it, unless
    /// it was [#queued].
    ///
    /// @param seqNo the message's FIXP number
    void accepted(final long seqNo) {
        if (seqNo == refused) {
            refused = 0L;
        } else if (seqNo != highestQueued) {
            taken(seqNo);
        }
    }

    /// A queued message was released or rejected after its connection began to end, and dropped
    /// unapplied: as at the discard, no number from it on counts as accepted any more.
    ///
    /// @param seqNo the message's FIXP number, the queue's oldest
    void dropped(final long seqNo) {
        highestTaken = Math.min(highestTaken, seqNo - 1);
    }

    /// A client message was neither applied, answered nor queued, the session being ended: it does
    /// not count as accepted. The mark holds for that message's [#accepted] only.
    ///
    /// @param seqNo the message's FIXP number
    void refused(final long seqNo) {
        refused = seqNo;
    }

    /// Takes the [#refused] mark of a message the handler has returned from, released from the
    /// queue (where no [#accepted] follows).
    ///
    /// @param seqNo the message's FIXP number
    /// @return whether it was refused, the mark then cleared
    boolean takeRefused(final long seqNo) {
        if (refused != seqNo) {
            return false;
        }
        refused = 0L;
        return true;
    }

    /// Returns whether the session's connection is established and not ending: a queued message
    /// released or rejected otherwise is discarded, and an arriving one refused (design §3.3). A
    /// failed store ends the connection on its next turn, so the session is not live from the
    /// failure on.
    ///
    /// @return whether it is
    boolean isLive() {
        FixpConnection current = connection;
        return current != null && current.phase() == FixpConnection.Phase.ESTABLISHED && !storeFailed;
    }

    /// A client message has been applied, rejected or dropped, at its arrival or from the queue.
    ///
    /// @param seqNo the message's FIXP number
    void taken(final long seqNo) {
        highestTaken = Math.max(highestTaken, seqNo);
        long lowest = lowestAbove(0L);
        if (lowest == seqNo) {
            // the queue's head, taken before the throttle removes it (an expiry): the cap is the next
            lowest = lowestAbove(seqNo);
        }
        persistAccepted(lowest <= 0 ? Long.MAX_VALUE : lowest - 1);
    }

    /// Returns whether the throttle holds messages of the session queued, which the graceful finish
    /// waits for (FXS-9: the venue applies what it has before its FinishedSending).
    ///
    /// @return whether it does
    boolean hasQueued() {
        return lowestAbove(0L) > 0;
    }

    /// The connection has ended and the throttle discards the session's queue (design §3.3): no number
    /// at or above the oldest discarded one counts as accepted any more, so that the client's resends
    /// from there are taken. Those above it were only rejected or dropped behind the queue (while it
    /// holds messages, no order-entry message is applied), so none is applied twice.
    void discardQueued() {
        long lowest = lowestAbove(0L);
        if (lowest > 0) {
            highestTaken = Math.min(highestTaken, lowest - 1);
        }
        highestQueued = 0L;
        refused = 0L;
        lowestQueued = null;
        persistAccepted(Long.MAX_VALUE);
    }

    /// Writes the state's `highestAccepted`: the highest number taken, but no higher than `cap` (below
    /// the oldest queued), so that what a restart or a discard leaves accepted never covers a number
    /// only queued.
    private void persistAccepted(final long cap) {
        long persisted = Math.min(highestTaken, cap);
        if (persisted > state.highestAccepted()) {
            state.highestAccepted(persisted);
        }
    }

    private long lowestAbove(final long seqNo) {
        LongUnaryOperator queued = lowestQueued;
        return queued == null ? 0L : queued.applyAsLong(seqNo);
    }

    /// Returns whether a connection is attached (negotiated or established on it).
    ///
    /// @return whether one is
    public boolean isConnected() {
        return connection != null;
    }

    /// Returns whether an append has failed, which ends the session's connection (design §9).
    ///
    /// @return whether one has
    public boolean storeFailed() {
        return storeFailed;
    }

    /// Numbers and stores an outbound application message. The frame is whole (SOFH included) and
    /// starts with the venue's header, whose `seqNum` and `sendingTimeEpochNs` this writes in place and
    /// whose `possRetrans` it clears. A failure to store is logged (ERROR) and ends the session's
    /// connection; the message is not sent unstored.
    ///
    /// @param buffer holds the frame
    /// @param offset where it starts
    /// @param length its length, at least [FixpOutboundHeader#MIN_LENGTH]
    /// @param shard the journal shard it comes from, or
    ///     [com.soliscode.market.session.OrderEntrySink#NO_SHARD]
    /// @param journalPosition its position there, or
    ///     [com.soliscode.market.session.OrderEntrySink#NO_POSITION]
    /// @return the number it took, or [#NOT_APPENDED]
    public long append(final MutableDirectBuffer buffer, final int offset, final int length, final int shard,
            final long journalPosition) {
        return store(buffer, offset, length, shard, journalPosition, true);
    }

    /// Numbers and stores a NotApplied: a session-schema message that consumes an outbound number
    /// (the published schema) and has no venue header.
    ///
    /// @param buffer holds the frame, whole
    /// @param offset where it starts
    /// @param length its length
    /// @return the number it took, or [#NOT_APPENDED]
    long appendSessionMessage(final MutableDirectBuffer buffer, final int offset, final int length) {
        return store(buffer, offset, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION, false);
    }

    private long store(final MutableDirectBuffer buffer, final int offset, final int length, final int shard,
            final long journalPosition, final boolean venueHeader) {
        lock.lock();
        try {
            FixpMessageStore current = store;
            if (current == null) {
                return NOT_APPENDED;
            }
            int shortest = venueHeader ? FixpOutboundHeader.MIN_LENGTH : Sofh.MIN_FRAME_LENGTH;
            if (length > FixpSettings.MAX_FRAME_BYTES || length < shortest) {
                throw new IllegalArgumentException("FIXP: a message of " + length + " bytes is outside "
                        + shortest + " to " + FixpSettings.MAX_FRAME_BYTES);
            }
            long seqNo = current.nextSeqNo();
            if (venueHeader) {
                buffer.putLong(offset + FixpOutboundHeader.SEQ_NUM_OFFSET, seqNo, ByteOrder.LITTLE_ENDIAN);
                buffer.putLong(offset + FixpOutboundHeader.SENDING_TIME_OFFSET, clock.nanos(),
                        ByteOrder.LITTLE_ENDIAN);
                buffer.putByte(offset + FixpOutboundHeader.POSS_RETRANS_OFFSET, (byte) 0);
            }
            current.append(buffer, offset, length, shard, journalPosition);
            appendedBytes += length;
            return seqNo;
        } catch (final RuntimeException e) {
            storeFailed = true;
            LOG.error("FIXP {}: store write failed; the session's connection ends", compId(), e);
            return NOT_APPENDED;
        } finally {
            lock.unlock();
        }
    }

    /// Returns whether the current store has taken a journal event already (design §3.6); called
    /// under [#lock].
    ///
    /// @param shard the event's shard, or [OrderEntrySink#NO_SHARD]
    /// @param journalPosition its position
    /// @return whether it has; `false` with no store, for no shard, or for a shard the store does not
    ///     keep (whose append then fails)
    boolean holds(final int shard, final long journalPosition) {
        FixpMessageStore current = store;
        return current != null && shard >= 0 && shard < current.shardCount() && current.holds(shard,
                journalPosition);
    }

    /// The messages that this session's stores evicted before any connection wrote them, since the
    /// session was opened: those of its current store, and of the stores before it.
    ///
    /// @return the count
    public long evictedUnsent() {
        lock.lock();
        try {
            FixpMessageStore current = store;
            return evictedBefore + (current == null ? 0L : current.evictedUnsent());
        } finally {
            lock.unlock();
        }
    }

    /// T-0513 (ADR 056, section 5): gives a session that has no store one, under the id of all
    /// zeroes, which no client can negotiate while the store is there. A gateway on a matching
    /// cluster starts each FIXP session with a new store, and its read-back puts into it the
    /// reports that wait for the session; the client's Negotiate then carries them over to the
    /// store of the session's own id, as it does at any supersession. Does nothing for a session
    /// that has a store.
    public void startStore() {
        lock.lock();
        try {
            if (store == null) {
                store = stores.create(compId(), 0L, 0L);
                storeIdHigh = 0L;
                storeIdLow = 0L;
                appendedBytes = 0L;
                storeFailed = false;
            }
        } finally {
            lock.unlock();
        }
    }

    /// Starts a new FIXP session, superseding the current one (design §3.1). The new store is
    /// created, and the old one closed and removed, outside the lock, so that the outbound poller's
    /// appends wait only for the carry-over and the swap. Once the state names the new id the
    /// Negotiate has taken effect: a failure to remove the old store is logged, not refused.
    ///
    /// @param sessionIdHigh the new id's high 64 bits
    /// @param sessionIdLow the new id's low 64 bits
    void negotiate(final long sessionIdHigh, final long sessionIdLow) {
        if (isTaken(sessionIdHigh, sessionIdLow)) {
            throw new IllegalStateException("FIXP " + compId() + ": session id " + new UUID(sessionIdHigh,
                    sessionIdLow) + " is taken");
        }
        FixpMessageStore fresh = stores.create(compId(), sessionIdHigh, sessionIdLow);
        FixpMessageStore old;
        long oldHigh = storeIdHigh;
        long oldLow = storeIdLow;
        lock.lock();
        try {
            old = store;
            long carried;
            try {
                carried = old == null ? 0L : carryOver(old, fresh);
            } catch (final RuntimeException e) {
                fresh.close();
                stores.delete(compId(), sessionIdHigh, sessionIdLow);
                throw e;
            }
            evictedBefore += old == null ? 0L : old.evictedUnsent();
            state.begin(sessionIdHigh, sessionIdLow);
            highestTaken = state.highestAccepted();
            highestQueued = 0L;
            store = fresh;
            storeIdHigh = sessionIdHigh;
            storeIdLow = sessionIdLow;
            appendedBytes = carried;
            storeFailed = false;
        } finally {
            lock.unlock();
        }
        if (old != null) {
            try {
                old.close();
                stores.delete(compId(), oldHigh, oldLow);
            } catch (final RuntimeException e) {
                LOG.error("FIXP {}: cannot remove the superseded store", compId(), e);
            }
        }
    }

    /// Carries the old store's unwritten application messages and its journal positions over.
    private static long carryOver(final FixpMessageStore old, final FixpMessageStore fresh) {
        UnsafeBuffer scratch = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
        long bytes = 0;
        long from = Math.max(old.highestWritten() + 1, old.firstRetained());
        for (long seqNo = from; seqNo < old.nextSeqNo(); seqNo++) {
            if (old.isWritten(seqNo)) {
                continue;
            }
            int length = old.read(seqNo, scratch, 0);
            if (!FixpOutboundHeader.isApplication(scratch, 0)) {
                continue;
            }
            scratch.putLong(FixpOutboundHeader.SEQ_NUM_OFFSET, fresh.nextSeqNo(), ByteOrder.LITTLE_ENDIAN);
            fresh.append(scratch, 0, length, old.shardOf(seqNo), old.journalPositionOf(seqNo));
            bytes += length;
        }
        int shards = Math.min(old.shardCount(), fresh.shardCount());
        for (int shard = 0; shard < shards; shard++) {
            fresh.raiseJournalPosition(shard, old.journalPosition(shard));
        }
        return bytes;
    }

    /// The end-of-day cut (design §3.5): the used ids are forgotten and the messages a connection
    /// has written leave the retention. The FIXP session and its numbering carry on.
    void endOfDay() {
        state.clearUsedIds();
        lock.lock();
        try {
            FixpMessageStore current = store;
            if (current != null) {
                current.cutWritten();
            }
        } finally {
            lock.unlock();
        }
    }

    /// Returns the lock that guards the store.
    ///
    /// @return the lock
    ReentrantLock lock() {
        return lock;
    }

    /// Returns the current FIXP session's store; called under [#lock].
    ///
    /// @return the store, or `null` before any Negotiate
    @Nullable FixpMessageStore store() {
        return store;
    }

    /// Returns the bytes appended since the FIXP session began, carried-over ones included; called
    /// under [#lock].
    ///
    /// @return the bytes
    long appendedBytes() {
        return appendedBytes;
    }

    @Nullable FixpConnection connection() {
        return connection;
    }

    void attach(final FixpConnection connectionArg) {
        this.connection = connectionArg;
    }

    /// Detaches the connection that ended. A store failure it was ended for is cleared, so that the
    /// next connection is not ended for the same one; a store that keeps failing ends it again.
    @SuppressWarnings("ReferenceEquality")
    void detach(final FixpConnection connectionArg) {
        if (connection == connectionArg) {
            connection = null;
            storeFailed = false;
        }
    }

    /// Releases the state and the store; mapped files stay, to be reopened.
    @Override
    public void close() {
        lock.lock();
        try {
            FixpMessageStore current = store;
            if (current != null) {
                current.close();
            }
            state.close();
        } finally {
            lock.unlock();
        }
    }
}
