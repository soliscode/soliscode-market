/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.DirectBuffer;

import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderDecoder;

/// The venue's header on every outbound application message of its own schema (Feature 042 design
/// §5.1; a NotApplied, of the session schema, is stored and numbered without one): after the
/// SOFH and the SBE message header, `seqNum` (`uint64`), `sendingTimeEpochNs` (`uint64`) and
/// `possRetrans` (`uint8`, 0 or 1), little-endian. [FixpSession#append] writes the first two and
/// clears the third before storing; a connection sets `possRetrans` on its copy of a retransmitted
/// message. Offsets are from the frame's start.
///
/// Thread safety: constants only.
public final class FixpOutboundHeader {

    /// The venue's application schema id (design §5).
    public static final int APPLICATION_SCHEMA_ID = 300;

    /// Where `seqNum` is.
    public static final int SEQ_NUM_OFFSET = Sofh.HEADER_LENGTH + MessageHeaderDecoder.ENCODED_LENGTH;

    /// Where `sendingTimeEpochNs` is.
    public static final int SENDING_TIME_OFFSET = SEQ_NUM_OFFSET + Long.BYTES;

    /// Where `possRetrans` is.
    public static final int POSS_RETRANS_OFFSET = SENDING_TIME_OFFSET + Long.BYTES;

    /// The shortest outbound application message: the frame's headers and the venue's.
    public static final int MIN_LENGTH = POSS_RETRANS_OFFSET + 1;

    private static final int SCHEMA_ID_OFFSET = Sofh.HEADER_LENGTH + MessageHeaderDecoder.schemaIdEncodingOffset();

    private FixpOutboundHeader() {
    }

    /// Returns whether a stored frame is on the application schema, and so has the venue's header. A
    /// NotApplied (the session schema) is stored too and has none.
    ///
    /// @param buffer holds the frame
    /// @param offset where it starts
    /// @return whether it is
    public static boolean isApplication(final DirectBuffer buffer, final int offset) {
        return (buffer.getShort(offset + SCHEMA_ID_OFFSET, ByteOrder.LITTLE_ENDIAN) & 0xFFFF) == APPLICATION_SCHEMA_ID;
    }
}
