/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.features.ExecInstFlags;

/// Thread-safe map of orderId to `MutableOrderContext`, with a
/// secondary index on clOrdId.
///
/// In Topology B/C backed by a Chronicle Queue append log for crash
/// recovery. Inject an `OrderContextLogWriter` via `setLogWriter()`
/// before the FIX acceptor starts accepting logons. Call `replay()`
/// to rebuild state from the log after a restart.
///
/// ## Threading contract (T-0151)
///
/// **Model: single map-mutator thread + concurrent readers, over
/// `ConcurrentHashMap`.**
///
///   - **Map mutations** (`put`, `remove`, `updateClOrdId`) happen on
///     the inbound FixLibrary-poller thread (via `ArtioFixTranslator`),
///     but for two: the outbound poller gives a refused request's order
///     its `ClOrdID` back (`restoreRefused`, T-0219), and `expire` lets
///     closed orders go (T-0271). So a lookup reads the index once and
///     uses what it read (T-0182). `reset()` is test-only and requires
///     quiesced traffic; `replay()` runs at startup before any FIX
///     traffic. No other thread may mutate the maps.
///   - **Reads** (`get`, `findBy*`, `lookupByClOrdId`, `isClOrdIdUsed`,
///     `contains`, `size`, `maxOrderIdCounter`) are safe from any
///     thread; each is atomic and sees the latest completed mutation
///     (`ConcurrentHashMap` happens-before).
///   - **Enumerations / snapshots** (`countNonTerminal`,
///     `enumerateOpenOrders`, `enumerateCinbByInstrument`,
///     `orderIdsByTimeInForce`) are weakly
///     consistent: they never throw `ConcurrentModificationException`,
///     and reflect some interleaving of concurrent mutations — adequate
///     for their consumers (admin snapshots, CoD scans, GTC sweeps),
///     which tolerate orders appearing/disappearing at the boundary.
///   - **Cross-map atomicity**: `put`/`remove`/`updateClOrdId` update
///     `byOrderId` and `clOrdIdIndex` as two steps. Any reader may
///     observe the one-step-old index and must tolerate a null/missing
///     entry — every current caller does. A `ClOrdID` a refusal gives
///     back is reserved until it is in the index again, so a check that
///     reads the reservations first and the index second sees one of
///     them (T-0182).
///   - **Context-field visibility**: post-publication mutation of a
///     stored `MutableOrderContext` is covered by that class's own
///     volatile-field contract (see its javadoc), not by this store.
///
/// History: the pre-T-0155 plain-`HashMap` version had no
/// happens-before edge between the inbound `put` and the outbound
/// poller's `get`; under CPU contention the poller missed just-stored
/// contexts and silently dropped ExecutionReports (the chronic
/// system-test ER-timeout flake).
public final class OrderContextStore {

    /// T-0271: how long a closed order's context is kept, by default: its late events (a fill
    /// reported after its cancel) and late requests are answered from it.
    public static final long DEFAULT_CONTEXT_RETENTION_MILLIS = 60_000L;
    /// T-0271: the most closed orders whose contexts are kept, by default.
    public static final int DEFAULT_CONTEXT_RETENTION_MAX = 200_000;
    /// T-0271: how long a closed order's `ClOrdID` is kept, by default: until then a new order
    /// with it is refused as a duplicate, and a cancel or replace of it answered "too late".
    public static final long DEFAULT_CLORDID_RETENTION_MILLIS = 600_000L;
    /// T-0271: the most closed orders whose `ClOrdID`s are kept, by default.
    public static final int DEFAULT_CLORDID_RETENTION_MAX = 1_000_000;

    private final Map<Long, MutableOrderContext> byOrderId    = new ConcurrentHashMap<>();
    private final Map<String, Long>              clOrdIdIndex = new ConcurrentHashMap<>();
    /// T-0182: the orders that reserve a `ClOrdID`: the one each had before its pending request, which
    /// a refusal gives back. A participant may reuse its own, so it can have several. An entry counts
    /// only while its order's request is pending ([#reserves]). Changed under this object's lock.
    private final Map<String, Set<Long>>         reservations = new ConcurrentHashMap<>();
    /// T-0182: the `ClOrdID` each order reserves. Under this object's lock.
    private final Map<Long, String>              reservedByOrder = new HashMap<>();
    /// T-0346: the orders that carry, or have carried, CINB (`ExecInst=d`), by instrument, then
    /// by orderId. The CINB monitor reads only these on each best-price change, never the whole
    /// store. An entry goes when its context leaves [#byOrderId]. The outer map is replaced, never
    /// changed in place (an instrument is added once, under [#cinbLock]), so a reader takes no
    /// lock and boxes no instrument id.
    private volatile Int2ObjectHashMap<Map<Long, MutableOrderContext>> cinbByInstrument =
            new Int2ObjectHashMap<>();
    private final Object cinbLock = new Object();

    private @Nullable OrderContextLogWriter logWriter;
    private volatile SessionJournal journal = SessionJournal.NONE;

    /// T-0271: closed orders whose contexts are kept, oldest first.
    private final ClosedRing closing = new ClosedRing();
    /// T-0271: closed orders whose contexts are gone and whose `ClOrdID`s are still kept.
    private final ClosedRing retired = new ClosedRing();
    private volatile long contextRetentionMillis = DEFAULT_CONTEXT_RETENTION_MILLIS;
    private volatile int contextRetentionMax = DEFAULT_CONTEXT_RETENTION_MAX;
    private volatile long clOrdIdRetentionMillis = DEFAULT_CLORDID_RETENTION_MILLIS;
    private volatile int clOrdIdRetentionMax = DEFAULT_CLORDID_RETENTION_MAX;


