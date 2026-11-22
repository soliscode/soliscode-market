/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.handoff;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.handoff.HandoffStore.RecordWithRevision;

/// Coordinator that drives a sequence-number-fenced primary→standby handoff.
///
/// The protocol's invariant: **no item with seq-num ≤ F can be accepted by
/// any process after the new primary has accepted seq-num F+1**, where F
/// is the seq-num the old primary actually stopped at (not a value the
/// coordinator pre-commits to). The coordinator discovers F from the old
/// primary's report after DRAINING takes effect, which removes the TOCTOU
/// race between coordinator-chooses-fence and primary-accepts-more.
///
/// State machine (driven by the coordinator, observed by workers via etcd):
///
///   STEADY → DRAINING → AWAITING_REPLAY → PROMOTING → COMPLETE → STEADY
///
/// In DRAINING the fence value is `0` (sentinel — "stop ASAP"); workers
/// in this state reject all submissions. When the old primary observes
/// DRAINING it stops accepting and publishes `stopped=true` along with
/// its current `lastAcceptedSeqNum`. The coordinator then transitions to
/// AWAITING_REPLAY with `fenceSeqNum` set to that observed value, and the
/// new primary later promotes starting at `fence + 1`.
///
/// CAS against the record's `modRevision` ensures two coordinators racing
/// the same protocol cannot both advance. The coordinator polls the
/// workers' reports (their own subkeys in etcd via
/// [SeqNumFencedHandoff.WorkerReportPoller]) and advances state once
/// preconditions are met.
///
/// This class is **not** thread-safe — call [#runOneHandoff] from a single
/// coordinator thread.
public final class SeqNumFencedHandoff {

    private static final Logger LOG = LoggerFactory.getLogger(SeqNumFencedHandoff.class);

    private final HandoffStore store;

    /// Creates a handoff driver over the given handoff store.
    ///
    /// @param storeArg the CAS-able handoff record store
    public SeqNumFencedHandoff(final HandoffStore storeArg) {
        this.store = storeArg;
    }

