/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import org.agrona.concurrent.ControlledMessageHandler;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.ManyToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

/// T-0614 (ADR 066, section 5): a gateway's RFQ commands to RFQ's cluster, as one producer: every sender of
/// the gateway's RFQ queue (the library thread, the response poller, the venue's outbox) sends through it.
/// [#send] encodes a command into the transport's inbox and never waits: a full inbox answers `false`, as the
/// in-process queue's did. The transport's own thread alone uses the client: it moves the inbox's commands into the
/// client's outbox (where each is kept until the leader acknowledges it, and sent again after a leader loss, a
/// command the outbox has no room for staying first in the inbox), and polls it (acknowledgements, resends,
/// keepalives, an `ALIVE` entry every second while idle, and the reconnect after the cluster closes the session,
/// which may take a while). Events come from the output's recording ([#poll] and [#drain] give none).
///
/// Thread safety: [#send] may be called from any thread; the client is used under one lock, which the transport's
/// thread holds while it polls; no send takes it.
public final class RfqClusterTransport implements Transport<RfqCommand, RfqEvent> {

    private static final Logger LOG = LoggerFactory.getLogger(RfqClusterTransport.class);
    /// The outbox: requests sent and not yet acknowledged.
    private static final int CAPACITY = 1 << 12;
    private static final long RESEND_AFTER_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private static final long ALIVE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long POLL_PAUSE_NANOS = TimeUnit.MICROSECONDS.toNanos(200);
    /// The least time between two warnings that the cluster could not be reached.
    private static final long FAILURE_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);
    /// The inbox's size: room for many of the longest requests.
    private static final int INBOX_BYTES = 1 << 22;
    private static final int COMMAND = 1;
    /// The most commands moved into the client at one pass.
    private static final int MOVE_LIMIT = 256;

    private final ShardClient<RfqCommand> client;
    /// The client is used under it: by the transport's thread, and at the start and the close.
    private final ReentrantLock lock = new ReentrantLock();
    /// The commands sent and not yet moved into the client's outbox.
    private final ManyToOneRingBuffer inbox = new ManyToOneRingBuffer(
            new UnsafeBuffer(ByteBuffer.allocateDirect(INBOX_BYTES + RingBufferDescriptor.TRAILER_LENGTH)));
    /// Encodes into the inbox; used under its own monitor, held only while a command is encoded.
    private final RfqCommandCodec codec = new RfqCommandCodec();
    private final Thread thread;
    private volatile boolean closed;
    private volatile boolean fenced;

    private RfqClusterTransport(final ShardClient<RfqCommand> clientArg) {
        this.client = clientArg;
        this.thread = new Thread(this::run, "rfq-cluster-client");
        this.thread.setDaemon(true);
    }

    /// Connects to RFQ's cluster and asks for this producer's epoch; blocks until a leader accepts the
    /// session (for up to two minutes).
    ///
    /// @param aeronDirectoryName the media driver's directory
    /// @param ingressEndpoints the members' ingress endpoints (`id=host:port,...`)
    /// @param egressChannel where the leader replies
    /// @param egressStreamId the stream of the replies
    /// @param producerId this gateway's producer id
    /// @return the transport, its thread started
    public static RfqClusterTransport connect(final String aeronDirectoryName, final String ingressEndpoints,
            final String egressChannel, final int egressStreamId, final int producerId) {
        ShardClient<RfqCommand> client = ShardClient.connect(aeronDirectoryName, ingressEndpoints, egressChannel,
                egressStreamId, new RfqCommandWriter(), producerId, CAPACITY, RESEND_AFTER_NANOS,
                (request, outcome, command) -> {
                    if (outcome != ClusterProtocol.APPLIED && outcome != ClusterProtocol.DUPLICATE) {
                        LOG.warn("RFQ request {} answered {} (command {})", request, outcome, command);
                    }
                });
        client.aliveEvery(ALIVE_INTERVAL_NANOS);
        RfqClusterTransport transport = new RfqClusterTransport(client);
        transport.lock.lock();
        try {
            client.openEpoch();
        } finally {
            transport.lock.unlock();
        }
        transport.thread.start();
        return transport;
    }

    /// Waits until the cluster has given this producer its epoch: a command sent before is kept and goes
    /// once it is given.
    ///
    /// @param timeoutNanos how long to wait
    /// @return whether the epoch was given in time
    public boolean awaitEpoch(final long timeoutNanos) {
        long deadline = System.nanoTime() + timeoutNanos;
        while (client.epoch() == 0 && !client.fenced()) {
            if (System.nanoTime() - deadline > 0) {
                return false;
            }
            Thread.onSpinWait();
            sleepBriefly();
        }
        return client.epoch() != 0;
    }

    /// The epoch the cluster gave this producer, 0 until given.
    ///
    /// @return the epoch
    public int epoch() {
        return client.epoch();
    }

    /// The requests sent and not yet acknowledged.
    ///
    /// @return the count
    public long unacknowledged() {
        lock.lock();
        try {
            return client.unacknowledged();
        } finally {
            lock.unlock();
        }
    }

    /// Puts a command in the inbox, from which the transport's thread moves it into the client's outbox. It never
    /// waits (the transport's thread may be reconnecting after a leader loss): `false` for a full inbox, a closed
    /// transport, a fenced gateway or a command longer than the cluster takes, so a caller on the FIX library thread
    /// is never held.
    ///
    /// @throws IllegalArgumentException for a command the codec cannot encode (an id too long, or not ASCII)
    @Override
    public boolean send(final RfqCommand command) {
        if (closed || fenced) {
            return false;
        }
        int length = RfqCommandCodec.length(command);
        if (ClusterProtocol.HEADER_LENGTH + length > RfqProtocol.MAX_REQUEST_LENGTH) {
            return false; // longer than the cluster takes: it would stay first in the inbox for good
        }
        synchronized (codec) {
            int index = inbox.tryClaim(COMMAND, length);
            if (index < 0) {
                return false;
            }
            try {
                codec.encode(command, 0L, 0L, inbox.buffer(), index);
            } catch (final RuntimeException e) {
                inbox.abort(index);
                throw e;
            }
            inbox.commit(index);
        }
        return true;
    }

    /// Moves the inbox's commands into the client's outbox, in order, until it has no room.
    private int move() {
        return inbox.controlledRead((type, buffer, index, length) -> {
            long request = client.sendEncoded(buffer, index, length);
            if (request == ShardClient.FENCED) {
                if (!fenced) {
                    fenced = true;
                    LOG.error("RFQ's cluster has fenced this gateway: a later process holds its producer id");
                }
                return ControlledMessageHandler.Action.CONTINUE;
            }
            return request < 0 ? ControlledMessageHandler.Action.ABORT : ControlledMessageHandler.Action.COMMIT;
        }, MOVE_LIMIT);
    }

    @Override
    public @Nullable RfqEvent poll() {
        return null;
    }

    @Override
    public int drain(final Consumer<RfqEvent> handler, final int limit) {
        return 0;
    }

    /// The transport's thread: it alone polls the client, and so reconnects it. A reconnect that fails (the whole
    /// cluster down, or electing) is tried again at the next poll, the client's session being still closed; the
    /// thread never ends before [#close].
    private void run() {
        long lastFailureLogNanos = 0L;
        while (!closed) {
            int work;
            lock.lock();
            try {
                work = closed ? 0 : client.poll() + move();
            } catch (final RuntimeException e) {
                long now = System.nanoTime();
                if (now - lastFailureLogNanos > FAILURE_LOG_INTERVAL_NANOS) {
                    lastFailureLogNanos = now;
                    LOG.warn("RFQ's cluster could not be reached ({}); trying again", e.toString());
                }
                work = 0;
            } finally {
                lock.unlock();
            }
            if (work == 0) {
                sleepBriefly();
            }
        }
    }

    private static void sleepBriefly() {
        java.util.concurrent.locks.LockSupport.parkNanos(POLL_PAUSE_NANOS);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lock.lock();
        try {
            client.close();
        } finally {
            lock.unlock();
        }
    }
}
