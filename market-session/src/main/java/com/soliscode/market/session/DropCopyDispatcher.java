/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import org.jctools.queues.MpscArrayQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import uk.co.real_logic.artio.session.Session;

/// Routes paired trade records to all active drop copy sessions for each relevant firm.
///
/// Thread model: `.fanOut` is called from session threads (T1); `.register`,
/// `.markDisconnected`, `.remove` and `.reset` are called from the Artio
/// acceptor thread. Multiple session threads may offer to the same DC
/// session's MPSC queue concurrently — hence each `DropCopySessionState`
/// uses `MpscArrayQueue`.
///
/// T-0129 slice 4c2g — migrated from QFJ `SessionID` + `QuickFIX/J Message`
/// queues to Artio `Session` + [DropCopyTradeRecord] queues. The consumer
/// thread builds the `TradeCaptureReportEncoder` from the record before
/// calling `Session.trySend`.
///
/// T-0129 slice 4c2m — subscriptions are now keyed on the composite-key
/// string (`"FIX.4.4:SENDER->TARGET"`), not the Artio `Session.id()`, because
/// drop-copy sessions run on a separate Artio engine whose id space overlaps
/// order-entry's. [#register] rebinds an existing subscription on reconnect
/// (preserving its queue so reports buffered while offline are replayed),
/// [#markDisconnected] retains it through a transient drop, and [#remove]
/// tears it down on a clean logout or shutdown.
public final class DropCopyDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyDispatcher.class);
    private static final long DROP_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final int queueCapacity;

    /// firmId -> list of subscriptions for that firm (drained for fan-out).
    private final ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>> firmIndex
            = new ConcurrentHashMap<>();

    /// All subscriptions — iterated by `DropCopyConsumerThread`.
    private final CopyOnWriteArrayList<DropCopySessionState> allSessions
            = new CopyOnWriteArrayList<>();

    /// Composite-key string -> subscription, for reconnect rebinding and
    /// targeted removal.
    private final ConcurrentHashMap<String, DropCopySessionState> byCompositeKey
            = new ConcurrentHashMap<>();

    /// T-0307 (Feature 017 Rule DC-7): the configured drop-copy sessions, by composite key, with
    /// their firm. Each has a subscription from start-up, kept through logouts and the test reset.
    private final ConcurrentHashMap<String, Integer> configured = new ConcurrentHashMap<>();
    /// T-0307: whether the configured sessions are held yet ([#awaitConfiguredSessions]); until then
    /// what is fanned out waits in [#early], so a report made at start-up (a poller's catch-up) reaches
    /// the sessions held once they are known.
    private volatile boolean configuredKnown = true;
    private final ArrayList<DropCopyTradeRecord> early = new ArrayList<>();
    private long earlyDropped;

    /// Creates a dispatcher with the given per-session queue capacity.
    ///
    /// @param queueCapacityArg per-session MPSC queue capacity
    ///                      (`market.drop-copy.queue-size`, default 4096)
    public DropCopyDispatcher(final int queueCapacityArg) {
        this.queueCapacity = queueCapacityArg;
    }

    /// T-0307: the composite key of a drop-copy session, as the acceptor builds it at logon. T-0181:
    /// the acceptor takes the `BeginString` from the session; the drop-copy engine has Artio's FIX 4.4
    /// session dictionary alone, so it is `FIX.4.4`, written here.
    ///
    /// @param localCompId the venue's CompID (the session's SenderCompID)
    /// @param remoteCompId the client's CompID
    /// @return `"FIX.4.4:LOCAL->REMOTE"`
    public static String compositeKey(final String localCompId, final String remoteCompId) {
        return "FIX.4.4:" + localCompId + "->" + remoteCompId;
    }

    /// T-0307 (Feature 017 Rule DC-7): holds a subscription for a configured drop-copy session before
    /// it logs on, so reports queue for it until its logon binds the subscription; a logout keeps it.
    /// Called at start-up for every configured `DROP_COPY` session, and for one added at runtime.
    ///
    /// @param compositeKey the session's composite key ([#compositeKey])
    /// @param firmId the session's firm
    public synchronized void hold(final String compositeKey, final int firmId) {
        configured.put(compositeKey, firmId);
        DropCopySessionState existing = byCompositeKey.get(compositeKey);
        if (existing != null && existing.firmId() == firmId) {
            return;
        }
        if (existing != null) {
            removeState(existing);
        }
        addState(compositeKey, new DropCopySessionState(firmId, new MpscArrayQueue<>(queueCapacity)));
    }

    /// T-0307: from now until [#holdConfigured], reports wait for the configured sessions to be held:
    /// called at start-up, before any poller can make one.
    public synchronized void awaitConfiguredSessions() {
        configuredKnown = false;
    }

    /// T-0307 (Feature 017 Rule DC-7): holds every configured drop-copy session, then hands each report
    /// made meanwhile to the sessions of its firms. Called once the configured sessions are known.
    ///
    /// @param sessions each configured session's composite key and firm
    public synchronized void holdConfigured(final Map<String, Integer> sessions) {
        sessions.forEach(this::hold);
        // The reports made meanwhile go first: a report fanned out now waits on this lock until they
        // are queued, so the sessions get them in the order they were made.
        for (final DropCopyTradeRecord record : early) {
            deliver(record);
        }
        early.clear();
        configuredKnown = true;
        if (earlyDropped > 0) {
            LOG.warn("Drop copy: {} report(s) made before the configured sessions were known dropped "
                    + "(more than {} waited)", earlyDropped, queueCapacity);
        }
    }

    /// T-0307: a configured drop-copy session is no longer configured (the membership removed it): its
    /// subscription goes with its queue.
    ///
    /// @param compositeKey the session's composite key
    public synchronized void unhold(final String compositeKey) {
        configured.remove(compositeKey);
        DropCopySessionState state = byCompositeKey.remove(compositeKey);
        if (state != null) {
            removeState(state);
        }
    }

    /// Registers — or, on reconnect, rebinds — the drop-copy subscription for
    /// the given composite key. Called from
    /// `ArtioMarketAcceptor.registerSession` when a DROP_COPY session is
    /// acquired (initial logon) or re-acquired (auto-reconnect after a
    /// transient drop).
    ///
    /// If a subscription already exists for this key it is rebound to the new
    /// live session, **keeping its queue** so reports accumulated while the
    /// client was offline flush on the new connection. Only when no
    /// subscription exists (or the firm changed) is a fresh queue created.
    ///
    /// @param compositeKey the `"FIX.4.4:SENDER->TARGET"` string key
    /// @param session the live Artio session
    /// @param firmId the firm identifier for the connecting session
    public synchronized void register(final String compositeKey, final Session session, final int firmId) {
        // T-0307: a session that logs on is configured: a logout keeps its subscription from now on.
        configured.put(compositeKey, firmId);
        DropCopySessionState existing = byCompositeKey.get(compositeKey);
        if (existing != null && existing.firmId() == firmId) {
            existing.bind(session);
            return;
        }
        if (existing != null) {
            // Firm reassignment (unusual): drop the stale subscription.
            removeState(existing);
        }
        MpscArrayQueue<DropCopyTradeRecord> queue = new MpscArrayQueue<>(queueCapacity);
        addState(compositeKey, new DropCopySessionState(session, firmId, queue));
    }

    private void addState(final String compositeKey, final DropCopySessionState state) {
        byCompositeKey.put(compositeKey, state);
        allSessions.add(state);
        firmIndex.computeIfAbsent(state.firmId(), k -> new CopyOnWriteArrayList<>()).add(state);
    }

    /// Marks the subscription for the given key disconnected after a transient
    /// TCP drop. The subscription and its queue are RETAINED so fan-out keeps
    /// buffering; the consumer stops sending until the client reconnects and
    /// [#register] rebinds. Called from `ArtioMarketAcceptor.onDisconnect` on
    /// `REMOTE_DISCONNECT`-class reasons.
    ///
    /// @param compositeKey the `"FIX.4.4:SENDER->TARGET"` string key
    public synchronized void markDisconnected(final String compositeKey) {
        DropCopySessionState state = byCompositeKey.get(compositeKey);
        if (state != null) {
            state.unbind();
        }
    }

    /// Removes the subscription for the given key (clean logout, engine/library shutdown, or auth
    /// failure). Called from `ArtioMarketAcceptor.onDisconnect`. T-0307 (Feature 017 Rule DC-7): a
    /// configured session's subscription is only unbound, its queue kept, so reports keep queuing
    /// until it logs on again; any other's goes with its buffered reports.
    ///
    /// @param compositeKey the `"FIX.4.4:SENDER->TARGET"` string key
    public synchronized void remove(final String compositeKey) {
        if (configured.containsKey(compositeKey)) {
            markDisconnected(compositeKey);
            return;
        }
        DropCopySessionState state = byCompositeKey.remove(compositeKey);
        if (state != null) {
            removeState(state);
        }
    }

    /// Clears every subscription and buffered report. Used by
    /// `TestResetService.resetAll` so drop-copy state does not leak across
    /// system-test methods sharing one Spring context.
    public synchronized void reset() {
        byCompositeKey.clear();
        firmIndex.clear();
        allSessions.clear();
        // T-0307: the configured sessions are held again, as at start-up.
        configured.forEach(this::hold);
    }

    /// Routes a paired trade record to all active DC sessions for the
    /// given firms. Deduplicates when both firms are the same
    /// (self-trade).
    ///
    /// Non-blocking: uses `MpscArrayQueue.offer()`. Silently drops if
    /// queue is full (metrics tracked separately).
    ///
    /// @param record the paired trade record; carries both firm IDs
    public void fanOut(final DropCopyTradeRecord record) {
        if (!configuredKnown) {
            synchronized (this) {
                if (!configuredKnown) {
                    if (early.size() < queueCapacity) {
                        early.add(record);
                    } else {
                        earlyDropped++;
                    }
                    return;
                }
            }
        }
        deliver(record);
    }

    private void deliver(final DropCopyTradeRecord record) {
        deliverToFirm(record.aggressorFirmId(), record);
        if (record.passiveFirmId() != record.aggressorFirmId() && record.passiveFirmId() > 0) {
            deliverToFirm(record.passiveFirmId(), record);
        }
    }

    /// Returns the list of all subscriptions for `DropCopyConsumerThread`.
    ///
    /// @return all drop copy subscriptions
    public CopyOnWriteArrayList<DropCopySessionState> allSessions() {
        return allSessions;
    }

    // --- private helpers ---

    private void removeState(final DropCopySessionState state) {
        CopyOnWriteArrayList<DropCopySessionState> firmSessions = firmIndex.get(state.firmId());
        if (firmSessions != null) {
            firmSessions.remove(state);
        }
        allSessions.remove(state);
    }

    private void deliverToFirm(final int firmId, final DropCopyTradeRecord record) {
        CopyOnWriteArrayList<DropCopySessionState> firmSessions = firmIndex.get(firmId);
        if (firmSessions == null) {
            return;
        }
        for (final DropCopySessionState dc : firmSessions) {
            if (!dc.queue().offer(record)) {
                // T-0307: a full queue (a session long offline, or slow) drops the report: counted, and
                // logged once a second at most, so the operator sees it.
                long dropped = dc.recordDropped();
                long now = System.nanoTime();
                if (now - dc.lastDropLogNanos() >= DROP_LOG_INTERVAL_NANOS) {
                    dc.lastDropLogNanos(now);
                    LOG.warn("Drop copy: queue of a session of firm {} is full; TradeCaptureReport dropped "
                            + "({} dropped so far)", firmId, dropped);
                }
            }
        }
    }
}
