/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

import io.aeron.cluster.client.AeronCluster;

/// ADR 041 items 3 and 4 — a producer's connection to a shard's matching cluster ([ShardClient]),
/// with matching's own requests: a new order's command with its client block behind it (T-0520), an
/// order that entered suspended and its end (T-0543), a collar change, a move (T-0092) and a book
/// refresh (T-0266).
///
/// Thread safety: one thread, which calls [#send] and [#poll].
public final class ClusterCommandClient extends ShardClient<MatchingCommand> {

    private ClusterCommandClient(final Connection connection, final int producerIdArg, final int capacityArg,
            final long resendAfterNanosArg, final AckListener listenerArg) {
        super(connection, new MatchingCommandWriter(), producerIdArg, capacityArg, resendAfterNanosArg,
                listenerArg);
    }

    /// Connects to a cluster. Blocks until a leader accepts the session, for up to two minutes.
    ///
    /// @param aeronDirectoryName the client's media driver
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader replies (`aeron:udp?endpoint=host:0`)
    /// @param producerIdArg this producer's id
    /// @param capacityArg how many unacknowledged requests the outbox holds; a power of two
    /// @param resendAfterNanosArg how long a request waits for its ack before it is resent
    /// @param listenerArg receives the outcomes
    /// @return the client
    public static ClusterCommandClient connect(final String aeronDirectoryName, final String ingressEndpoints,
            final String egressChannel, final int producerIdArg, final int capacityArg,
            final long resendAfterNanosArg, final AckListener listenerArg) {
        return connect(aeronDirectoryName, ingressEndpoints, egressChannel,
                AeronCluster.Configuration.egressStreamId(), producerIdArg, capacityArg,
                resendAfterNanosArg, listenerArg);
    }

    /// T-0539: as [#connect(String, String, String, int, int, long, AckListener)], with the
    /// stream on which the leader replies: a process that is a client of several clusters gives each
    /// its own, so that no client takes another cluster's replies.
    ///
    /// @param aeronDirectoryName the media driver's directory
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader replies (`aeron:udp?endpoint=host:0`)
    /// @param egressStreamId the stream of the replies
    /// @param producerIdArg this producer's id
    /// @param capacityArg how many unacknowledged requests the outbox holds; a power of two
    /// @param resendAfterNanosArg how long a request waits for its ack before it is resent
    /// @param listenerArg receives the outcomes
    /// @return the client
    public static ClusterCommandClient connect(final String aeronDirectoryName, final String ingressEndpoints,
            final String egressChannel, final int egressStreamId, final int producerIdArg,
            final int capacityArg, final long resendAfterNanosArg, final AckListener listenerArg) {
        ClusterCommandClient client = new ClusterCommandClient(connection(aeronDirectoryName, ingressEndpoints,
                egressChannel, egressStreamId, producerIdArg), producerIdArg, capacityArg, resendAfterNanosArg,
                listenerArg);
        client.listen();
        return client;
    }

