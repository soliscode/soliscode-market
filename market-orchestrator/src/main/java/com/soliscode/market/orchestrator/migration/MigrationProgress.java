/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import org.jspecify.annotations.Nullable;

/// ADR 041 (T-0092) — how far the venue has moved an instrument between shards, as the session
/// process's migration agent reports it in etcd, at `<progress prefix><instrumentId>` beside the
/// coordinator's migration records ([#prefixFor]).
///
/// The coordinator's [InstrumentMigrator] drives the phases by writing the migration record; the
/// agent follows them and moves the data from shard to shard, so the coordinator sees the move
/// only through this record.
///
/// @param instrumentId the instrument
/// @param state where the move stands: `COPYING`, `CATCHING_UP`, `CUTTING_OVER`, `ACTIVE`, `FAILED`,
///   `CANCELLED`
/// @param copiedAt the source shard's command number of the copy, -1 before it
/// @param head the last source command forwarded to the target
/// @param applied the last source command the target has applied, -1 before it holds the copy
/// @param fencedAt the last command the source took before its fence, -1 before it
/// @param error why the move failed, if it did
/// @param updatedAtEpochMillis when the agent wrote it
public record MigrationProgress(int instrumentId, String state, long copiedAt, long head, long applied,
        long fencedAt, @Nullable String error, long updatedAtEpochMillis) {

    /// The agent has given the move up, or a shard refused a step.
    public static final String FAILED = "FAILED";
    /// The target trades the instrument.
    public static final String ACTIVE = "ACTIVE";

    /// The prefix of the progress records beside the migration records: a sibling of the
    /// migrations prefix, so that reading every migration record does not read them too.
    ///
    /// @param migrationsKeyPrefix the migration records' prefix (`.../migrations/`)
    /// @return the progress records' prefix (`.../migrations-progress/`)
    public static String prefixFor(final String migrationsKeyPrefix) {
        String base = migrationsKeyPrefix.endsWith("/")
            ? migrationsKeyPrefix.substring(0, migrationsKeyPrefix.length() - 1)
            : migrationsKeyPrefix;
        return base + "-progress/";
    }

    /// Whether the target holds the copy.
    ///
    /// @return whether it has been loaded
    public boolean loaded() {
        return applied >= 0;
    }

    /// The source commands forwarded and not yet applied by the target.
    ///
    /// @return the lag
    public long lag() {
        return loaded() ? Math.max(0L, head - applied) : Long.MAX_VALUE;
    }
}
