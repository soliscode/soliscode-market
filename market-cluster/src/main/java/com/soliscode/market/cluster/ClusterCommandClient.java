/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.function.LongConsumer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

import io.aeron.Publication;
import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.client.EgressListener;
import io.aeron.exceptions.TimeoutException;
import io.aeron.logbuffer.Header;

/// ADR 041 items 3 and 4 — a producer's connection to a shard's matching cluster: it numbers each
/// request, keeps it in an outbox until the leader acknowledges it, and sends the outbox in order,
/// with at most [#WINDOW] requests sent and unacknowledged at a time. After a leader change, a gap
/// refusal, or no acknowledgement for a while, it goes back to the oldest unacknowledged request
/// and sends forward from there. The service discards a resend it has applied ([ProducerMarks]) and
/// acknowledges it as a duplicate.
///
/// The outbox here is in memory, which covers a leader change. Surviving a restart of the producer
/// itself needs it on disk (ADR 041 item 4); that is part of the cluster build.
///
/// Thread safety: one thread, which calls [#send] and [#poll].
public final class ClusterCommandClient implements AutoCloseable {

    /// Receives the outcome of each request.
    @FunctionalInterface
    public interface AckListener {

        /// A request's outcome, from the leader.
        ///
        /// @param requestNumber the request
        /// @param outcome [ClusterProtocol#APPLIED], [ClusterProtocol#DUPLICATE] or
        ///        [ClusterProtocol#STALE_EPOCH]
        /// @param commandNumber the command number it was applied as, 0 if not applied
        void onAck(long requestNumber, int outcome, long commandNumber);
    }

    /// The most requests sent and not yet acknowledged.
    public static final int WINDOW = 1024;
    /// T-0543: what a send answers once this producer is fenced: the request is not kept.
    public static final long FENCED = -2L;
    /// T-0543: how long a request for an epoch waits for its answer before it is made again.
    private static final long OPEN_INTERVAL_NANOS = 500_000_000L;

    private static final Logger LOG = LoggerFactory.getLogger(ClusterCommandClient.class);
    private static final int SLOT = ClusterProtocol.MAX_MESSAGE_LENGTH;
    /// T-0520: the outbox's bytes for each request that it may hold. Requests are of different
    /// lengths (a new order's has its client block), so the outbox is a ring of bytes, not of slots
    /// of the longest request.
    private static final int OUTBOX_BYTES_PER_REQUEST = 512;
    /// The least time between two rewinds asked for by gap refusals: the refusals of the requests
    /// sent behind a lost one arrive together, and one rewind answers them all.
    private static final long REWIND_INTERVAL_NANOS = 1_000_000L;
    /// An idle client sends a keepalive this often, well inside the cluster's session timeout
    /// (10 s by default), so that a producer that sends nothing for a while (a cold spare, a quiet
    /// night) keeps its session.
    private static final long KEEPALIVE_INTERVAL_NANOS = 1_000_000_000L;
    /// How long [#connect] waits for a leader: the members may still be starting.
    private static final long CONNECT_TIMEOUT_NANOS = 120_000_000_000L;
    /// T-0511: how long the first proposal of the incarnation waits for its answer before it is sent
    /// again. The wait doubles with each proposal, up to [#PROPOSE_INTERVAL_MAX_NANOS]: a client that
    /// cannot hear its answers must not fill the log with proposals.
    private static final long PROPOSE_INTERVAL_NANOS = 20_000_000L;
    private static final long PROPOSE_INTERVAL_MAX_NANOS = 1_000_000_000L;

    private AeronCluster cluster;
    private final Holder holder;
    private final Connector connector;
    private final int producerId;
    /// T-0543: the epoch that the shard gave this producer, 0 until it has given one.
    private volatile int epoch;
    /// T-0543: the last request acknowledged when the epoch was given: the requests after it are
    /// numbered from 1 in the epoch.
    private long epochBase;
    private boolean openPending;
    private long openToken;
    /// T-0588 (ADR 060, section 2): the lease token each open carries; 0 for a producer that holds no
    /// lease.
    private volatile long leaseToken;
    private long lastOpenNanos;
    /// T-0543: the number of the fence record of this producer's epoch, 0 until it is given.
    private volatile long fenceRecord;
    /// T-0513: the log incarnation of that fence record, which with its number is its identity.
    private volatile long fenceIncarnation;
    /// T-0543: the highest epoch in a fence record of this producer that was read while this
    /// client's own was not known yet; judged once it is.
    private int fenceEpochSeen;
    private volatile boolean fenced;
    private FenceListener fenceListener = reason -> { };
    private ReplayRefusalListener replayRefusalListener = (from, oldest) -> { };
    /// T-0543: the incarnation that this client first learnt of the shard's log; another one later
    /// is a log restored under it.
    private volatile long logIncarnation;
    /// T-0543: the incarnation that this client last asked the shard to fork its log to ([#sendFork]):
    /// the shard's change to it is this client's own doing, not a log restored under it.
    private long forkedTo;
    private boolean stopAtRestore;
    private long aliveIntervalNanos;
    private long lastRequestNanos = System.nanoTime();
    private final int capacity;
    private final int mask;
    private final UnsafeBuffer outbox;
    private final int outboxBytes;
    /// Where each request starts, as a count of bytes written since the start; its place in the
    /// ring is that count modulo [#outboxBytes]. A request is never split over the ring's end.
    private final long[] starts;
    private final int[] lengths;
    /// Where the next request is written, as a count of bytes since the start.
    private long outboxTail;
    private final long resendAfterNanos;
    private AckListener listener;
    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer encodeBuffer = BufferUtil.allocateDirectAligned(SLOT, 64);
    private final UnsafeBuffer encodeView = new UnsafeBuffer(encodeBuffer);
    private final UnsafeBuffer controlBuffer = new UnsafeBuffer(new byte[SLOT]);

