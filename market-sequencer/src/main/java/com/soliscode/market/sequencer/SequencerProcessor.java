/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;
import java.util.function.Consumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.jctools.queues.MpscArrayQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.PollIdle;

/// Single-threaded sequencer event loop. One instance per matching shard. Runs in its own
/// dedicated thread (Topology B/C only).
///
/// Drains the inbound MPSC queue, inspects the 1-byte frame type prefix, assigns a monotonic
/// sequence number to each frame, and appends it to the durable log via
/// `SequencerLogWriter`. For AdminCommand frames (frame type `0x02`), also invokes
/// the response callback via `SequencerAdminCommandHandler` after appending.
///
/// Thread safety: NOT thread-safe. Runs on a single dedicated thread. The inbound queue is
/// MPSC-safe (multiple session and admin threads write).
public final class SequencerProcessor implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(SequencerProcessor.class);
    private static final int DRAIN_LIMIT = 256;

    private final MpscArrayQueue<FrameEnvelope> inboundQueue;
    private final SequencerLogWriter logWriter;
    private final SequencerAdminCommandHandler adminHandler;
    private final SequenceNumberStore sequenceNumberStore;
    private final LeaseManager leaseManager;
    private final boolean leaseCheckOnWrite;
    private final int shardId;
    private final CountersManager countersManager;

    private long nextSequenceNumber;
    private volatile boolean running;

    private final int commandsSequencedSlot;
    private final int drainBatchSizeSlot;

    /// Pre-allocated Agrona buffer used to wrap inbound ByteBuffers before calling append().
    /// Allocated once at construction; wrap() is a pointer assignment with no heap allocation.
    private final UnsafeBuffer receiveBuffer = new UnsafeBuffer();

    /// Creates a processor for the given shard.
    ///
    /// @param inboundQueueArg MPSC queue from session threads and admin listener
    /// @param logWriterArg durable log appender
    /// @param adminHandlerArg handles AdminCommand frames (frame type `0x02`)
    /// @param sequenceNumberStoreArg persists last sequence number for recovery
    /// @param leaseManagerArg lease guard for fencing-on-write (Topology B/C)
    /// @param leaseCheckOnWriteArg when true, verifies lease before each append
    /// @param shardIdArg logical shard identifier (for metrics tagging)
    /// @param countersManagerArg Agrona counters for off-heap metrics
    public SequencerProcessor(
            final MpscArrayQueue<FrameEnvelope> inboundQueueArg,
            final SequencerLogWriter logWriterArg,
            final SequencerAdminCommandHandler adminHandlerArg,
            final SequenceNumberStore sequenceNumberStoreArg,
            final LeaseManager leaseManagerArg,
            final boolean leaseCheckOnWriteArg,
            final int shardIdArg,
            final CountersManager countersManagerArg) {
        this.inboundQueue = inboundQueueArg;
        this.logWriter = logWriterArg;
        this.adminHandler = adminHandlerArg;
        this.sequenceNumberStore = sequenceNumberStoreArg;
        this.leaseManager = leaseManagerArg;
        this.leaseCheckOnWrite = leaseCheckOnWriteArg;
        this.shardId = shardIdArg;
        this.countersManager = countersManagerArg;
        this.nextSequenceNumber = sequenceNumberStoreArg.read() + 1;
        this.running = true;
        this.commandsSequencedSlot = SequencerMetrics.claimCommandsSequenced(countersManagerArg, shardIdArg);
        this.drainBatchSizeSlot = SequencerMetrics.claimDrainBatchSize(countersManagerArg, shardIdArg);
    }

    @Override
    public void run() {
        Thread.currentThread().setName("sequencer-" + shardId);
        LOG.info("SequencerProcessor started: shardId={} nextSeqNo={}", shardId, nextSequenceNumber);
        final PollIdle.Idler idler = PollIdle.newIdler();
        while (running) {
            int drained = drainBatch();
            idler.idle(drained);
        }
        // Graceful shutdown: drain remaining commands
        drainBatch();
        logWriter.flush();
        sequenceNumberStore.write(nextSequenceNumber - 1);
        LOG.info("SequencerProcessor stopped: shardId={} lastSeqNo={}", shardId, nextSequenceNumber - 1);
    }

    /// Signals the processor to stop after draining any remaining commands.
    public void stop() {
        running = false;
    }

    // --- private helpers ---

    private int drainBatch() {
        int count = inboundQueue.drain(this::processFrame, DRAIN_LIMIT);
        if (count > 0) {
            countersManager.setCounterValue(drainBatchSizeSlot, count);
        }
        return count;
    }

    private void processFrame(final FrameEnvelope envelope) {
        if (leaseCheckOnWrite && !leaseManager.isHeld()) {
            LOG.error("Sequencer lost lease before write at seqNo {}; terminating", nextSequenceNumber);
            System.exit(1);
        }

        long seqNo = nextSequenceNumber++;
        ByteBuffer buf = envelope.payload();
        receiveBuffer.wrap(buf.array(), buf.arrayOffset() + buf.position(), buf.remaining());
        int payloadLength = buf.remaining();
        logWriter.append(seqNo, receiveBuffer, payloadLength);
        countersManager.setCounterValue(commandsSequencedSlot, seqNo);

        if (envelope.frameType()
                == FrameEnvelope.FRAME_TYPE_ADMIN_COMMAND) {
            AdminCommand adminCommand = envelope.adminCommand();
            Consumer<AdminResponse> responseCallback = envelope.responseCallback();
            if (adminCommand != null && responseCallback != null) {
                adminHandler.onSequenced(seqNo, adminCommand, responseCallback);
            }
        }
    }
}
