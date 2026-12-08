/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.matching.SnapshotBuffer;

import io.aeron.Aeron;
import io.aeron.DirectBufferVector;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.service.ClientSession;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.Header;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0616: the shard runs a service that is not matching's. [Counter] is the least a service can be:
/// a command of one long, which it adds to its total, and an event of one long, the total after it.
/// The shard gives it what it gives a matching shard: its protocol, its output with the identity of
/// each record, the snapshot's frame, and a member with a recorder that fills a gap from a detached
/// copy of the service. RFQ's cluster (#614) relies on this.
class ShardServiceTest {

    /// The minimal service's records: an event of one long.
    private static final RecordShape SHAPE = new RecordShape(Long.BYTES, ClusterProtocol.MAX_RECORD_LENGTH);

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final long INCARNATION = 0x0FED_CBA9_8765_4321L;
    private static final int PRODUCER = 3;

    /// The least service: its total, its commands and its events.
    static final class Counter extends ShardService {
        private long total;
        private boolean started;

        Counter(final String channel) {
            super(channel, List.of(), ClusterProtocol.OUTPUT_STREAM_ID, 1 << 8, (message, buffer, offset) -> {
                if (!(message instanceof Long value)) {
                    return -1;
                }
                buffer.putLong(offset, value);
                return Long.BYTES;
            });
        }

        @Override
        protected String serviceName() {
            return "Counter service";
        }

        @Override
        protected boolean wholeServiceEntry(final int kind, final DirectBuffer buffer, final int offset,
                final int length) {
            return kind != ClusterProtocol.COMMAND || length == ClusterProtocol.HEADER_LENGTH + Long.BYTES;
        }

        @Override
        protected boolean isServiceNumbered(final int kind) {
            return kind == ClusterProtocol.COMMAND;
        }

        @Override
        protected int applyServiceRequest(final int kind, final DirectBuffer buffer, final int body,
                final int bodyLength) {
            total += buffer.getLong(body);
            output().send(total);
            return ClusterProtocol.APPLIED;
        }

        @Override
        protected boolean applyServiceUnnumbered(final int kind, final DirectBuffer buffer, final int offset,
                final int length, final long position) {
            return false;
        }

        @Override
        protected void createService() {
            total = 0L;
            started = false;
        }

        @Override
        protected void startService() {
            started = true;
        }

        @Override
        protected void writeServiceSettings(final SnapshotBuffer out) {
            out.putInt(7);
        }

        @Override
        protected void readServiceSettings(final SnapshotBuffer in) {
            assertThat(in.getInt()).isEqualTo(7);
        }

        @Override
        protected void writeServiceState(final SnapshotBuffer out) {
            out.putLong(total);
        }

        @Override
        protected void readServiceState(final SnapshotBuffer in, final byte[] bytes) {
            total = in.getLong();
        }

        @Override
        protected int snapshotVersion() {
            return 1;
        }

        @Override
        protected byte[] canonicalState() {
            return SnapshotBuffer.forWriting().reset(true).putLong(total).toByteArray();
        }

        @Override
        protected Counter detachedCopy() {
            Counter copy = new Counter(outputChannel());
            copy.shard(shardNumber());
            return copy;
        }

        @Override
        protected RecordShape recordShape() {
            return SHAPE;
        }
    }

    /// The service's events, for a reader of its output.
    static final class Totals implements EventReader<Long> {
        @Override
        public Long read(final DirectBuffer buffer, final int offset, final int length) {
            return buffer.getLong(offset);
        }

        @Override
        public int shortestBody() {
            return Long.BYTES;
        }
    }