    /// The last request put in the outbox.
    private long requestNumber;
    private volatile @Nullable ShardFreshness freshness;
    /// The last request offered to the cluster, in this pass over the outbox.
    private long sentThrough;
    /// The highest request ever offered: a request offered again at or below it is a resend.
    private long highestSent;
    private long ackedThrough;
    private long lastProgressNanos = System.nanoTime();
    private boolean rewindPending;
    private long lastRewindNanos;
    private long resends;
    private boolean closed;
    private long lastIngressNanos = System.nanoTime();
    private Runnable newLeaderListener = () -> { };
    private LongConsumer recordsListener = number -> { };
    /// T-0511: proposes the log's incarnation; not on the path of a request.
    private final SecureRandom random = new SecureRandom();
    /// T-0511: the shard's log incarnation, 0 until the answer to this connection's proposal.
    private volatile long incarnation;
    private volatile long restoreBoundary;
    private long lastProposalNanos = System.nanoTime() - PROPOSE_INTERVAL_NANOS;
    private long proposalIntervalNanos = PROPOSE_INTERVAL_NANOS;
    /// T-0511: the shard refused a request as of another format version: nothing more is sent.
    private volatile boolean wrongVersion;

    private ClusterCommandClient(final AeronCluster clusterArg, final Holder holderArg, final Connector connectorArg,
            final int producerIdArg, final int capacityArg, final long resendAfterNanosArg,
            final AckListener listenerArg) {
        if (Integer.bitCount(capacityArg) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two: " + capacityArg);
        }
        this.cluster = clusterArg;
        this.holder = holderArg;
        this.connector = connectorArg;
        this.producerId = producerIdArg;
        this.capacity = capacityArg;
        this.mask = capacityArg - 1;
        this.outboxBytes = Math.max(capacityArg * OUTBOX_BYTES_PER_REQUEST, 2 * SLOT);
        this.outbox = new UnsafeBuffer(BufferUtil.allocateDirectAligned(outboxBytes, 64));
        this.starts = new long[capacityArg];
        this.lengths = new int[capacityArg];
        this.resendAfterNanos = resendAfterNanosArg;
        this.listener = listenerArg;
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
        Holder holder = new Holder();
        Connector connector = () -> {
            long deadline = System.nanoTime() + CONNECT_TIMEOUT_NANOS;
            while (true) {
                try {
                    return AeronCluster.connect(new AeronCluster.Context()
                            .aeronDirectoryName(aeronDirectoryName)
                            .ingressChannel("aeron:udp?term-length=64k")
                            .ingressEndpoints(ingressEndpoints)
                            .egressChannel(egressChannel)
                            .egressStreamId(egressStreamId)
                            .credentialsSupplier(new ClusterFormatCredentials())
                            .egressListener(holder));
                } catch (final TimeoutException e) {
                    // No leader yet (the members are starting, or electing): try again.
                    if (System.nanoTime() - deadline > 0) {
                        throw e;
                    }
                    LOG.info("Producer {}: no cluster leader yet ({}); retrying", producerIdArg, e.getMessage());
                }
            }
        };
        ClusterCommandClient client = new ClusterCommandClient(connector.connect(), holder, connector, producerIdArg,
                capacityArg, resendAfterNanosArg, listenerArg);
        holder.client = client;
        return client;
    }

    /// Sends a command, keeping it until it is acknowledged.
    ///
    /// @param command the command
    /// @return the request number, or -1 if the outbox is full
    public long send(final MatchingCommand command) {
        return send(command, 0L);
    }

    /// T-0543: as [#send(MatchingCommand)], with the number of the client's message that the command
    /// came from.
    ///
    /// @param command the command
    /// @param clientSequence the client's sequence number, or 0 for a command that the producer made
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long send(final MatchingCommand command, final long clientSequence) {
        header(encodeView, ClusterProtocol.COMMAND, clientSequence);
        int length = ClusterProtocol.HEADER_LENGTH + codec.encode(command, encodeBuffer, ClusterProtocol.HEADER_LENGTH);
        return enqueue(encodeView, length);
    }

