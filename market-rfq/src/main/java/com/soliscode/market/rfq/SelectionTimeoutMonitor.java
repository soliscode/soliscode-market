/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

/// The venue's selection timeout (Feature 011 Rule TE-8): how long a requester has to choose a quote once
/// they are presented.
///
/// ADR 065 (T-0310): the deadline is a function of logged values, the arming command's logged time
/// (`nowMs`) and the timeout the RFQ opened under; the monitor reads no clock and arms nothing: the RFQ
/// holds the deadline with its selection generation, and the engine arms it (none while a start replays).
///
/// Thread safety: called from the RFQ consumer thread only.
public class SelectionTimeoutMonitor {

    private long selectionTimeoutMs;

    /// Creates the monitor.
    ///
    /// @param selectionTimeoutSeconds the venue's selection timeout, seconds (0 disables)
    public SelectionTimeoutMonitor(final int selectionTimeoutSeconds) {
        setTimeoutSeconds(selectionTimeoutSeconds);
    }

    /// ADR 065: sets the venue's selection timeout for the run (the start command's).
    ///
    /// @param seconds the timeout, seconds (0 disables)
    public void setTimeoutSeconds(final int seconds) {
        this.selectionTimeoutMs = Math.max(0, seconds) * 1000L;
    }

    /// Whether the venue arms a selection timeout.
    ///
    /// @return `true` when the timeout is above 0
    public boolean isEnabled() {
        return selectionTimeoutMs > 0;
    }

    /// The venue's selection timeout, milliseconds; 0 when none.
    ///
    /// @return the timeout
    public long timeoutMs() {
        return selectionTimeoutMs;
    }

    /// The deadline of a selection timer armed at `nowMs` for `timeoutMs`; 0 when `timeoutMs` arms none.
    ///
    /// @param nowMs the arming command's logged time, epoch ms
    /// @param timeoutMs the timeout, ms
    /// @return the deadline, or 0
    public static long deadline(final long nowMs, final long timeoutMs) {
        return timeoutMs > 0 ? nowMs + timeoutMs : 0L;
    }
}
