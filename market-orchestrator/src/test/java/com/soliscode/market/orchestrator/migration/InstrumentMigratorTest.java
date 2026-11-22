/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookSnapshotProvider;
import com.soliscode.market.api.InstrumentEventStream;
import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.handoff.SeqNumFencedHandoff;
import com.soliscode.market.orchestrator.handoff.WorkerReport;
import com.soliscode.market.orchestrator.spike.InMemoryHandoffStore;
import com.soliscode.market.orchestrator.spike.InMemoryWorkerReportStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for the [InstrumentMigrator] five-phase live-migration
/// coordinator. Uses in-memory substitutes for every external
/// dependency so the test runs without etcd.
///
/// Scenarios:
///
///   - happy-path five-phase advance to DONE
///   - concurrent migration of the same instrument rejected (Rule MIG-3)
///   - cancel during CATCH_UP moves the record to ABORTED
///   - audit records emitted at INITIATED and COMPLETED / ABORTED
class InstrumentMigratorTest {

    private InMemoryMigrationStore migrationStore;
    private InMemoryHandoffStore handoffStore;
    private InMemoryWorkerReportStore reportStore;
    private FakeBookSnapshotProvider snapshotProvider;
    private FakeInstrumentEventStream eventStream;
    private InMemoryAuditMirror audit;
    private SeqNumFencedHandoff handoff;
    private InstrumentMigrator migrator;
    private AtomicBoolean workerStop;

    @BeforeEach
    void setUp() {
        migrationStore = new InMemoryMigrationStore();
        handoffStore = new InMemoryHandoffStore();
        reportStore = new InMemoryWorkerReportStore();
        snapshotProvider = new FakeBookSnapshotProvider();
        eventStream = new FakeInstrumentEventStream();
        audit = new InMemoryAuditMirror();
        handoff = new SeqNumFencedHandoff(handoffStore);
        handoff.initialize("W1", "W2");
        // Seed reports so the handoff's later phases have data to work with
        reportStore.publish("W1", WorkerReport.empty("W1").withLastAccepted(500));
        reportStore.publish("W2", WorkerReport.empty("W2"));
        migrator = new InstrumentMigrator(
            migrationStore, handoff, reportStore,
            snapshotProvider, eventStream, audit,
            /*tradabilityCheck*/ instrumentId -> true,
            InstrumentMigrator.Settings.defaults());
        workerStop = new AtomicBoolean(false);
    }

    @AfterEach
    void tearDown() {
        workerStop.set(true);
        migrator.close();
    }

    @Test
    @DisplayName("happy path advances to done")
    void happyPathAdvancesToDone() throws Exception {
        startSimulatedWorkers();

        MigrationHandle handle = migrator.migrate(
            42, 1, 2,
            MigrationRecord.MigrationReason.OPERATOR,
            "alice");

        MigrationStatus finalStatus = handle.await(Duration.ofSeconds(5));
        assertThat(finalStatus.overall()).isEqualTo(MigrationStatus.Overall.COMPLETED);
        assertThat(finalStatus.record()).isPresent();
        assertThat(finalStatus.record().orElseThrow().phase()).isEqualTo(MigrationRecord.Phase.DONE);

        // Audit: INITIATED + COMPLETED, both OK
        List<AuditRecord> records = audit.readAll();
        assertThat(records).extracting(AuditRecord::eventType)
            .contains(AuditRecord.EventType.MIGRATION_INITIATED,
                      AuditRecord.EventType.MIGRATION_COMPLETED);
        AuditRecord completed = records.stream()
            .filter(r -> r.eventType() == AuditRecord.EventType.MIGRATION_COMPLETED)
            .findFirst().orElseThrow();
        assertThat(completed.outcome()).isEqualTo(AuditRecord.Outcome.OK);

        // EventStream subscribed once for the instrument
        assertThat(eventStream.subscriptions()).containsKey(42);
    }

    /// ADR 041 (T-0092): the venue carries the move out; the migrator waits for its progress:
    /// the copy, the catch-up, the sync, and the target taking the instrument at the cut-over.
    @Test
    @DisplayName("a venue move is waited for phase by phase and completes")
    void aVenueMoveIsWaitedForPhaseByPhaseAndCompletes() throws Exception {
        AtomicReference<MigrationProgress> venueProgress = new AtomicReference<>();
        InstrumentMigrator venueMigrator = venueMigrator(venueProgress, 1_000);
        Thread venue = simulatedVenue(42, venueProgress, 110);
        venue.start();

        MigrationStatus finalStatus = venueMigrator.migrate(42, 0, 1, MigrationRecord.MigrationReason.OPERATOR,
            "alice").await(Duration.ofSeconds(5));
        venue.join(5_000);
        venueMigrator.close();

        assertThat(finalStatus.overall()).isEqualTo(MigrationStatus.Overall.COMPLETED);
        assertThat(venueProgress.get().state()).isEqualTo(MigrationProgress.ACTIVE);
    }

