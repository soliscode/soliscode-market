/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Per-instrument event subscription channel.
///
/// Implemented by `market-matching` (via the per-`InstrumentProcessor`
/// event-log path planned in F-036's design phase); consumed by the
/// orchestrator's `InstrumentMigrator` during the SUBSCRIBE / CATCH_UP
/// phases of ADR-028's live-migration protocol.
///
/// **Hot-path neutrality rule** (ADR-028 §"Subscribe-channel hot-path
/// neutrality rule"):
///
/// > The matching thread writes its events to its primary event log
/// > (Chronicle Queue / Aeron) as it does today — unchanged hot path.
/// > A **separate subscribe-forwarder thread** tails the primary event
/// > log filtered by instrument-id and republishes matching events for
/// > the migrating instrument(s) to the subscribe channel. The
/// > forwarder is decoupled from the matching thread. If the forwarder
/// > lags beyond a configured threshold, the **migration is aborted**.
/// > The matching thread is never blocked.
///
/// Implementations must guarantee this discipline. The
/// `lagEventsFromHead()` method exists specifically so the orchestrator
/// can monitor forwarder lag and abort the migration before it can
/// back-pressure matching.
public interface InstrumentEventStream extends AutoCloseable {

    /// Begins forwarding `instrumentId`'s events to the target shard's
    /// inbound queue. Returns a subscription handle. Implementations
    /// must spin up the forwarder thread asynchronously — this call
    /// must not block until forwarding is "complete" (it never is —
    /// forwarding continues until cut-over or cancellation).
    ///
    /// @param instrumentId the instrument whose events to forward
    /// @param consumer      receives each forwarded event on the
    ///   subscribe-forwarder thread
    /// @return a handle for monitoring and cancelling the subscription
    Subscription subscribe(int instrumentId, EventConsumer consumer);

    /// Cancels every subscription this stream owns and releases
    /// underlying resources.
    @Override
    void close();

    /// A single subscription returned from [#subscribe].
    interface Subscription extends AutoCloseable {

        /// Returns the seq-num of the most recently *applied* event at
        /// the consumer. Used by the orchestrator to monitor catch-up
        /// progress during the CATCH_UP phase.
        ///
        /// @return the seq-num of the most recently applied event
        long appliedSeqNum();

        /// Returns the lag (in events) between the forwarder's head
        /// and the matching primary's `lastAcceptedSeqNum` for this
        /// instrument. The orchestrator aborts the migration if this
        /// exceeds the configured threshold per the hot-path neutrality
        /// rule.
        ///
        /// @return the number of events the forwarder lags behind the
        ///   matching primary's head for this instrument
        long lagEventsFromHead();

        /// Cancels this subscription. Idempotent.
        @Override
        void close();
    }

    /// Consumer the target shard provides to receive forwarded events.
    @FunctionalInterface
    interface EventConsumer {
        /// Invoked on the subscribe-forwarder thread for each event.
        /// Implementations should hand off to the target shard's
        /// inbound queue and return — they must not perform synchronous
        /// I/O or matching work on the forwarder thread.
        ///
        /// @param instrumentId the instrument the event belongs to
        /// @param seqNum       the event's matching seq-num
        /// @param eventBytes   the opaque encoded event payload
        void onEvent(int instrumentId, long seqNum, byte[] eventBytes);
    }
}
