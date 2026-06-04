package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jctools.queues.MpscArrayQueue;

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

    /// Creates a dispatcher with the given per-session queue capacity.
    ///
    /// @param queueCapacityArg per-session MPSC queue capacity
    ///                      (`market.drop-copy.queue-size`, default 4096)
    public DropCopyDispatcher(final int queueCapacityArg) {
        this.queueCapacity = queueCapacityArg;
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
    public void register(final String compositeKey, final Session session, final int firmId) {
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
        DropCopySessionState state = new DropCopySessionState(session, firmId, queue);
        byCompositeKey.put(compositeKey, state);
        allSessions.add(state);
        firmIndex.computeIfAbsent(firmId, k -> new CopyOnWriteArrayList<>()).add(state);
    }

    /// Marks the subscription for the given key disconnected after a transient
    /// TCP drop. The subscription and its queue are RETAINED so fan-out keeps
    /// buffering; the consumer stops sending until the client reconnects and
    /// [#register] rebinds. Called from `ArtioMarketAcceptor.onDisconnect` on
    /// `REMOTE_DISCONNECT`-class reasons.
    ///
    /// @param compositeKey the `"FIX.4.4:SENDER->TARGET"` string key
    public void markDisconnected(final String compositeKey) {
        DropCopySessionState state = byCompositeKey.get(compositeKey);
        if (state != null) {
            state.unbind();
        }
    }

    /// Permanently removes the subscription for the given key (clean logout,
    /// engine/library shutdown, or auth failure). Any buffered reports are
    /// discarded. Called from `ArtioMarketAcceptor.onDisconnect`.
    ///
    /// @param compositeKey the `"FIX.4.4:SENDER->TARGET"` string key
    public void remove(final String compositeKey) {
        DropCopySessionState state = byCompositeKey.remove(compositeKey);
        if (state != null) {
            removeState(state);
        }
    }

    /// Clears every subscription and buffered report. Used by
    /// `TestResetService.resetAll` so drop-copy state does not leak across
    /// system-test methods sharing one Spring context.
    public void reset() {
        byCompositeKey.clear();
        firmIndex.clear();
        allSessions.clear();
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
        for (DropCopySessionState dc : firmSessions) {
            dc.queue().offer(record);
        }
    }
}