    /// ADR-028 hot-path neutrality rule: a forwarder lagging beyond the abort threshold aborts the
    /// migration rather than holding the source back.
    @Test
    @DisplayName("a venue move lagging beyond the threshold is aborted")
    void aVenueMoveLaggingBeyondTheThresholdIsAborted() throws Exception {
        AtomicReference<MigrationProgress> venueProgress = new AtomicReference<>();
        InstrumentMigrator venueMigrator = venueMigrator(venueProgress, 1_000);
        Thread venue = simulatedVenue(43, venueProgress, 100_000);
        venue.start();

        MigrationStatus finalStatus = venueMigrator.migrate(43, 0, 1, MigrationRecord.MigrationReason.OPERATOR,
            "alice").await(Duration.ofSeconds(5));
        venue.interrupt();
        venueMigrator.close();

        assertThat(finalStatus.overall()).isEqualTo(MigrationStatus.Overall.FAILED);
        assertThat(finalStatus.errorMessage()).contains("lag");
    }

    private InstrumentMigrator venueMigrator(final AtomicReference<MigrationProgress> venueProgress,
            final long lagAbort) {
        VenueMigration venue = new VenueMigration(id -> Optional.ofNullable(venueProgress.get()),
            Duration.ofMillis(2), Duration.ofSeconds(2));
        return new InstrumentMigrator(migrationStore, handoff, reportStore, venue, venue, audit,
            instrumentId -> true, new InstrumentMigrator.Settings(10, lagAbort, Duration.ofMillis(2),
                Duration.ofSeconds(2)), venue);
    }

    /// The session process's agent, simulated: it copies the instrument at source command 100, the
    /// target then applies the source's commands up to `head`, and it takes the instrument once the
    /// record says CUT_OVER.
    private Thread simulatedVenue(final int instrumentId, final AtomicReference<MigrationProgress> progress,
            final long head) {
        return new Thread(() -> {
            long applied = 100;
            while (!Thread.currentThread().isInterrupted()) {
                MigrationRecord.Phase phase = migrationStore.read(instrumentId)
                    .map(r -> r.record().phase()).orElse(null);
                if (phase == MigrationRecord.Phase.CUT_OVER) {
                    progress.set(new MigrationProgress(instrumentId, "ACTIVE", 100, head, head, head, null, 0));
                    return;
                }
                if (phase == MigrationRecord.Phase.ABORTED || phase == MigrationRecord.Phase.DONE) {
                    return;
                }
                if (phase != null) {
                    applied = Math.min(head, applied + 1);
                    progress.set(new MigrationProgress(instrumentId, "CATCHING_UP", 100, head,
                        head > 1_000 ? 100 : applied, -1, null, 0));
                }
                LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
            }
        }, "simulated-venue");
    }

