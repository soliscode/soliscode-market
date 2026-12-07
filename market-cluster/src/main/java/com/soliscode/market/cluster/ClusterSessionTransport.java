/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.function.Consumer;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import io.aeron.Aeron;

/// ADR 041 item 3 — the session side's `Transport` to a shard's matching cluster, in place of the
/// matching channel: commands go through a [ClusterCommandClient] (numbered, kept until
/// acknowledged, resent after a leader change), events come from the shard's output stream through
/// an [OutputStreamReader] (once each, in order). The session layer sees the same `Transport` it
/// sees for every other matching channel, so no `io.aeron` type reaches `market-session`.
///
/// Thread safety: [#send] may be called from any thread (the session's dispatch threads, the
/// trading scheduler); [#poll] and [#drain] from one consumer thread. An event returned by [#poll]
/// is valid until the [#RING]-th following one.
public final class ClusterSessionTransport implements Transport<MatchingCommand, MatchingEvent> {

    /// T-0523 (ADR 061, section 1): [#offer] put the command in the outbox.
    public static final int OFFERED = 0;
    /// T-0523: [#offer] found the outbox full; offer it again later.
    public static final int FULL = 1;
    /// T-0523: [#offer] cannot send: the transport is closed or its producer fenced.
    public static final int REFUSED = 2;

    /// T-0543: the first of the streams on which a process's shards answer its clients: each shard's
    /// client has its own, this plus the shard's index.
    public static final int EGRESS_STREAM = 4260;

    /// Events delivered by the reader and not yet taken by the consumer, at most.
    public static final int RING = OutputStreamReader.HOLD * 2;

    private static final Logger LOG = LoggerFactory.getLogger(ClusterSessionTransport.class);
    private static final long NOTHING = -1L;
    private static final long HOLD_AT_NEXT = -2L;

    private final ClusterCommandClient client;
    private final OutputStreamReader reader;
    private volatile @Nullable ShardFreshness freshness;
    private long arrivedThrough;
    private final Object lock = new Object();
    private final MutableMatchingEvent[] ring = new MutableMatchingEvent[RING];
    /// T-0269: `(shard + 1) << 48`, the high bits of each event's [MatchingEvent#streamEventId].
    private final long shardTag;
    private long written;
    private long read;
    private volatile boolean closed;
    /// T-0513: the events kept while the consumer reads its state back; `null` for a consumer that
    /// never holds its output. Consumer thread.
    private @Nullable KeptEvents kept;
    /// T-0513: whether the events that the reader delivers are kept and none is given to the consumer.
    private volatile boolean holding;
    /// T-0513: what was kept while holding is not whole: more events arrived than may be kept, or
    /// the leader could not fill a hole. What was kept is dropped.
    private volatile boolean overflowed;
    /// T-0513: what is told, once, that a consumer that was released has a hole in its output that
    /// the leader cannot fill; on the consumer thread.
    private volatile Runnable lostListener = () -> { };
    private boolean lostTold;
    /// T-0513: what the consumer's owner asked for, taken by the consumer thread at its next poll:
    /// [#NOTHING], [#HOLD_AT_NEXT], or a record number to hold from.
    private volatile long holdRequest = NOTHING;
    /// T-0513: the record up to which the kept events are dropped when they are released, or [#NOTHING].
    private volatile long releaseRequest = NOTHING;
    /// T-0513: the place that the consumer's state was built as of: an event at or before it is
    /// in that state already, and is never given to the consumer. Consumer thread.
    private long releasedThrough;