    /// Creates an empty order context store.
    public OrderContextStore() {}

    /// Attaches a Chronicle Queue-backed log writer for Topology B/C
    /// persistence. When set, every `put()`, `remove()`, and
    /// `updateClOrdId()` call appends a log record so the store can
    /// be rebuilt after a restart via `replay()`.
    ///
    /// @param writer the log writer to attach; must not be null
    public void setLogWriter(final OrderContextLogWriter writer) {
        this.logWriter = writer;
    }

    /// T-0271: how long, and how many, closed orders are remembered. Their contexts for the first
    /// window; their `ClOrdID`s for the second, which is the longer. Within the first, a closed
    /// order's late events are reported and its late cancels and replaces answered "too late",
    /// from its context; within the second, a new order with its `ClOrdID` is refused as a
    /// duplicate and a cancel or replace of it answered "too late". After both, the `ClOrdID` may
    /// be used again, and a cancel or replace of it is answered "unknown order". Whichever of the
    /// time and the count is reached first applies.
    ///
    /// @param contextMillis how long a closed order's context is kept
    /// @param contextMax the most closed orders' contexts kept
    /// @param clOrdIdMillis how long a closed order's `ClOrdID` is kept (at least `contextMillis`)
    /// @param clOrdIdMax the most closed orders' `ClOrdID`s kept (at least `contextMax`)
    public void retention(final long contextMillis, final int contextMax, final long clOrdIdMillis,
            final int clOrdIdMax) {
        this.contextRetentionMillis = contextMillis;
        this.contextRetentionMax = contextMax;
        this.clOrdIdRetentionMillis = Math.max(clOrdIdMillis, contextMillis);
        this.clOrdIdRetentionMax = Math.max(clOrdIdMax, contextMax);
    }

    /// T-0271: the order has closed (filled, cancelled, expired or rejected): its context is kept
    /// for the retention ([#retention]), then released by [#expire]. Once for an order; a second
    /// call does nothing.
    ///
    /// @param ctx the closed order's context
    /// @param nowMillis the time
    public void closed(final MutableOrderContext ctx, final long nowMillis) {
        if (ctx.markRetiring()) {
            synchronized (closing) {
                closing.add(ctx.orderId(), null, nowMillis);
            }
        }
    }

    /// T-0402: registers for the retention, as [#closed] does, each order held that is closed
    /// (cancelled, expired, rejected or filled). Called once after a restart, when the replay and
    /// the start-up rebuild have left the orders as they were: the live route registers an order
    /// only as it closes, and what it registered before the stop was held in memory only.
    ///
    /// @param nowMillis the time
    /// @return the orders registered
    public int closedOnRestart(final long nowMillis) {
        int before = closedContexts();
        for (final MutableOrderContext ctx : byOrderId.values()) {
            if (ctx.closedStatus() != 0 || ctx.leavesQty() == 0) {
                closed(ctx, nowMillis);
            }
        }
        return closedContexts() - before;
    }

    /// T-0271: releases what the retention no longer keeps: the contexts of orders closed
    /// longer ago than the context retention (or beyond its count), whose `ClOrdID`s are kept on;
    /// then the `ClOrdID`s of orders closed longer ago than its retention (or beyond its count).
    /// Called often, on one thread.
    ///
    /// @param nowMillis the time
    /// @return the contexts released
    public int expire(final long nowMillis) {
        int released = 0;
        synchronized (closing) {
            long before = nowMillis - contextRetentionMillis;
            while (!closing.isEmpty() && (closing.oldestTime() <= before || closing.size() > contextRetentionMax)) {
                long orderId = closing.oldestOrderId();
                long at = closing.oldestTime();
                closing.removeOldest();
                MutableOrderContext ctx = byOrderId.remove(orderId);
                if (ctx == null) {
                    continue;
                }
                release(orderId);
                forgetCinb(ctx);
                released++;
                if (logWriter != null) {
                    logWriter.appendRemove(orderId); // a restart does not bring it back
                }
                String clOrdId = ctx.clOrdId();
                if (clOrdId != null && !clOrdId.isEmpty()) {
                    retired.add(orderId, clOrdId, at);
                }
                String refused = ctx.refusedClOrdId();
                if (refused != null) {
                    retired.add(orderId, refused, at); // T-0274: kept as long as the order's own
                }
            }
            long forget = nowMillis - clOrdIdRetentionMillis;
            while (!retired.isEmpty() && (retired.oldestTime() <= forget || retired.size() > clOrdIdRetentionMax)) {
                String clOrdId = retired.oldestClOrdId();
                long orderId = retired.oldestOrderId();
                retired.removeOldest();
                if (clOrdId != null) {
                    clOrdIdIndex.remove(clOrdId, orderId);
                }
            }
        }
        return released;
    }

    /// T-0271: closed orders whose contexts are kept.
    ///
    /// @return the count
    public int closedContexts() {
        synchronized (closing) {
            return closing.size();
        }
    }

    /// T-0271: closed orders whose `ClOrdID`s alone are kept.
    ///
    /// @return the count
    public int retiredClOrdIds() {
        synchronized (closing) {
            return retired.size();
        }
    }