    @Test
    @DisplayName("mig 5 refuses non tradable instrument")
    void mig5RefusesNonTradableInstrument() {
        // Rule MIG-5: build a migrator whose tradabilityCheck returns false
        // for instrument 42 and assert the migrate() call is refused.
        InstrumentMigrator strictMigrator = new InstrumentMigrator(
            migrationStore, handoff, reportStore,
            snapshotProvider, eventStream, audit,
            /*tradabilityCheck*/ id -> id != 42,
            InstrumentMigrator.Settings.defaults());
        try {
            assertThatThrownBy(() -> strictMigrator.migrate(42, 1, 2,
                    MigrationRecord.MigrationReason.OPERATOR, "alice"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("INSTRUMENT_NOT_TRADABLE")
                .hasMessageContaining("Rule MIG-5");

            // A tradable instrument should still pass through
            startSimulatedWorkers();
            assertThat(strictMigrator.status(99).overall())
                .isEqualTo(MigrationStatus.Overall.NOT_FOUND);
        } finally {
            strictMigrator.close();
        }
    }

    @Test
    @DisplayName("concurrent same instrument rejected")
    void concurrentSameInstrumentRejected() {
        startSimulatedWorkers();
        migrator.migrate(42, 1, 2,
            MigrationRecord.MigrationReason.OPERATOR, "alice");

        // Second initiator's call must fail per Rule MIG-3
        assertThatThrownBy(() -> migrator.migrate(42, 1, 2,
                MigrationRecord.MigrationReason.LOAD_BALANCING, "system"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("MIGRATION_IN_FLIGHT");
    }

    @Test
    @DisplayName("cancel moves to aborted")
    void cancelMovesToAborted() throws Exception {
        // Don't start workers — migration will stall during CUT_OVER
        // (handoff waits for stopped=true). Cancel mid-flight.
        MigrationHandle handle = migrator.migrate(
            42, 1, 2,
            MigrationRecord.MigrationReason.OPERATOR,
            "alice");

        // Give the migrator a moment to advance past SUBSCRIBE
        LockSupport.parkNanos(Duration.ofMillis(100).toNanos());

        handle.cancel();

        // After cancel, eventually the record reaches ABORTED
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (System.nanoTime() < deadline) {
            MigrationStatus s = handle.status();
            if (s.overall() == MigrationStatus.Overall.CANCELLED) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }
        MigrationStatus finalStatus = handle.status();
        assertThat(finalStatus.overall()).isEqualTo(MigrationStatus.Overall.CANCELLED);

        // Audit captures the abort
        assertThat(audit.readAll()).extracting(AuditRecord::eventType)
            .contains(AuditRecord.EventType.MIGRATION_ABORTED);
    }

    @Test
    @DisplayName("a target that does not catch up within the phase timeout fails the migration")
    void aTargetNotCaughtUpWithinThePhaseTimeoutFails() {
        eventStream.report(0L, 5L);
        assertThat(migrateWithTimeout(Duration.ofMillis(100)))
            .isEqualTo("CATCH_UP: instrument 42 not done within PT0.1S (applied 0, lag 5)");
    }

    @Test
    @DisplayName("a lag not yet known does not abort the migration, only the timeout fails it")
    void anUnknownLagDoesNotAbort() {
        eventStream.report(0L, Long.MAX_VALUE);
        assertThat(migrateWithTimeout(Duration.ofMillis(100)))
            .isEqualTo("CATCH_UP: instrument 42 not done within PT0.1S (applied 0, lag " + Long.MAX_VALUE + ")");
    }

    @Test
    @DisplayName("a forwarder lagging beyond the abort threshold fails the migration")
    void aForwarderLaggingBeyondTheThresholdFails() {
        eventStream.report(0L, 20_000L);
        assertThat(migrateWithTimeout(Duration.ofSeconds(5)))
            .isEqualTo("CATCH_UP: forwarder lag 20000 exceeds 10000 (ADR-028 hot-path neutrality rule)");
    }

    @Test
    @DisplayName("a migration cancelled while the target catches up is aborted")
    void aMigrationCancelledDuringCatchUpIsAborted() {
        eventStream.report(0L, 0L);
        InstrumentMigrator slow = new InstrumentMigrator(migrationStore, handoff, reportStore, snapshotProvider,
            eventStream, audit, instrumentId -> true,
            new InstrumentMigrator.Settings(10L, 10_000L, Duration.ofMillis(5), Duration.ofSeconds(30)));
        try {
            MigrationHandle handle = slow.migrate(42, 1, 2, MigrationRecord.MigrationReason.OPERATOR, "alice");
            awaitPhase(handle, MigrationRecord.Phase.CATCH_UP);
            handle.cancel();
            MigrationStatus finalStatus = handle.await(Duration.ofSeconds(5));
            assertThat(finalStatus.overall()).isEqualTo(MigrationStatus.Overall.CANCELLED);
            assertThat(audit.readAll()).extracting(AuditRecord::eventType)
                .contains(AuditRecord.EventType.MIGRATION_ABORTED);
        } finally {
            slow.close();
        }
    }

    /// Runs a migration of instrument 42 with the given phase timeout to its end.
    ///
    /// @return the error it failed with
    private String migrateWithTimeout(final Duration phaseTimeout) {
        InstrumentMigrator m = new InstrumentMigrator(migrationStore, handoff, reportStore, snapshotProvider,
            eventStream, audit, instrumentId -> true,
            new InstrumentMigrator.Settings(10L, 10_000L, Duration.ofMillis(5), phaseTimeout));
        try {
            MigrationStatus finalStatus = m.migrate(42, 1, 2, MigrationRecord.MigrationReason.OPERATOR, "alice")
                .await(Duration.ofSeconds(10));
            assertThat(finalStatus.overall()).isEqualTo(MigrationStatus.Overall.FAILED);
            return finalStatus.errorMessage();
        } finally {
            m.close();
        }
    }

    private static void awaitPhase(final MigrationHandle handle, final MigrationRecord.Phase phase) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (handle.status().record().map(r -> r.phase() == phase).orElse(false)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
        throw new AssertionError("migration never reached " + phase + ": " + handle.status());
    }

    @Test
    @DisplayName("status for unknown instrument returns not found")
    void statusForUnknownInstrumentReturnsNotFound() {
        MigrationStatus s = migrator.status(99999);
        assertThat(s.overall()).isEqualTo(MigrationStatus.Overall.NOT_FOUND);
        assertThat(s.record()).isEmpty();
    }

    /// Background "worker" threads — mirror the T-0081 / FailoverPolicy
    /// pattern so the handoff embedded in CUT_OVER can complete.
    private void startSimulatedWorkers() {
        Thread w1 = new Thread(() -> driveWorker("W1"), "test-W1");
        Thread w2 = new Thread(() -> driveWorker("W2"), "test-W2");
        w1.setDaemon(true);
        w2.setDaemon(true);
        w1.start();
        w2.start();
    }

    private void driveWorker(final String workerId) {
        while (!workerStop.get()) {
            handoffStore.read().ifPresent(rwr -> {
                var rec = rwr.record();
                WorkerReport mine = reportStore.read(workerId);
                switch (rec.state()) {
                    case DRAINING -> {
                        if (workerId.equals(rec.primaryId()) && !mine.stopped()) {
                            reportStore.publish(workerId, mine.withStopped(true));
                        }
                    }
                    case AWAITING_REPLAY -> {
                        if (workerId.equals(rec.standbyId())
                                && mine.replayedSeqNum() < rec.fenceSeqNum()) {
                            reportStore.publish(workerId,
                                mine.withReplayed(rec.fenceSeqNum()));
                        }
                    }
                    case PROMOTING, COMPLETE -> {
                        if (workerId.equals(rec.primaryId())
                                && mine.firstAcceptedAfterPromotion() < rec.fenceSeqNum() + 1) {
                            reportStore.publish(workerId,
                                mine.withFirstAcceptedAfterPromotion(rec.fenceSeqNum() + 1));
                        }
                    }
                    default -> { /* STEADY */ }
                }
            });
            LockSupport.parkNanos(Duration.ofMillis(2).toNanos());
        }
    }

    // ---------- Fakes ----------

    /// In-memory MigrationStore — same shape as the InMemoryHandoffStore
    /// pattern from T-0081.
    private static final class InMemoryMigrationStore implements MigrationStore {
        private final Object lock = new Object();
        private final AtomicLong rev = new AtomicLong(0);
        private final Map<Integer, MigrationWithRevision> records = new HashMap<>();

        @Override
        public Optional<MigrationWithRevision> read(final int instrumentId) {
            synchronized (lock) {
                return Optional.ofNullable(records.get(instrumentId));
            }
        }
        @Override
        public List<MigrationRecord> readAll() {
            synchronized (lock) {
                List<MigrationRecord> out = new ArrayList<>(records.size());
                for (final MigrationWithRevision m : records.values()) {
                    out.add(m.record());
                }
                return out;
            }
        }
        @Override
        public Optional<Long> compareAndWrite(final MigrationRecord next, final long expectedModRevision) {
            synchronized (lock) {
                MigrationWithRevision existing = records.get(next.instrumentId());
                long currentRev = existing == null ? 0 : existing.modRevision();
                if (currentRev != expectedModRevision) {
                    return Optional.empty();
                }
                long newRev = rev.incrementAndGet();
                records.put(next.instrumentId(), new MigrationWithRevision(next, newRev));
                return Optional.of(newRev);
            }
        }
        @Override
        public void deleteForTest(final int instrumentId) {
            synchronized (lock) { records.remove(instrumentId); }
        }
    }

    private static final class FakeBookSnapshotProvider implements BookSnapshotProvider {
        @Override
        public Snapshot snapshot(final int instrumentId) {
            return new Snapshot(instrumentId, 500L, new byte[]{1, 2, 3});
        }
    }

    private static final class FakeInstrumentEventStream implements InstrumentEventStream {
        private final Map<Integer, Subscription> subs = new HashMap<>();
        /// What every subscription reports: caught up to the snapshot (500) with no lag, unless a test
        /// says otherwise.
        private volatile long applied = 500L;
        private volatile long lag;

        @Override
        public Subscription subscribe(final int instrumentId, final EventConsumer consumer) {
            FakeSubscription s = new FakeSubscription(this);
            subs.put(instrumentId, s);
            return s;
        }
        Map<Integer, Subscription> subscriptions() { return subs; }
        void report(final long appliedArg, final long lagArg) {
            applied = appliedArg;
            lag = lagArg;
        }
        @Override public void close() { subs.clear(); }

        private static final class FakeSubscription implements Subscription {
            private final FakeInstrumentEventStream stream;
            FakeSubscription(final FakeInstrumentEventStream streamArg) { this.stream = streamArg; }
            @Override public long appliedSeqNum() { return stream.applied; }
            @Override public long lagEventsFromHead() { return stream.lag; }
            @Override public void close() { /* no-op */ }
        }
    }

    private static final class InMemoryAuditMirror implements AuditMirror {
        private final List<AuditRecord> records = Collections.synchronizedList(new ArrayList<>());
        @Override public void append(final AuditRecord record) { records.add(record); }
        @Override public List<AuditRecord> readAll() {
            synchronized (records) { return List.copyOf(records); }
        }
    }
}