    private ClusterSessionTransport(final ClusterCommandClient clientArg, final Aeron aeron,
            final String outputChannel, final int outputStreamId, final int shard) {
        this.client = clientArg;
        this.shardTag = (long) (shard + 1) << 48;
        for (int i = 0; i < RING; i++) {
            ring[i] = new MutableMatchingEvent();
        }
        this.reader = new OutputStreamReader(aeron, outputChannel, outputStreamId,
                (eventNumber, command, event) -> keep(eventNumber, event), this::requestReplay);
        client.onNewLeader(reader::onNewLeader);
        client.onRecords(reader::expect);
        // T-0543: a fence record of this producer with a later epoch fences this process, and a
        // record of an incarnation that the log did not have before is a log restored under it.
        reader.onFence((number, producer, epoch) -> fenceRecordSeen(producer, epoch));
        reader.watchIncarnation(client::logIncarnation, this::incarnationSeen);
        client.onReplayRefused(reader::replayRefused);
    }

    private void fenceRecordSeen(final int producer, final int epoch) {
        synchronized (lock) {
            client.fenceRecordSeen(producer, epoch);
        }
    }

    private void incarnationSeen(final long incarnation) {
        synchronized (lock) {
            client.incarnationSeen(incarnation);
        }
    }

    /// Connects to a shard. Blocks until a leader accepts the session.
    ///
    /// @param aeron the process's Aeron client (its media driver serves the client too)
    /// @param aeronDirectoryName that media driver's directory
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader acknowledges (`aeron:udp?endpoint=host:0`)
    /// @param outputChannel this process's endpoint of the output stream
    /// @param outputStreamId the output stream's id
    /// @param producerId this producer's id
    /// @param resendAfterNanos how long a request waits for its ack before the outbox is resent
    /// @return the transport
    public static ClusterSessionTransport connect(final Aeron aeron, final String aeronDirectoryName,
            final String ingressEndpoints, final String egressChannel, final String outputChannel,
            final int outputStreamId, final int producerId, final long resendAfterNanos) {
        return connect(aeron, aeronDirectoryName, ingressEndpoints, egressChannel, outputChannel, outputStreamId,
                producerId, resendAfterNanos, 0);
    }

    /// As [#connect(Aeron, String, String, String, String, int, int, long)], for one shard of
    /// several: the shard tags each event's [MatchingEvent#streamEventId] (T-0269). T-0543: each
    /// shard's client has an answer stream of its own ([#EGRESS_STREAM] plus the shard's index), so
    /// that no client of the process takes another shard's answers.
    ///
    /// @param aeron the process's Aeron client (its media driver serves the client too)
    /// @param aeronDirectoryName that media driver's directory
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader acknowledges (`aeron:udp?endpoint=host:0`)
    /// @param outputChannel this process's endpoint of the output stream
    /// @param outputStreamId the output stream's id
    /// @param producerId this producer's id
    /// @param resendAfterNanos how long a request waits for its ack before the outbox is resent
    /// @param shard the shard's index
    /// @return the transport
    public static ClusterSessionTransport connect(final Aeron aeron, final String aeronDirectoryName,
            final String ingressEndpoints, final String egressChannel, final String outputChannel,
            final int outputStreamId, final int producerId, final long resendAfterNanos,
            final int shard) {
        ClusterCommandClient client = ClusterCommandClient.connect(aeronDirectoryName, ingressEndpoints,
                egressChannel, EGRESS_STREAM + shard, producerId, 1 << 16, resendAfterNanos,
                (request, outcome, command) -> { });
        return new ClusterSessionTransport(client, aeron, outputChannel, outputStreamId, shard);
    }

    @Override
    public boolean send(final MatchingCommand command) {
        return send(command, 0L);
    }

    @Override
    public boolean send(final MatchingCommand command, final long clientSequence) {
        synchronized (lock) {
            long request;
            while (!closed && (request = client.send(command, clientSequence)) < 0) {
                if (request == ClusterCommandClient.FENCED) {
                    return false;
                }
                // The outbox is full: wait for acknowledgements.
                client.poll();
                Thread.onSpinWait();
            }
            return polled();
        }
    }

