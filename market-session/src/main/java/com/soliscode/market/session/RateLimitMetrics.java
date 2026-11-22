/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// The rate-limit metrics of Feature 027 Rule RL-9, each per session. `market-app` binds them to
/// the observability pipeline (Feature 010); [#NOOP] records nothing.
///
/// Called from the session layer's poller thread, except [#register] and [#unregister], which
/// run at logon and logout on the same thread.
public interface RateLimitMetrics {

    /// Records nothing.
    RateLimitMetrics NOOP = new RateLimitMetrics() { };

    /// Registers a session's gauges (queue depth, bucket utilization, OTR ratio).
    ///
    /// @param session the session's key
    /// @param context its rate-limit state, read by the gauges
    default void register(final String session, final SessionRateLimitContext context) { }

    /// Removes a session's gauges.
    ///
    /// @param session the session's key
    default void unregister(final String session) { }

    /// Counts a message rejected by the throttle, for any cause (`rate-limit.session.rejected`).
    ///
    /// @param session the session's key
    default void rejected(final String session) { }

    /// Counts a dropped message (`rate-limit.session.dropped`).
    ///
    /// @param session the session's key
    default void dropped(final String session) { }

    /// Counts a message put in the queue (`rate-limit.session.queued`).
    ///
    /// @param session the session's key
    default void queued(final String session) { }

    /// Records the wait of a released message (`rate-limit.session.queue.wait`).
    ///
    /// @param session the session's key
    /// @param waitNanos the time from queueing to release
    default void queueWait(final String session, final long waitNanos) { }

    /// Counts a message rejected because the queue was full or it was too large to queue
    /// (`rate-limit.session.queue.overflow`).
    ///
    /// @param session the session's key
    default void queueOverflow(final String session) { }

    /// Counts a queued message rejected because it waited too long (`rate-limit.session.queue.expired`).
    ///
    /// @param session the session's key
    default void queueExpired(final String session) { }

    /// Counts a queued message discarded or rejected at logout or disconnect
    /// (`rate-limit.session.queue.discarded`).
    ///
    /// @param session the session's key
    /// @param count the number of messages
    default void queueDiscarded(final String session, final int count) { }

    /// Counts a disconnection under Rule RL-18 (`rate-limit.session.disconnected`).
    ///
    /// @param session the session's key
    default void disconnected(final String session) { }

    /// Counts a warning sent (`rate-limit.warning.sent`).
    ///
    /// @param session the session's key
    default void warningSent(final String session) { }

    /// Counts an order-to-trade ratio breach (`rate-limit.otr.breach`).
    ///
    /// @param session the session's key
    default void otrBreach(final String session) { }
}
