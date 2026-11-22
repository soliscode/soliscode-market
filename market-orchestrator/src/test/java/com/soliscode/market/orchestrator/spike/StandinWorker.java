/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.spike;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.handoff.HandoffRecord;
import com.soliscode.market.orchestrator.handoff.HandoffState;
import com.soliscode.market.orchestrator.handoff.HandoffStore;
import com.soliscode.market.orchestrator.handoff.HandoffStore.RecordWithRevision;
import com.soliscode.market.orchestrator.handoff.WorkerReport;
import com.soliscode.market.orchestrator.handoff.WorkerReportStore;

/// In-JVM stand-in for a real venue worker (matching primary / standby).
///
/// Accepts numbered work items via [#submit(long)], persists them to an
/// on-disk log file plus a shared audit log, and publishes its observable
/// state to etcd via [EtcdWorkerReportStore] so the coordinator can drive
/// the handoff state machine.
///
/// **Submit rules** (the contract that makes the coordinator's
/// fence-based handoff safe):
///
///   - STEADY + this worker is primary → ACCEPT
///   - DRAINING + this worker is primary → REJECT (fence is not yet known)
///   - AWAITING_REPLAY → REJECT (lease released)
///   - PROMOTING + this worker is new primary → ACCEPT iff seq-num > fence
///   - COMPLETE + this worker is new primary → ACCEPT iff seq-num > fence
///   - Anything else → REJECT
///
/// **Process boundary discipline.** Even though the IT runs two
/// StandinWorker instances in the same JVM, the protocol invariants
/// cannot depend on shared in-process state. The handoff record is read
/// from etcd on every submission; the disk log is the durable truth.
///
/// **Publish ordering.** Only the observer loop calls
/// [EtcdWorkerReportStore#publish] (every tick). submit() updates the
/// local report ref but does not publish. This makes publishes
/// serialized — the observer reads the current ref and publishes it,
/// always reflecting the most recent submit() update.
public final class StandinWorker {

    private static final Logger LOG = LoggerFactory.getLogger(StandinWorker.class);

    private final String workerId;
    private final Path logFile;
    private final Path sharedAuditLog;
    private final HandoffStore handoffStore;
    private final WorkerReportStore reportStore;

    private final AtomicReference<WorkerReport> report;

    public StandinWorker(final String workerIdArg,
                          final Path logFileArg,
                          final HandoffStore handoffStoreArg,
                          final WorkerReportStore reportStoreArg) {
        this.workerId = workerIdArg;
        this.logFile = logFileArg;
        this.sharedAuditLog = logFileArg.getParent().resolve("audit-log");
        this.handoffStore = handoffStoreArg;
        this.reportStore = reportStoreArg;
        this.report = new AtomicReference<>(WorkerReport.empty(workerIdArg));
        this.reportStore.publish(workerIdArg, report.get());
    }

    public String workerId() { return workerId; }
    public Path logFile() { return logFile; }

    /// Attempts to accept a work item with the given seq-num. See class
    /// javadoc for the submit-rules table.
    public SubmitResult submit(final long seqNum) {
        Optional<RecordWithRevision> r = handoffStore.read();
        if (r.isEmpty()) {
            return SubmitResult.REJECTED_NOT_PRIMARY;
        }
        HandoffRecord rec = r.get().record();
        if (!workerId.equals(rec.primaryId())) {
            return SubmitResult.REJECTED_NOT_PRIMARY;
        }
        HandoffState s = rec.state();
        switch (s) {
            case STEADY -> {
                // accepted
            }
            case DRAINING, AWAITING_REPLAY -> {
                return SubmitResult.REJECTED_FENCED;
            }
            case PROMOTING, COMPLETE -> {
                if (seqNum <= rec.fenceSeqNum()) {
                    return SubmitResult.REJECTED_FENCED;
                }
            }
        }

        // Append to both this worker's log and the shared audit log so
        // the standby can replay from a single source. Audit-log append
        // is the linearization point: once it returns, the item is
        // durably part of the record.
        appendToFile(sharedAuditLog, seqNum);
        appendToFile(logFile, seqNum);

        WorkerReport next = report.getAndUpdate(prev -> {
            WorkerReport updated = prev.withLastAccepted(seqNum);
            if ((s == HandoffState.PROMOTING || s == HandoffState.COMPLETE)
                    && (updated.firstAcceptedAfterPromotion() == 0
                        || updated.firstAcceptedAfterPromotion() < rec.fenceSeqNum() + 1)) {
                updated = updated.withFirstAcceptedAfterPromotion(seqNum);
            }
            return updated;
        });
        return SubmitResult.ACCEPTED;
    }

    /// Background observer loop. Polls the handoff record at
    /// `pollIntervalNanos`; on every tick, reconciles the worker's report
    /// against the current handoff state and publishes the latest report
    /// to etcd. Runs until `stopFlag` flips to true.
    public void runObserverLoop(final long pollIntervalNanos, final AtomicBoolean stopFlag) {
        while (!stopFlag.get()) {
            Optional<RecordWithRevision> r = handoffStore.read();
            if (r.isPresent()) {
                reconcile(r.get().record());
            }
            reportStore.publish(workerId, report.get());
            LockSupport.parkNanos(pollIntervalNanos);
        }
    }

    private void reconcile(final HandoffRecord rec) {
        if (rec.state() == HandoffState.DRAINING
                && workerId.equals(rec.primaryId())) {
            report.getAndUpdate(r -> r.withStopped(true));
        } else if (rec.state() == HandoffState.AWAITING_REPLAY
                && workerId.equals(rec.standbyId())) {
            long replayed = replayToFence(rec.fenceSeqNum());
            report.getAndUpdate(r -> r.withReplayed(replayed));
        } else if (rec.state() == HandoffState.STEADY
                && workerId.equals(rec.primaryId())) {
            // Clear stopped flag if we are the (possibly new) primary in
            // a steady epoch — i.e. we have been promoted.
            report.getAndUpdate(r -> r.withStopped(false));
        }
    }

    private void appendToFile(final Path path, final long seqNum) {
        try {
            Files.writeString(path,
                seqNum + "\n",
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
        } catch (final IOException e) {
            throw new RuntimeException(
                "worker " + workerId + " failed to append seq-num " + seqNum
                + " to " + path, e);
        }
    }

    /// Replay the shared audit log up to and including the fence.
    private long replayToFence(final long fence) {
        try {
            if (!Files.exists(sharedAuditLog)) {
                return fence == 0 ? 0 : 0;
            }
            long max = 0;
            for (final String line : Files.readAllLines(sharedAuditLog, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                long s = Long.parseLong(line.trim());
                if (s <= fence && s > max) {
                    max = s;
                }
            }
            return max >= fence ? fence : max;
        } catch (final IOException e) {
            throw new RuntimeException("standby replay failed", e);
        }
    }

    public enum SubmitResult {
        ACCEPTED,
        REJECTED_NOT_PRIMARY,
        REJECTED_FENCED
    }
}