    /// T-0523 (ADR 061, section 1): offers a command without waiting: a venue command sender keeps
    /// what the outbox cannot take now and offers it again, so that a shard that cannot acknowledge
    /// holds up no other shard.
    ///
    /// @param command the command
    /// @return [#OFFERED], [#FULL] or [#REFUSED]
    public int offer(final MatchingCommand command) {
        synchronized (lock) {
            if (closed) {
                return REFUSED;
            }
            long request = client.send(command, 0L);
            if (request == ClusterCommandClient.FENCED) {
                return REFUSED;
            }
            client.poll();
            return request < 0 ? FULL : OFFERED;
        }
    }

    /// T-0520: the command goes with the order's client block, which is copied into the outbox
    /// before this returns.
    @Override
    public boolean send(final MatchingCommand command, final ClientBlock block) {
        return send(command, block.bytes(), block.length(), 0L);
    }

    @Override
    public boolean send(final MatchingCommand command, final ClientBlock block, final long clientSequence) {
        return send(command, block.bytes(), block.length(), clientSequence);
    }

    /// Sends a command with a client block's bytes behind it; with no bytes, the command alone.
    ///
    /// @param command the command
    /// @param block the block's bytes, from offset 0
    /// @param blockLength the block's length, 0 for none
    /// @param clientSequence the client's sequence number, or 0
    /// @return whether it was sent: `false` if the transport is closed or its producer is fenced
    boolean send(final MatchingCommand command, final byte[] block, final int blockLength,
            final long clientSequence) {
        if (blockLength == 0) {
            return send(command, clientSequence);
        }
        synchronized (lock) {
            long request;
            while (!closed && (request = client.send(command, block, blockLength, clientSequence)) < 0) {
                if (request == ClusterCommandClient.FENCED) {
                    return false;
                }
                client.poll();
                Thread.onSpinWait();
            }
            return polled();
        }
    }

    /// T-0520: an order that entered suspended is a log entry of its own, with its block alone.
    @Override
    public boolean sendSuspended(final int instrumentId, final ClientBlock block) {
        return sendSuspended(block.bytes(), block.length(), 0L);
    }

    @Override
    public boolean sendSuspended(final int instrumentId, final ClientBlock block, final long clientSequence) {
        return sendSuspended(block.bytes(), block.length(), clientSequence);
    }

    /// Sends a suspended order's block.
    ///
    /// @param block the block's bytes, from offset 0
    /// @param blockLength the block's length
    /// @param clientSequence the client's sequence number, or 0
    /// @return whether it was sent: `false` if the transport is closed or its producer is fenced
    boolean sendSuspended(final byte[] block, final int blockLength, final long clientSequence) {
        synchronized (lock) {
            long request;
            while (!closed && (request = client.sendSuspended(block, blockLength, clientSequence)) < 0) {
                if (request == ClusterCommandClient.FENCED) {
                    return false;
                }
                client.poll();
                Thread.onSpinWait();
            }
            return polled();
        }
    }

    /// T-0543: the end of a suspended order is a log entry of its own.
    @Override
    public boolean sendSuspendedEnd(final int instrumentId, final long orderId, final int reason,
            final CharSequence clOrdId, final long clientSequence) {
        synchronized (lock) {
            long request;
            while (!closed && (request = client.sendSuspendedEnd(orderId, reason, clOrdId, clientSequence)) < 0) {
                if (request == ClusterCommandClient.FENCED) {
                    return false;
                }
                client.poll();
                Thread.onSpinWait();
            }
            return polled();
        }
    }

    /// T-0543: a session's logon or logoff is a log entry of this shard.
    @Override
    public boolean sendSession(final boolean logon, final int sessionNumber, final CharSequence senderCompId,
            final long clientSequence) {
        synchronized (lock) {
            long request;
            while (!closed
                    && (request = client.sendSession(logon, sessionNumber, senderCompId, clientSequence)) < 0) {
                if (request == ClusterCommandClient.FENCED) {
                    return false;
                }
                client.poll();
                Thread.onSpinWait();
            }
            return polled();
        }
    }

