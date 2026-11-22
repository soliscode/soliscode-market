/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// One inbound order-entry request as the message-rate throttle sees it (Feature 027, Feature 042
/// design §4.3): its frame, the protocol it came on, its FIX `MsgType` (a FIXP message is weighed and
/// counted as its FIX counterpart, Rule THR-1) and, for FIXP, its sequence number, for the
/// `RefSeqNum` of a later reject.
///
/// A mutable holder, reused: the caller fills one per arrival, and the throttle fills its own from the
/// head of a queue before handing it back. The frame is not copied here; it is valid while the
/// buffer it points into is, which for a released message is until the next message is queued.
/// Single-threaded, on the session layer's poller thread.
public final class QueuedRequest {

    /// The sequence number of a request that has none (a FIX request, whose number is its own).
    public static final long NO_SEQ_NUM = -1L;

    private static final DirectBuffer EMPTY = new UnsafeBuffer(new byte[0]);

    private OrderEntryProtocol protocol = OrderEntryProtocol.FIX;
    private DirectBuffer buffer = EMPTY;
    private int offset;
    private int length;
    private long messageType;
    private long seqNum = NO_SEQ_NUM;

    /// Creates an empty request.
    public QueuedRequest() {
    }

    /// Fills the request with a FIX message.
    ///
    /// @param bufferArg the message's buffer
    /// @param offsetArg its offset
    /// @param lengthArg its length
    /// @param messageTypeArg its packed `MsgType`
    /// @return this request
    public QueuedRequest fix(final DirectBuffer bufferArg, final int offsetArg, final int lengthArg,
                             final long messageTypeArg) {
        return set(OrderEntryProtocol.FIX, bufferArg, offsetArg, lengthArg, messageTypeArg, NO_SEQ_NUM);
    }

    /// Fills the request.
    ///
    /// @param protocolArg the protocol it came on
    /// @param bufferArg its frame's buffer
    /// @param offsetArg the frame's offset
    /// @param lengthArg the frame's length
    /// @param messageTypeArg the packed `MsgType` of it or of its FIX counterpart
    /// @param seqNumArg its FIXP sequence number, or [#NO_SEQ_NUM]
    /// @return this request
    public QueuedRequest set(final OrderEntryProtocol protocolArg, final DirectBuffer bufferArg, final int offsetArg,
                             final int lengthArg, final long messageTypeArg, final long seqNumArg) {
        this.protocol = protocolArg;
        this.buffer = bufferArg;
        this.offset = offsetArg;
        this.length = lengthArg;
        this.messageType = messageTypeArg;
        this.seqNum = seqNumArg;
        return this;
    }

    /// Returns the protocol the request came on.
    ///
    /// @return the protocol
    public OrderEntryProtocol protocol() {
        return protocol;
    }

    /// Returns the buffer holding the frame.
    ///
    /// @return the buffer
    public DirectBuffer buffer() {
        return buffer;
    }

    /// Returns the frame's offset in [#buffer].
    ///
    /// @return the offset
    public int offset() {
        return offset;
    }

    /// Returns the frame's length.
    ///
    /// @return the length
    public int length() {
        return length;
    }

    /// Returns the packed FIX `MsgType` of the request, or of its FIX counterpart.
    ///
    /// @return the type
    public long messageType() {
        return messageType;
    }

    /// Returns the request's FIXP sequence number, or [#NO_SEQ_NUM].
    ///
    /// @return the number
    public long seqNum() {
        return seqNum;
    }
}
