/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;

/// T-0192: receives every state-changing command routed by [AdminCommandRouter], with its outcome,
/// so the mutation is recorded with its principal and reason. The venue implementation publishes
/// an `ADMIN_AUDIT` frame on the admin broadcast (ADR-037 `admin-audit` topic).
///
/// Thread safety: implementations must be thread-safe; the router calls them from request threads.
@FunctionalInterface
public interface AdminAuditSink {

    /// A sink that records nothing (no admin broadcast in this process).
    AdminAuditSink NONE = (command, response) -> { };

    /// Records one routed mutation.
    ///
    /// @param command the command as routed
    /// @param response the target's response (its status is the outcome)
    void record(AdminCommand command, AdminResponse response);
}