    /// After a send, under the lock: `false` if the transport was closed, else polls the client.
    private boolean polled() {
        if (closed) {
            return false;
        }
        client.poll();
        return true;
    }

    @Override
    public @Nullable MatchingEvent poll() {
        if (closed) {
            return null;
        }
        if (read == written) {
            applyHoldRequests();
            synchronized (lock) {
                client.poll();
            }
            final KeptEvents queue = kept;
            if (queue != null && !holding && !queue.isEmpty()) {
                // T-0513: what was kept during the read-back goes first, in the output's order, and
                // the stream is not read meanwhile: reading it would add to the kept events faster
                // than the consumer takes them, on a busy shard.
                queue.take(ring[(int) (written % RING)], shardTag);
                written++;
            } else {
                reader.poll(16);
                ShardFreshness evidence = freshness;
                long through = reader.lastEventNumber();
                if (evidence != null && through != arrivedThrough) {
                    arrivedThrough = through;
                    evidence.arrived(through, System.nanoTime()); // T-0584 (ADR 058, section 5)
                }
            }
            if (queue != null && reader.refusedFrom() != 0L) {
                outputHole(queue);
            }
        }
        if (read == written) {
            return null;
        }
        return ring[(int) (read++ % RING)];
    }

    /// T-0513 (ADR 056, section 4): this consumer holds its output until it has read its state
    /// back. It reads nothing until [#holdFrom] says from which record, then keeps every event,
    /// unapplied, until [#release]. Call before the first [#poll].
    ///
    /// @param limit the most events that are kept (`market.session.read-back.kept-records`)
    public void holdOutput(final long limit) {
        this.kept = new KeptEvents(limit);
        this.holding = true;
        reader.waitForStart();
    }

    /// T-0513: keeps every event after a record, dropping what was kept before. The gateway calls
    /// this with its fence record once the shard has given its epoch. Any thread; the consumer
    /// thread makes the change at its next poll.
    ///
    /// @param afterRecord the record after which every event is kept
    public void holdFrom(final long afterRecord) {
        requireHolding();
        holdRequest = afterRecord;
    }

    /// T-0513: keeps every event from the next record that arrives, dropping what was kept before:
    /// for a read-back that starts again, after more events arrived than may be kept or the leader
    /// could not fill a hole. Any thread; the consumer thread makes the change at its next poll.
    public void holdFromNextRecord() {
        requireHolding();
        holdRequest = HOLD_AT_NEXT;
    }

    /// T-0513: the record after which every event is kept, since the last [#holdFrom] or
    /// [#holdFromNextRecord]. Any thread.
    ///
    /// @return the record number, or -1 while it is not known (the hold that was asked for is not
    ///         made yet, or no record has arrived since)
    public long heldAfter() {
        return holdRequest != NOTHING ? NOTHING : reader.startedAfter();
    }

    /// T-0513: whether what was kept while holding is no longer whole: more events arrived than
    /// may be kept, or the leader could not fill a hole in the output. What was kept is then
    /// dropped, nothing more is kept, and a [#release] is not made, until the hold starts again
    /// ([#holdFromNextRecord]).
    ///
    /// @return whether the kept events were lost
    public boolean heldOverflowed() {
        return overflowed;
    }

    /// T-0513 (ADR 056, section 4, step 5): sets what is told, once, on the consumer thread, that
    /// this consumer, after its release, has a hole in its output that the leader cannot fill. Its
    /// state can then no longer follow the shard: a gateway stops, and reads back at its next start.
    ///
    /// @param listener the listener; it must not block
    public void onOutputLost(final Runnable listener) {
        this.lostListener = listener;
    }

