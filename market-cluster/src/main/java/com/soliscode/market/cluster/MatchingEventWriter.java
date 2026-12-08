/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.sbe.generated.MatchingEventEncoder;

/// T-0616: a matching shard's events in its output, SBE-encoded, with the ClOrdID echo of T-0269.
///
/// Thread safety: the service thread only.
final class MatchingEventWriter implements EventWriter {

    private static final int EVENT_CLORDID_OFFSET = MatchingEventEncoder.clOrdIdEncodingOffset();

    private final SbeCodec codec = new SbeCodec();
    /// T-0269: the order of the command being applied, whose events carry its ClOrdID; 0 for none.
    private long echoOrderId;
    private @Nullable DirectBuffer echoBuffer;
    private int echoOffset;

    @Override
    public int write(final Object message, final UnsafeBuffer buffer, final int offset) {
        if (!(message instanceof MatchingEvent event)) {
            return -1;
        }
        ByteBuffer target = buffer.byteBuffer();
        if (target == null) {
            throw new IllegalStateException("The output's buffer is not a direct one");
        }
        int length = codec.encodeEvent(event, target, offset);
        DirectBuffer echo = echoBuffer;
        if (echoOrderId != 0L && echo != null && event.orderId() == echoOrderId
                && buffer.getByte(offset + EVENT_CLORDID_OFFSET) == 0) {
            buffer.putBytes(offset + EVENT_CLORDID_OFFSET, echo, echoOffset, MatchingEventEncoder.clOrdIdLength());
        }
        return length;
    }

    /// T-0269: while a command is applied, its order's events carry the command's ClOrdID, where the
    /// matching engine left it out: a session process that never saw the command (the spare of the
    /// one that sent it) can tell the participant's order by it.
    ///
    /// @param orderId the command's order, or 0 when the command has been applied
    /// @param buffer the command, SBE-encoded
    /// @param offset where its ClOrdID starts
    void echoClOrdId(final long orderId, final DirectBuffer buffer, final int offset) {
        this.echoOrderId = buffer.getByte(offset) == 0 ? 0L : orderId;
        this.echoBuffer = buffer;
        this.echoOffset = offset;
    }
}
