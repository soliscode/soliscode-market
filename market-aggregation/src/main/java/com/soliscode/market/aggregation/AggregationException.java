/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

/// T-0539 (ADR 055) — a replica cannot go on: what it read cannot be applied with certainty, or a
/// checkpoint is refused. The replica stops reading every shard; it never guesses.
public final class AggregationException extends IllegalStateException {

    /// The serial version.
    private static final long serialVersionUID = 1L;

    /// Why the replica stops.
    private final Reason reason;

    /// Why a replica stops.
    public enum Reason {
        /// A report names an order id that two open records of one shard have.
        AMBIGUOUS_ORDER,
        /// A checkpoint's mark, version, length or checksum is wrong.
        CHECKPOINT_REFUSED,
        /// A checkpoint does not fit the replica's settings (it has more shards).
        CHECKPOINT_MISFIT,
        /// A record of the output could not be read as this release writes it.
        BAD_RECORD
    }

    /// Creates the exception.
    ///
    /// @param reasonArg why the replica stops
    /// @param message what was found
    public AggregationException(final Reason reasonArg, final String message) {
        super(message);
        this.reason = reasonArg;
    }

    /// Why the replica stops.
    ///
    /// @return the reason
    public Reason reason() {
        return reason;
    }
}
