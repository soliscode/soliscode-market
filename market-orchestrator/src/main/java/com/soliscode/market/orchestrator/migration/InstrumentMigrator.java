/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookSnapshotProvider;
import com.soliscode.market.api.InstrumentEventStream;
import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.handoff.SeqNumFencedHandoff;
import com.soliscode.market.orchestrator.handoff.WorkerReportStore;
import com.soliscode.market.orchestrator.migration.MigrationRecord.Phase;
import com.soliscode.market.orchestrator.migration.MigrationStore.MigrationWithRevision;

/// Per-instrument live-migration coordinator implementing ADR-028's
/// five-phase protocol: SUBSCRIBE → INITIAL_SNAPSHOT → CATCH_UP → SYNC
/// → CUT_OVER → DONE.
///
/// Cut-over reduces to the T-0081 `SeqNumFencedHandoff` parameterised
/// for one instrument. Submitter-visible pause is bounded by cut-over
/// only (per the ADR-028 §"Subscribe-channel hot-path neutrality rule"
/// design); the SUBSCRIBE / INITIAL_SNAPSHOT / CATCH_UP / SYNC phases
/// run with source still accepting orders normally.
///
/// Rule MIG-3 — single migration in flight per instrument — is enforced
/// by `MigrationStore`'s CAS-on-modRevision: the initial SUBSCRIBE
/// write fails when another coordinator already created a record for
/// the same instrument.
///
/// Coordinator restart survives because all state lives in etcd; a
/// promoted standby can read `migrations/<instrumentId>` and resume.
///
/// **Thread model**:
///
///   - `migrate()` is called from the operator's REST handler thread
///     or from a policy component thread; it returns a handle
///     immediately and schedules the phase advance on a dedicated
///     single-thread executor.
///   - The phase-advance executor walks SUBSCRIBE → DONE with the
///     blocking polls / CAS writes serialised per migration.
public final class InstrumentMigrator implements AutoCloseable {

    /// The error message of a migration the operator cancelled.
    public static final String OPERATOR_CANCEL = "operator cancel";

    private static final Logger LOG = LoggerFactory.getLogger(InstrumentMigrator.class);

    private final MigrationStore store;
    private final BookSnapshotProvider snapshotProvider;
    private final InstrumentEventStream eventStream;
    private final AuditMirror auditMirror;
    private final InstrumentTradabilityCheck tradabilityCheck;
    private final long catchUpGapThreshold;
    private final long subscribeForwarderLagAbortThreshold;
    private final Duration phasePollInterval;
    private final Duration phaseTimeout;
    private final ScheduledExecutorService executor;
    private final CutOver cutOver;
    private final Map<Integer, InstrumentEventStream.Subscription> subscriptions = new ConcurrentHashMap<>();

    /// Creates a migrator over its collaborating stores, streams, and settings.
    ///
    /// @param storeArg the CAS-able store of in-flight migration records
    /// @param handoffArg the sequence-number-fenced handoff driver
    /// @param reportStoreArg the per-worker report store
    /// @param snapshotProviderArg supplies order-book snapshots for transfer
    /// @param eventStreamArg the instrument event stream used during catch-up
    /// @param auditMirrorArg the audit mirror that records migration events
    /// @param tradabilityCheckArg the Rule MIG-5 tradability check
    /// @param settings the migrator's tuning settings
    public InstrumentMigrator(final MigrationStore storeArg,
                                final SeqNumFencedHandoff handoffArg,
                                final WorkerReportStore reportStoreArg,
                                final BookSnapshotProvider snapshotProviderArg,
                                final InstrumentEventStream eventStreamArg,
                                final AuditMirror auditMirrorArg,
                                final InstrumentTradabilityCheck tradabilityCheckArg,
                                final Settings settings) {
        this(storeArg, handoffArg, reportStoreArg, snapshotProviderArg, eventStreamArg, auditMirrorArg,
            tradabilityCheckArg, settings, null);
    }

