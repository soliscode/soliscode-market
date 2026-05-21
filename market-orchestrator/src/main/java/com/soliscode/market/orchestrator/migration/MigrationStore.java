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

    Optional<MigrationWithRevision> read(int instrumentId);

    List<MigrationRecord> readAll();

    /// CAS-write. `expectedModRevision == 0` creates the record;
    /// otherwise updates only if the current revision matches.
    /// Returns the new revision on success, empty if CAS failed (the
    /// caller is responsible for treating the failure as `MIGRATION_IN_FLIGHT`
    /// per Rule MIG-3).
    Optional<Long> compareAndWrite(MigrationRecord next, long expectedModRevision);

    void deleteForTest(int instrumentId);

    record MigrationWithRevision(MigrationRecord record, long modRevision) {
        public static @Nullable MigrationWithRevision orNull(final Optional<MigrationWithRevision> opt) {
            return opt.orElse(null);
        }
    }
}
