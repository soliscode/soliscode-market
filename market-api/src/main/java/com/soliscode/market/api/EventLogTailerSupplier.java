package com.soliscode.market.api;

/// Supplier of an `EventLogTailer`. Implemented in `market-app` to isolate
/// the Chronicle Queue compile dependency from consumer modules.
///
/// Thread safety: implementations must be safe for one-time call from the
/// recovery thread.
@FunctionalInterface
public interface EventLogTailerSupplier {

    /// Opens a tailer at the given position in the event log.
    ///
    /// @param position the log position to start reading from
    /// @return the opened tailer
    EventLogTailer openAt(long position);
}