    /// T-0520: sends a new order's command with its client block behind it, keeping both until the
    /// request is acknowledged. The block's bytes are copied before this returns.
    ///
    /// @param command the command
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [ClusterProtocol#MAX_BLOCK_LENGTH]
    /// @return the request number, or -1 if the outbox is full
    public long send(final MatchingCommand command, final byte[] block, final int blockLength) {
        return send(command, block, blockLength, 0L);
    }

    /// T-0543: as [#send(MatchingCommand, byte[], int)], with the number of the client's message that
    /// the command came from. A replace's command has its block too (ADR 056, section 2).
    ///
    /// @param command the command
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [ClusterProtocol#MAX_BLOCK_LENGTH]
    /// @param clientSequence the client's sequence number, or 0
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long send(final MatchingCommand command, final byte[] block, final int blockLength,
            final long clientSequence) {
        checkBlock(blockLength);
        header(encodeView, ClusterProtocol.COMMAND, clientSequence);
        int length = ClusterProtocol.HEADER_LENGTH + codec.encode(command, encodeBuffer, ClusterProtocol.HEADER_LENGTH);
        encodeView.putBytes(length, block, 0, blockLength);
        return enqueue(encodeView, length + blockLength);
    }

    /// T-0520: sends an order that entered suspended ([ClusterProtocol#SUSPENDED]): its client block
    /// alone, kept in the outbox and acknowledged like a command.
    ///
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [ClusterProtocol#MAX_BLOCK_LENGTH]
    /// @return the request number, or -1 if the outbox is full
    public long sendSuspended(final byte[] block, final int blockLength) {
        return sendSuspended(block, blockLength, 0L);
    }

    /// T-0543: as [#sendSuspended(byte[], int)], with the number of the client's message.
    ///
    /// @param block the client block's bytes, from offset 0
    /// @param blockLength the block's length, at most [ClusterProtocol#MAX_BLOCK_LENGTH]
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

    /// T-0543 (ADR 056, section 2): sends a session's logon ([ClusterProtocol#SESSION_LOGON]) or its
    /// logoff ([ClusterProtocol#SESSION_LOGOFF]), kept in the outbox and acknowledged like a command.
    ///
    /// @param logon `true` for a logon, `false` for a logoff
    /// @param sessionNumber the session's number in this producer's commands
    /// @param senderCompId the session's `SenderCompID`, at most
    ///        [ClusterProtocol#MAX_SENDER_LENGTH] characters; a character above 0xFF is sent as `?`
    /// @param clientSequence the number of the client's Logon or Logout, or 0
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long sendSession(final boolean logon, final int sessionNumber, final CharSequence senderCompId,
            final long clientSequence) {
        int size = senderCompId.length();
        if (size > ClusterProtocol.MAX_SENDER_LENGTH) {
            throw new IllegalArgumentException("a SenderCompID of " + size + " characters");
        }
        header(encodeView, logon ? ClusterProtocol.SESSION_LOGON : ClusterProtocol.SESSION_LOGOFF, clientSequence);
        int at = ClusterProtocol.HEADER_LENGTH;
        encodeView.putInt(at, sessionNumber);
        encodeView.putShort(at + Integer.BYTES, (short) size);
        at += Integer.BYTES + Short.BYTES;
        for (int i = 0; i < size; i++) {
            char c = senderCompId.charAt(i);
            encodeView.putByte(at + i, c <= 0xFF ? (byte) c : (byte) '?');
        }
        return enqueue(encodeView, at + size);
    }

    /// T-0543 (ADR 056, section 2): sends an entry that says only that this producer is there
    /// ([ClusterProtocol#ALIVE]). [#poll] sends one by itself when [#aliveEvery] is set.
    ///
    /// @return the request number, -1 if the outbox is full, or [#FENCED]
    public long sendAlive() {
        header(encodeView, ClusterProtocol.ALIVE, 0L);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH);
    }

    private static void checkBlock(final int blockLength) {
        if (blockLength < ClientBlock.MIN_LENGTH || blockLength > ClusterProtocol.MAX_BLOCK_LENGTH) {
            throw new IllegalArgumentException("client block of " + blockLength + " bytes; a block is "
                    + ClientBlock.MIN_LENGTH + " to " + ClusterProtocol.MAX_BLOCK_LENGTH);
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

    /// T-0511: sends a fork ([ClusterProtocol#FORK]): the shard starts a new incarnation in its log.
    /// Sent by the operator's command line after a log was restored, never by a gateway.
    ///
    /// T-0543: a fork is not kept in the outbox, and its sender opens no epoch, so that nothing is
    /// written between the restore's boundary and the fork's record. Its outcome is an
    /// acknowledgement of request 0. A fork that is sent again to the incarnation that the log is
    /// already in changes nothing, and is acknowledged [ClusterProtocol#DUPLICATE].
    ///
    /// @param newIncarnation the new incarnation, a random number, not 0
    /// @param boundary the restore boundary ([#restoreBoundary], read before anything else was sent)
    /// @return 0, the request number that the acknowledgement carries, or -1 if it was not sent
    public long sendFork(final long newIncarnation, final long boundary) {
        forkedTo = newIncarnation;
        control(ClusterProtocol.FORK);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, newIncarnation);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH + 8, boundary);
        return offerControl(ClusterProtocol.HEADER_LENGTH + 16) ? 0L : -1L;
    }

    /// T-0511: the shard's log incarnation, as the answer to this connection's proposal gave it. No
    /// request is sent before it is known. May be read from any thread.
    ///
    /// @return the incarnation, or 0 while the proposal is not answered
    public long incarnation() {
        return incarnation;
    }

    /// T-0511: where the last entry that wrote output ended in the shard's log, when this
    /// connection's proposal was answered: the restore boundary of a fork. May be read from any
    /// thread.
    ///
    /// @return the log position
    public long restoreBoundary() {
        return restoreBoundary;
    }

    /// T-0511: asks the shard for its incarnation again ([#incarnation] is 0 until it answers), as
    /// after a fork.
    public void askIncarnation() {
        incarnation = 0L;
        proposalIntervalNanos = PROPOSE_INTERVAL_NANOS;
        lastProposalNanos = System.nanoTime() - PROPOSE_INTERVAL_NANOS;
    }

    /// T-0511: whether the shard refused a request of this client as of another format version.
    /// The client then sends nothing more: it and the shard are of different releases.
    ///
    /// @return whether refused
    public boolean wrongVersion() {
        return wrongVersion;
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
        if (ClusterProtocol.HEADER_LENGTH + length > SLOT) {
            throw new IllegalArgumentException("migration request of " + length + " bytes");
        }
        header(encodeView, kind, 0L);
        encodeView.putBytes(ClusterProtocol.HEADER_LENGTH, body, offset, length);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + length);
    }

    /// Sets what learns, from each acknowledgement, the number of the last record of the output
    /// stream when it was answered ([OutputStreamReader#expect]).
    ///
    /// @param recordsListenerArg the listener
    public void onRecords(final LongConsumer recordsListenerArg) {
        this.recordsListener = recordsListenerArg;
    }

    /// Sets what receives the outcomes, in place of the listener given at [#connect].
    ///
    /// @param listenerArg the listener
    public void onAck(final AckListener listenerArg) {
        this.listener = listenerArg;
    }

    /// Asks the leader to publish part of the output stream again. Not kept in the outbox.
    ///
    /// @param fromEventNumber the first event wanted
    /// @param toEventNumber the last event wanted ([Long#MAX_VALUE] for every event after the first)
    /// @return whether it was sent
    public boolean requestReplay(final long fromEventNumber, final long toEventNumber) {
        control(ClusterProtocol.REPLAY);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, fromEventNumber);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH + 8, toEventNumber);
        return offerControl(ClusterProtocol.HEADER_LENGTH + 16);
    }

    /// T-0266: asks for every book and trading state of the shard on the output stream, ended by a
    /// [ClusterProtocol#OUT_REFRESHED] record with `token`. Not kept in the outbox: the caller asks
    /// again if that record does not arrive.
    ///
    /// @param token identifies the request's end record
    /// @return whether it was sent
    public boolean requestBookRefresh(final long token) {
        if (incarnation == 0L) {
            // T-0511: a shard with no incarnation writes nothing for a refresh, and the caller would
            // wait for records that never come. The caller asks again once the incarnation is known.
            return false;
        }
        control(ClusterProtocol.BOOK_REFRESH);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, token);
        return offerControl(ClusterProtocol.HEADER_LENGTH + 8);
    }

    /// T-0266: asks every member to add `endpoint` to its output publication's destinations. Not kept
    /// in the outbox: asking again changes nothing, so the caller asks again until it hears.
    ///
    /// @param endpoint the consumer's endpoint (`aeron:udp?endpoint=host:port`)
    /// @return whether it was sent
    public boolean requestOutputDestination(final String endpoint) {
        control(ClusterProtocol.ADD_OUTPUT_DESTINATION);
        int length = controlBuffer.putStringAscii(ClusterProtocol.HEADER_LENGTH, endpoint);
        return offerControl(ClusterProtocol.HEADER_LENGTH + length);
    }

    /// Asks every member for a digest of its state ([MatchingClusteredService#stateDigest]).
    ///
    /// @return whether it was sent
    public boolean requestDigest() {
        control(MatchingClusteredService.DIGEST);
        return offerControl(ClusterProtocol.HEADER_LENGTH);
    }

    /// Polls the leader's replies, goes back to the oldest unacknowledged request if needed, and
    /// sends what the window allows.
    ///
    /// @return the work done
    public int poll() {
        if (cluster.isClosed() && !closed) {
            reconnect();
        }
        int work = cluster.pollEgress();
        long now = System.nanoTime();
        if (now - lastIngressNanos > KEEPALIVE_INTERVAL_NANOS && cluster.sendKeepAlive()) {
            lastIngressNanos = now;
        }
        work += proposeIfDue(now);
        work += openIfDue(now);
        if (aliveIntervalNanos > 0L && epoch != 0 && now - lastRequestNanos > aliveIntervalNanos) {
            // T-0543: nothing was sent to this shard for the interval. (Before the first epoch none
            // is sent; while a new one is asked for after a restore it waits in the outbox; a fenced
            // client's is not kept.)
            lastRequestNanos = now;
            sendAlive();
            work++;
        }
        if (ackedThrough < sentThrough) {
            boolean stalled = now - lastProgressNanos > resendAfterNanos;
            if ((rewindPending && now - lastRewindNanos > REWIND_INTERVAL_NANOS) || stalled) {
                rewindPending = false;
                lastRewindNanos = now;
                lastProgressNanos = now;
                sentThrough = ackedThrough;
                work++;
            }
        } else {
            rewindPending = false;
        }
        return work + flush();
    }

    /// Requests sent and not yet acknowledged.
    ///
    /// @return the count
    public long unacknowledged() {
        return requestNumber - ackedThrough;
    }

    /// T-0543 (ADR 056, section 1): asks the shard for an epoch. The shard gives one that its log has
    /// never given this producer, and from that entry on refuses every request of an earlier one:
    /// the grant is the fence. Nothing is sent until it is answered; an answer that is lost is asked
    /// for again, which is one more grant, and only the answer to the latest request is used.
    ///
    /// A client asks by itself before its first numbered request. A gateway may call this before it
    /// has anything to send, so that it has its fence record. A client that sends no numbered
    /// request (a market-data process, a replica) never asks, and is never fenced.
    ///
    /// **A client that holds an epoch, or has asked for one, asks for no other.** A second grant
    /// would be a second fence record of the same producer, which logs off, in a replica, the
    /// sessions that this process has logged on in its first epoch, and it would renumber requests
    /// whose acknowledgements are still on their way. Only a restored log makes a client ask again.
    public void openEpoch() {
        if (fenced || epoch != 0 || openPending) {
            return;
        }
        requestEpoch();
    }

    private void requestEpoch() {
        openPending = true;
        lastOpenNanos = System.nanoTime() - OPEN_INTERVAL_NANOS;
    }

    /// T-0588 (ADR 060, section 2): sets the lease token that each [#openEpoch] carries: the etcd
    /// create revision of the lease a deciding replica holds. A shard refuses an open with a lower
    /// token than it has given this producer an epoch under, and the client is then fenced
    /// ([Fenced#SUPERSEDED]). 0, the default, is for a producer that holds no lease.
    ///
    /// @param token the token, 0 or more
    public void leaseToken(final long token) {
        this.leaseToken = token;
    }

    /// This producer's epoch, as the shard gave it. May be read from any thread.
    ///
    /// @return the epoch, or 0 while none is given
    public int epoch() {
        return epoch;
    }

    /// T-0543: the number of the fence record of this producer's epoch in the shard's output: every
    /// record of a request that an earlier process of the producer sent is before it. May be read
    /// from any thread.
    ///
    /// @return the record number, or 0 while no epoch is given
    public long fenceRecord() {
        return fenceRecord;
    }

    /// T-0513 (ADR 056, section 4): the log incarnation of this producer's fence record. A gateway
    /// names its fence record to a replica by its incarnation and number.
    ///
    /// @return the incarnation, or 0 while no epoch is given
    public long fenceIncarnation() {
        return fenceIncarnation;
    }

    /// T-0543: whether this producer is fenced: another process of the producer has opened a newer
    /// epoch, or the shard's log was restored under a client that stops at a restore. A fenced
    /// client sends nothing more, and its sends answer [#FENCED]. May be read from any thread.
    ///
    /// @return whether fenced
    public boolean fenced() {
        return fenced;
    }

    /// T-0543: sets what is told, once, that this producer is fenced. It runs on the thread that
    /// polls the client.
    ///
    /// @param fenceListenerArg the listener
    public void onFenced(final FenceListener fenceListenerArg) {
        this.fenceListener = fenceListenerArg;
    }

    /// T-0543: sets what is told that the leader refused a replay request ([#requestReplay]) because
    /// its ring no longer holds the first record asked for.
    ///
    /// @param replayRefusalListenerArg the listener
    public void onReplayRefused(final ReplayRefusalListener replayRefusalListenerArg) {
        this.replayRefusalListener = replayRefusalListenerArg;
    }

    /// T-0543 (ADR 056, section 1): a client that holds state made from the shard's output (a
    /// gateway) stops when the shard's log is restored under it, as a fenced one does: an order that
    /// it shows as open may not exist any more. Any other producer opens its epoch again in the
    /// restored log, which is the default.
    public void stopAtRestore() {
        this.stopAtRestore = true;
    }

    /// T-0543 (ADR 056, section 2): makes [#poll] send an [ClusterProtocol#ALIVE] entry when this
    /// producer has an epoch and has sent the shard no request for the interval.
    ///
    /// @param intervalNanos the interval, or 0 to send none
    public void aliveEvery(final long intervalNanos) {
        this.aliveIntervalNanos = intervalNanos;
    }

    /// T-0584 (ADR 058, section 5): where this producer notes each request's send and each
    /// acknowledgement that moves its mark, for the age of a gateway's copy of the totals.
    ///
    /// @param evidence the shard's evidence, or `null` for none
    public void freshness(final @Nullable ShardFreshness evidence) {
        this.freshness = evidence;
    }

    /// T-0543: a fence record of the shard's output, as its reader delivers it. One of this
    /// producer with a later epoch than this client's own says that another process holds the
    /// epoch now. An epoch that the shard gives a producer is higher than every earlier one, so the
    /// later epoch is the later record. While this client's own is not known, the record is kept
    /// and judged when it is.
    ///
    /// @param producer the record's producer
    /// @param recordEpoch the record's epoch
    public void fenceRecordSeen(final int producer, final int recordEpoch) {
        if (producer != producerId) {
            return;
        }
        if (epoch == 0 || openPending) {
            fenceEpochSeen = Math.max(fenceEpochSeen, recordEpoch);
        } else if (recordEpoch > epoch) {
            fence(Fenced.NEWER_EPOCH);
        }
    }

    /// T-0543: the shard's output has the record of a fork from the incarnation that this client
    /// knows to another: the log was restored ([OutputStreamReader#watchIncarnation]).
    ///
    /// @param found the fork's new incarnation
    public void incarnationSeen(final long found) {
        if (logIncarnation != 0L && found != 0L && found != logIncarnation && found != forkedTo) {
            restored(found);
        }
    }

    /// T-0543: the incarnation that this client first learnt of the shard's log, or the one it
    /// opened its epoch again in. May be read from any thread.
    ///
    /// @return the incarnation, or 0 before the first answer
    public long logIncarnation() {
        return logIncarnation;
    }

    /// The last request acknowledged, with every one before it (T-0269).
    ///
    /// @return the request number, 0 before any
    public long acknowledgedThrough() {
        return ackedThrough;
    }

    /// Requests sent again since start.
    ///
    /// @return the count
    public long resends() {
        return resends;
    }

    /// The last request number sent.
    ///
    /// @return the request number
    public long requestNumber() {
        return requestNumber;
    }

    /// Sets what runs when the cluster has a new leader (a consumer's [OutputStreamReader#onNewLeader]).
    ///
    /// @param newLeaderListenerArg the listener
    public void onNewLeader(final Runnable newLeaderListenerArg) {
        this.newLeaderListener = newLeaderListenerArg;
    }

    /// The member the client sends to.
    ///
    /// @return the leader's member id
    public int leaderMemberId() {
        return cluster.leaderMemberId();
    }

    @Override
    public void close() {
        closed = true;
        cluster.close();
    }

    private void restored(final long found) {
        LOG.error("Producer {}: the shard's log incarnation changed from {} to {}: the log was restored under "
                + "this process", producerId, Long.toHexString(logIncarnation), Long.toHexString(found));
        if (stopAtRestore) {
            fence(Fenced.LOG_RESTORED);
            return;
        }
        logIncarnation = found;
        if (epoch != 0 || openPending) {
            // The old epoch is kept until the new one is given: nothing is sent meanwhile, and an
            // acknowledgement of a request that the restored log applied in the old epoch still
            // counts, so that the request is not sent, and applied, again in the new one.
            requestEpoch();
        }
    }

    private void fence(final Fenced reason) {
        if (fenced) {
            return;
        }
        fenced = true;
        LOG.error("Producer {} epoch {} is fenced ({}): it sends nothing more, and {} requests are not sent again",
                producerId, epoch, reason, requestNumber - ackedThrough);
        fenceListener.onFenced(reason);
    }

    /// T-0543: asks for an epoch, again after each interval while none is given.
    private int openIfDue(final long now) {
        if (!openPending || fenced || wrongVersion || incarnation == 0L || now - lastOpenNanos < OPEN_INTERVAL_NANOS) {
            return 0;
        }
        lastOpenNanos = now;
        long token = random.nextLong();
        controlBuffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OPEN_EPOCH));
        controlBuffer.putInt(ClusterProtocol.PRODUCER_OFFSET, producerId);
        controlBuffer.putInt(ClusterProtocol.EPOCH_OFFSET, 0);
        controlBuffer.putLong(ClusterProtocol.REQUEST_OFFSET, 0L);
        controlBuffer.putLong(ClusterProtocol.CLIENT_SEQUENCE_OFFSET, 0L);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, token);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, leaseToken);
        if (cluster.offer(controlBuffer, 0, ClusterProtocol.HEADER_LENGTH + 2 * Long.BYTES) <= 0) {
            return 0;
        }
        openToken = token; // only the answer to this request is used
        return 1;
    }

    /// T-0543: the shard's answer to [#openEpoch].
    private void onGrant(final DirectBuffer buffer, final int offset) {
        if (!openPending || buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET) != openToken
                || buffer.getInt(offset + ClusterProtocol.PRODUCER_OFFSET) != producerId) {
            return; // the answer to an earlier request, which a later one has replaced
        }
        openPending = false;
        int given = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
        if (given == 0) {
            // T-0588 (ADR 060, section 2): refused: a later holder of this producer's lease has opened.
            fence(Fenced.SUPERSEDED);
            return;
        }
        // The requests not yet acknowledged are sent in the new epoch, numbered from 1.
        epochBase = ackedThrough;
        sentThrough = ackedThrough;
        rewindPending = false;
        lastProgressNanos = System.nanoTime();
        lastRequestNanos = lastProgressNanos;
        fenceIncarnation = buffer.getLong(offset + ClusterProtocol.GRANT_INCARNATION_OFFSET);
        fenceRecord = buffer.getLong(offset + ClusterProtocol.GRANT_RECORD_OFFSET);
        // The fence record is one that the leader has written, as an acknowledgement's is: if its
        // offer on the output was lost on a quiet shard, the reader asks for it.
        recordsListener.accept(fenceRecord);
        epoch = given;
        LOG.info("Producer {}: the shard gave epoch {} (fence record {}, incarnation {})", producerId, given,
                fenceRecord, Long.toHexString(fenceIncarnation));
        if (fenceEpochSeen > given) {
            fence(Fenced.NEWER_EPOCH);
        }
        fenceEpochSeen = 0;
    }

    /// The cluster closed this client's session (it sent nothing within the session timeout, or the
    /// leader lost it): opens a new one, as the same producer and epoch, and sends the outbox again
    /// from the oldest unacknowledged request. The service discards what it already applied.
    private void reconnect() {
        LOG.warn("Producer {} epoch {}: the cluster closed the session; reconnecting, {} requests to resend",
                producerId, epoch, requestNumber - ackedThrough);
        cluster = connector.connect();
        holder.client = this;
        sentThrough = ackedThrough;
        rewindPending = false;
        lastProgressNanos = System.nanoTime();
        askIncarnation();
        newLeaderListener.run();
    }

    /// Offers a request that is not kept in the outbox (a replay, a book refresh, an output
    /// destination, a digest). T-0511: none is offered once the shard has refused this client as of
    /// another format version: it would only be one more entry in every member's log.
    ///
    /// A replay request does not wait for the shard's incarnation: it changes nothing and writes no
    /// record, and a reader's request after a reconnect or a new leader is made once, so it must not
    /// be turned away while the client asks for the incarnation again. Only a book refresh waits
    /// ([#requestBookRefresh]).
    ///
    /// @param length the message's length in the control buffer
    /// @return whether it was sent
    private boolean offerControl(final int length) {
        return !wrongVersion && cluster.offer(controlBuffer, 0, length) > 0;
    }

    /// T-0511: while the shard's incarnation is not known, proposes one, again after each interval.
    ///
    /// @return 1 if a proposal was sent
    private int proposeIfDue(final long now) {
        if (wrongVersion || incarnation != 0L || now - lastProposalNanos < proposalIntervalNanos) {
            return 0;
        }
        // An offer that the cluster pushed back is paced as an unanswered one is: no proposal, and
        // no random number, on every poll.
        lastProposalNanos = now;
        if (!propose()) {
            return 0;
        }
        proposalIntervalNanos = Math.min(PROPOSE_INTERVAL_MAX_NANOS, proposalIntervalNanos * 2);
        return 1;
    }

    /// T-0511: proposes a random incarnation for the shard's log. The shard takes the first one it
    /// applies, from any client, and answers each with the one it has. Not kept in the outbox.
    private boolean propose() {
        long proposed = random.nextLong();
        while (!LogIncarnations.isValid(proposed)) {
            proposed = random.nextLong();
        }
        control(ClusterProtocol.INCARNATION);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, proposed);
        return cluster.offer(controlBuffer, 0, ClusterProtocol.HEADER_LENGTH + 8) > 0;
    }

    private void control(final int kind) {
        header(controlBuffer, kind, 0L);
    }

    /// Writes a message's header. A numbered request's epoch and number are written when it is
    /// offered ([#flush]): the epoch may not be given yet, and the number counts from the epoch's
    /// first request.
    private void header(final UnsafeBuffer buffer, final int kind, final long clientSequence) {
        buffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(kind));
        buffer.putInt(ClusterProtocol.PRODUCER_OFFSET, producerId);
        buffer.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
        buffer.putLong(ClusterProtocol.REQUEST_OFFSET, 0L);
        buffer.putLong(ClusterProtocol.CLIENT_SEQUENCE_OFFSET, clientSequence);
    }

    /// Puts a request in the outbox and offers what the window allows.
    ///
    /// @return the request's number, or -1 if the outbox has no room for it: it holds as many
    ///         requests as it may, or its bytes are taken by requests not yet acknowledged
    private long enqueue(final DirectBuffer message, final int length) {
        if (fenced) {
            return FENCED;
        }
        if (epoch == 0 && !openPending) {
            openEpoch(); // T-0543: this producer's first numbered request
        }
        if (requestNumber - ackedThrough >= capacity) {
            return -1L;
        }
        long start = outboxTail;
        if ((int) (start % outboxBytes) + length > outboxBytes) {
            start += outboxBytes - start % outboxBytes; // never split over the ring's end
        }
        long oldest = requestNumber == ackedThrough ? start : starts[(int) ((ackedThrough + 1) & mask)];
        if (start + length - oldest > outboxBytes) {
            return -1L;
        }
        long request = ++requestNumber;
        ShardFreshness evidence = freshness;
        if (evidence != null) {
            evidence.sent(request, System.nanoTime()); // T-0584 (ADR 058, section 5)
        }
        int slot = (int) (request & mask);
        outbox.putBytes((int) (start % outboxBytes), message, 0, length);
        starts[slot] = start;
        lengths[slot] = length;
        outboxTail = start + length;
        lastRequestNanos = System.nanoTime();
        if (ackedThrough == sentThrough) {
            lastProgressNanos = System.nanoTime(); // the wait for an ack starts now
        }
        flush();
        return request;
    }

    /// Offers the outbox from the first request not yet offered in this pass, in order, while the
    /// window allows and the cluster accepts.
    private int flush() {
        if (incarnation == 0L || wrongVersion || epoch == 0 || openPending || fenced) {
            // T-0511: nothing before the shard's incarnation is known, or after a version refusal.
            // T-0543: nothing before the shard has given the epoch, or once this producer is fenced.
            return 0;
        }
        int sent = 0;
        while (sentThrough < requestNumber && sentThrough - ackedThrough < WINDOW) {
            long request = sentThrough + 1;
            int slot = (int) (request & mask);
            int at = (int) (starts[slot] % outboxBytes);
            outbox.putInt(at + ClusterProtocol.EPOCH_OFFSET, epoch);
            outbox.putLong(at + ClusterProtocol.REQUEST_OFFSET, request - epochBase);
            long result = cluster.offer(outbox, at, lengths[slot]);
            if (result < 0) {
                if (result != Publication.BACK_PRESSURED && result != Publication.ADMIN_ACTION) {
                    // NOT_CONNECTED during an election: the outbox waits for the new leader.
                    rewindPending = true;
                }
                break;
            }
            if (request <= highestSent) {
                resends++;
            } else {
                highestSent = request;
            }
            sentThrough = request;
            lastIngressNanos = System.nanoTime();
            sent++;
        }
        return sent;
    }

    void onEgress(final DirectBuffer buffer, final int offset) {
        int kindField = buffer.getInt(offset + ClusterProtocol.KIND_OFFSET);
        if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION) {
            return;
        }
        int kind = ClusterProtocol.kindOf(kindField);
        switch (kind) {
            case ClusterProtocol.INCARNATION_REPLY -> onIncarnationReply(buffer, offset);
            case ClusterProtocol.EPOCH_GRANT -> onGrant(buffer, offset);
            case ClusterProtocol.REPLAY_REFUSED -> replayRefusalListener.onReplayRefused(
                    buffer.getLong(offset + ClusterProtocol.REFUSED_FROM_OFFSET),
                    buffer.getLong(offset + ClusterProtocol.REFUSED_OLDEST_OFFSET));
            case ClusterProtocol.ACK -> onAckMessage(buffer, offset);
            default -> {
                // A kind that this release does not know.
            }
        }
    }

    private void onIncarnationReply(final DirectBuffer buffer, final int offset) {
        restoreBoundary = buffer.getLong(offset + ClusterProtocol.REPLY_BOUNDARY_OFFSET);
        long answered = buffer.getLong(offset + ClusterProtocol.REPLY_INCARNATION_OFFSET);
        if (answered != incarnation && answered != 0L) {
            LOG.info("Producer {}: the shard's log incarnation is {}", producerId, Long.toHexString(answered));
        }
        incarnation = answered;
        if (answered == 0L) {
            return;
        }
        if (logIncarnation == 0L || answered == forkedTo) {
            logIncarnation = answered; // the first answer, or the incarnation of this client's own fork
        } else if (answered != logIncarnation) {
            restored(answered); // T-0543
        }
    }

    private void onAckMessage(final DirectBuffer buffer, final int offset) {
        int outcome = buffer.getInt(offset + ClusterProtocol.ACK_OUTCOME_OFFSET);
        long numbered = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
        long command = buffer.getLong(offset + ClusterProtocol.ACK_COMMAND_OFFSET);
        if (numbered == 0L && outcome != ClusterProtocol.WRONG_VERSION) {
            // T-0543: the outcome of a request that is not numbered (a fork), whatever this client's
            // epoch: it moves no mark, and goes to the listener as it is.
            recordsListener.accept(buffer.getLong(offset + ClusterProtocol.ACK_EVENT_OFFSET));
            listener.onAck(0L, outcome, command);
            return;
        }
        if (buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET) != epoch && outcome != ClusterProtocol.WRONG_VERSION) {
            return; // T-0543: of a request sent in an epoch that this client has left
        }
        long lastRecord = buffer.getLong(offset + ClusterProtocol.ACK_EVENT_OFFSET);
        recordsListener.accept(lastRecord);
        onAck(numbered + epochBase, outcome, command, lastRecord);
    }

    /// One acknowledgement: a gap rewinds the outbox; any other outcome but a stale epoch moves the
    /// acknowledged mark up to its request.
    private void onAck(final long request, final int outcome, final long command, final long lastRecord) {
        if (outcome == ClusterProtocol.GAP) {
            // An earlier request was lost: go back to the oldest unacknowledged one.
            rewindPending = true;
            return;
        }
        if (outcome == ClusterProtocol.NO_INCARNATION) {
            // T-0511: the shard has no incarnation (this client's proposal was lost): propose again,
            // then go back to the oldest unacknowledged request.
            askIncarnation();
            rewindPending = true;
            return;
        }
        if (outcome == ClusterProtocol.WRONG_VERSION) {
            if (!wrongVersion) {
                wrongVersion = true;
                LOG.error("Producer {} epoch {}: request {} refused as of another format version. This process "
                        + "and the matching shard are of different releases; it sends nothing more.", producerId,
                        epoch, request);
            }
            listener.onAck(request, outcome, command);
            return;
        }
        if (outcome == ClusterProtocol.STALE_EPOCH && openPending) {
            // T-0543: this client is asking for a new epoch (a restored log has not the old one):
            // the request stays unacknowledged, and is sent in the new epoch.
            return;
        }
        if (outcome == ClusterProtocol.STALE_EPOCH) {
            // T-0543: another process of this producer has opened a newer epoch. This one stops
            // sending: its outbox is not sent again.
            fence(Fenced.NEWER_EPOCH);
            listener.onAck(request, outcome, command);
            return;
        }
        if (request > ackedThrough) {
            // Requests are applied strictly in order, so an ack covers every request before it.
            ackedThrough = request;
            ShardFreshness evidence = freshness;
            if (evidence != null) {
                evidence.acknowledged(request, lastRecord); // T-0584: only an ack that moves the mark
            }
            if (sentThrough < ackedThrough) {
                sentThrough = ackedThrough;
            }
            lastProgressNanos = System.nanoTime();
        }
        listener.onAck(request, outcome, command);
    }

    private void onNewLeader(final int leaderMemberId) {
        LOG.info("Producer {}: new leader {}; {} requests to resend", producerId, leaderMemberId,
                requestNumber - ackedThrough);
        rewindPending = true;
        newLeaderListener.run();
    }

    /// T-0543: why a producer is fenced.
    public enum Fenced {
        /// Another process of the producer has opened a newer epoch in the shard.
        NEWER_EPOCH,
        /// The shard's log was restored under a client that holds state made from its output.
        LOG_RESTORED,
        /// T-0588 (ADR 060, section 2): the shard refused this producer's open: its lease token is
        /// lower than one the shard has given the producer an epoch under.
        SUPERSEDED
    }

    /// T-0543: is told that this producer is fenced.
    @FunctionalInterface
    public interface FenceListener {
        /// The producer is fenced, and sends nothing more.
        ///
        /// @param reason why
        void onFenced(Fenced reason);
    }

    /// T-0543: is told that the leader refused a replay request.
    @FunctionalInterface
    public interface ReplayRefusalListener {
        /// The leader's ring no longer holds the first record of a replay request.
        ///
        /// @param from the first record that was asked for
        /// @param oldest the oldest record that the ring holds
        void onReplayRefused(long from, long oldest);
    }

    /// Opens a session with the cluster, waiting for a leader.
    @FunctionalInterface
    private interface Connector {
        AeronCluster connect();
    }

    /// Lets the egress listener reach the client, which is built after the connection.
    private static final class Holder implements EgressListener {
        private @Nullable ClusterCommandClient client;

        @Override
        public void onMessage(final long clusterSessionId, final long timestamp, final DirectBuffer buffer,
                final int offset, final int length, final Header header) {
            ClusterCommandClient target = client;
            if (target != null) {
                target.onEgress(buffer, offset);
            }
        }

        @Override
        public void onNewLeader(final long clusterSessionId, final long leadershipTermId, final int leaderMemberId,
                final String ingressEndpoints) {
            ClusterCommandClient target = client;
            if (target != null) {
                target.onNewLeader(leaderMemberId);
            }
        }
    }
}