    @Test
    @Tag("unit")
    @DisplayName("T-0616: a service of its own is numbered, refused, answered, recorded and restored by the shard")
    void aServiceOfItsOwnRunsOnTheShard() {
        Counter service = new Counter("aeron:udp?endpoint=localhost:0");
        service.shard(4);
        service.startDetached(null);
        assertThat(service.started).isTrue();
        Replies session = new Replies();
        Entries log = new Entries(service, session);

        log.command(1L, 5L);
        assertThat(session.outcome).as("no incarnation yet").isEqualTo(ClusterProtocol.NO_INCARNATION);
        log.unnumbered(ClusterProtocol.INCARNATION, INCARNATION);
        assertThat(service.incarnation()).isEqualTo(INCARNATION);
        log.openEpoch();
        assertThat(session.epoch).as("an epoch given").isPositive();

        log.command(1L, 5L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        long first = session.command;
        log.command(1L, 5L);
        assertThat(session.outcome).as("a resend").isEqualTo(ClusterProtocol.DUPLICATE);
        log.command(3L, 5L);
        assertThat(session.outcome).as("a request past the next").isEqualTo(ClusterProtocol.GAP);
        log.command(2L, 7L);
        assertThat(session.outcome).isEqualTo(ClusterProtocol.APPLIED);
        assertThat(session.command).isEqualTo(first + 1);
        assertThat(service.total).isEqualTo(12L);
        long commands = service.commandNumber();
        log.unnumbered(99, 0L);
        assertThat(service.commandNumber()).as("an unknown kind is ignored").isEqualTo(commands);
        assertThat(service.malformedRequests()).isZero();

        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = service.outputRecord(service.eventNumber(), record);
        assertThat(OutputRecording.isRecord(record, 0, length, SHAPE)).isTrue();
        assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                .isEqualTo(ClusterProtocol.OUT_EVENT);
        assertThat(record.getLong(ClusterProtocol.OUT_INCARNATION_OFFSET)).isEqualTo(INCARNATION);
        assertThat(record.getInt(ClusterProtocol.OUT_SHARD_OFFSET)).isEqualTo(4);
        assertThat(record.getLong(ClusterProtocol.OUT_COMMAND_OFFSET)).isEqualTo(first + 1);
        assertThat(record.getLong(ClusterProtocol.OUT_BODY_OFFSET)).as("the event").isEqualTo(12L);

        Counter restored = new Counter("aeron:udp?endpoint=localhost:0");
        restored.startDetached(service.snapshotState());
        assertThat(restored.total).isEqualTo(12L);
        assertThat(restored.commandNumber()).isEqualTo(service.commandNumber());
        assertThat(restored.eventNumber()).isEqualTo(service.eventNumber());
        assertThat(restored.incarnation()).isEqualTo(INCARNATION);
        assertThat(restored.snapshotState()).isEqualTo(service.snapshotState());
    }

    @Test
    @Tag("cluster-spike")
    @DisplayName("T-0616: a member of a service of its own records its output, fills a gap and restarts from its log")
    void aMemberOfItsOwnRecordsFillsAndRestarts() {
        File dir = SpikeCluster.workDir("t0616-shard-service").toFile();
        int basePort = SpikeCluster.freePortBlock(30);
        String output = "aeron:udp?endpoint=localhost:" + (basePort + 21);
        ShardMember.Spec spec = new ShardMember.Spec(0, List.of("localhost"), basePort, new File(dir, "member-0"),
                true, "backoff", 2_000);
        ShardMember.Recording recording = new ShardMember.Recording(true, 0L, OutputRecording.TERM_LENGTH,
                ShardMember.Recording.LOG_TERM_LENGTH, 0L);
        ShardMember<Counter> member = ShardMember.launch(spec, new Counter(output), recording);
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(new File(dir, "client-driver").getAbsolutePath())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
                Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            List<Long> totals = new ArrayList<>();
            Object lock = new Object();
            // The client is closed before its driver: one left open ends the process when the driver goes.
            try (ShardClient<Long> client = ShardClient.connect(driver.aeronDirectoryName(), spec.ingressEndpoints(),
                    "aeron:udp?endpoint=localhost:0", 4242, (command, buffer, offset) -> {
                        buffer.putLong(offset, command);
                        return Long.BYTES;
                    }, PRODUCER, 1 << 6, Duration.ofSeconds(2).toNanos(), (request, outcome, command) -> { });
                    OutputStreamReader<Long> reader = new OutputStreamReader<>(aeron, output,
                    ClusterProtocol.OUTPUT_STREAM_ID, new Totals(), (number, command, total) -> totals.add(total),
                    client::requestReplay)) {
                client.follow(reader, lock);
                Runnable work = () -> {
                    client.poll();
                    reader.poll(64);
                };
                for (long value = 1; value <= 10; value++) {
                    long sent = value;
                    SpikeCluster.await(() -> client.send(sent) > 0, TIMEOUT, work, "room");
                }
                SpikeCluster.await(() -> client.unacknowledged() == 0 && totals.size() == 10, TIMEOUT, work,
                        "the totals");
                assertThat(totals).as("each command once, in order").containsExactly(1L, 3L, 6L, 10L, 15L, 21L,
                        28L, 36L, 45L, 55L);

                OutputRecorder recorder = member.recorder();
                long last = member.service().eventNumber();
                SpikeCluster.await(() -> recorder.behind() == 0L, TIMEOUT, work, "the recording");
                long fills = recorder.fills();
                recorder.fillNow();
                SpikeCluster.await(() -> recorder.fills() > fills && recorder.state() == OutputRecorder.WRITING,
                        TIMEOUT, work, "a fill by the detached copy");
                assertThat(recorder.refusal()).isNull();
                assertThat(recorded(aeron, spec, last)).as("the recording, after the fill").hasSize((int) last)
                        .endsWith(55L);
            }
        } finally {
            member.close();
        }
        ShardMember<Counter> restarted = ShardMember.launch(spec.restart(), new Counter(output), recording);
        try {
            SpikeCluster.await(restarted::isJoined, TIMEOUT, () -> { }, "the restart");
            SpikeCluster.await(() -> restarted.service().total == 55L, TIMEOUT, () -> { }, "the log applied again");
        } finally {
            restarted.close();
        }
    }