    /// T-0269 (ADR 043): records every `put()`, `remove()` and `updateClOrdId()` for the session
    /// process's spare.
    ///
    /// @param journalArg the record
    public void setJournal(final SessionJournal journalArg) {
        this.journal = journalArg;
    }

    /// Rebuilds in-memory state by replaying all records in the
    /// attached log writer's Chronicle Queue. No-op when no log
    /// writer has been set.
    ///
    /// Must be called before `EventLogCatchUpReader.catchUp()` so
    /// that order context metadata is present when fill events are
    /// replayed.
    public void replay() {
        if (logWriter != null) {
            logWriter.replayInto(this);
        }
    }

    /// Returns the maximum orderId-counter (low 48 bits of the encoded
    /// `(intSessionId << 48) | counter` orderId) across all stored
    /// contexts, or 0 when empty. After a recovery replay this lets the
    /// session layer re-seed its orderId allocator past every recovered
    /// order so freshly-issued orderIds cannot collide with recovered
    /// ones (the post-restart counter + session-id both reset to their
    /// initial values otherwise).
    ///
    /// @return the highest recovered orderId counter, or 0 if the store is empty
    public long maxOrderIdCounter() {
        long max = 0L;
        for (final long orderId : byOrderId.keySet()) {
            long counter = orderId & 0x0000_FFFF_FFFF_FFFFL;
            if (counter > max) {
                max = counter;
            }
        }
        return max;
    }

    /// Stores the given `MutableOrderContext`. Overwrites any existing
    /// entry for the same orderId.
    ///
    /// @param ctx the mutable order context to store
    public void put(final MutableOrderContext ctx) {
        byOrderId.put(ctx.orderId(), ctx);
        if (ctx.clOrdId() != null && !ctx.clOrdId().isEmpty()) {
            clOrdIdIndex.put(ctx.clOrdId(), ctx.orderId());
        }
        indexCinb(ctx);
        if (logWriter != null) {
            logWriter.appendPut(ctx);
        }
        journal.onPut(ctx);
    }

    /// Returns the `MutableOrderContext` for the given orderId, or
    /// `null` if not found.
    ///
    /// @param orderId the server-assigned order identifier
    /// @return the context, or `null`
    public @Nullable MutableOrderContext get(final long orderId) {
        return byOrderId.get(orderId);
    }

    /// Convenience canonical lookup by orderId (Feature 035 T1-5).
    /// Equivalent to [#get(long)]; provided as a named accessor that
    /// pairs with [#findByCompIdAndClOrdId].
    ///
    /// @param orderId the server-assigned order identifier
    /// @return the context, or `null`
    public @Nullable MutableOrderContext findByOrderId(final long orderId) {
        return byOrderId.get(orderId);
    }

    /// Returns the `MutableOrderContext` whose
    /// `MutableOrderContext.senderCompID()` matches the given
    /// `senderCompID` and whose `MutableOrderContext.clOrdId()`
    /// matches the given `clOrdID`, or `null` if no such context
    /// exists. Ownership lookups are keyed on the stable
    /// participant identity (FIX `SenderCompID`) rather than the
    /// ephemeral integer `sessionId` so that cancels / replaces
    /// resolve correctly even after a participant has reconnected
    /// with a different `sessionId` (Feature 035 T1-5, ADR 018).
    ///
    /// Implementation: linear scan of the order context map.
    /// O(n) on the number of live contexts, acceptable for the
    /// expected v1 working-set size; can be replaced with a
    /// secondary `(senderCompID, clOrdID) → orderId` index if
    /// profiling shows hotspot.
    ///
    /// @param senderCompID the participant's FIX SenderCompID
    /// @param clOrdID the client order identifier
    /// @return the context, or `null`
    public @Nullable MutableOrderContext findByCompIdAndClOrdId(
            final String senderCompID, final String clOrdID) {
        if (senderCompID == null || clOrdID == null) {
            return null;
        }
        for (final MutableOrderContext ctx : byOrderId.values()) {
            if (clOrdID.equals(ctx.clOrdId())
                    && senderCompID.equals(ctx.senderCompID())) {
                return ctx;
            }
        }
        return null;
    }

    /// Returns the orderId for the given clOrdId, or `null` if not
    /// found.
    ///
    /// @param clOrdId the client order identifier
    /// @return the orderId, or `null`
    public @Nullable Long lookupByClOrdId(final String clOrdId) {
        return clOrdIdIndex.get(clOrdId);
    }

    /// Returns the orderId for the given clOrdId, or `-1` if not found, whoever's order it is. No request
    /// may use it: see the one below.
    ///
    /// @param clOrdId the client order identifier
    /// @return the orderId, or `-1`
    long getOrderIdByClOrdId(final String clOrdId) {
        Long id = clOrdIdIndex.get(clOrdId);
        return id != null ? id : -1L;
    }

    /// T-0182: the order a participant's request names. Another participant's is not found, so a
    /// request can neither reach it nor learn of it. Whose order it is, is as for the open orders above.
    /// Once the order's context is released (T-0271) its owner is not known, and it is found.
    ///
    /// @param clOrdId the request's `OrigClOrdID (41)`
    /// @param sessionId the live integer session id
    /// @param participantCompId the participant's FIX CompID
    /// @return the orderId, or `-1`
    public long getOrderIdByClOrdId(final String clOrdId, final int sessionId,
            final @Nullable String participantCompId) {
        long orderId = getOrderIdByClOrdId(clOrdId); // once: a refusal on another thread can change it
        return isAnothers(orderId, sessionId, participantCompId) ? -1L : orderId;
    }

