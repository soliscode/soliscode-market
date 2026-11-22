/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.session;

/// Per-region binding record naming which host the active session
/// process currently runs on.
///
/// Persisted in etcd at `/market/orchestrator/session/<region>/active-binding`.
/// Watched by the session-side `SessionColdSpareController` (lives in
/// `market-session`); on observing its own host id, the controller
/// binds the QFJ acceptor and accepts logons.
///
/// Bound at venue startup with the manifest's active session host;
/// rewritten by [SessionFailoverPolicy] on host failure or operator
/// command.
///
/// @param region region identifier (matches the manifest's `region`)
/// @param activeHostId host the session-active process runs on
/// @param boundAtEpochMillis when this binding was written (audit / debug)
/// @param boundByOperator identity that wrote this binding — operator
///   name for manual bind; policy-component identifier for automated
public record SessionBinding(
    String region,
    String activeHostId,
    long boundAtEpochMillis,
    String boundByOperator
) {
    /// Validates that the region, active host, and operator are present.
    public SessionBinding {
        if (region == null || region.isBlank()) {
            throw new IllegalArgumentException("region required");
        }
        if (activeHostId == null || activeHostId.isBlank()) {
            throw new IllegalArgumentException("activeHostId required");
        }
        if (boundByOperator == null || boundByOperator.isBlank()) {
            throw new IllegalArgumentException("boundByOperator required");
        }
    }
}
