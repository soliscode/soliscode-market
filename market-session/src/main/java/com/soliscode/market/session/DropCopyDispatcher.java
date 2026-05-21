package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jctools.queues.MpscArrayQueue;

import quickfix.Message;
import quickfix.SessionID;

/// Routes `TradeCaptureReport` messages to all active drop copy sessions for each relevant
/// firm.
///
/// Thread model: `.fanOut` is called from session threads (T1); `.register` and
/// `.unregister` are called from the QFJ acceptor thread. Multiple session threads may offer
/// to the same DC session's MPSC queue concurrently — hence each `DropCopySessionState` uses
/// `MpscArrayQueue`.
public final class DropCopyDispatcher {

    private final int queueCapacity;

    /// firmId -> list of active DC sessions for that firm.
    private final ConcurrentHashMap<Integer, CopyOnWriteArrayList<DropCopySessionState>> firmIndex
            = new ConcurrentHashMap<>();

    /// All registered DC sessions — used by `DropCopyConsumerThread`.
    private final CopyOnWriteArrayList<DropCopySessionState> allSessions
            = new CopyOnWriteArrayList<>();

    /// Creates a dispatcher with the given per-session queue capacity.
    ///
    /// @param queueCapacityArg per-session MPSC queue capacity
    ///                      (`market.drop-copy.queue-size`, default 4096)
    public DropCopyDispatcher(final int queueCapacityArg) {
        this.queueCapacity = queueCapacityArg;
    }

    /// Called from `MarketAcceptor.onLogon()` when a DROP_COPY session connects.
    ///
    /// @param sessionId the QFJ session identity
    /// @param firmId the firm identifier for the connecting session
    public void register(final SessionID sessionId, final int firmId) {
        MpscArrayQueue<Message> queue = new MpscArrayQueue<>(queueCapacity);
        DropCopySessionState state = new DropCopySessionState(sessionId, firmId, queue);
        allSessions.add(state);
        firmIndex.computeIfAbsent(firmId, k -> new CopyOnWriteArrayList<>()).add(state);
    }

    /// Called from `MarketAcceptor.onLogout()` when a DROP_COPY session disconnects.
    ///
    /// @param sessionId the QFJ session identity
    /// @param firmId the firm identifier for the disconnecting session
    public void unregister(final SessionID sessionId, final int firmId) {
        CopyOnWriteArrayList<DropCopySessionState> firmSessions = firmIndex.get(firmId);
        if (firmSessions != null) {
            firmSessions.removeIf(s -> s.sessionId().equals(sessionId));
        }
        allSessions.removeIf(s -> s.sessionId().equals(sessionId));
    }

    /// Routes a `TradeCaptureReport` to all active DC sessions for the given firms.
    /// Deduplicates when both firms are the same (self-trade).
    ///
    /// Non-blocking: uses `MpscArrayQueue.offer()`. Silently drops if queue is full
    /// (metrics tracked separately).
    ///
    /// @param aggressiveFirmId firm of the aggressor side
    /// @param passiveFirmId firm of the passive side; may equal `aggressiveFirmId`
    /// @param tradeCaptureReport the FIX message to deliver
    public void fanOut(final int aggressiveFirmId, final int passiveFirmId, final Message tradeCaptureReport) {
        deliverToFirm(aggressiveFirmId, tradeCaptureReport);
        if (passiveFirmId != aggressiveFirmId && passiveFirmId > 0) {
            deliverToFirm(passiveFirmId, tradeCaptureReport);
        }
    }

    /// Returns the list of all registered DC sessions for `DropCopyConsumerThread`.
    ///
    /// @return all registered drop copy session states
    public CopyOnWriteArrayList<DropCopySessionState> allSessions() {
        return allSessions;
    }

    // --- private helpers ---

    private void deliverToFirm(final int firmId, final Message msg) {
        CopyOnWriteArrayList<DropCopySessionState> firmSessions = firmIndex.get(firmId);
        if (firmSessions == null) {
            return;
        }
        for (DropCopySessionState dc : firmSessions) {
            dc.queue().offer(msg);
        }
    }
}