    /// T-0182: whether a `ClOrdID` is another participant's order's, or reserved by one. A cancel may
    /// not take it: the order's own participant could not cancel or replace it by its `ClOrdID` any
    /// more. Once the order's context is released its owner is not known, and this is `false`.
    ///
    /// @param clOrdId the `ClOrdID`
    /// @param sessionId the live integer session id
    /// @param participantCompId the participant's FIX CompID
    /// @return whether it is another's
    public boolean isAnothers(final String clOrdId, final int sessionId, final @Nullable String participantCompId) {
        return reservedByAnother(clOrdId, sessionId, participantCompId) // first: see the class's contract
                || isAnothers(getOrderIdByClOrdId(clOrdId), sessionId, participantCompId);
    }

    private boolean isAnothers(final long orderId, final int sessionId, final @Nullable String participantCompId) {
        MutableOrderContext ctx = byOrderId.get(orderId);
        return ctx != null && !matchesParticipant(ctx, sessionId, participantCompId);
    }

    /// T-0182: whether a new order or a replace may not have a `ClOrdID`: it has been used, or another
    /// participant's order reserves it until its pending request is answered.
    ///
    /// @param clOrdId the `ClOrdID`
    /// @param sessionId the live integer session id
    /// @param participantCompId the participant's FIX CompID
    /// @return whether it is taken
    public boolean isClOrdIdTaken(final String clOrdId, final int sessionId,
            final @Nullable String participantCompId) {
        return reservedByAnother(clOrdId, sessionId, participantCompId) // first: see the class's contract
                || isClOrdIdUsed(clOrdId);
    }

    private boolean reservedByAnother(final String clOrdId, final int sessionId,
            final @Nullable String participantCompId) {
        for (final Long orderId : reservations.getOrDefault(clOrdId, Set.of())) {
            MutableOrderContext ctx = byOrderId.get(orderId);
            if (ctx != null && reserves(ctx, clOrdId) && !matchesParticipant(ctx, sessionId, participantCompId)) {
                return true;
            }
        }
        return false;
    }

    private static boolean reserves(final MutableOrderContext ctx, final String clOrdId) {
        MutableOrderContext.PendingRequest pending = ctx.pendingRequest();
        return pending != null && clOrdId.equals(pending.priorClOrdId());
    }

    /// The order reserves the `ClOrdID` it had before its pending request, if it has one.
    private synchronized void reserve(final MutableOrderContext ctx) {
        release(ctx.orderId());
        MutableOrderContext.PendingRequest pending = ctx.pendingRequest();
        String prior = pending != null ? pending.priorClOrdId() : null;
        if (prior != null && !prior.isEmpty()) {
            reservedByOrder.put(ctx.orderId(), prior);
            reservations.merge(prior, Set.of(ctx.orderId()), OrderContextStore::union);
        }
    }

    /// The order's reservation goes, unless its request is pending still: an end recorded late, after
    /// the order's next request has begun, leaves that one's. Another order's of the same one stays.
    private synchronized void release(final long orderId) {
        String prior = reservedByOrder.get(orderId);
        MutableOrderContext ctx = byOrderId.get(orderId);
        if (prior == null || (ctx != null && reserves(ctx, prior))) {
            return;
        }
        reservedByOrder.remove(orderId);
        reservations.computeIfPresent(prior, (id, orders) -> {
            Set<Long> left = new HashSet<>(orders);
            left.remove(orderId);
            return left.isEmpty() ? null : Set.copyOf(left);
        });
    }

    private static Set<Long> union(final Set<Long> a, final Set<Long> b) {
        Set<Long> both = new HashSet<>(a);
        both.addAll(b);
        return Set.copyOf(both);
    }

    /// The order's `ClOrdID` becomes `clOrdId` in the index. It lets its earlier one go only if that
    /// is still its own (and not at all for `keepEarlier`), and does not take one that another
    /// participant's order has.
    private void rename(final MutableOrderContext ctx, final @Nullable String clOrdId, final boolean keepEarlier) {
        String earlier = ctx.clOrdId();
        if (earlier != null && !keepEarlier) {
            clOrdIdIndex.remove(earlier, ctx.orderId());
        }
        ctx.updateClOrdId(clOrdId);
        if (clOrdId != null && !clOrdId.isEmpty()) {
            clOrdIdIndex.compute(clOrdId, (id, holder) ->
                    holder != null && isAnotherParticipants(holder, ctx) ? holder : Long.valueOf(ctx.orderId()));
        }
    }

    private boolean isAnotherParticipants(final long orderId, final MutableOrderContext ctx) {
        MutableOrderContext holder = byOrderId.get(orderId);
        return holder != null && !matchesParticipant(holder, ctx.sessionId(), ctx.senderCompID());
    }

    /// Returns `true` if the given clOrdId has ever been used in this
    /// session (including terminal orders). Detects clOrdId reuse.
    ///
    /// @param clOrdId the client order identifier to check
    /// @return `true` if the clOrdId was previously used
    public boolean isClOrdIdUsed(final String clOrdId) {
        return clOrdIdIndex.containsKey(clOrdId);
    }

