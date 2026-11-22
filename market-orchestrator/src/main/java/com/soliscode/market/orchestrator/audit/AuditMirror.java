/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.audit;

import java.util.List;

/// Abstract cross-process-visible mirror of orchestrator audit records.
///
/// Two implementations:
///
///   - `EtcdAuditMirror` — production, jetcd-backed at
///     `/market/orchestrator/audit-mirror/<recordId>`.
///   - In-memory test substitute (in `src/test`) for unit-testing
///     audit emission without etcd.
///
/// **This is not the source of truth.** Per Rule OBS-3, audit records
/// dual-write to (a) the matching command log via `AUDIT_EVENT` admin
/// command and (b) the orchestrator's local Chronicle Queue. This
/// mirror exists for cross-process visibility from coordinator standbys
/// and operator tooling.
public interface AuditMirror {

    /// Append an audit record. Best-effort — failures are logged but do
    /// not fail the originating action.
    ///
    /// @param record the audit record to append
    void append(AuditRecord record);

    /// Read every audit record currently mirrored.
    ///
    /// @return all mirrored audit records, in append order
    List<AuditRecord> readAll();
}