    /// Creates a migrator whose cut-over is the venue's (ADR 041, "Migration"): the target shard
    /// takes the instrument once the source is fenced, which `cutOverArg` waits for; the T-0081
    /// handoff is not used.
    ///
    /// @param storeArg the CAS-able store of in-flight migration records
    /// @param handoffArg the sequence-number-fenced handoff driver, used when `cutOverArg` is `null`
    /// @param reportStoreArg the per-worker report store
    /// @param snapshotProviderArg supplies order-book snapshots for transfer
    /// @param eventStreamArg the instrument event stream used during catch-up
    /// @param auditMirrorArg the audit mirror that records migration events
    /// @param tradabilityCheckArg the Rule MIG-5 tradability check
    /// @param settings the migrator's tuning settings
    /// @param cutOverArg the cut-over, or `null` for the handoff
    @SuppressWarnings("checkstyle:ParameterNumber")
    public InstrumentMigrator(final MigrationStore storeArg,
                                final SeqNumFencedHandoff handoffArg,
                                final WorkerReportStore reportStoreArg,
                                final BookSnapshotProvider snapshotProviderArg,
                                final InstrumentEventStream eventStreamArg,
                                final AuditMirror auditMirrorArg,
                                final InstrumentTradabilityCheck tradabilityCheckArg,
                                final Settings settings,
                                final @Nullable CutOver cutOverArg) {
        this.cutOver = cutOverArg != null ? cutOverArg
            : (instrumentId, timeout) -> handoffArg.runOneHandoff(reportStoreArg, timeout);
        this.store = storeArg;
        this.snapshotProvider = snapshotProviderArg;
        this.eventStream = eventStreamArg;
        this.auditMirror = auditMirrorArg;
        this.tradabilityCheck = tradabilityCheckArg;
        this.catchUpGapThreshold = settings.catchUpGapThreshold();
        this.subscribeForwarderLagAbortThreshold = settings.subscribeForwarderLagAbortThreshold();
        this.phasePollInterval = settings.phasePollInterval();
        this.phaseTimeout = settings.phaseTimeout();
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "instrument-migrator");
            t.setDaemon(true);
            return t;
        });
    }

    /// Rule MIG-5 callback: queried before each migration starts.
    /// Returns true when the instrument is currently tradable (i.e. not
    /// HALTED / SUSPENDED / AUCTION). Implementations consult the
    /// session-layer's `SessionTradingStateCache` or equivalent.
    ///
    /// Tests inject a `(id) -> true` no-op; production wires the real
    /// trading-state lookup.
    @FunctionalInterface
    public interface InstrumentTradabilityCheck {
        /// Returns whether the instrument is currently tradable.
        ///
        /// @param instrumentId the instrument to check
        /// @return `true` if the instrument is tradable (not HALTED/SUSPENDED/AUCTION)
        boolean isTradable(int instrumentId);
    }

    /// How a migration cuts over, once the target is in sync: in v1 the T-0081 fenced handoff; with
    /// a matching cluster, the venue's own cut-over ([VenueMigration]).
    @FunctionalInterface
    public interface CutOver {
        /// Cuts the instrument over, returning once the target trades it.
        ///
        /// @param instrumentId the instrument
        /// @param timeout how long to wait
        void cutOver(int instrumentId, Duration timeout);
    }

    // The phase task's future is not kept: runPhases catches and records its own failures, and
    // close() stops it with executor.shutdownNow().
    /// Starts a migration. Returns immediately with a handle; the
    /// actual five-phase advance runs on the migrator's executor.
    ///
    /// Throws if Rule MIG-3 is violated (concurrent migration for the
    /// same instrument) or Rule MIG-5 is violated (instrument is
    /// HALTED / SUSPENDED — the orchestrator's tradability check is
    /// expected to be performed by the caller; this method does not
    /// check trading state itself, but the migrator does verify no
    /// in-flight migration exists).
    ///
    /// @param instrumentId the instrument to migrate
    /// @param sourceShardId the shard the instrument is migrating from
    /// @param targetShardId the shard the instrument is migrating to
    /// @param reason the reason for the migration
    /// @param operatorOrPolicy the operator or policy component initiating the migration
    /// @return a handle to the started migration
    @SuppressWarnings("FutureReturnValueIgnored")
    public MigrationHandle migrate(final int instrumentId,
                                     final int sourceShardId,
                                     final int targetShardId,
                                     final MigrationRecord.MigrationReason reason,
                                     final String operatorOrPolicy) {
        // Rule MIG-5: refuse migrations of HALTED / SUSPENDED instruments.
        // The tradability check encapsulates the lookup so this class
        // remains decoupled from the session-layer's trading-state cache.
        if (!tradabilityCheck.isTradable(instrumentId)) {
            throw new IllegalStateException(
                "INSTRUMENT_NOT_TRADABLE — instrument " + instrumentId
                + " is HALTED / SUSPENDED / AUCTION; migration refused (Rule MIG-5)");
        }
        // Rule MIG-3 check via CAS: create the initial SUBSCRIBE
        // record; if it already exists, CAS fails and we surface
        // MIGRATION_IN_FLIGHT.
        long now = System.currentTimeMillis();
        MigrationRecord initial = new MigrationRecord(
            instrumentId, sourceShardId, targetShardId,
            reason, Phase.SUBSCRIBE, /*fence*/ 0L,
            operatorOrPolicy, now, now, null);
        Optional<Long> created = store.compareAndWrite(initial, 0);
        if (created.isEmpty()) {
            throw new IllegalStateException(
                "MIGRATION_IN_FLIGHT — another migration exists for instrument "
                + instrumentId);
        }

        emitAudit(AuditRecord.EventType.MIGRATION_INITIATED, initial, "OK", null);

        executor.submit(() -> runPhases(instrumentId));
        return new MigrationHandle(instrumentId, this::status, this::cancel);
    }

    /// Public so the REST API + handle can read status. Returns
    /// `NOT_FOUND` overall when no record exists for the instrument.
    ///
    /// @param instrumentId the instrument whose migration status to read
    /// @return the migration's current status, or `NOT_FOUND` if none exists
    public MigrationStatus status(final int instrumentId) {
        Optional<MigrationWithRevision> rwr = store.read(instrumentId);
        if (rwr.isEmpty()) {
            return MigrationStatus.notFound();
        }
        MigrationRecord r = rwr.get().record();
        return new MigrationStatus(Optional.of(r),
            MigrationStatus.overallFor(r.phase(), r.errorMessage()),
            r.errorMessage());
    }

    /// Cancels an in-flight migration. The orchestrator writes an
    /// ABORTED record; the running phase-advance task picks this up
    /// on its next poll and exits. Idempotent — calling cancel on a
    /// terminal record is a no-op.
    ///
    /// @param instrumentId the instrument whose migration to cancel
    public void cancel(final int instrumentId) {
        Optional<MigrationWithRevision> rwr = store.read(instrumentId);
        if (rwr.isEmpty()) {
            return;
        }
        MigrationRecord r = rwr.get().record();
        if (r.phase() == Phase.DONE || r.phase() == Phase.ABORTED) {
            return;
        }
        MigrationRecord aborted = new MigrationRecord(
            r.instrumentId(), r.sourceShardId(), r.targetShardId(),
            r.reason(), Phase.ABORTED, r.fenceSeqNum(),
            r.operatorOrPolicy(),
            r.startedAtEpochMillis(), System.currentTimeMillis(),
            OPERATOR_CANCEL);
        store.compareAndWrite(aborted, rwr.get().modRevision());
        emitAudit(AuditRecord.EventType.MIGRATION_ABORTED, aborted, "CANCELLED",
            OPERATOR_CANCEL);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    // ---- phase machine ----

    private void runPhases(final int instrumentId) {
        try {
            advanceSubscribe(instrumentId);
            BookSnapshotProvider.Snapshot snap = advanceInitialSnapshot(instrumentId);
            advanceCatchUp(instrumentId, snap);
            advanceSync(instrumentId);
            advanceCutOver(instrumentId);
            advanceDone(instrumentId);
        } catch (final RuntimeException e) {
            LOG.warn("Migration of instrument {} failed: {}", instrumentId, e.getMessage(), e);
            abortWithError(instrumentId, e.getMessage());
        }
    }

    private void advanceSubscribe(final int instrumentId) {
        // Subscription begins; forwarder runs asynchronously. We capture
        // the subscription handle for later lag monitoring.
        // (In v1 we hold no reference here — the subscription lives on
        // the eventStream's internal map keyed by instrumentId. Tests
        // verify lifecycle via the stream's own bookkeeping.)
        subscriptions.put(instrumentId,
            eventStream.subscribe(instrumentId, (id, seq, body) -> { /* target inbound queue */ }));
        LOG.info("Migration {} entered SUBSCRIBE", instrumentId);
    }

    private BookSnapshotProvider.Snapshot advanceInitialSnapshot(final int instrumentId) {
        BookSnapshotProvider.Snapshot snap = snapshotProvider.snapshot(instrumentId);
        MigrationWithRevision cur = readOrThrow(instrumentId);
        MigrationRecord next = withPhase(cur.record(), Phase.INITIAL_SNAPSHOT);
        casOrThrow(next, cur.modRevision());
        LOG.info("Migration {} produced snapshot at seq={}", instrumentId, snap.snapshotSeqNum());
        return snap;
    }

    private void advanceCatchUp(final int instrumentId, final BookSnapshotProvider.Snapshot snap) {
        MigrationWithRevision cur = readOrThrow(instrumentId);
        casOrThrow(withPhase(cur.record(), Phase.CATCH_UP), cur.modRevision());
        // CATCH_UP: the target applies the source's commands from the snapshot on; it has caught
        // up to the snapshot once its applied number reaches it.
        awaitSubscription(instrumentId, "CATCH_UP",
            sub -> sub.appliedSeqNum() >= snap.snapshotSeqNum());
    }

    private void advanceSync(final int instrumentId) {
        MigrationWithRevision cur = readOrThrow(instrumentId);
        casOrThrow(withPhase(cur.record(), Phase.SYNC), cur.modRevision());
        // SYNC: the target is within catchUpGapThreshold of the source's head.
        awaitSubscription(instrumentId, "SYNC", sub -> sub.lagEventsFromHead() <= catchUpGapThreshold);
    }

    /// Waits for the subscription to satisfy `done`, aborting (an exception) if the record is
    /// cancelled, if the forwarder lags beyond the abort threshold (ADR-028 hot-path neutrality
    /// rule: the source is never held back), or after the phase timeout.
    private void awaitSubscription(final int instrumentId, final String phase,
            final Predicate<InstrumentEventStream.Subscription> done) {
        InstrumentEventStream.Subscription sub = subscriptions.get(instrumentId);
        if (sub == null) {
            throw new IllegalStateException(phase + ": no subscription for instrument " + instrumentId);
        }
        long deadline = System.nanoTime() + phaseTimeout.toNanos();
        while (!done.test(sub)) {
            if (isAborted(instrumentId)) {
                throw new IllegalStateException(phase + ": migration of instrument " + instrumentId + " aborted");
            }
            long lag = sub.lagEventsFromHead();
            if (lag != Long.MAX_VALUE && lag > subscribeForwarderLagAbortThreshold) {
                throw new IllegalStateException(phase + ": forwarder lag " + lag + " exceeds "
                    + subscribeForwarderLagAbortThreshold + " (ADR-028 hot-path neutrality rule)");
            }
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException(phase + ": instrument " + instrumentId + " not done within "
                    + phaseTimeout + " (applied " + sub.appliedSeqNum() + ", lag " + lag + ")");
            }
            LockSupport.parkNanos(phasePollInterval.toNanos());
        }
    }

    private void advanceCutOver(final int instrumentId) {
        MigrationWithRevision cur = readOrThrow(instrumentId);
        casOrThrow(withPhase(cur.record(), Phase.CUT_OVER), cur.modRevision());
        // v1: the T-0081 fenced handoff, per-instrument and pre-initialized by the caller.
        // ADR 041: the venue cuts over itself once the record says CUT_OVER (VenueMigration).
        cutOver.cutOver(instrumentId, phaseTimeout);
    }

    private void advanceDone(final int instrumentId) {
        MigrationWithRevision cur = readOrThrow(instrumentId);
        MigrationRecord done = withPhase(cur.record(), Phase.DONE);
        casOrThrow(done, cur.modRevision());
        closeSubscription(instrumentId);
        emitAudit(AuditRecord.EventType.MIGRATION_COMPLETED, done, "OK", null);
        LOG.info("Migration {} complete", instrumentId);
    }

    private boolean isAborted(final int instrumentId) {
        return store.read(instrumentId)
            .map(rwr -> rwr.record().phase() == Phase.ABORTED)
            .orElse(false);
    }

    private void closeSubscription(final int instrumentId) {
        InstrumentEventStream.Subscription sub = subscriptions.remove(instrumentId);
        if (sub != null) {
            sub.close();
        }
    }

    private void abortWithError(final int instrumentId, final @Nullable String error) {
        closeSubscription(instrumentId);
        Optional<MigrationWithRevision> rwr = store.read(instrumentId);
        if (rwr.isEmpty()) {
            return;
        }
        MigrationRecord r = rwr.get().record();
        if (r.phase() == Phase.ABORTED || r.phase() == Phase.DONE) {
            return;
        }
        MigrationRecord aborted = new MigrationRecord(
            r.instrumentId(), r.sourceShardId(), r.targetShardId(),
            r.reason(), Phase.ABORTED, r.fenceSeqNum(),
            r.operatorOrPolicy(),
            r.startedAtEpochMillis(), System.currentTimeMillis(),
            error);
        store.compareAndWrite(aborted, rwr.get().modRevision());
        emitAudit(AuditRecord.EventType.MIGRATION_ABORTED, aborted, "FAILED", error);
    }

    private MigrationWithRevision readOrThrow(final int instrumentId) {
        return store.read(instrumentId).orElseThrow(() ->
            new IllegalStateException(
                "Migration record for instrument " + instrumentId + " disappeared"));
    }

    private void casOrThrow(final MigrationRecord next, final long expectedRev) {
        Optional<Long> r = store.compareAndWrite(next, expectedRev);
        if (r.isEmpty()) {
            throw new IllegalStateException(
                "CAS failed advancing migration phase to " + next.phase()
                + " for instrument " + next.instrumentId());
        }
    }

    private MigrationRecord withPhase(final MigrationRecord r, final Phase phase) {
        return new MigrationRecord(
            r.instrumentId(), r.sourceShardId(), r.targetShardId(),
            r.reason(), phase, r.fenceSeqNum(),
            r.operatorOrPolicy(),
            r.startedAtEpochMillis(), System.currentTimeMillis(),
            r.errorMessage());
    }

    private void emitAudit(final AuditRecord.EventType type, final MigrationRecord r,
                              final String outcome, final @Nullable String error) {
        AuditRecord.Outcome o = outcome.equals("OK")
            ? AuditRecord.Outcome.OK
            : outcome.equals("CANCELLED")
                ? AuditRecord.Outcome.ABORTED
                : AuditRecord.Outcome.FAILED;
        Map<String, String> ctx = new HashMap<>();
        ctx.put("instrumentId", Integer.toString(r.instrumentId()));
        ctx.put("sourceShardId", Integer.toString(r.sourceShardId()));
        ctx.put("targetShardId", Integer.toString(r.targetShardId()));
        ctx.put("phase", r.phase().name());
        ctx.put("reason", r.reason().name());
        ctx.put("fenceSeqNum", Long.toString(r.fenceSeqNum()));
        auditMirror.append(new AuditRecord(
            recordId(), type, r.operatorOrPolicy(), Map.copyOf(ctx),
            "migration " + r.phase() + " for instrument " + r.instrumentId(),
            o, error, System.currentTimeMillis()));
    }

    private static String recordId() {
        return System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /// Migrator settings — bundled as a record so the constructor doesn't
    /// explode with parameters.
    ///
    /// @param catchUpGapThreshold sequence-gap threshold below which catch-up is complete
    /// @param subscribeForwarderLagAbortThreshold subscribe-forwarder lag at which the migration aborts
    /// @param phasePollInterval poll interval between phase status checks
    /// @param phaseTimeout maximum time to wait for a single migration phase
    public record Settings(
        long catchUpGapThreshold,
        long subscribeForwarderLagAbortThreshold,
        Duration phasePollInterval,
        Duration phaseTimeout
    ) {
        /// Returns the default migrator settings.
        ///
        /// @return a settings instance with the default tuning values
        public static Settings defaults() {
            return new Settings(
                /*catchUpGapThreshold*/ 10L,
                /*forwarderLagAbortThreshold*/ 10_000L,
                /*phasePollInterval*/ Duration.ofMillis(20),
                /*phaseTimeout*/ Duration.ofSeconds(10));
        }
    }
}
