/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Called by `InstrumentProcessor` before each command is executed in
/// Topology B/C to persist the command to the sequencer log for recovery.
@FunctionalInterface
public interface MatchingCommandLogger {

    /// Logs a command with its assigned sequence number before execution.
    ///
    /// @param seqNo   the sequence number that will be used by `processCommand`
    /// @param command the matching command about to be executed
    void log(long seqNo, MatchingCommand command);
}
