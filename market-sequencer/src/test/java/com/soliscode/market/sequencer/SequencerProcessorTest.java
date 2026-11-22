/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.sequencer;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.AdminCommand;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.LeaseManager;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SequencerProcessorTest {

    @TempDir Path tempDir;

    private SequencerLogWriter logWriter;
    private SequenceNumberStore seqStore;
    private CountersManager countersManager;

    private static final class AlwaysHeldLeaseManager implements LeaseManager {
        @Override public long tryAcquire()       { return 1L; }
        @Override public void heartbeat(final long t)  {}
        @Override public void release(final long t)    {}
        @Override public boolean isHeld()        { return true; }
        @Override public long currentFencingToken() { return 1L; }
    }

    private static AdminCommand command(final int type, final long correlationId) {
        return new AdminCommand() {
            @Override public int commandType()    { return type; }
            @Override public int sessionId()      { return 0; }
            @Override public int instrumentId()   { return -1; }
            @Override public int firmId()         { return 0; }
            @Override public int accountId()      { return 0; }
            @Override public long parameter()     { return 0L; }
            @Override public long correlationId() { return correlationId; }
        };
    }

    private static CountersManager newCountersManager() {
        int valuesLength = 4096 * 64;
        return new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(valuesLength * 4)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(valuesLength)));
    }

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp() {
        logWriter = new SequencerLogWriter(tempDir.resolve("log").toString());
        seqStore = new SequenceNumberStore(tempDir.resolve("seq.dat"));
        countersManager = newCountersManager();
    }

    @AfterEach
    void tearDown() {
        logWriter.close();
    }

    private SequencerProcessor processor(
            final MpscArrayQueue<FrameEnvelope> queue,
            final SequencerAdminCommandHandler adminHandler) {
        return new SequencerProcessor(
                queue, logWriter, adminHandler, seqStore,
                new AlwaysHeldLeaseManager(),
                /* leaseCheckOnWrite */ false, /* shardId */ 0, countersManager);
    }

    @Test
    @DisplayName("constructor starts next seq no at one when store is empty")
    void constructorStartsNextSeqNoAtOneWhenStoreIsEmpty() {
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        SequencerAdminCommandHandler adminHandler =
                new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager());
        SequencerProcessor proc = processor(queue, adminHandler);
        // store.read() returns 0 → nextSequenceNumber = 1
        // verify by processing a frame and checking the log
        byte[] payload = {1, 2, 3, 4};
        queue.offer(FrameEnvelope.matchingCommand(
                ByteBuffer.wrap(payload)));
        proc.stop(); // set running=false so run() exits after one drain
        proc.run();  // drains the queue once in the shutdown path
        // If nextSequenceNumber started at 1, the store should now hold 1
        assertThat(seqStore.read()).isEqualTo(1L);
    }

    @Test
    @DisplayName("run sequences multiple frames monotonically")
    void runSequencesMultipleFramesMonotonically() {
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        SequencerAdminCommandHandler adminHandler =
                new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager());
        SequencerProcessor proc = processor(queue, adminHandler);

        for (int i = 0; i < 5; i++) {
            queue.offer(FrameEnvelope.matchingCommand(
                    ByteBuffer.wrap(new byte[]{(byte) i})));
        }
        proc.stop();
        proc.run();

        assertThat(seqStore.read()).isEqualTo(5L);
    }

    @Test
    @DisplayName("run recovers starting sequence number from store")
    void runRecoversStartingSequenceNumberFromStore() {
        // Pre-seed the store to simulate a restart scenario.
        seqStore.write(50L);
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        SequencerAdminCommandHandler adminHandler =
                new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager());
        SequencerProcessor proc = processor(queue, adminHandler);

        queue.offer(FrameEnvelope.matchingCommand(ByteBuffer.wrap(new byte[]{7})));
        proc.stop();
        proc.run();

        assertThat(seqStore.read()).isEqualTo(51L); // started at 51
    }

    @Test
    @DisplayName("run invokes admin handler on admin command frame")
    void runInvokesAdminHandlerOnAdminCommandFrame() {
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        List<AdminResponse> responses = new ArrayList<>();
        AtomicLong sequencedAt = new AtomicLong();
        SequencerAdminCommandHandler adminHandler =
                new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager());

        SequencerProcessor proc = processor(queue, adminHandler);

        AdminCommand cmd = command(20, 100L); // commandType=20 (read-only)
        queue.offer(FrameEnvelope.adminCommand(
                ByteBuffer.wrap(new byte[]{1, 2}), cmd, resp -> {
                    responses.add(resp);
                    sequencedAt.set(resp.sequenceNumber());
                }));
        proc.stop();
        proc.run();

        assertThat(responses).hasSize(1);
        assertThat(sequencedAt.get()).isEqualTo(1L); // first frame gets seqNo 1
    }

    @Test
    @DisplayName("with the lease checked on write and held, frames are sequenced")
    void withTheLeaseCheckedOnWriteAndHeldFramesAreSequenced() {
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        SequencerProcessor proc = new SequencerProcessor(
                queue, logWriter, new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager()), seqStore,
                new AlwaysHeldLeaseManager(), /* leaseCheckOnWrite */ true, /* shardId */ 0, countersManager);

        queue.offer(FrameEnvelope.matchingCommand(ByteBuffer.wrap(new byte[]{1})));
        queue.offer(FrameEnvelope.matchingCommand(ByteBuffer.wrap(new byte[]{2})));
        proc.stop();
        proc.run();

        assertThat(seqStore.read()).isEqualTo(2L);
    }

    /// An admin frame without its command or its callback is sequenced, and nothing is answered.
    @Test
    @DisplayName("an admin frame without its command or callback is sequenced and not answered")
    void anAdminFrameWithoutItsCommandOrCallbackIsSequencedAndNotAnswered() {
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        List<AdminResponse> responses = new ArrayList<>();
        SequencerProcessor proc = processor(queue,
                new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager()));

        queue.offer(new FrameEnvelope(FrameEnvelope.FRAME_TYPE_ADMIN_COMMAND, ByteBuffer.wrap(new byte[]{1}),
                null, responses::add));
        queue.offer(new FrameEnvelope(FrameEnvelope.FRAME_TYPE_ADMIN_COMMAND, ByteBuffer.wrap(new byte[]{2}),
                command(20, 7L), null));
        queue.offer(FrameEnvelope.adminCommand(ByteBuffer.wrap(new byte[]{3}), command(20, 8L), responses::add));
        proc.stop();
        proc.run();

        assertThat(seqStore.read()).isEqualTo(3L);
        assertThat(responses).as("only the whole frame is answered").hasSize(1);
        assertThat(responses.get(0).correlationId()).isEqualTo(8L);
        assertThat(responses.get(0).sequenceNumber()).isEqualTo(3L);
    }

    @Test
    @DisplayName("stop causes run to terminate")
    void stopCausesRunToTerminate() throws InterruptedException {
        MpscArrayQueue<FrameEnvelope> queue = new MpscArrayQueue<>(16);
        SequencerAdminCommandHandler adminHandler =
                new SequencerAdminCommandHandler(new AlwaysHeldLeaseManager());
        SequencerProcessor proc = processor(queue, adminHandler);

        Thread t = new Thread(proc);
        t.start();
        proc.stop();
        t.join(2_000);
        assertThat(t.isAlive()).isFalse();
    }
}
