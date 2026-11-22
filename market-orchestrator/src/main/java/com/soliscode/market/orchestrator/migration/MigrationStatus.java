/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.util.Optional;

import org.jspecify.annotations.Nullable;

/// Snapshot of one instrument's migration state. Returned from
/// [MigrationHandle#status()].
///
/// @param record the persisted migration record (see [MigrationRecord])
///   or empty if no migration is in flight for the instrument
/// @param overall summarised state derived from the record's phase
/// @param errorMessage non-null only when overall == FAILED
public record MigrationStatus(
    Optional<MigrationRecord> record,
    Overall overall,
    @Nullable String errorMessage
) {
    /// Validates that the overall state is present.
    public MigrationStatus {
        if (overall == null) {
            throw new IllegalArgumentException("overall required");
        }
    }

    /// Summarised migration state derived from the record's phase.
    public enum Overall {
        /// The migration is still in progress.
        IN_PROGRESS,
        /// The migration completed.
        COMPLETED,
        /// The migration failed.
        FAILED,
        /// The migration was cancelled.
        CANCELLED,
        /// No migration record exists for the instrument.
        NOT_FOUND
    }

    /// Returns a status indicating no migration exists for the instrument.
    ///
    /// @return a `NOT_FOUND` status with no record
    public static MigrationStatus notFound() {
        return new MigrationStatus(Optional.empty(), Overall.NOT_FOUND, null);
    }

    /// Derives the summarised overall state from a phase and optional error.
    ///
    /// @param phase the migration's current phase
    /// @param errorMessage the migration's error message, or null if none
    /// @return the summarised overall state
    public static Overall overallFor(final MigrationRecord.Phase phase, final @Nullable String errorMessage) {
        if (errorMessage != null) {
            // T-0092: an abort is the operator's cancel only when the operator cancelled; one the
            // migrator made on an error (a timeout, a lagging forwarder, a venue refusal) failed.
            return phase == MigrationRecord.Phase.ABORTED && InstrumentMigrator.OPERATOR_CANCEL.equals(errorMessage)
                ? Overall.CANCELLED : Overall.FAILED;
        }
        return switch (phase) {
            case DONE -> Overall.COMPLETED;
            case ABORTED -> Overall.CANCELLED;
            default -> Overall.IN_PROGRESS;
        };
    }
}
