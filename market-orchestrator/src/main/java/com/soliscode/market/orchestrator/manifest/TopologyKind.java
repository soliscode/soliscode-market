package com.soliscode.market.orchestrator.manifest;

/// Canonical deployment topology kinds per ADR-027.
///
///   - **A**: single JVM; dev/test only; orchestrator not deployed
///   - **B**: single host, multi-process with per-module active/standby
///   - **C**: two-host (standard production; etcd needs off-host arbiter)
///   - **D**: three-host with dedicated etcd quorum, cold-spare session, hot-standby coordinator
///   - **E**: two-region asymmetric DR (each region a Topology D internally)
public enum TopologyKind {
    A, B, C, D, E
}
