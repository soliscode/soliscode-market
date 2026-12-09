/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.RfqCommand;

/// T-0617 (ADR 067, section 7): where an engine run outside a cluster records each command it numbers, before it
/// applies it: the tests' replay machinery (ADR 065), which replays what was recorded ([RfqCommandSource]). No
/// deployment records commands: Topology A keeps nothing, and on RFQ's cluster the cluster's log is RFQ's.
interface RfqCommandRecorder {

    /// Records nothing.
    RfqCommandRecorder NONE = new RfqCommandRecorder() {
        @Override
        public void append(final long seqNo, final long timestampMs, final RfqCommand command) {
            // nothing kept
        }

        @Override
        public long lastSeqNo() {
            return 0L;
        }
    };

    /// Records a command.
    ///
    /// @param seqNo its number
    /// @param timestampMs the venue time it was taken at (epoch ms)
    /// @param command the command
    void append(long seqNo, long timestampMs, RfqCommand command);

    /// The number of the last command recorded, when the recorder is set.
    ///
    /// @return the number, or 0 if none
    long lastSeqNo();
}
