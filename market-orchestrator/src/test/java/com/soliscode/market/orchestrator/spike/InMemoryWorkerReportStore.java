/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.spike;

import java.util.concurrent.ConcurrentHashMap;

import com.soliscode.market.orchestrator.handoff.WorkerReport;
import com.soliscode.market.orchestrator.handoff.WorkerReportStore;

/// Spike-scope substitute for `EtcdWorkerReportStore`. Holds the per-worker
/// reports in a `ConcurrentHashMap`; publishes are atomic per-key.
///
/// Used only by the T-0081 spike's `SeqNumFencedHandoffIT`.
public final class InMemoryWorkerReportStore implements WorkerReportStore {

    private final ConcurrentHashMap<String, WorkerReport> reports = new ConcurrentHashMap<>();

    @Override
    public void publish(final String workerId, final WorkerReport report) {
        reports.put(workerId, report);
    }

    @Override
    public WorkerReport read(final String workerId) {
        WorkerReport r = reports.get(workerId);
        return r != null ? r : WorkerReport.empty(workerId);
    }

    @Override public long lastAcceptedSeqNum(final String workerId) {
        return read(workerId).lastAcceptedSeqNum();
    }

    @Override public boolean isStopped(final String workerId) {
        return read(workerId).stopped();
    }

    @Override public long replayedSeqNum(final String workerId) {
        return read(workerId).replayedSeqNum();
    }

    @Override public long firstAcceptedAfterPromotion(final String workerId) {
        return read(workerId).firstAcceptedAfterPromotion();
    }
}