    /// T-0513: the consumer has built its state as of `place`: the kept events up to that record
    /// are dropped, those after it are given to the consumer in order, and then the stream goes on.
    /// The place must be at or after [#heldAfter]. Any thread; the consumer thread makes the change
    /// at its next poll, after which [#holding] is `false`. If what was kept is lost by then
    /// ([#heldOverflowed]), the release is not made and the transport holds on.
    ///
    /// @param place the last record that the consumer's state already holds
    public void release(final long place) {
        requireHolding();
        if (place < 0) {
            throw new IllegalArgumentException("place " + place);
        }
        releaseRequest = place;
    }

    /// T-0513: whether this consumer still holds its output.
    ///
    /// @return whether holding
    public boolean holding() {
        return holding;
    }

    /// T-0513: the leader cannot fill a hole in the output. While holding, what was kept is lost;
    /// after the release, the consumer's owner is told, once.
    private void outputHole(final KeptEvents queue) {
        if (holding) {
            if (!overflowed) {
                LOG.warn("The leader cannot fill a hole in the output during the read-back: the kept events are "
                        + "dropped");
                queue.clear();
                overflowed = true;
            }
        } else if (!lostTold) {
            lostTold = true;
            lostListener.run();
        }
    }

    private void requireHolding() {
        if (kept == null || !holding) {
            throw new IllegalStateException("this transport does not hold its output");
        }
    }

    /// Makes the hold or the release that was asked for, on the consumer thread.
    private void applyHoldRequests() {
        final KeptEvents queue = kept;
        if (queue == null) {
            return;
        }
        long hold = holdRequest;
        if (hold != NOTHING) {
            queue.clear();
            overflowed = false;
            if (hold == HOLD_AT_NEXT) {
                reader.startAtNextRecord();
            } else {
                reader.startAfter(hold);
            }
            // A release that was asked for the hold before this one is not made: the consumer's
            // owner asks again once it has built its state for this hold.
            releaseRequest = NOTHING;
            holdRequest = NOTHING;
            return;
        }
        long place = releaseRequest;
        if (place != NOTHING) {
            releaseRequest = NOTHING;
            if (overflowed || reader.refusedFrom() != 0L) {
                queue.clear();
                overflowed = true;
                return;
            }
            long dropped = 0;
            while (!queue.isEmpty() && queue.headNumber() <= place) {
                queue.drop();
                dropped++;
            }
            LOG.info("Output released after record {}: {} kept events dropped as already in the state, {} to apply",
                    place, dropped, queue.size());
            releasedThrough = place;
            holding = false;
        }
    }

    @Override
    public int drain(final Consumer<MatchingEvent> handler, final int limit) {
        int count = 0;
        while (count < limit) {
            MatchingEvent event = poll();
            if (event == null) {
                break;
            }
            handler.accept(event);
            count++;
        }
        return count;
    }

    /// ADR 041 (T-0092): sends a migration request to this shard, as [#send] sends a command: in
    /// order with them, kept until acknowledged.
    ///
    /// @param kind the request's kind ([ClusterProtocol#MIGRATE_BEGIN], ...)
    /// @param body its body
    /// @param offset where it starts
    /// @param length its length
    /// @return its request number, or -1 if the transport is closed
    public long sendMigration(final int kind, final DirectBuffer body, final int offset, final int length) {
        synchronized (lock) {
            if (closed) {
                return -1L;
            }
            long request;
            while ((request = client.sendMigration(kind, body, offset, length)) < 0) {
                client.poll();
                Thread.onSpinWait();
            }
            client.poll();
            return request;
        }
    }

    /// ADR 041 (T-0092): sets what receives this shard's migration records, on the thread that polls
    /// the transport.
    ///
    /// @param handler the handler
    public void onMigration(final OutputStreamReader.MigrationHandler handler) {
        reader.onMigration(handler);
    }

    /// ADR 041 (T-0092): sets what receives the outcome of each request, on the thread that polls
    /// the transport or sends.
    ///
    /// @param listener the listener
    public void onAck(final ClusterCommandClient.AckListener listener) {
        synchronized (lock) {
            client.onAck(listener);
        }
    }

