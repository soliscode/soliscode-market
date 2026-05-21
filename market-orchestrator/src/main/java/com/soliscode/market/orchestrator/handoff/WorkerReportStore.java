package com.soliscode.market.orchestrator.handoff;

/// Abstract store for per-worker [WorkerReport]s the coordinator reads to
/// drive the handoff state machine. Two implementations:
///
///   - `EtcdWorkerReportStore` — production, backed by jetcd writes to
///     `/market/orchestrator/workers/<workerId>`.
///   - `InMemoryWorkerReportStore` — spike / unit-test substitute backed
///     by a synchronized in-process map.
///
/// Workers call [#publish(String, WorkerReport)]; the coordinator uses the
/// `WorkerReportPoller` half (a super-interface so the coordinator does
/// not need write capability — it only reads).
public interface WorkerReportStore extends SeqNumFencedHandoff.WorkerReportPoller {

    /// Publishes a worker's current report.
    void publish(String workerId, WorkerReport report);

    /// Reads the worker's most-recently-published report, or
    /// [WorkerReport#empty(String)] when nothing has been published yet.
    WorkerReport read(String workerId);
}
