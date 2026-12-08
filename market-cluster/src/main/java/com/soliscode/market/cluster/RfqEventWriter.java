/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;

/// T-0614 (ADR 066, section 1): the RFQ service's events in its output, as [RfqEventCodec] writes them.
///
/// Thread safety: the service thread only.
final class RfqEventWriter implements EventWriter {

    private final RfqEventCodec codec = new RfqEventCodec();

    @Override
    public int write(final Object message, final UnsafeBuffer buffer, final int offset) {
        if (!(message instanceof RfqEvent event)) {
            return -1;
        }
        return codec.encode(event, buffer, offset);
    }

    @Override
    public int maxRecordLength() {
        return RfqProtocol.MAX_RECORD_LENGTH;
    }
}
