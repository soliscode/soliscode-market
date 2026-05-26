package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jctools.queues.MpscArrayQueue;

import uk.co.real_logic.artio.session.Session;

/// Routes paired trade records to all active drop copy sessions for each relevant firm.
///
/// Thread model: `.fanOut` is called from session threads (T1); `.register` and
/// `.unregister` are called from the Artio acceptor thread. Multiple session threads may offer
/// to the same DC session's MPSC queue concurrently — hence each `DropCopySessionState` uses
/// `MpscArrayQueue`.
///
/// T-0129 slice 4c2g — migrated from QFJ `SessionID` + `quickfix.Message`
/// queues to Artio `Session` + [DropCopyTradeRecord] queues. The
/// consumer thread builds the `TradeCaptureReportEncoder` from the
/// record before calling `Session.trySend`.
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

    /// Called from `ArtioMarketAcceptor.onSessionAcquired` when a
    /// DROP_COPY session connects.
    ///
    /// @param session the live Artio session
    /// @param firmId the firm identifier for the connecting session
    public void register(final Session session, final int firmId) {
        MpscArrayQueue<DropCopyTradeRecord> queue = new MpscArrayQueue<>(queueCapacity);
        DropCopySessionState state = new DropCopySessionState(session, firmId, queue);
        allSessions.add(state);
        firmIndex.computeIfAbsent(firmId, k -> new CopyOnWriteArrayList<>()).add(state);
    }

    /// Called from `ArtioMarketAcceptor.onSessionDisconnected` when a
    /// DROP_COPY session disconnects.
    ///
    /// @param session the Artio session being removed
    /// @param firmId the firm identifier for the disconnecting session
    public void unregister(final Session session, final int firmId) {
        CopyOnWriteArrayList<DropCopySessionState> firmSessions = firmIndex.get(firmId);
        if (firmSessions != null) {
            firmSessions.removeIf(s -> s.session() == session);
        }
        allSessions.removeIf(s -> s.session() == session);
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
        deliverToFirm(record.aggressorFirmId(), record);
        if (record.passiveFirmId() != record.aggressorFirmId() && record.passiveFirmId() > 0) {
            deliverToFirm(record.passiveFirmId(), record);
        }
    }

    /// Returns the list of all registered DC sessions for `DropCopyConsumerThread`.
    ///
    /// @return all registered drop copy session states
    public CopyOnWriteArrayList<DropCopySessionState> allSessions() {
        return allSessions;
    }

    // --- private helpers ---

    private void deliverToFirm(final int firmId, final DropCopyTradeRecord record) {
        CopyOnWriteArrayList<DropCopySessionState> firmSessions = firmIndex.get(firmId);
        if (firmSessions == null) {
            return;
        }
        for (DropCopySessionState dc : firmSessions) {
            dc.queue().offer(record);
        }
    }
}
