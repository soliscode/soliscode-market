/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.source;

import java.util.Arrays;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/// Reusable flyweight for one sequencer command-log frame, as written by
/// `SequencerLogWriter` (`market-sequencer`): an 8-byte sequence number
/// followed by the original command payload, verbatim. The payload is not
/// interpreted here; projections decode it with the transport codecs.
///
/// Thread safety: NOT thread-safe; owned by the feed thread.
public final class CommandLogRecord {

    private static final int INITIAL_CAPACITY = 512;

    private final UnsafeBuffer payloadView = new UnsafeBuffer(new byte[0]);
    private byte[] payload = new byte[INITIAL_CAPACITY];
    private long sequenceNumber;
    private int payloadLength;

    /// Creates an empty record; the command-log source decodes frames into it.
    public CommandLogRecord() {
    }

    /// Returns the sequencer-assigned sequence number.
    ///
    /// @return the sequencer-assigned sequence number
    public long sequenceNumber() {
        return sequenceNumber;
    }

    /// Returns the payload length in bytes.
    ///
    /// @return the payload length in bytes
    public int payloadLength() {
        return payloadLength;
    }

    /// A view over the payload bytes `[0, payloadLength())`, valid until the
    /// next record is decoded into this flyweight.
    ///
    /// @return the payload buffer
    public DirectBuffer payload() {
        payloadView.wrap(payload, 0, payloadLength);
        return payloadView;
    }

    /// Returns a copy of the payload bytes.
    ///
    /// @return a copy of the payload bytes
    public byte[] payloadCopy() {
        return Arrays.copyOf(payload, payloadLength);
    }

    /// Prepares the payload array for `length` bytes and records the header.
    ///
    /// @param sequenceNumberArg the frame's sequence number
    /// @param length the payload length
    /// @return the (possibly grown) backing array to fill
    byte[] prepare(final long sequenceNumberArg, final int length) {
        if (length > payload.length) {
            payload = new byte[Math.max(length, payload.length * 2)];
        }
        this.sequenceNumber = sequenceNumberArg;
        this.payloadLength = length;
        return payload;
    }
}
