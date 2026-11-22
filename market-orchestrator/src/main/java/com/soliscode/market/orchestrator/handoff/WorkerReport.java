/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.handoff;

/// Snapshot a worker publishes to etcd so the coordinator can drive the
/// handoff state machine.
///
/// All four seq-num fields default to zero; the coordinator interprets
/// "0" as "this worker has not yet observed the relevant event."
///
/// @param workerId identity of the worker that published this report
/// @param lastAcceptedSeqNum the highest seq-num the worker has acknowledged
///   accepting (monotonic; only used by the primary role)
/// @param stopped `true` once the worker has stopped accepting further
///   work (it has reached the fence value the coordinator set, or has been
///   explicitly fenced out). Set by the worker when transitioning into the
///   drained state.
/// @param replayedSeqNum the highest seq-num the standby has replayed and
///   is ready to resume from. Only meaningful when this worker is in the
///   standby role.
/// @param firstAcceptedAfterPromotion the first seq-num the worker accepts
///   after promotion to primary. Should equal `fence + 1`. Zero until
///   promotion completes.
public record WorkerReport(
    String workerId,
    long lastAcceptedSeqNum,
    boolean stopped,
    long replayedSeqNum,
    long firstAcceptedAfterPromotion
) {
    /// Returns an empty report for a worker that has observed no events yet.
    ///
    /// @param workerId the worker the report is for
    /// @return a report with all sequence numbers zero and `stopped` false
    public static WorkerReport empty(final String workerId) {
        return new WorkerReport(workerId, 0, false, 0, 0);
    }

    /// Returns a copy with an updated last-accepted sequence number.
    ///
    /// @param seqNum the new last-accepted sequence number
    /// @return a copy with the updated sequence number
    public WorkerReport withLastAccepted(final long seqNum) {
        return new WorkerReport(workerId, seqNum, stopped, replayedSeqNum,
            firstAcceptedAfterPromotion);
    }

    /// Returns a copy with an updated stopped flag.
    ///
    /// @param isStopped whether the worker has stopped accepting work
    /// @return a copy with the updated stopped flag
    public WorkerReport withStopped(final boolean isStopped) {
        return new WorkerReport(workerId, lastAcceptedSeqNum, isStopped,
            replayedSeqNum, firstAcceptedAfterPromotion);
    }

    /// Returns a copy with an updated replayed sequence number.
    ///
    /// @param seqNum the new replayed sequence number
    /// @return a copy with the updated replayed sequence number
    public WorkerReport withReplayed(final long seqNum) {
        return new WorkerReport(workerId, lastAcceptedSeqNum, stopped, seqNum,
            firstAcceptedAfterPromotion);
    }

    /// Returns a copy with an updated first-accepted-after-promotion sequence number.
    ///
    /// @param seqNum the first sequence number accepted after promotion
    /// @return a copy with the updated sequence number
    public WorkerReport withFirstAcceptedAfterPromotion(final long seqNum) {
        return new WorkerReport(workerId, lastAcceptedSeqNum, stopped,
            replayedSeqNum, seqNum);
    }
}