    /// Executes one full handoff cycle. Returns the identity of the
    /// newly-promoted primary when the cycle reaches COMPLETE.
    ///
    /// Preconditions: a [HandoffRecord] in [HandoffState#STEADY] must exist
    /// in the store with valid `primaryId` and `standbyId`. Use
    /// [#initialize(String, String)] once on the very first run.
    ///
    /// @param poller the per-worker report poller used to advance phases
    /// @param phaseTimeout the maximum time to wait for any single phase
    /// @return the identity of the newly-promoted primary
    public String runOneHandoff(final WorkerReportPoller poller, final Duration phaseTimeout) {
        RecordWithRevision current = readOrThrow();
        if (current.record().state() != HandoffState.STEADY) {
            throw new IllegalStateException(
                "Cannot start handoff from state " + current.record().state()
                + " — coordinator may be mid-cycle from a prior run");
        }
        String oldPrimaryId = current.record().primaryId();
        String oldStandbyId = current.record().standbyId();

        // Phase 1: STEADY → DRAINING (no fence yet; primary will stop ASAP).
        HandoffRecord draining = new HandoffRecord(
            current.record().epoch() + 1,
            HandoffState.DRAINING,
            oldPrimaryId,
            oldStandbyId,
            0L,
            oldPrimaryId);
        current = casAdvanceOrThrow(current, draining);
        LOG.info("handoff epoch={} → DRAINING (primary={}, standby={})",
            draining.epoch(), oldPrimaryId, oldStandbyId);

        // Phase 2: wait for old primary to report stopped=true. Its
        // lastAcceptedSeqNum at that point becomes the fence.
        long deadline = System.nanoTime() + phaseTimeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (poller.isStopped(oldPrimaryId)) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        if (!poller.isStopped(oldPrimaryId)) {
            throw new IllegalStateException(
                "Old primary " + oldPrimaryId
                + " did not report stopped within " + phaseTimeout);
        }
        long fence = poller.lastAcceptedSeqNum(oldPrimaryId);
        LOG.info("handoff epoch={} old primary {} stopped at lastAccepted={} (fence)",
            current.record().epoch(), oldPrimaryId, fence);

        // Phase 3: DRAINING → AWAITING_REPLAY with the discovered fence.
        HandoffRecord awaiting = new HandoffRecord(
            current.record().epoch() + 1,
            HandoffState.AWAITING_REPLAY,
            oldPrimaryId,
            oldStandbyId,
            fence,
            null /* lease released */);
        current = casAdvanceOrThrow(current, awaiting);

        // Phase 4: wait for standby to report it replayed to fence.
        deadline = System.nanoTime() + phaseTimeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (poller.replayedSeqNum(oldStandbyId) >= fence) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        long replayed = poller.replayedSeqNum(oldStandbyId);
        if (replayed < fence) {
            throw new IllegalStateException(
                "Standby " + oldStandbyId
                + " did not replay to fence " + fence + " within " + phaseTimeout
                + " (got " + replayed + ")");
        }
        LOG.info("handoff epoch={} standby {} replayed to {}",
            current.record().epoch(), oldStandbyId, replayed);

        // Phase 5: AWAITING_REPLAY → PROMOTING (swap roles).
        String newPrimaryId = oldStandbyId;
        String newStandbyId = oldPrimaryId;
        HandoffRecord promoting = new HandoffRecord(
            current.record().epoch() + 1,
            HandoffState.PROMOTING,
            newPrimaryId,
            newStandbyId,
            fence,
            newPrimaryId);
        current = casAdvanceOrThrow(current, promoting);

        // Phase 6: wait for the new primary to accept first item > fence.
        deadline = System.nanoTime() + phaseTimeout.toNanos();
        while (System.nanoTime() < deadline) {
            long first = poller.firstAcceptedAfterPromotion(newPrimaryId);
            if (first >= fence + 1) {
                break;
            }
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        long newPrimaryFirst = poller.firstAcceptedAfterPromotion(newPrimaryId);
        if (newPrimaryFirst < fence + 1) {
            throw new IllegalStateException(
                "New primary " + newPrimaryId
                + " did not accept seq-num ≥ " + (fence + 1)
                + " within " + phaseTimeout
                + " (got " + newPrimaryFirst + ")");
        }
        LOG.info("handoff epoch={} new primary {} accepted first seq-num {}",
            current.record().epoch(), newPrimaryId, newPrimaryFirst);

        // Phase 7: PROMOTING → COMPLETE → STEADY (next epoch).
        HandoffRecord complete = new HandoffRecord(
            current.record().epoch() + 1,
            HandoffState.COMPLETE,
            newPrimaryId, newStandbyId, fence, newPrimaryId);
        current = casAdvanceOrThrow(current, complete);

        HandoffRecord nextSteady = new HandoffRecord(
            current.record().epoch() + 1,
            HandoffState.STEADY,
            newPrimaryId, newStandbyId, fence, newPrimaryId);
        casAdvanceOrThrow(current, nextSteady);

        return newPrimaryId;
    }

    /// Idempotently writes the initial STEADY record. Returns true if it
    /// created the record, false if one already existed.
    ///
    /// @param primaryId the initial primary's identity
    /// @param standbyId the initial standby's identity
    /// @return `true` if the record was created, `false` if one already existed
    public boolean initialize(final String primaryId, final String standbyId) {
        Optional<RecordWithRevision> existing = store.read();
        if (existing.isPresent()) {
            return false;
        }
        Optional<Long> rev = store.compareAndWrite(
            HandoffRecord.initial(primaryId, standbyId), 0);
        return rev.isPresent();
    }

    private RecordWithRevision readOrThrow() {
        return store.read().orElseThrow(() ->
            new IllegalStateException("no handoff record present — call initialize() first"));
    }

    private RecordWithRevision casAdvanceOrThrow(final RecordWithRevision from,
                                                   final HandoffRecord to) {
        Optional<Long> newRev = store.compareAndWrite(to, from.modRevision());
        if (newRev.isEmpty()) {
            throw new IllegalStateException(
                "CAS failed advancing from epoch=" + from.record().epoch()
                + " state=" + from.record().state()
                + " to epoch=" + to.epoch() + " state=" + to.state()
                + " — another coordinator advanced first");
        }
        return new RecordWithRevision(to, newRev.get());
    }

    /// Polls the per-worker reports the coordinator depends on to advance
    /// the protocol. In the spike each method consults etcd via
    /// [com.soliscode.market.orchestrator.etcd.EtcdWorkerReportStore].
    public interface WorkerReportPoller {
        /// Returns the highest sequence number the worker has accepted.
        ///
        /// @param workerId the worker to query
        /// @return the worker's last accepted sequence number
        long lastAcceptedSeqNum(String workerId);

        /// Returns whether the worker has stopped accepting input.
        ///
        /// @param workerId the worker to query
        /// @return `true` if the worker has stopped
        boolean isStopped(String workerId);

        /// Returns the highest sequence number the worker has replayed.
        ///
        /// @param workerId the worker to query
        /// @return the worker's replayed sequence number
        long replayedSeqNum(String workerId);

        /// Returns the first sequence number the worker accepted after promotion.
        ///
        /// @param workerId the worker to query
        /// @return the first sequence number accepted after promotion
        long firstAcceptedAfterPromotion(String workerId);
    }
}