    /// Removes the order context for the given orderId.
    ///
    /// @param orderId the server-assigned order identifier
    public void remove(final long orderId) {
        MutableOrderContext ctx = byOrderId.remove(orderId);
        if (ctx != null && ctx.clOrdId() != null) {
            clOrdIdIndex.remove(ctx.clOrdId(), orderId);
        }
        release(orderId);
        forgetRefused(ctx);
        forgetCinb(ctx);
        if (logWriter != null) {
            logWriter.appendRemove(orderId);
        }
        journal.onRemove(orderId);
    }

    /// Updates the clOrdId index when a cancel/replace assigns a new
    /// clOrdId.
    ///
    /// @param orderId the server-assigned order identifier
    /// @param newClOrdId the replacement client order identifier
    public synchronized void updateClOrdId(final long orderId, final String newClOrdId) {
        MutableOrderContext existing = byOrderId.get(orderId);
        if (existing != null) {
            updateClOrdId(existing, newClOrdId, false);
        }
    }

    private void updateClOrdId(final MutableOrderContext ctx, final String newClOrdId, final boolean keepEarlier) {
        rename(ctx, newClOrdId, keepEarlier);
        if (logWriter != null) {
            logWriter.appendUpdateClOrdId(ctx.orderId(), newClOrdId);
        }
        journal.onClOrdId(ctx.orderId(), newClOrdId);
    }

    /// T-0219 — Undoes a refused cancel or cancel/replace request on the order's context: the
    /// order answers to its previous `ClOrdID` again (the request's id leaves the index), and
    /// the context's peg, `ExecInst` and previous-id state are as before the request.
    ///
    /// Unlike the other mutations this may run on the outbound event thread (a refusal from
    /// the matching engine arrives there), so it and [#updateClOrdId] are synchronized: a
    /// request for the same order arriving on the inbound thread sees either the pending
    /// request or the restored order, never a half-restored one.
    ///
    /// T-0274: the request's `ClOrdID` stays known as the order's, until the order's `ClOrdID`
    /// retention ends ([#expire]). The participant may have sent a cancel of it before the
    /// refusal reached it, most often when the refusal is because the order has just filled: that
    /// cancel is answered too late, not unknown order. One such `ClOrdID` is kept per order, the
    /// latest.
    ///
    /// @param orderId the order
    /// @param request the refused request (from [MutableOrderContext#pendingRequest()])
    public void restoreAfterRefusal(final long orderId, final MutableOrderContext.PendingRequest request) {
        if (restoreRefused(orderId, request)) {
            requestEnded(orderId, request.requestClOrdId(), true);
        }
    }

    /// T-0378 — Undoes a refused request as [#restoreAfterRefusal] does, without recording the
    /// request's end: for a caller that answers the refusal first and then records the end
    /// ([#requestEnded]), so that a restart between the two answers it again (the poller's
    /// refusal, whose event is routed again).
    ///
    /// @param orderId the order
    /// @param request the refused request (from [MutableOrderContext#pendingRequest()])
    /// @return `false` if the order is no longer held
    public synchronized boolean restoreRefused(final long orderId, final MutableOrderContext.PendingRequest request) {
        MutableOrderContext existing = byOrderId.get(orderId);
        if (existing == null) {
            return false;
        }
        String refused = request.requestClOrdId();
        if (refused.equals(existing.clOrdId())) {
            // T-0182: the request's own stays in the index all through, where it is this order's: let go
            // and put back, another participant's request could take it in between.
            boolean kept = !refused.equals(request.priorClOrdId())
                    && Long.valueOf(orderId).equals(clOrdIdIndex.get(refused));
            updateClOrdId(existing, request.priorClOrdId(), kept);
            if (kept || (!refused.isEmpty() && clOrdIdIndex.putIfAbsent(refused, orderId) == null)) {
                String earlier = existing.refused(refused);
                if (earlier != null) {
                    clOrdIdIndex.remove(earlier, orderId);
                }
            }
        }
        existing.restoreAfterRefusal(request);
        indexCinb(existing);
        return true;
    }

    /// T-0378 — Records that a cancel or cancel/replace request was accepted for an order, in
    /// the context log (for a restart) and the session journal (for the spare), so a report or a
    /// refusal routed after either finds it. Call once the request is applied (its peg and
    /// `ExecInst` changes made: see [MutableOrderContext#recordedRequest()]) and before its rename
    /// ([#updateClOrdId]).
    ///
    /// @param ctx the order's context, its request just begun and applied
    public void requestBegun(final MutableOrderContext ctx) {
        reserve(ctx); // before its rename frees the ClOrdID
        MutableOrderContext.PendingRequest request = ctx.recordedRequest();
        if (request == null) {
            return;
        }
        if (logWriter != null) {
            logWriter.appendRequest(ctx.orderId(), request);
        }
        journal.onRequest(ctx.orderId(), request);
    }

    /// T-0378 — Records that an order's request, named by its `ClOrdID`, was resolved: its
    /// confirmation routed, its refusal undone and answered, or its dispatch failed. The context
    /// has already forgotten it. A refused request's end tells a replay and the spare to put back
    /// what the request changed.
    ///
    /// @param orderId the order
    /// @param requestClOrdId the request's `ClOrdID`
    /// @param refused whether the request was undone (refused, or its dispatch failed)
    public void requestEnded(final long orderId, final String requestClOrdId, final boolean refused) {
        release(orderId);
        if (logWriter != null) {
            logWriter.appendRequestEnd(orderId, requestClOrdId, refused);
        }
        journal.onRequestEnded(orderId, requestClOrdId, refused);
    }

