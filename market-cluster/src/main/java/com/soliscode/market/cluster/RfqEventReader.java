/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.DirectBuffer;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

/// T-0614 (ADR 066): reads the RFQ service's events from its output records.
///
/// Thread safety: one reader thread. Each event read is a new object (RFQ's events are few, and a gateway
/// keeps them in its journal).
public final class RfqEventReader implements EventReader<RfqEvent> {

    private final RfqEventCodec codec = new RfqEventCodec();

    /// Creates the reader.
    public RfqEventReader() {
        // nothing to set
    }

    @Override
    public RfqEvent read(final DirectBuffer buffer, final int offset, final int length) {
        return codec.decode(buffer, offset);
    }

    @Override
    public int shortestBody() {
        return RfqProtocol.SHORTEST_EVENT_BODY;
    }

    @Override
    public int maxRecordLength() {
        return RfqProtocol.MAX_RECORD_LENGTH;
    }
}