    /// The events of the member's output recording, read from the start until `count` records have
    /// come (-1 for a record that is not an event).
    private static List<Long> recorded(final Aeron aeron, final ShardMember.Spec spec, final long count) {
        List<Long> events = new ArrayList<>();
        try (AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron)
                .ownsAeronClient(false)
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + (spec.basePort() + 5))
                .controlResponseChannel("aeron:udp?endpoint=localhost:0"));
                OutputRecordingReader reader = OutputRecordingReader.open(archive,
                        "aeron:udp?endpoint=localhost:" + (spec.basePort() + 25), 4600, null,
                        (place, buffer, offset, length) -> events.add(ClusterProtocol.kindOf(buffer.getInt(
                                offset + ClusterProtocol.OUT_KIND_OFFSET)) == ClusterProtocol.OUT_EVENT
                                ? buffer.getLong(offset + ClusterProtocol.OUT_BODY_OFFSET) : -1L),
                        SHAPE)) {
            SpikeCluster.await(() -> events.size() >= count, TIMEOUT, reader::poll, "the recording's records");
        }
        return events;
    }

    /// Writes ingress entries to a service as the cluster gives them, with their log positions.
    private static final class Entries {
        private final ShardService service;
        private final ClientSession session;
        private final UnsafeBuffer ingress = new UnsafeBuffer(new byte[ClusterProtocol.MAX_MESSAGE_LENGTH]);
        private final Header header = new Header(0, 16).buffer(new UnsafeBuffer(new byte[64])).offset(0);
        private final Replies replies;
        private long time = 1_000_000_000L * (ClusterProtocol.EPOCH_ORIGIN_SECONDS + 100);

        Entries(final ShardService serviceArg, final Replies repliesArg) {
            this.service = serviceArg;
            this.session = repliesArg;
            this.replies = repliesArg;
        }

        void command(final long request, final long value) {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, value);
            send(ClusterProtocol.COMMAND, replies.epoch, request, Long.BYTES);
        }

        void unnumbered(final int kind, final long value) {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, value);
            send(kind, 0, 0L, Long.BYTES);
        }

        void openEpoch() {
            ingress.putLong(ClusterProtocol.HEADER_LENGTH, 77L);
            ingress.putLong(ClusterProtocol.HEADER_LENGTH + Long.BYTES, 0L);
            send(ClusterProtocol.OPEN_EPOCH, 0, 0L, 2 * Long.BYTES);
        }

        private void send(final int kind, final int epoch, final long request, final int bodyLength) {
            ingress.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(kind));
            ingress.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
            ingress.putInt(ClusterProtocol.EPOCH_OFFSET, epoch);
            ingress.putLong(ClusterProtocol.REQUEST_OFFSET, request);
            ingress.putLong(ClusterProtocol.CLIENT_SEQUENCE_OFFSET, 0L);
            time += 1_000_000L;
            service.onSessionMessage(session, time, ingress, 0, ClusterProtocol.HEADER_LENGTH + bodyLength, header);
        }
    }

    /// The client's session: keeps the last acknowledgement and the epoch given.
    private static final class Replies implements ClientSession {
        int outcome = -1;
        long command;
        int epoch;

        @Override
        public long offer(final DirectBuffer buffer, final int offset, final int length) {
            int kind = ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.KIND_OFFSET));
            if (kind == ClusterProtocol.ACK) {
                outcome = buffer.getInt(offset + ClusterProtocol.ACK_OUTCOME_OFFSET);
                command = buffer.getLong(offset + ClusterProtocol.ACK_COMMAND_OFFSET);
            } else if (kind == ClusterProtocol.EPOCH_GRANT) {
                epoch = buffer.getInt(offset + ClusterProtocol.EPOCH_OFFSET);
            }
            return 1L;
        }

        @Override
        public long id() {
            return 1L;
        }

        @Override
        public int responseStreamId() {
            return 0;
        }

        @Override
        public String responseChannel() {
            return "";
        }

        @Override
        public byte[] encodedPrincipal() {
            return new byte[0];
        }

        @Override
        public void close() {
        }

        @Override
        public boolean isClosing() {
            return false;
        }

        @Override
        public long offer(final DirectBufferVector[] vectors) {
            return 1L;
        }

        @Override
        public long tryClaim(final int length, final BufferClaim bufferClaim) {
            return 1L;
        }
    }
}
