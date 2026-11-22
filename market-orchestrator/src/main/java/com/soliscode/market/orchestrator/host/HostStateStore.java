/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
    ///
    /// @param hostId the host whose report to read
    /// @return the host's most recent report, or empty if none is live
    Optional<HostStateReport> read(String hostId);

    /// Reads every currently-live host report.
    ///
    /// @return every currently-live host report
    List<HostStateReport> readAll();

    /// Agent-side publish.
    ///
    /// @param report the host's self-report to publish
    void publish(HostStateReport report);
}
