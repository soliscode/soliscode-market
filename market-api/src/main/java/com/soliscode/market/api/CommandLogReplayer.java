/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Replays sequenced commands from a durable command log.
///
/// Used by the matching-layer recovery coordinator to replay commands
/// from the last known good position to the current log tail.
///
/// The implementation lives in `market-sequencer`
/// (`SequencerLogReplayer`); this interface lives in `market-api` so
/// that `market-matching` can depend on it without importing the
/// sequencer module.
///
/// Each replayed command is delivered as a `(seqNo, MatchingCommand)`
/// pair via the provided callback. The `MatchingCommand` instance may
/// be a flyweight that is reused across calls -- callers must not
/// retain references.
///
/// Thread safety: NOT thread-safe. Called sequentially on the matching
/// thread during single-threaded recovery startup.
public interface CommandLogReplayer extends AutoCloseable {

    /// Callback for each replayed command.
    @FunctionalInterface
    interface ReplayCallback {

        /// Called for each replayed command.
        ///
        /// @param seqNo the sequence number assigned by the sequencer
        /// @param command the decoded matching command (may be a
        ///     reused flyweight)
        void onCommand(long seqNo, MatchingCommand command);
    }

    /// Replays all commands from `startSeqNo` to the log tail.
    ///
    /// Commands with sequence numbers less than `startSeqNo` are
    /// skipped. The callback is invoked for each command in sequence
    /// order. Returns when the log tail is reached (no live-tailing).
    ///
    /// @param startSeqNo the first sequence number to replay
    ///     (inclusive)
    /// @param callback invoked for each replayed command
    /// @return the number of commands replayed
    long replay(long startSeqNo, ReplayCallback callback);

    /// Closes the underlying log reader and releases resources.
    @Override
    void close();
}
