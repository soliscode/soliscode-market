/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.DirectBuffer;

import com.soliscode.market.api.ClientBlock;

/// T-0616: what is a matching shard's own in the cluster's protocol ([ClusterProtocol] holds what
/// every shard shares): the length of a [ClusterProtocol#COMMAND]'s SBE `MatchingCommand`, the
/// client block behind a new order's (T-0520), the fill id's range (T-0511), and the lengths of the
/// kinds only a matching shard reads ([ClusterProtocol#SUSPENDED], [ClusterProtocol#SUSPENDED_END],
/// [ClusterProtocol#COLLAR], [ClusterProtocol#BOOK_REFRESH] and the `MIGRATE_*` kinds). Their kind
/// numbers stay in [ClusterProtocol], so that no number is given twice.
public final class MatchingProtocol {

    /// The length of the SBE `MatchingCommand` in a [ClusterProtocol#COMMAND] (it has no SBE header).
    public static final int COMMAND_LENGTH = 164;

    /// The longest client block (T-0520): what is left of an entry after its header and the
    /// command. It is `ClientBlock.MAX_LENGTH`.
    public static final int MAX_BLOCK_LENGTH = ClusterProtocol.MAX_MESSAGE_LENGTH - ClusterProtocol.HEADER_LENGTH
            - COMMAND_LENGTH;

    /// The highest command number a fill id holds (T-0511; `FillIdAllocator`, 39 bits). Past it
    /// nothing reaches the matching engine.
    public static final long FILL_ID_COMMAND_LIMIT = (1L << 39) - 1;

    private MatchingProtocol() {
    }

    /// T-0520: whether an ingress message of at least a header has a length that its kind can have,
    /// as a matching shard reads it: the shared kinds by [ClusterProtocol#wholeEntry], matching's own
    /// by their rules, and a kind that neither knows is left to the service, which ignores it. Only
    /// lengths are looked at, never a field's value, except the lengths that entries state.
    ///
    /// @param kind the message's kind, without its format version
    /// @param buffer the message
    /// @param offset where the message starts
    /// @param length the message's length, header included
    /// @return whether the service may read the message's body
    public static boolean wholeEntry(final int kind, final DirectBuffer buffer, final int offset, final int length) {
        if (ClusterProtocol.isShared(kind)) {
            return ClusterProtocol.wholeEntry(kind, buffer, offset, length);
        }
        int body = length - ClusterProtocol.HEADER_LENGTH;
        if (length > ClusterProtocol.MAX_MESSAGE_LENGTH || body < shortestBody(kind)) {
            return false;
        }
        if (kind == ClusterProtocol.COMMAND) {
            return body == COMMAND_LENGTH || body >= COMMAND_LENGTH + ClientBlock.MIN_LENGTH;
        }
        if (kind == ClusterProtocol.SUSPENDED) {
            return body <= MAX_BLOCK_LENGTH; // a block alone is no longer than one behind a command
        }
        if (kind == ClusterProtocol.SUSPENDED_END) {
            int stated = buffer.getShort(offset + ClusterProtocol.HEADER_LENGTH + Long.BYTES + Integer.BYTES)
                    & 0xFFFF;
            return stated <= ClusterProtocol.MAX_CLORDID_LENGTH && body == shortestBody(kind) + stated;
        }
        return true;
    }

    /// The shortest body of an ingress kind on a matching shard: what it reads of it at fixed offsets.
    ///
    /// @param kind the kind
    /// @return the length; 0 for a kind with no body, and for one this release does not know
    static int shortestBody(final int kind) {
        return switch (kind) {
            case ClusterProtocol.COMMAND -> COMMAND_LENGTH;
            case ClusterProtocol.SUSPENDED -> ClientBlock.MIN_LENGTH;
            case ClusterProtocol.COLLAR, ClusterProtocol.MIGRATE_ACTIVATE -> 12;
            case ClusterProtocol.SUSPENDED_END -> Long.BYTES + Integer.BYTES + Short.BYTES;
            case ClusterProtocol.BOOK_REFRESH -> 8;
            case ClusterProtocol.MIGRATE_BEGIN, ClusterProtocol.MIGRATE_FENCE, ClusterProtocol.MIGRATE_CANCEL -> 4;
            case ClusterProtocol.MIGRATE_LOAD -> 20;
            case ClusterProtocol.MIGRATE_APPLY -> 20 + COMMAND_LENGTH;
            default -> ClusterProtocol.shortestBody(kind);
        };
    }
}