    /// T-0378: a spare gives an order the request its active accepted, without recording it again.
    ///
    /// @param orderId the order
    /// @param request the request
    public void requestReplica(final long orderId, final MutableOrderContext.PendingRequest request) {
        requestDirect(orderId, request);
    }

    /// T-0378: a spare ends an order's request as its active did, without recording it again.
    ///
    /// @param orderId the order
    /// @param requestClOrdId the ended request's `ClOrdID`
    /// @param refused whether the request was undone
    public void requestEndedReplica(final long orderId, final String requestClOrdId, final boolean refused) {
        requestEndedDirect(orderId, requestClOrdId, refused);
    }

    /// Returns the count of non-terminal (active) order entries for the
    /// given sessionId. Used by `CancelOnDisconnectHandler` to determine
    /// if a CancelAll is needed.
    ///
    /// T-0148 / ADR-020, T-0182 — an order is the participant's if it has its CompID, which does not
    /// change across restarts and reconnects. One saved with no CompID is the session number's.
    ///
    /// @param sessionId the live integer session id
    /// @param participantCompId the participant's FIX CompID; null to
    ///        match only orders with no CompID, by sessionId
    /// @return the count of open orders
    public int countNonTerminal(final int sessionId, final @Nullable String participantCompId) {
        int count = 0;
        for (final MutableOrderContext ctx : byOrderId.values()) {
            if (isOpen(ctx) && matchesParticipant(ctx, sessionId, participantCompId)) {
                count++;
            }
        }
        return count;
    }

    /// Streams a participant's open orders (as above), for `35=AF` and `35=q`. The map is a
    /// `ConcurrentHashMap` (T-0155), so an order changed meanwhile may or may not be among them.
    ///
    /// @param sessionId the live integer session id
    /// @param participantCompId the participant's FIX CompID; null to
    ///        match only orders with no CompID, by sessionId
    /// @param consumer invoked once per matching open-order context
    public void enumerateOpenOrders(final int sessionId, final @Nullable String participantCompId,
            final Consumer<MutableOrderContext> consumer) {
        for (final MutableOrderContext ctx : byOrderId.values()) {
            if (isOpen(ctx) && matchesParticipant(ctx, sessionId, participantCompId)) {
                consumer.accept(ctx);
            }
        }
    }

    /// T-0182: every participant's open orders, by its CompID, whatever protocol they were entered on.
    ///
    /// @return the order ids of each participant with an open order, both sorted
    public SortedMap<String, SortedSet<Long>> openOrdersByParticipant() {
        SortedMap<String, SortedSet<Long>> open = new TreeMap<>();
        for (final MutableOrderContext ctx : byOrderId.values()) {
            String compId = ctx.senderCompID();
            if (compId != null && isOpen(ctx)) {
                open.computeIfAbsent(compId, id -> new TreeSet<>()).add(ctx.orderId());
            }
        }
        return open;
    }

    /// T-0451: whether an order is still open: it has leaves, and the venue has not reported it
    /// cancelled, expired or rejected. A closed order's context keeps its leaves for the retention
    /// (T-0271), so the leaves alone would count it, and a mass cancel would cancel it again.
    private static boolean isOpen(final MutableOrderContext ctx) {
        return ctx.leavesQty() > 0 && ctx.closedStatus() == 0;
    }

    /// T-0182: whether an order is a participant's. An order with its owner's CompID is that
    /// participant's alone. The session number is used only for an order saved with no CompID: numbers
    /// start again at 1 in each process, and saved orders keep theirs, so one can be another's.
    private static boolean matchesParticipant(final MutableOrderContext ctx,
            final int sessionId, final @Nullable String participantCompId) {
        String owner = ctx.senderCompID();
        return owner != null ? owner.equals(participantCompId) : ctx.sessionId() == sessionId;
    }

    /// T-0346 — Streams every open order context for `instrumentId` that carries CINB
    /// (`ExecInst=d`), across all sessions. Used by the T-0046 `CinbBestPriceMonitor` on each
    /// best-price change, on the outbound event poller's thread. It reads only the instrument's
    /// CINB index, so its cost is that of the CINB orders, not of the whole store (scanning the
    /// whole store per change put the poller ever further behind matching in release 0.1.25).
    ///
    /// **Iteration semantics.** Weakly consistent, like [#enumerateOpenOrders].
    ///
    /// @param instrumentId the instrument identifier
    /// @param consumer     invoked once per open CINB context for the instrument
    public void enumerateCinbByInstrument(final int instrumentId,
                                           final Consumer<MutableOrderContext> consumer) {
        Map<Long, MutableOrderContext> cinb = cinbByInstrument.get(instrumentId);
        if (cinb == null) {
            return;
        }
        for (final MutableOrderContext ctx : cinb.values()) {
            if ((ctx.execInst() & ExecInstFlags.CINB) != 0 && isOpen(ctx)) {
                consumer.accept(ctx);
            }
        }
    }

