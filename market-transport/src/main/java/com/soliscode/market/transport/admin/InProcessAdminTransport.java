/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.admin;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminCommandHandler;
import com.soliscode.market.api.AdminResponse;

/// In-process AdminTransport implementation for Topology A.
///
/// Calls the AdminCommandHandler directly on the calling thread.
/// No serialization or network I/O.
///
/// Thread safety: thread-safe if the wrapped AdminCommandHandler is thread-safe.
/// The handler is called on the caller's thread.
public class InProcessAdminTransport implements AdminTransport {

    private final String name;
    private final AdminCommandHandler handler;

    /// Creates an in-process admin transport that delegates to the given handler.
    ///
    /// @param nameArg the logical name of the target process
    /// @param handlerArg the command handler to delegate to
    public InProcessAdminTransport(final String nameArg, final AdminCommandHandler handlerArg) {
        this.name = nameArg;
        this.handler = handlerArg;
    }

    @Override
    public AdminResponse send(final AdminCommand command) {
        return handler.handle(command);
    }

    @Override
    public String targetName() {
        return name;
    }

    @Override
    public void close() {
        // No resources to release for in-process transport
    }
}
