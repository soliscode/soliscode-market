/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

/// T-0520: a reader of client blocks ([ClientBlockReader]) refused an entry of a shard's log. The
/// message names the entry: the shard, the log position, and the identity of the output record
/// that pointed at it.
public final class ClientBlockException extends IllegalStateException {

    /// The serial version.
    private static final long serialVersionUID = 1L;

    /// Why the entry was refused.
    private final Reason reason;

    /// Why an entry was refused.
    public enum Reason {
        /// The block is of a version that this release does not read.
        UNKNOWN_VERSION,
        /// The block is of a type that this release does not read.
        UNKNOWN_TYPE,
        /// The entry is of another format version of the cluster's protocol.
        OTHER_FORMAT,
        /// The block's length disagrees with its entry's.
        BAD_LENGTH,
        /// T-0584: a fixed field of the block holds a value that no gateway writes.
        BAD_VALUE,
        /// No entry of the log ends at the record's position.
        NOT_AN_ENTRY,
        /// The record's position is before the start of the log that the member has kept.
        BEFORE_KEPT_LOG,
        /// T-0539: a new order's entry has no client block. No process of this release sends one,
        /// and a reader cannot tell it from an order whose block was lost.
        NO_BLOCK
    }

    /// Creates the exception.
    ///
    /// @param reasonArg why the entry was refused
    /// @param message what was found, naming the entry
    public ClientBlockException(final Reason reasonArg, final String message) {
        super(message);
        this.reason = reasonArg;
    }

    /// Why the entry was refused.
    ///
    /// @return the reason
    public Reason reason() {
        return reason;
    }
}
