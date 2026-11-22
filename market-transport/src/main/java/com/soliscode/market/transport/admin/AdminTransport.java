/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;

/// Request/response channel between the admin process and one target market process.
///
/// Topology A: implemented by `InProcessAdminTransport` (direct method call).
/// Topology B/C: implemented by `SocketAdminTransport` (length-prefixed TCP with SBE encoding).
///
/// Thread safety: `send()` may be called from multiple threads concurrently
/// (REST handler thread + QFJ session thread). Implementations must serialize access
/// to the underlying channel.
public interface AdminTransport {

    /// Sends an AdminCommand to the target process and blocks until a response is received
    /// or the configured timeout elapses.
    ///
    /// @param command the command to send; must not be null
    ///
    /// @return the response from the target process; never null
    /// @throws AdminTimeoutException if no response is received within market.admin.transport.timeout-ms
    AdminResponse send(AdminCommand command);

    /// Returns the logical name of the target process (e.g. "sequencer", "session").
    /// Used for logging and error messages.
    ///
    /// @return the logical target name, never null
    String targetName();

    /// Closes this transport and releases any associated resources.
    /// Idempotent.
    void close();
}
