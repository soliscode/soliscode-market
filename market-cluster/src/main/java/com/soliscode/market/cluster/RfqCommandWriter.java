/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

/// T-0614 (ADR 066, section 1): an RFQ command in the body of a [ClusterProtocol#COMMAND] request, as
/// [RfqCommandCodec] writes it, with no number and no time: the shard numbers it and the log times it.
///
/// Thread safety: the client's thread.
public final class RfqCommandWriter implements CommandWriter<RfqCommand> {

    private final RfqCommandCodec codec = new RfqCommandCodec();

    /// Creates the writer.
    public RfqCommandWriter() {
        // nothing to set
    }

    /// The length of a command's body, for the gateway's check before it sends one ([#maxRequestLength]).
    ///
    /// @param command the command
    /// @return the body's length
    public static int bodyLength(final RfqCommand command) {
        return RfqCommandCodec.length(command);
    }

    @Override
    public int write(final RfqCommand command, final UnsafeBuffer buffer, final int offset) {
        return codec.encode(command, 0L, 0L, buffer, offset);
    }

    @Override
    public int maxRequestLength() {
        return RfqProtocol.MAX_REQUEST_LENGTH;
    }
}
