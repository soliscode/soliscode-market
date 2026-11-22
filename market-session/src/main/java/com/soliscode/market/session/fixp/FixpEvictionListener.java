/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;

/// Told of each message a [FixpMessageStore] evicts before any connection wrote it: a report the
/// client never got (Feature 042 design §3.4, RTX-4). The store counts it; the listener logs it.
///
/// [#warning] logs the configured session, the number and, for an ExecutionReport, its ExecID,
/// decoded from the message (T-0433); the store also holds the venue's NotApplied messages, of the
/// session schema ([FixpOutboundHeader#isApplication] tells them apart), which have no ExecID.
///
/// Thread safety: called under the FIXP session's lock, from the thread that appends.
@FunctionalInterface
public interface FixpEvictionListener {

    /// A message was evicted unwritten. The bytes are valid only during the call. It must not throw:
    /// the store has counted the eviction and is part way through an append.
    ///
    /// @param label the configured session's name
    /// @param seqNo the message's number
    /// @param buffer holds the message
    /// @param offset where it starts
    /// @param length its length
    void evictedUnsent(String label, long seqNo, DirectBuffer buffer, int offset, int length);

    /// Returns the listener that logs a WARN naming the configured session, the number and, for an
    /// ExecutionReport, its ExecID.
    ///
    /// @return the listener
    static FixpEvictionListener warning() {
        return FixpEvictionWarning.INSTANCE;
    }
}