    /// T-0346 — Records that a stored order's `ExecInst` has changed (a cancel/replace under
    /// `ALLOW_CHANGE`), so an order that has just taken CINB is in the CINB index. Call after
    /// [MutableOrderContext#updateExecInst]. It only ever adds: an order whose replace took CINB
    /// away stays in the index (the enumeration checks the flag). A refusal re-indexes the order
    /// as it is put back (T-0378, [#restoreRefused]).
    ///
    /// @param ctx the order's context
    public void execInstChanged(final MutableOrderContext ctx) {
        if ((ctx.execInst() & ExecInstFlags.CINB) != 0 && byOrderId.get(ctx.orderId()) == ctx) {
            cinbOrders(ctx.instrumentId()).put(ctx.orderId(), ctx);
        }
    }

    /// Returns `true` if the store contains a context for the given
    /// orderId.
    ///
    /// @param orderId the server-assigned order identifier
    /// @return `true` if present
    public boolean contains(final long orderId) {
        return byOrderId.containsKey(orderId);
    }

    /// Returns the total number of stored order contexts.
    /// @return the store size
    public int size() {
        return byOrderId.size();
    }

    /// Returns the order IDs of all active orders with the given
    /// TimeInForce. Used by the EOD scheduler to collect DAY orders
    /// for cancellation.
    ///
    /// @param tif the TimeInForce wire value
    ///        (0=DAY, 1=GTC, 3=IOC, 4=FOK, 6=GTD)
    /// @return list of matching order IDs
    public List<Long> orderIdsByTimeInForce(final int tif) {
        var result = new ArrayList<Long>();
        for (final MutableOrderContext ctx : byOrderId.values()) {
            if (isOpen(ctx) && ctx.timeInForce() == tif) {
                result.add(ctx.orderId());
            }
        }
        return result;
    }

    /// Clears all stored contexts and the ClOrdID index.
    /// Test-only -- must be gated by config.
    public void reset() {
        byOrderId.clear();
        clOrdIdIndex.clear();
        synchronized (this) {
            reservations.clear();
            reservedByOrder.clear();
        }
        synchronized (cinbLock) {
            cinbByInstrument = new Int2ObjectHashMap<>();
        }
        synchronized (closing) {
            closing.clear();
            retired.clear();
        }
    }

    /// T-0269 (ADR 043): gives every stored context to `consumer` (a spare that takes over records
    /// them for a spare of its own).
    ///
    /// @param consumer receives each context
    public void forEach(final Consumer<MutableOrderContext> consumer) {
        for (final MutableOrderContext ctx : byOrderId.values()) {
            consumer.accept(ctx);
        }
    }

    /// T-0269 (ADR 043): a spare stores a context its active stored, without recording it again.
    ///
    /// @param ctx the context
    public void putReplica(final MutableOrderContext ctx) {
        putDirect(ctx);
    }

    /// T-0269: a spare removes a context its active removed, without recording it again.
    ///
    /// @param orderId the order
    public void removeReplica(final long orderId) {
        removeDirect(orderId);
    }

    /// T-0269: a spare gives an order the `ClOrdID` its active gave it, without recording it again.
    ///
    /// @param orderId the order
    /// @param clOrdId the `ClOrdID`
    public synchronized void clOrdIdReplica(final long orderId, final String clOrdId) {
        updateClOrdIdDirect(orderId, clOrdId);
    }

    /// T-0286 — Records that an order took a confirmed replace's terms (the context has already
    /// taken them): in the context log, for a restart, and in the session journal, for the spare.
    ///
    /// @param ctx the order's context
    public void replaced(final MutableOrderContext ctx) {
        if (logWriter != null) {
            logWriter.appendReplace(ctx);
        }
        journal.onReplaced(ctx);
    }

    /// T-0389 — Records in the context log the order's fill state as the start-up rebuild left it,
    /// as of a journal position, so the next start need not read the journal before it.
    ///
    /// @param ctx the order's context
    /// @param asOf the journal position the rebuild read up to
    public void fillStateRebuilt(final MutableOrderContext ctx, final long asOf) {
        if (logWriter != null) {
            logWriter.appendFillState(ctx, asOf);
        }
        ctx.fillStateRecorded(asOf);
    }

    /// T-0286: a spare gives its copy of an order the terms its active's confirmed replace gave
    /// it, without recording them again.
    ///
    /// @param replica a context carrying the order's new terms
    public void replacedReplica(final MutableOrderContext replica) {
        replacedDirect(replica);
    }

    // -------------------------------------------------------------------------
    // Package-private replay helpers — called by OrderContextLogWriter.replayInto()
    // to bypass the log writer during replay.
    // -------------------------------------------------------------------------

    void putDirect(final MutableOrderContext ctx) {
        byOrderId.put(ctx.orderId(), ctx);
        if (ctx.clOrdId() != null && !ctx.clOrdId().isEmpty()) {
            clOrdIdIndex.put(ctx.clOrdId(), ctx.orderId());
        }
        indexCinb(ctx);
    }

    /// T-0286: the order takes the recorded terms; its leaves become `OrderQty` less `CumQty`.
    void replacedDirect(final MutableOrderContext recorded) {
        MutableOrderContext existing = byOrderId.get(recorded.orderId());
        if (existing == null) {
            return;
        }
        existing.applyTerms(recorded.terms());
        existing.restateLeaves();
    }

    /// T-0389: the order takes its recorded fill state; ignored for an order no longer held.
    void fillStateDirect(final long orderId, final long cum, final long notionalHi, final long notionalLo,
                         final long leaves, final char closed, final long asOf) {
        MutableOrderContext existing = byOrderId.get(orderId);
        if (existing != null) {
            existing.restoreFillState(cum, notionalHi, notionalLo, leaves, closed, asOf);
        }
    }

