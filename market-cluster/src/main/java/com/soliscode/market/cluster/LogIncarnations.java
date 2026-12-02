/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.Arrays;

import com.soliscode.market.matching.SnapshotBuffer;

/// T-0511 (ADR 054) — the incarnations of one shard's log, oldest first: the one a client proposed
/// when the log was new, and one for each fork of a restored log.
///
/// A log incarnation is a random 64-bit number, never 0 or -1 ([#isValid]). It is part of the identity of every output
/// record, `(incarnation, shard, command number, count)`, so a log that is emptied or restored
/// never gives an identity again. Each entry of the list has the first command number that belongs
/// to it and, for a fork, two log positions: where the fork entry ends, and the restore boundary
/// that the fork named (where the last entry of the restored log that wrote output ends).
///
/// Part of the replicated, snapshotted state of the service; bounded by the number of forks.
///
/// Thread safety: the service thread only.
final class LogIncarnations {

    /// The bits of an incarnation that an `ExecID` holds: two incarnations of one shard must differ
    /// in them.
    static final long EXEC_ID_MASK = (1L << 60) - 1;

    private static final int FIELDS = 5;
    private static final int NUMBER = 0;
    private static final int FIRST_COMMAND = 1;
    private static final int FORK_POSITION = 2;
    private static final int BOUNDARY = 3;
    private static final int RECORD = 4;

    private long[] entries = new long[FIELDS * 4];
    private int size;

    /// Whether the log has no incarnation yet.
    ///
    /// @return whether none was set
    boolean isEmpty() {
        return size == 0;
    }

    /// How many incarnations the log has had.
    ///
    /// @return the count
    int size() {
        return size;
    }

    /// The incarnation the log is in.
    ///
    /// @return the incarnation, 0 before any
    long current() {
        return size == 0 ? 0L : entries[(size - 1) * FIELDS + NUMBER];
    }

    /// Whether a proposed incarnation could be taken for one of the list's in an `ExecID`.
    ///
    /// @param incarnation the proposed incarnation
    /// @return whether its low 60 bits are those of an incarnation of this log
    boolean clashes(final long incarnation) {
        for (int i = 0; i < size; i++) {
            if (((entries[i * FIELDS + NUMBER] ^ incarnation) & EXEC_ID_MASK) == 0L) {
                return true;
            }
        }
        return false;
    }

    /// Whether a number may be a log incarnation: any but 0, which means "none" (and is the "none" of
    /// SBE market data's field), and -1, all bits set, which is the null value of FIXP's optional
    /// 64-bit field: a trade of such a log would read as having no incarnation there.
    ///
    /// @param incarnation a proposed incarnation
    /// @return whether it may be one
    static boolean isValid(final long incarnation) {
        return incarnation != 0L && incarnation != -1L;
    }

    /// Adds an incarnation: the log's first, or a fork's.
    ///
    /// @param incarnation the incarnation, not 0
    /// @param firstCommand the first command number that belongs to it
    /// @param forkPosition where the fork entry ends in the log, 0 for the log's first
    /// @param boundary the restore boundary the fork named, 0 for the log's first
    /// @param record the number of the output record that says so (T-0533): the incarnation's first
    void add(final long incarnation, final long firstCommand, final long forkPosition, final long boundary,
            final long record) {
        if (!isValid(incarnation)) {
            throw new IllegalArgumentException("a log incarnation is never 0 or -1");
        }
        if ((size + 1) * FIELDS > entries.length) {
            entries = Arrays.copyOf(entries, entries.length * 2);
        }
        int at = size * FIELDS;
        entries[at + NUMBER] = incarnation;
        entries[at + FIRST_COMMAND] = firstCommand;
        entries[at + FORK_POSITION] = forkPosition;
        entries[at + BOUNDARY] = boundary;
        entries[at + RECORD] = record;
        size++;
    }

    /// The log's first incarnation, which a fork never changes (T-0533: it names the log, and the
    /// recording of its output).
    ///
    /// @return the incarnation, 0 before any
    long first() {
        return size == 0 ? 0L : entries[NUMBER];
    }

    /// T-0533: the number of the record of the fork that ended an incarnation. In a recording that
    /// this log made, every record numbered so or higher is of a later incarnation.
    ///
    /// @param incarnation an incarnation
    /// @return the fork's record number; -1 if the log has not forked from `incarnation`, or has
    ///         never had it
    long forkRecordAfter(final long incarnation) {
        for (int i = 0; i + 1 < size; i++) {
            if (entries[i * FIELDS + NUMBER] == incarnation) {
                return entries[(i + 1) * FIELDS + RECORD];
            }
        }
        return -1L;
    }

    /// The incarnation before the current one.
    ///
    /// @return the parent, 0 if the log was never forked
    long parent() {
        return size < 2 ? 0L : entries[(size - 2) * FIELDS + NUMBER];
    }

    /// The restore boundary of the current incarnation's fork.
    ///
    /// @return the log position, 0 if the log was never forked
    long boundary() {
        return size == 0 ? 0L : entries[(size - 1) * FIELDS + BOUNDARY];
    }

    /// Writes the list.
    ///
    /// @param out the snapshot buffer
    void write(final SnapshotBuffer out) {
        out.putInt(size);
        for (int i = 0; i < size * FIELDS; i++) {
            out.putLong(entries[i]);
        }
    }

    /// Reads a list written by [#write], replacing the current one.
    ///
    /// @param in the snapshot buffer
    void read(final SnapshotBuffer in) {
        int count = in.getInt();
        entries = new long[Math.max(4, count) * FIELDS];
        size = count;
        for (int i = 0; i < count * FIELDS; i++) {
            entries[i] = in.getLong();
        }
    }
}