    /// T-0584 (ADR 058, section 5): keeps this shard's evidence for the age of the gateway's copy of
    /// the published totals: the records that the output's reader reaches, and this producer's
    /// sends and acknowledgements. Set before the first send.
    ///
    /// @param evidence the evidence
    public void freshness(final ShardFreshness evidence) {
        this.freshness = evidence;
        client.freshness(evidence);
    }

    /// T-0584: this shard's evidence, if [#freshness(ShardFreshness)] set one.
    ///
    /// @return the evidence, or `null`
    public @Nullable ShardFreshness freshness() {
        return freshness;
    }

    /// Whether every event of the stream up to `recordNumber` has been read and taken by the
    /// consumer: the reader is past it, and no event it delivered waits in the ring. Consumer thread.
    ///
    /// @param recordNumber a record number of the stream
    /// @return whether the consumer has seen everything up to it
    public boolean drainedThrough(final long recordNumber) {
        final KeptEvents queue = kept;
        return read == written && (queue == null || queue.isEmpty()) && !holding
                && reader.lastEventNumber() >= recordNumber;
    }

    /// T-0543 (ADR 056, section 1): asks the shard for this producer's epoch and waits for it. The
    /// grant fences every earlier process of the producer in this shard. A gateway calls this at
    /// its start and at a takeover; any other producer's first request asks by itself.
    ///
    /// @param timeoutNanos how long to wait for the shard's answer
    /// @return the epoch given
    /// @throws IllegalStateException if the shard has not answered in time, or the producer is fenced
    public int openEpoch(final long timeoutNanos) {
        long deadline = System.nanoTime() + timeoutNanos;
        synchronized (lock) {
            client.openEpoch();
        }
        while (true) {
            synchronized (lock) {
                client.poll();
                if (client.fenced()) {
                    throw new IllegalStateException("the producer is fenced: no epoch is opened");
                }
                int given = client.epoch();
                if (given != 0) {
                    return given;
                }
            }
            if (System.nanoTime() - deadline > 0 || closed) {
                throw new IllegalStateException("the shard gave no epoch within "
                        + timeoutNanos / 1_000_000L + " ms");
            }
            Thread.onSpinWait();
        }
    }

    /// T-0543: this producer's epoch in the shard.
    ///
    /// @return the epoch, or 0 while none is given
    public int epoch() {
        return client.epoch();
    }

    /// T-0543: the number of this producer's fence record in the shard's output.
    ///
    /// @return the record number, or 0 while no epoch is given
    public long fenceRecord() {
        return client.fenceRecord();
    }

    /// T-0513: the log incarnation of this producer's fence record, which with its number is the
    /// record's identity.
    ///
    /// @return the incarnation, or 0 while no epoch is given
    public long fenceIncarnation() {
        return client.fenceIncarnation();
    }

    /// T-0543: whether this producer is fenced in the shard.
    ///
    /// @return whether fenced
    public boolean fenced() {
        return client.fenced();
    }

    /// T-0543: sets what is told, once, that this producer is fenced in the shard. It runs on a
    /// thread that polls or sends, under the transport's lock: it must not block.
    ///
    /// @param listener the listener
    public void onFenced(final ClusterCommandClient.FenceListener listener) {
        synchronized (lock) {
            client.onFenced(listener);
        }
    }

    /// T-0543: this transport's producer holds state made from the shard's output: it stops when
    /// the shard's log is restored under it ([ClusterCommandClient#stopAtRestore]).
    public void stopAtRestore() {
        synchronized (lock) {
            client.stopAtRestore();
        }
    }

    /// T-0543: makes the producer send the shard an alive entry when it has sent it nothing for
    /// the interval ([ClusterCommandClient#aliveEvery]).
    ///
    /// @param intervalNanos the interval, or 0 for none
    public void aliveEvery(final long intervalNanos) {
        synchronized (lock) {
            client.aliveEvery(intervalNanos);
        }
    }

