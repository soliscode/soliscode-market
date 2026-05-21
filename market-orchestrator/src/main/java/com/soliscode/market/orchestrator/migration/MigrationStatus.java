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
    public MigrationStatus {
        if (overall == null) {
            throw new IllegalArgumentException("overall required");
        }
    }

    public enum Overall {
        IN_PROGRESS,
        COMPLETED,
        FAILED,
        CANCELLED,
        NOT_FOUND
    }

    public static MigrationStatus notFound() {
        return new MigrationStatus(Optional.empty(), Overall.NOT_FOUND, null);
    }

    public static Overall overallFor(final MigrationRecord.Phase phase, final String errorMessage) {
        if (errorMessage != null) {
            return phase == MigrationRecord.Phase.ABORTED ? Overall.CANCELLED : Overall.FAILED;
        }
        return switch (phase) {
            case DONE -> Overall.COMPLETED;
            case ABORTED -> Overall.CANCELLED;
            default -> Overall.IN_PROGRESS;
        };
    }
}
