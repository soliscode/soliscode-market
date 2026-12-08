/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.sbe.generated.MatchingEventEncoder;

/// T-0616: a matching shard's events, SBE-decoded from its output's records.
///
/// Thread safety: one reader thread.
public final class MatchingEventReader implements EventReader<MatchingEvent> {

    /// The shortest body of a matching event's record: the SBE block of a `MatchingEvent`.
    public static final int SHORTEST_BODY = MatchingEventEncoder.BLOCK_LENGTH;

    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer decodeView = new UnsafeBuffer(decodeBuffer);

    /// Creates a reader, with a decode buffer of its own.
    public MatchingEventReader() {
        // The buffers are the fields'.
    }

    @Override
    public MatchingEvent read(final DirectBuffer buffer, final int offset, final int length) {
        decodeView.putBytes(0, buffer, offset, length);
        return codec.decode(decodeBuffer, 0);
    }

    @Override
    public int shortestBody() {
        return SHORTEST_BODY;
    }
}
