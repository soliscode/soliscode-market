/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// T-0404 — What the event log's tail says about how far its commands' records go
/// ([EventLogWriter#scanTail]).
///
/// Thread safety: not thread-safe; used during recovery only.
final class TailScan {

    /// What the scan found.
    enum Kind {
        /// Nothing: an empty log, or a record written before T-0404.
        UNKNOWN,
        /// A counted record: [#seqNo] is the last command with records, [#written] how many.
        COUNTED,
        /// A fence: every command up to [#seqNo] has its records.
        FENCE
    }

    private Kind kind = Kind.UNKNOWN;
    private long seqNo;
    private int written;
    private final MatchingEventIdentity last = new MatchingEventIdentity();

    void counted(final long seqNoArg, final int writtenArg) {
        this.kind = Kind.COUNTED;
        this.seqNo = seqNoArg;
        this.written = writtenArg;
    }

    void fence(final long seqNoArg) {
        this.kind = Kind.FENCE;
        this.seqNo = seqNoArg;
    }

    Kind kind() {
        return kind;
    }

    long seqNo() {
        return seqNo;
    }

    int written() {
        return written;
    }

    MatchingEventIdentity last() {
        return last;
    }
}
