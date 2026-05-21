package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Minimal tailer abstraction for reading `MatchingEvent` entries from
/// the event log.
///
/// Implementations include a Chronicle Queue tailer adapter (Topology B),
/// `EventLogRelayTransport` over TCP (Topology C), and test stubs.
///
/// Thread safety: NOT thread-safe. Called from a single consumer thread.
public interface EventLogTailer {

    /// Returns the next event from the log, or `null` if at the tail.
    ///
    /// @return the next matching event, or `null`
    @Nullable MatchingEvent poll();

    /// Returns the current tailer position (for advancing the watermark).
    ///
    /// @return the current log position
    long currentPosition();
}
