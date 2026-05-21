package com.soliscode.market.orchestrator.host;

import java.util.List;
import java.util.Optional;

/// Abstract store for per-host agent reports.
///
/// Two implementations:
///
///   - `EtcdHostStateStore` — production, jetcd-backed with TTL'd keys.
///   - In-memory test substitute (in `src/test`) for unit-testing
///     coordinator components without etcd.
///
/// Unlike CAS-based stores (manifest, deploy state, migration), this
/// one does not use CAS — agents are the sole writers of their own
/// report keys; the coordinator only reads. Last-write-wins by the
/// agent is the correct semantic.
public interface HostStateStore {

    /// Reads one host's most recent report.
    Optional<HostStateReport> read(String hostId);

    /// Reads every currently-live host report.
    List<HostStateReport> readAll();

    /// Agent-side publish.
    void publish(HostStateReport report);
}
