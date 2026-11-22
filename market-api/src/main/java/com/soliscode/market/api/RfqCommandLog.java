/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// ADR 048 (T-0306): the RFQ command log. The RFQ engine numbers each command it takes, gap-free
/// from 1, and appends it here with the venue time before applying it, so the log is the record of
/// every input RFQ acted on. Topology B/C keep it in a Chronicle queue; Topology A keeps none
/// ([#NONE]).
public interface RfqCommandLog {

    /// No log: commands are numbered in memory only (Topology A).
    RfqCommandLog NONE = new RfqCommandLog() {
        @Override
        public void append(final long seqNo, final long timestampMs, final RfqCommand command) {
            // nothing kept
        }

        @Override
        public long lastSeqNo() {
            return 0L;
        }
    };

    /// Appends a command.
    ///
    /// @param seqNo its number
    /// @param timestampMs the venue time it was taken at (epoch ms)
    /// @param command the command
    void append(long seqNo, long timestampMs, RfqCommand command);

    /// The number of the last command logged, at start-up.
    ///
    /// @return the number, or 0 if the log is empty
    long lastSeqNo();

    /// T-0309: the venue time of the last command logged, at start-up; the end time of a partial
    /// best-execution record the start-up journals for an RFQ that a crash left without one.
    ///
    /// @return the time (epoch ms), or 0 if the log is empty or keeps nothing
    default long lastTimestampMs() {
        return 0L;
    }

    /// T-0307 (ADR 049): reads the log from its start, in order, at start-up (the lone-leg repair),
    /// until the visitor returns `false`. A log that keeps nothing reads nothing.
    ///
    /// @param visitor told each command with its number; returns whether to go on
    default void scan(final Visitor visitor) {
        // nothing kept
    }

    /// A reader of logged commands.
    @FunctionalInterface
    interface Visitor {
        /// Called with each logged command.
        ///
        /// @param seqNo the command's number
        /// @param command the command
        /// @return `true` to read on
        boolean visit(long seqNo, RfqCommand command);
    }
}
