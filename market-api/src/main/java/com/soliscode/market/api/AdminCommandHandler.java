/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Server-side handler for admin commands received via AdminTransport. Feature 021.
///
/// Each target process provides one implementation that handles the subset
/// of `AdminCommandType` values relevant to that process. Commands not
/// recognised by an implementation return `AdminResponse` with
/// `status = NOT_FOUND`.
///
/// Thread safety: the handler is called from a single `AdminCommandListener`
/// thread per target process. Implementations must be thread-safe relative to the
/// process's own main thread (e.g. using `volatile` reads or hand-off queues
/// for state-changing commands).
///
/// Lease check: for state-changing commands (types that modify book or session state),
/// implementations must check whether the current process holds the active lease before
/// applying the command. If not, return `AdminResponseStatus.NOT_LEADER`.
public interface AdminCommandHandler {

    /// Handles the given admin command and returns a synchronous response.
    ///
    /// @param command the inbound admin command; never null
    ///
    /// @return the response to be returned to the admin process; never null
    AdminResponse handle(AdminCommand command);
}
