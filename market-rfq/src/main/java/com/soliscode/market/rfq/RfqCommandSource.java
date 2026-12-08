/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// ADR 065 (T-0310, section 5): the RFQ command log read from its start, for a start's replay: each
/// command with its number and the time it was logged at.
@FunctionalInterface
public interface RfqCommandSource {

    /// No command logged (Topology A, or a first start).
    RfqCommandSource EMPTY = entry -> { };

    /// Calls `entry` with every logged command, in log order.
    ///
    /// @param entry called with each command
    void forEach(Entry entry);

    /// One logged command.
    @FunctionalInterface
    interface Entry {
        /// A logged command.
        ///
        /// @param seqNo its number in the log
        /// @param timeMs the venue time logged with it, epoch milliseconds
        /// @param command the command
        void accept(long seqNo, long timeMs, RfqCommand command);
    }
}
