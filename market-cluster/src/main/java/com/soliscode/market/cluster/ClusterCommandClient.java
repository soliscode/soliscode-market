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
    private int epoch;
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
    /// The last request offered to the cluster, in this pass over the outbox.
    private long sentThrough;
    /// The highest request ever offered: a request offered again at or below it is a resend.
    private long highestSent;
    private long ackedThrough;
    private long lastProgressNanos = System.nanoTime();
    private boolean rewindPending;
    private long lastRewindNanos;
    private long resends;
    private boolean staleLogged;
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
            final int producerIdArg, final int epochArg, final int capacityArg, final long resendAfterNanosArg,
            final AckListener listenerArg) {
        if (Integer.bitCount(capacityArg) != 1) {
            throw new IllegalArgumentException("capacity must be a power of two: " + capacityArg);
        }
        this.cluster = clusterArg;
        this.holder = holderArg;
        this.connector = connectorArg;
        this.producerId = producerIdArg;
        this.epoch = epochArg;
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
    /// @param epochArg this producer's epoch; a replacement starts a higher one
    /// @param capacityArg how many unacknowledged requests the outbox holds; a power of two
    /// @param resendAfterNanosArg how long a request waits for its ack before it is resent
    /// @param listenerArg receives the outcomes
    /// @return the client
    public static ClusterCommandClient connect(final String aeronDirectoryName, final String ingressEndpoints,
            final String egressChannel, final int producerIdArg, final int epochArg, final int capacityArg,
            final long resendAfterNanosArg, final AckListener listenerArg) {
        return connect(aeronDirectoryName, ingressEndpoints, egressChannel,
                AeronCluster.Configuration.egressStreamId(), producerIdArg, epochArg, capacityArg,
                resendAfterNanosArg, listenerArg);
    }

    /// T-0539: as [#connect(String, String, String, int, int, int, long, AckListener)], with the
    /// stream on which the leader replies: a process that is a client of several clusters gives each
    /// its own, so that no client takes another cluster's replies.
    ///
    /// @param aeronDirectoryName the media driver's directory
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader replies (`aeron:udp?endpoint=host:0`)
    /// @param egressStreamId the stream of the replies
    /// @param producerIdArg this producer's id
    /// @param epochArg this producer's epoch; a replacement starts a higher one
    /// @param capacityArg how many unacknowledged requests the outbox holds; a power of two
    /// @param resendAfterNanosArg how long a request waits for its ack before it is resent
    /// @param listenerArg receives the outcomes
    /// @return the client
    public static ClusterCommandClient connect(final String aeronDirectoryName, final String ingressEndpoints,
            final String egressChannel, final int egressStreamId, final int producerIdArg, final int epochArg,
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
                epochArg, capacityArg, resendAfterNanosArg, listenerArg);
        holder.client = client;
        return client;
    }

    /// Sends a command, keeping it until it is acknowledged.
    ///
    /// @param command the command
    /// @return the request number, or -1 if the outbox is full
    public long send(final MatchingCommand command) {
        header(encodeView, ClusterProtocol.COMMAND, requestNumber + 1);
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
        checkBlock(blockLength);
        header(encodeView, ClusterProtocol.COMMAND, requestNumber + 1);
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
        checkBlock(blockLength);
        header(encodeView, ClusterProtocol.SUSPENDED, requestNumber + 1);
        encodeView.putBytes(ClusterProtocol.HEADER_LENGTH, block, 0, blockLength);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + blockLength);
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
        header(encodeView, ClusterProtocol.COLLAR, requestNumber + 1);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH, priceProtection);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH + 4, widthBps);
        encodeView.putInt(ClusterProtocol.HEADER_LENGTH + 8, reference);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + 12);
    }

    /// T-0269: sends a request that changes nothing ([ClusterProtocol#FENCE]), kept in the outbox and
    /// acknowledged like a command. A producer that takes over from another in a newer epoch sends
    /// it first: once it is acknowledged, no request of the older epoch can be applied.
    ///
    /// @return the request number, or -1 if the outbox is full
    public long sendFence() {
        header(encodeView, ClusterProtocol.FENCE, requestNumber + 1);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH);
    }

    /// T-0511: sends a fork ([ClusterProtocol#FORK]), kept in the outbox and acknowledged like a
    /// command: the shard starts a new incarnation in its log. Sent by the operator's command line
    /// after a log was restored, never by a gateway.
    ///
    /// @param newIncarnation the new incarnation, a random number, not 0
    /// @param boundary the restore boundary ([#restoreBoundary], read before anything else was sent)
    /// @return the request number, or -1 if the outbox is full
    public long sendFork(final long newIncarnation, final long boundary) {
        header(encodeView, ClusterProtocol.FORK, requestNumber + 1);
        encodeView.putLong(ClusterProtocol.HEADER_LENGTH, newIncarnation);
        encodeView.putLong(ClusterProtocol.HEADER_LENGTH + 8, boundary);
        return enqueue(encodeView, ClusterProtocol.HEADER_LENGTH + 16);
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
        header(encodeView, kind, requestNumber + 1);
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
        header(controlBuffer, ClusterProtocol.REPLAY, 0L);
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
        header(controlBuffer, ClusterProtocol.BOOK_REFRESH, 0L);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, token);
        return offerControl(ClusterProtocol.HEADER_LENGTH + 8);
    }

    /// T-0266: asks every member to add `endpoint` to its output publication's destinations. Not kept
    /// in the outbox: asking again changes nothing, so the caller asks again until it hears.
    ///
    /// @param endpoint the consumer's endpoint (`aeron:udp?endpoint=host:port`)
    /// @return whether it was sent
    public boolean requestOutputDestination(final String endpoint) {
        header(controlBuffer, ClusterProtocol.ADD_OUTPUT_DESTINATION, 0L);
        int length = controlBuffer.putStringAscii(ClusterProtocol.HEADER_LENGTH, endpoint);
        return offerControl(ClusterProtocol.HEADER_LENGTH + length);
    }

    /// Asks every member for a digest of its state ([MatchingClusteredService#stateDigest]).
    ///
    /// @return whether it was sent
    public boolean requestDigest() {
        header(controlBuffer, MatchingClusteredService.DIGEST, 0L);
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

    /// T-0269: starts this producer's epoch anew, before its first request: a spare that takes over
    /// from the process it shares the producer with opens an epoch newer than the other's, whenever
    /// it started.
    ///
    /// @param epochArg the new epoch
    /// @throws IllegalStateException if a request has been sent
    public void newEpoch(final int epochArg) {
        if (requestNumber != 0L) {
            throw new IllegalStateException("producer " + producerId + ": a new epoch only before the first request");
        }
        LOG.info("Producer {}: epoch {} -> {}", producerId, epoch, epochArg);
        this.epoch = epochArg;
    }

    /// This producer's epoch.
    ///
    /// @return the epoch
    public int epoch() {
        return epoch;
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
        header(controlBuffer, ClusterProtocol.INCARNATION, 0L);
        controlBuffer.putLong(ClusterProtocol.HEADER_LENGTH, proposed);
        return cluster.offer(controlBuffer, 0, ClusterProtocol.HEADER_LENGTH + 8) > 0;
    }

    private void header(final UnsafeBuffer buffer, final int kind, final long request) {
        buffer.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(kind));
        buffer.putInt(ClusterProtocol.PRODUCER_OFFSET, producerId);
        buffer.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
        buffer.putLong(ClusterProtocol.REQUEST_OFFSET, request);
    }

    /// Puts a request in the outbox and offers what the window allows.
    ///
    /// @return the request's number, or -1 if the outbox has no room for it: it holds as many
    ///         requests as it may, or its bytes are taken by requests not yet acknowledged
    private long enqueue(final DirectBuffer message, final int length) {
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
        int slot = (int) (request & mask);
        outbox.putBytes((int) (start % outboxBytes), message, 0, length);
        starts[slot] = start;
        lengths[slot] = length;
        outboxTail = start + length;
        if (ackedThrough == sentThrough) {
            lastProgressNanos = System.nanoTime(); // the wait for an ack starts now
        }
        flush();
        return request;
    }

    /// Offers the outbox from the first request not yet offered in this pass, in order, while the
    /// window allows and the cluster accepts.
    private int flush() {
        if (incarnation == 0L || wrongVersion) {
            return 0; // T-0511: nothing before the shard's incarnation is known, or after a version refusal
        }
        int sent = 0;
        while (sentThrough < requestNumber && sentThrough - ackedThrough < WINDOW) {
            long request = sentThrough + 1;
            int slot = (int) (request & mask);
            long result = cluster.offer(outbox, (int) (starts[slot] % outboxBytes), lengths[slot]);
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
        if (kind == ClusterProtocol.INCARNATION_REPLY) {
            restoreBoundary = buffer.getLong(offset + ClusterProtocol.REPLY_BOUNDARY_OFFSET);
            long answered = buffer.getLong(offset + ClusterProtocol.REPLY_INCARNATION_OFFSET);
            if (answered != incarnation && answered != 0L) {
                LOG.info("Producer {}: the shard's log incarnation is {}", producerId, Long.toHexString(answered));
            }
            incarnation = answered;
            return;
        }
        if (kind != ClusterProtocol.ACK) {
            return;
        }
        long request = buffer.getLong(offset + ClusterProtocol.REQUEST_OFFSET);
        int outcome = buffer.getInt(offset + ClusterProtocol.ACK_OUTCOME_OFFSET);
        long command = buffer.getLong(offset + ClusterProtocol.ACK_COMMAND_OFFSET);
        recordsListener.accept(buffer.getLong(offset + ClusterProtocol.ACK_EVENT_OFFSET));
        onAck(request, outcome, command);
    }

    /// One acknowledgement: a gap rewinds the outbox; any other outcome but a stale epoch moves the
    /// acknowledged mark up to its request.
    private void onAck(final long request, final int outcome, final long command) {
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
        if (outcome == ClusterProtocol.STALE_EPOCH && !staleLogged) {
            // A newer process of this producer (a replacement) has started; this one is fenced.
            staleLogged = true;
            LOG.warn("Producer {} epoch {}: request {} refused, a newer epoch of this producer is active; "
                    + "this process is fenced", producerId, epoch, request);
        }
        if (request > ackedThrough && outcome != ClusterProtocol.STALE_EPOCH) {
            // Requests are applied strictly in order, so an ack covers every request before it.
            ackedThrough = request;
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