    /// T-0520: sends a new order's command with its client block behind it, keeping both until the
    /// request is acknowledged. The block's bytes are copied before this returns.
    ///
    /// @param command the command
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [MatchingProtocol#MAX_BLOCK_LENGTH]
    /// @return the request number, or -1 if the outbox is full
    public long send(final MatchingCommand command, final byte[] block, final int blockLength) {
        return send(command, block, blockLength, 0L);
    }

    /// T-0543: as [#send(MatchingCommand, byte[], int)], with the number of the client's message that
    /// the command came from. A replace's command has its block too (ADR 056, section 2).
    ///
    /// @param command the command
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [MatchingProtocol#MAX_BLOCK_LENGTH]
    /// @param clientSequence the client's sequence number, or 0
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long send(final MatchingCommand command, final byte[] block, final int blockLength,
            final long clientSequence) {
        checkBlock(blockLength);
        int length = writeCommand(command, clientSequence);
        encodeView.putBytes(length, block, 0, blockLength);
        return enqueue(encodeView, length + blockLength);
    }

    /// T-0520: sends an order that entered suspended ([ClusterProtocol#SUSPENDED]): its client block
    /// alone, kept in the outbox and acknowledged like a command.
    ///
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [MatchingProtocol#MAX_BLOCK_LENGTH]
    /// @return the request number, or -1 if the outbox is full
    public long sendSuspended(final byte[] block, final int blockLength) {
        return sendSuspended(block, blockLength, 0L);
    }

    /// T-0543: as [#sendSuspended(byte[], int)], with the number of the client's message.
    ///
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [MatchingProtocol#MAX_BLOCK_LENGTH]
    /// @param clientSequence the client's sequence number, or 0
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long sendSuspended(final byte[] block, final int blockLength, final long clientSequence) {
        checkBlock(blockLength);
        header(encodeView, ClusterProtocol.SUSPENDED, clientSequence);
        encodeView.putBytes(ClusterProtocol.HEADER_LENGTH, block, 0, blockLength);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + blockLength);
    }


    /// T-0543 (ADR 056, section 2): sends the end of a suspended order
    /// ([ClusterProtocol#SUSPENDED_END]), kept in the outbox and acknowledged like a command.
    ///
    /// @param orderId the order
    /// @param reason [ClusterProtocol#END_EXPIRED] or [ClusterProtocol#END_CANCELLED]
    /// @param clOrdId the `ClOrdID` of the client's cancel, at most
    ///        [ClusterProtocol#MAX_CLORDID_LENGTH] characters, or empty for an expiry; a character
    ///        above 0xFF is sent as `?`
    /// @param clientSequence the number of the client's cancel, or 0 for an expiry
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long sendSuspendedEnd(final long orderId, final int reason, final CharSequence clOrdId,
            final long clientSequence) {
        int size = clOrdId.length();
        if ((reason != ClusterProtocol.END_EXPIRED && reason != ClusterProtocol.END_CANCELLED)
                || size > ClusterProtocol.MAX_CLORDID_LENGTH) {
            throw new IllegalArgumentException("a suspended order's end with reason " + reason
                    + " and a ClOrdID of " + size + " characters");
        }
        header(encodeView, ClusterProtocol.SUSPENDED_END, clientSequence);
        encodeView.putLong(ClusterProtocol.HEADER_LENGTH, orderId);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH + Long.BYTES, reason);
        int at = ClusterProtocol.HEADER_LENGTH + Long.BYTES + Integer.BYTES;
        encodeView.putShort(at, (short) size);
        for (int i = 0; i < size; i++) {
            char c = clOrdId.charAt(i);
            encodeView.putByte(at + Short.BYTES + i, c <= 0xFF ? (byte) c : (byte) '?');
        }
        return enqueue(encodeView, at + Short.BYTES + size);
    }


    private static void checkBlock(final int blockLength) {
        if (blockLength < ClientBlock.MIN_LENGTH || blockLength > MatchingProtocol.MAX_BLOCK_LENGTH) {
            throw new IllegalArgumentException("client block of " + blockLength + " bytes; a block is "
                    + ClientBlock.MIN_LENGTH + " to " + MatchingProtocol.MAX_BLOCK_LENGTH);
        }
    }

    /// Sends a market-order collar change (ADR 041 item 2: configuration goes through the log).
    ///
    /// @param priceProtection the ordinal of the price-protection mode
    /// @param widthBps the width in basis points
    /// @param reference the ordinal of the collar reference
    /// @return the request number, or -1 if the outbox is full
    public long sendCollar(final int priceProtection, final int widthBps, final int reference) {
        header(encodeView, ClusterProtocol.COLLAR, 0L);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH, priceProtection);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH + 4, widthBps);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH + 8, reference);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + 12);
    }


    /// ADR 041 (T-0092): sends a migration request ([ClusterProtocol#MIGRATE_BEGIN], ...), kept in the
    /// outbox and acknowledged like a command.
    ///
    /// @param kind the request's kind
    /// @param body its body
    /// @param offset where the body starts
    /// @param length its length
    /// @return the request number, or -1 if the outbox is full
    public long sendMigration(final int kind, final DirectBuffer body, final int offset, final int length) {
        if (ClusterProtocol.HEADER_LENGTH + length > requestSlot) {
            throw new IllegalArgumentException("migration request of " + length + " bytes");
        }
        header(encodeView, kind, 0L);
        encodeView.putBytes(ClusterProtocol.HEADER_LENGTH, body, offset, length);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + length);
    }


    /// T-0266: asks for every book and trading state of the shard on the output stream, ended by a
    /// [ClusterProtocol#OUT_REFRESHED] record with `token`. Not kept in the outbox: the caller asks
    /// again if that record does not arrive.
    ///
    /// @param token identifies the request's end record
    /// @return whether it was sent
    public boolean requestBookRefresh(final long token) {
        if (incarnation() == 0L) {
            // T-0511: a shard with no incarnation writes nothing for a refresh, and the caller would
            // wait for records that never come. The caller asks again once the incarnation is known.
            return false;
        }
        control(ClusterProtocol.BOOK_REFRESH);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, token);
        return offerControl(ClusterProtocol.HEADER_LENGTH + 8);
    }

    /// T-0616: a matching command as a [ClusterProtocol#COMMAND] body: its SBE encoding, with no SBE
    /// header.
    private static final class MatchingCommandWriter implements CommandWriter<MatchingCommand> {
        private final SbeCodec codec = new SbeCodec();

        @Override
        public int write(final MatchingCommand command, final UnsafeBuffer buffer, final int offset) {
            ByteBuffer target = buffer.byteBuffer();
            if (target == null) {
                throw new IllegalStateException("The request's buffer is not a direct one");
            }
            return codec.encode(command, target, offset);
        }
    }
}