    /// T-0378: the order takes its recorded request; ignored for an order no longer held.
    void requestDirect(final long orderId, final MutableOrderContext.PendingRequest request) {
        MutableOrderContext existing = byOrderId.get(orderId);
        if (existing != null) {
            existing.restoreRequest(request);
            reserve(existing);
            indexCinb(existing);
        }
    }

    /// T-0378: the order's recorded request ends, if it is the one named; a refused one is undone.
    void requestEndedDirect(final long orderId, final String requestClOrdId, final boolean refused) {
        MutableOrderContext existing = byOrderId.get(orderId);
        if (existing != null && existing.endRequest(requestClOrdId, refused) && refused) {
            indexCinb(existing);
        }
        release(orderId);
    }

    void removeDirect(final long orderId) {
        MutableOrderContext ctx = byOrderId.remove(orderId);
        if (ctx != null && ctx.clOrdId() != null) {
            clOrdIdIndex.remove(ctx.clOrdId(), orderId);
        }
        release(orderId);
        forgetRefused(ctx);
        forgetCinb(ctx);
    }

    /// T-0346: an order that carries CINB goes in its instrument's CINB index; an order put again
    /// under the same orderId replaces its earlier context there, as in [#byOrderId].
    private void indexCinb(final MutableOrderContext ctx) {
        if ((ctx.execInst() & ExecInstFlags.CINB) != 0) {
            cinbOrders(ctx.instrumentId()).put(ctx.orderId(), ctx);
        } else {
            // put again without CINB (a replica, a replay): not a CINB order any longer
            Map<Long, MutableOrderContext> cinb = cinbByInstrument.get(ctx.instrumentId());
            if (cinb != null) {
                cinb.remove(ctx.orderId());
            }
        }
    }

    /// T-0346: the instrument's CINB orders, its map made (once) if it has none yet.
    private Map<Long, MutableOrderContext> cinbOrders(final int instrumentId) {
        Map<Long, MutableOrderContext> cinb = cinbByInstrument.get(instrumentId);
        if (cinb != null) {
            return cinb;
        }
        synchronized (cinbLock) {
            Int2ObjectHashMap<Map<Long, MutableOrderContext>> current = cinbByInstrument;
            cinb = current.get(instrumentId);
            if (cinb == null) {
                Int2ObjectHashMap<Map<Long, MutableOrderContext>> next =
                        new Int2ObjectHashMap<>(Math.max(8, current.size() * 2), 0.6f);
                next.putAll(current);
                cinb = new ConcurrentHashMap<>();
                next.put(instrumentId, cinb);
                cinbByInstrument = next;
            }
            return cinb;
        }
    }

    /// T-0346: a removed order leaves the CINB index.
    private void forgetCinb(final @Nullable MutableOrderContext ctx) {
        if (ctx == null) {
            return;
        }
        Map<Long, MutableOrderContext> cinb = cinbByInstrument.get(ctx.instrumentId());
        if (cinb != null) {
            cinb.remove(ctx.orderId(), ctx);
        }
    }

    /// T-0274: a removed order's refused request's `ClOrdID` goes with it.
    private void forgetRefused(final @Nullable MutableOrderContext ctx) {
        if (ctx == null) {
            return;
        }
        String refused = ctx.refusedClOrdId();
        if (refused != null) {
            clOrdIdIndex.remove(refused, ctx.orderId());
        }
    }

    void updateClOrdIdDirect(final long orderId, final String newClOrdId) {
        MutableOrderContext existing = byOrderId.get(orderId);
        if (existing == null) {
            return;
        }
        rename(existing, newClOrdId, false);
    }

    /// T-0271: closed orders, oldest first: order id, close time and (once the context is gone)
    /// `ClOrdID`, in arrays that grow as needed and are reused. Guarded by the `closing` lock.
    private static final class ClosedRing {
        private long[] orderIds = new long[1024];
        private long[] times = new long[1024];
        private @Nullable String[] clOrdIds = new String[1024];
        private int head;
        private int size;

        void add(final long orderId, final @Nullable String clOrdId, final long time) {
            if (size == orderIds.length) {
                grow();
            }
            int at = (head + size) % orderIds.length;
            orderIds[at] = orderId;
            times[at] = time;
            clOrdIds[at] = clOrdId;
            size++;
        }

        boolean isEmpty() {
            return size == 0;
        }

        int size() {
            return size;
        }

        long oldestOrderId() {
            return orderIds[head];
        }

        long oldestTime() {
            return times[head];
        }

        @Nullable String oldestClOrdId() {
            return clOrdIds[head];
        }

        void removeOldest() {
            clOrdIds[head] = null;
            head = (head + 1) % orderIds.length;
            size--;
        }

        void clear() {
            Arrays.fill(clOrdIds, null);
            head = 0;
            size = 0;
        }

        private void grow() {
            int n = orderIds.length * 2;
            long[] ids = new long[n];
            long[] ts = new long[n];
            @Nullable String[] cl = new @Nullable String[n];
            for (int i = 0; i < size; i++) {
                int from = (head + i) % orderIds.length;
                ids[i] = orderIds[from];
                ts[i] = times[from];
                cl[i] = clOrdIds[from];
            }
            orderIds = ids;
            times = ts;
            clOrdIds = cl;
            head = 0;
        }
    }
}