    /// T-0543: the first record of a hole in the output that the leader refused to fill
    /// ([OutputStreamReader#refusedFrom]). Consumer thread.
    ///
    /// @return the record number, or 0
    public long refusedFrom() {
        return reader.refusedFrom();
    }

    /// The last request acknowledged, with every one before it (T-0269).
    ///
    /// @return the request number
    public long acknowledgedThrough() {
        synchronized (lock) {
            client.poll();
            return client.acknowledgedThrough();
        }
    }

    /// The highest record number of the output stream the leader has announced (T-0269).
    ///
    /// @return the record number
    public long announced() {
        return reader.announced();
    }

    /// The number of the last request sent.
    ///
    /// @return the request number
    public long requestNumber() {
        synchronized (lock) {
            return client.requestNumber();
        }
    }

    /// Requests sent and not yet acknowledged.
    ///
    /// @return the count
    public long unacknowledged() {
        synchronized (lock) {
            return client.unacknowledged();
        }
    }

    /// Whether the output stream has a publisher connected (a leader).
    ///
    /// @return whether connected
    public boolean isConnected() {
        return reader.isConnected();
    }

    @Override
    public void close() {
        if (closed) {
            return; // closed by the transport's owner, and by Spring as a Transport bean
        }
        closed = true;
        synchronized (lock) {
            client.close();
        }
        reader.close();
    }

    /// T-0513: an event that arrives during the read-back, or behind kept events that the consumer
    /// has not taken yet, waits in the queue.
    private void keepForLater(final KeptEvents queue, final long eventNumber, final MatchingEvent event) {
        if (overflowed) {
            return; // dropped until the hold starts again
        }
        if (queue.add(eventNumber, reader.recordIncarnation(), event)) {
            return;
        }
        if (!holding) {
            throw new IllegalStateException("Cluster session transport: " + queue.size()
                    + " kept events not taken");
        }
        LOG.warn("More than {} events arrived during the read-back: the kept events are dropped", queue.size());
        queue.clear();
        overflowed = true;
    }

    private boolean requestReplay(final long from, final long to) {
        synchronized (lock) {
            return client.requestReplay(from, to);
        }
    }

    private void keep(final long eventNumber, final MatchingEvent event) {
        final KeptEvents queue = kept;
        if (queue != null && !holding && eventNumber <= releasedThrough) {
            // T-0513: the reader was behind the state's place when the output was released (a hole
            // that was filled since): the state holds this event already.
            return;
        }
        if (queue != null && (holding || !queue.isEmpty())) {
            keepForLater(queue, eventNumber, event);
            return;
        }
        if (written == 0) {
            LOG.info("First event from the cluster's output stream: event {}", eventNumber);
        }
        if (written - read >= RING) {
            throw new IllegalStateException("Cluster session transport: " + RING + " events not taken");
        }
        MutableMatchingEvent copy = ring[(int) (written % RING)];
        copy.reset();
        copy.eventType(event.eventType())
                .orderId(event.orderId())
                .execType(event.execType())
                .fillPrice(event.fillPrice())
                .fillQuantity(event.fillQuantity())
                .leavesQuantity(event.leavesQuantity())
                .cumulativeQuantity(event.cumulativeQuantity())
                .eventSeqNo(event.eventSeqNo())
                .receiptTimestampNs(event.receiptTimestampNs())
                .executionTimestampNs(event.executionTimestampNs())
                .clOrdId(event.clOrdId())
                .fillId(event.fillId())
                .refusal(event.refusedCommandType(), event.refusalReason())
                .streamEventId(shardTag | eventNumber)
                .logIncarnation(reader.recordIncarnation())
                .replaceFill(event.isReplaceFill())
                .sessionId(event.sessionId())
                .attribution(event.instrumentId(), event.side(), event.accountId());
        written++;
    }
}
