/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.util.List;
import java.util.Optional;

import org.jspecify.annotations.Nullable;

/// Abstract CAS-able store for in-flight instrument migrations.
///
/// Two implementations:
///
///   - `EtcdMigrationStore` — production (Phase 1).
///   - In-memory test substitute (in `src/test`) for unit-testing
///     [InstrumentMigrator] without etcd.
public interface MigrationStore {

    /// Reads one instrument's migration record with its revision.
    ///
    /// @param instrumentId the instrument to read
    /// @return the migration record with its revision, or empty if none exists
    Optional<MigrationWithRevision> read(int instrumentId);

    /// Reads every in-flight migration record.
    ///
    /// @return every in-flight migration record
    List<MigrationRecord> readAll();

    /// CAS-write. `expectedModRevision == 0` creates the record;
    /// otherwise updates only if the current revision matches.
    /// Returns the new revision on success, empty if CAS failed (the
    /// caller is responsible for treating the failure as `MIGRATION_IN_FLIGHT`
    /// per Rule MIG-3).
    ///
    /// @param next the migration record to write
    /// @param expectedModRevision the expected current revision, or 0 to create
    /// @return the new revision on success, or empty if the CAS failed
    Optional<Long> compareAndWrite(MigrationRecord next, long expectedModRevision);

    /// Test-only: removes the migration record for an instrument.
    ///
    /// @param instrumentId the instrument whose record to remove
    void deleteForTest(int instrumentId);

    /// A migration record paired with its underlying-store revision.
    ///
    /// @param record the migration record that was read
    /// @param modRevision the store revision the record was read at
    record MigrationWithRevision(MigrationRecord record, long modRevision) {
        /// Unwraps an optional migration-with-revision to a nullable reference.
        ///
        /// @param opt the optional to unwrap
        /// @return the contained value, or null if the optional is empty
        public static @Nullable MigrationWithRevision orNull(final Optional<MigrationWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
