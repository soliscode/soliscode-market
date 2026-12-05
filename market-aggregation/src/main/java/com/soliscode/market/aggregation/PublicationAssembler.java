/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

/// T-0584 (ADR 058, section 4) — a gateway's reading of a replica's publication messages, apart from
/// Aeron: it checks each message's header, keeps the sequence, and puts a publication's parts
/// together. The [TotalsClient] applies what it gives.
///
/// - A whole publication is always taken.
/// - A publication of changes is taken only if it is the next in sequence, from the replica start that
///   the copy came from; otherwise, while the copy is held, it is a gap.
/// - A part that does not follow the one before (a lost message) drops the publication being put
///   together; a whole one lost so asks for another.
///
/// Thread safety: one thread.
final class PublicationAssembler {

    /// The largest publication body that is taken.
    static final int MAX_BODY = Integer.MAX_VALUE - 8;

    /// What a message gave.
    enum Kind {
        /// Nothing to apply: not a publication of this version, a part of one, or changes while no
        /// copy is held.
        NOTHING,
        /// A whole publication, complete.
        WHOLE,
        /// The next publication of changes, complete.
        CHANGES,
        /// A gap in the sequence, or another replica start, while a copy is held: drop it and ask for
        /// a whole publication.
        GAP,
        /// A part of a whole publication was lost: ask for another.
        LOST
    }

    /// What a message gave, with the publication's body when it is complete.
    ///
    /// @param kind what it is
    /// @param body the body of a complete publication, else `null`
    /// @param expected for a gap, the sequence number that was expected
    /// @param sequence the message's sequence number
    record Result(Kind kind, byte @Nullable [] body, long expected, long sequence) {
        static final Result NOTHING = new Result(Kind.NOTHING, null, 0L, 0L);
    }

    /// One message of a publication, read from its header.
    ///
    /// @param start the replica's start id
    /// @param sequence the subscription's sequence number
    /// @param kind [TotalsProtocol#WHOLE] or [TotalsProtocol#CHANGES]
    /// @param total the body's whole length
    /// @param at where this part starts in the body
    /// @param length how many bytes this part has
    record Part(long start, long sequence, int kind, int total, int at, int length) {
    }

    private long startId;
    private long sequence;
    private byte @Nullable [] body;
    private long bodySequence;
    private int bodyReceived;

    /// Creates the reader.
    PublicationAssembler() {
    }

    /// Reads a message's header.
    ///
    /// @param buffer the message
    /// @param offset where it starts
    /// @param length its length
    /// @return the part, or `null` if it is not a publication message of this version, or its header is
    ///         not consistent
    static @Nullable Part partOf(final DirectBuffer buffer, final int offset, final int length) {
        if (length < TotalsProtocol.HEADER_LENGTH
                || buffer.getInt(offset + TotalsProtocol.TYPE_OFFSET) != TotalsProtocol.PUBLICATION
                || buffer.getInt(offset + TotalsProtocol.VERSION_OFFSET) != ReadBackProtocol.VERSION) {
            return null;
        }
        Part part = new Part(buffer.getLong(offset + TotalsProtocol.START_ID_OFFSET),
                buffer.getLong(offset + TotalsProtocol.SEQUENCE_OFFSET),
                buffer.getInt(offset + TotalsProtocol.KIND_OFFSET), buffer.getInt(offset + TotalsProtocol.TOTAL_OFFSET),
                buffer.getInt(offset + TotalsProtocol.CHUNK_OFFSET_OFFSET),
                buffer.getInt(offset + TotalsProtocol.CHUNK_LENGTH_OFFSET));
        return consistent(part, length) ? part : null;
    }

    private static boolean consistent(final Part part, final int length) {
        boolean kind = part.kind() == TotalsProtocol.WHOLE || part.kind() == TotalsProtocol.CHANGES;
        boolean bounds = part.total() >= 0 && part.total() <= MAX_BODY && part.at() >= 0 && part.length() >= 0;
        return kind && bounds && (long) part.at() + part.length() <= part.total()
                && TotalsProtocol.HEADER_LENGTH + part.length() <= length;
    }

    /// Takes one message.
    ///
    /// @param buffer the message
    /// @param offset where it starts
    /// @param length its length
    /// @param held whether the gateway holds a copy now
    /// @return what it gave
    Result take(final DirectBuffer buffer, final int offset, final int length, final boolean held) {
        Part part = partOf(buffer, offset, length);
        if (part == null) {
            return Result.NOTHING;
        }
        if (part.kind() == TotalsProtocol.CHANGES
                && !(held && part.start() == startId && part.sequence() == sequence + 1)) {
            return held ? new Result(Kind.GAP, null, sequence + 1, part.sequence()) : Result.NOTHING;
        }
        if (part.at() == 0) {
            body = new byte[part.total()];
            bodySequence = part.sequence();
            bodyReceived = 0;
        }
        byte[] assembling = body;
        if (assembling == null || bodySequence != part.sequence() || part.at() != bodyReceived) {
            body = null;
            return part.kind() == TotalsProtocol.WHOLE ? new Result(Kind.LOST, null, 0L, part.sequence())
                    : Result.NOTHING;
        }
        buffer.getBytes(offset + TotalsProtocol.HEADER_LENGTH, assembling, part.at(), part.length());
        bodyReceived += part.length();
        if (bodyReceived < part.total()) {
            return Result.NOTHING;
        }
        body = null;
        sequence = part.sequence();
        if (part.kind() == TotalsProtocol.WHOLE) {
            startId = part.start();
            return new Result(Kind.WHOLE, assembling, 0L, part.sequence());
        }
        return new Result(Kind.CHANGES, assembling, 0L, part.sequence());
    }

    /// Drops the publication being put together: the copy was dropped.
    void reset() {
        body = null;
    }
}
