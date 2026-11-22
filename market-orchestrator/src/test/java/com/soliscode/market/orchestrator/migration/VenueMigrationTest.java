/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookSnapshotProvider;
import com.soliscode.market.api.InstrumentEventStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 041 (T-0092) — the coordinator's view of a move the venue carries out, from the progress
/// the session process's migration agent reports.
class VenueMigrationTest {

    private static final Duration POLL = Duration.ofMillis(1);
    private final AtomicReference<MigrationProgress> reported = new AtomicReference<>();
    private final VenueMigration venue = new VenueMigration(id -> Optional.ofNullable(reported.get()), POLL,
        Duration.ofMillis(200));

    @Test
    @DisplayName("the snapshot is the sources copy once the target holds it")
    void theSnapshotIsTheSourcesCopyOnceTheTargetHoldsIt() {
        reported.set(progress("COPYING", 201, 201, -1));
        Thread arrives = new Thread(() -> {
            sleep(20);
            reported.set(progress("CATCHING_UP", 201, 230, 201));
        });
        arrives.start();

        BookSnapshotProvider.Snapshot snapshot = venue.snapshot(1);

        assertThat(snapshot.snapshotSeqNum()).isEqualTo(201);
        assertThat(snapshot.body()).as("the copy goes from shard to shard, not through the coordinator").isEmpty();
    }

    @Test
    @DisplayName("the subscription reports the targets applied command and its lag")
    void theSubscriptionReportsTheTargetsAppliedCommandAndItsLag() {
        InstrumentEventStream.Subscription sub = venue.subscribe(1, (id, seq, body) -> { });
        assertThat(sub.appliedSeqNum()).isEqualTo(-1);

        reported.set(progress("CATCHING_UP", 201, 230, 225));

        assertThat(sub.appliedSeqNum()).isEqualTo(225);
        assertThat(sub.lagEventsFromHead()).isEqualTo(5);
    }

    @Test
    @DisplayName("the cut over ends once the target trades the instrument")
    void theCutOverEndsOnceTheTargetTradesTheInstrument() {
        reported.set(progress("CUTTING_OVER", 201, 230, 230));
        new Thread(() -> {
            sleep(20);
            reported.set(progress("ACTIVE", 201, 230, 230));
        }).start();

        venue.cutOver(1, Duration.ofSeconds(5));

        assertThat(reported.get().state()).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("a failed move fails and a stalled one times out")
    void aFailedMoveFailsAndAStalledOneTimesOut() {
        reported.set(new MigrationProgress(1, "FAILED", -1, -1, -1, -1, "the target shard refused a step", 0));
        assertThatThrownBy(() -> venue.snapshot(1)).hasMessageContaining("MIGRATION_FAILED")
            .hasMessageContaining("refused");

        reported.set(progress("COPYING", 201, 201, -1));
        assertThatThrownBy(() -> venue.snapshot(1)).hasMessageContaining("MIGRATION_TIMEOUT");
    }

    @Test
    @DisplayName("progress records live beside the migration records not under them")
    void progressRecordsLiveBesideTheMigrationRecordsNotUnderThem() {
        assertThat(MigrationProgress.prefixFor("/market/orchestrator/migrations/"))
            .isEqualTo("/market/orchestrator/migrations-progress/");
    }

    private static MigrationProgress progress(final String state, final long copiedAt, final long head,
            final long applied) {
        return new MigrationProgress(1, state, copiedAt, head, applied, -1, null, 0);
    }

    private static void sleep(final long millis) {
        LockSupport.parkNanos(Duration.ofMillis(millis).toNanos());
    }
}
