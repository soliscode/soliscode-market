/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

/// The venue's reply window for a counter (Feature 011 Rule NEG item 6, T-0357): how long the countered
/// dealer has to answer.
///
/// ADR 065 (T-0310): the deadline is a function of logged values, the counter's logged time (`nowMs`) and
/// the timeout; the monitor reads no clock and arms nothing: the RFQ holds the deadline with its countered
/// quote, and the engine arms it (none while a start replays).
///
/// Thread safety: called from the RFQ consumer thread only.
public class NegotiationTimeoutMonitor {

    private long negotiationTimeoutMs;

    /// Creates the monitor.
    ///
    /// @param negotiationTimeoutSeconds the reply window, seconds (0: the RFQ's selection timeout)
    public NegotiationTimeoutMonitor(final int negotiationTimeoutSeconds) {
        setTimeoutSeconds(negotiationTimeoutSeconds);
    }

    /// ADR 065: sets the reply window for the run (the start command's).
    ///
    /// @param seconds the reply window, seconds
    public void setTimeoutSeconds(final int seconds) {
        this.negotiationTimeoutMs = Math.max(0, seconds) * 1000L;
    }

    /// Whether the venue sets a reply window of its own.
    ///
    /// @return `true` when it is above 0
    public boolean isEnabled() {
        return negotiationTimeoutMs > 0;
    }

    /// The reply window, milliseconds; 0 when none.
    ///
    /// @return the timeout
    public long timeoutMs() {
        return negotiationTimeoutMs;
    }

    /// The deadline of a reply window armed at `nowMs` for `timeoutMs`; 0 when `timeoutMs` arms none.
    ///
    /// @param nowMs the counter's logged time, epoch ms
    /// @param timeoutMs the timeout, ms
    /// @return the deadline, or 0
    public static long deadline(final long nowMs, final long timeoutMs) {
        return timeoutMs > 0 ? nowMs + timeoutMs : 0L;
    }
}
