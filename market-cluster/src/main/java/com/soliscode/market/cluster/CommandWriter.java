/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.concurrent.UnsafeBuffer;

/// T-0616: how a shard's client writes its service's commands into the body of a
/// [ClusterProtocol#COMMAND] request ([ShardClient]).
///
/// Thread safety: the client's thread. A writer allocates nothing.
///
/// @param <C> the service's command
@FunctionalInterface
public interface CommandWriter<C> {

    /// Encodes a command.
    ///
    /// @param command the command
    /// @param buffer where the request is built; its `byteBuffer()` is a direct buffer
    /// @param offset where the command's body starts
    /// @return the body's length
    int write(C command, UnsafeBuffer buffer, int offset);

    /// T-0614 (ADR 066, section 3): the service's largest request, header included: the size of the
    /// client's slots.
    ///
    /// @return the length; matching's [ClusterProtocol#MAX_MESSAGE_LENGTH] by default
    default int maxRequestLength() {
        return ClusterProtocol.MAX_MESSAGE_LENGTH;
    }
}
