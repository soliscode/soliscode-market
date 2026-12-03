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

    /// Events delivered by the reader and not yet taken by the consumer, at most.
    public static final int RING = OutputStreamReader.HOLD * 2;

    private static final Logger LOG = LoggerFactory.getLogger(ClusterSessionTransport.class);

    private final ClusterCommandClient client;
    private final OutputStreamReader reader;
    private final Object lock = new Object();
    private final MutableMatchingEvent[] ring = new MutableMatchingEvent[RING];
    /// T-0269: `(shard + 1) << 48`, the high bits of each event's [MatchingEvent#streamEventId].
    private final long shardTag;
    private long written;
    private long read;
    private volatile boolean closed;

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
    /// @param epoch this producer's epoch
    /// @param resendAfterNanos how long a request waits for its ack before the outbox is resent
    /// @return the transport
    public static ClusterSessionTransport connect(final Aeron aeron, final String aeronDirectoryName,
            final String ingressEndpoints, final String egressChannel, final String outputChannel,
            final int outputStreamId, final int producerId, final int epoch, final long resendAfterNanos) {
        return connect(aeron, aeronDirectoryName, ingressEndpoints, egressChannel, outputChannel, outputStreamId,
                producerId, epoch, resendAfterNanos, 0);
    }

    /// As [#connect(Aeron, String, String, String, String, int, int, int, long)], for one shard of
    /// several: the shard tags each event's [MatchingEvent#streamEventId] (T-0269).
    ///
    /// @param aeron the process's Aeron client (its media driver serves the client too)
    /// @param aeronDirectoryName that media driver's directory
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader acknowledges (`aeron:udp?endpoint=host:0`)
    /// @param outputChannel this process's endpoint of the output stream
    /// @param outputStreamId the output stream's id
    /// @param producerId this producer's id
    /// @param epoch this producer's epoch
    /// @param resendAfterNanos how long a request waits for its ack before the outbox is resent
    /// @param shard the shard's index
    /// @return the transport
    public static ClusterSessionTransport connect(final Aeron aeron, final String aeronDirectoryName,
            final String ingressEndpoints, final String egressChannel, final String outputChannel,
            final int outputStreamId, final int producerId, final int epoch, final long resendAfterNanos,
            final int shard) {
        ClusterCommandClient client = ClusterCommandClient.connect(aeronDirectoryName, ingressEndpoints,
                egressChannel, producerId, epoch, 1 << 16, resendAfterNanos, (request, outcome, command) -> { });
        return new ClusterSessionTransport(client, aeron, outputChannel, outputStreamId, shard);
    }

    @Override
    public boolean send(final MatchingCommand command) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            while (client.send(command) < 0) {
                // The outbox is full: wait for acknowledgements.
                client.poll();
                Thread.onSpinWait();
            }
            client.poll();
            return true;
        }
    }

    /// T-0520: the command goes with the order's client block, which is copied into the outbox
    /// before this returns.
    @Override
    public boolean send(final MatchingCommand command, final ClientBlock block) {
        return send(command, block.bytes(), block.length());
    }

    /// Sends a command with a client block's bytes behind it; with no bytes, the command alone.
    ///
    /// @param command the command
    /// @param block the block's bytes, from offset 0
    /// @param blockLength the block's length, 0 for none
    /// @return whether it was sent: `false` if the transport is closed
    boolean send(final MatchingCommand command, final byte[] block, final int blockLength) {
        if (blockLength == 0) {
            return send(command);
        }
        synchronized (lock) {
            if (closed) {
                return false;
            }
            while (client.send(command, block, blockLength) < 0) {
                client.poll();
                Thread.onSpinWait();
            }
            client.poll();
            return true;
        }
    }

    /// T-0520: an order that entered suspended is a log entry of its own, with its block alone.
    @Override
    public boolean sendSuspended(final int instrumentId, final ClientBlock block) {
        return sendSuspended(block.bytes(), block.length());
    }

    /// Sends a suspended order's block.
    ///
    /// @param block the block's bytes, from offset 0
    /// @param blockLength the block's length
    /// @return whether it was sent: `false` if the transport is closed
    boolean sendSuspended(final byte[] block, final int blockLength) {
        synchronized (lock) {
            if (closed) {
                return false;
            }
            while (client.sendSuspended(block, blockLength) < 0) {
                client.poll();
                Thread.onSpinWait();
            }
            client.poll();
            return true;
        }
    }

    @Override
    public @Nullable MatchingEvent poll() {
        if (closed) {
            return null;
        }
        if (read == written) {
            synchronized (lock) {
                client.poll();
            }
            reader.poll(16);
        }
        if (read == written) {
            return null;
        }
        return ring[(int) (read++ % RING)];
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

    /// Whether every event of the stream up to `recordNumber` has been read and taken by the
    /// consumer: the reader is past it, and no event it delivered waits in the ring. Consumer thread.
    ///
    /// @param recordNumber a record number of the stream
    /// @return whether the consumer has seen everything up to it
    public boolean drainedThrough(final long recordNumber) {
        return read == written && reader.lastEventNumber() >= recordNumber;
    }

    /// T-0269: starts the producer's epoch anew, before its first request
    /// ([ClusterCommandClient#newEpoch]).
    ///
    /// @param epoch the new epoch
    public void newEpoch(final int epoch) {
        synchronized (lock) {
            client.newEpoch(epoch);
        }
    }

    /// T-0269: sends a [ClusterProtocol#FENCE], in order with the commands.
    ///
    /// @return its request number, or -1 if the transport is closed
    public long sendFence() {
        synchronized (lock) {
            if (closed) {
                return -1L;
            }
            long request;
            while ((request = client.sendFence()) < 0) {
                client.poll();
                Thread.onSpinWait();
            }
            client.poll();
            return request;
        }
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

    private boolean requestReplay(final long from, final long to) {
        synchronized (lock) {
            return client.requestReplay(from, to);
        }
    }

    private void keep(final long eventNumber, final MatchingEvent event) {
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
                .attribution(event.instrumentId(), event.side(), event.accountId());
        written++;
    }
}
