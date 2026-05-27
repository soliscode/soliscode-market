package com.soliscode.market.session;

import org.jctools.queues.MpscArrayQueue;

import uk.co.real_logic.artio.session.Session;

/// Mutable holder for one drop-copy subscription.
///
/// The `queue` is an MPSC queue because multiple session threads (one per
/// order-entry FIX session) may call `DropCopyDispatcher.fanOut`
/// concurrently for the same drop-copy session; a single
/// `DropCopyConsumerThread` drains it.
///
/// **Rebindable session / retain-through-reconnect (T-0129 slice 4c2m).**
/// Drop-copy clients reconnect with preserved sequence numbers after a
/// transient TCP drop (AC-DC-06). To replay the `TradeCaptureReport`s for
/// trades that happened while the client was offline, the subscription —
/// and crucially its `queue` — must survive the disconnect: records keep
/// accumulating and flush once the client is back. So this is no longer an
/// immutable record:
///   - [#session] is `volatile` and swapped via [#bind] when the same
///     composite key reconnects on a fresh Artio `Session` object (Artio may
///     recycle `Session` instances, so the stale reference must never be
///     used).
///   - [#connected] gates the consumer: while `false` the consumer leaves
///     records queued rather than calling `trySend` on a disconnected (or
///     recycled) session.
///
/// `firmId` and `queue` are final; only the session binding and the
/// connected flag mutate.
public final class DropCopySessionState {

    private volatile Session session;
    private volatile boolean connected;
    private final int firmId;
    private final MpscArrayQueue<DropCopyTradeRecord> queue;

    /// Creates a connected subscription bound to the given live session.
    ///
    /// @param sessionArg the live Artio session this DC subscriber is bound to
    /// @param firmIdArg the configured firm this session subscribes to
    /// @param queueArg MPSC queue of paired trade records: many producers,
    ///        one consumer
    public DropCopySessionState(
            final Session sessionArg,
            final int firmIdArg,
            final MpscArrayQueue<DropCopyTradeRecord> queueArg) {
        this.session = sessionArg;
        this.connected = true;
        this.firmId = firmIdArg;
        this.queue = queueArg;
    }

    /// @return the currently bound Artio session (only valid to send on when
    ///         [#connected] is `true`)
    public Session session() {
        return session;
    }

    /// @return the firm this subscription belongs to
    public int firmId() {
        return firmId;
    }

    /// @return the pending-report queue (preserved across reconnects)
    public MpscArrayQueue<DropCopyTradeRecord> queue() {
        return queue;
    }

    /// @return `true` when the bound session is live and sendable
    public boolean connected() {
        return connected;
    }

    /// Rebinds to a freshly-acquired live session (reconnect) and marks the
    /// subscription connected. The queue is intentionally left intact so
    /// reports buffered while offline are delivered on the new connection.
    ///
    /// @param sessionArg the new live Artio session
    public void bind(final Session sessionArg) {
        this.session = sessionArg;
        this.connected = true;
    }

    /// Marks the subscription disconnected after a transient drop. The queue
    /// is retained; the consumer stops sending until [#bind] runs again.
    public void unbind() {
        this.connected = false;
    }
}
