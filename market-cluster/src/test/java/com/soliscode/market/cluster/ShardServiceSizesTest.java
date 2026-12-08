/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.matching.SnapshotBuffer;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066, sections 2 and 3): a shard service with sizes above matching's, and cluster timers. [Echo]
/// takes requests of up to 64 KiB, each asking for a record of a given length (up to 32 KiB) or for a timer;
/// each timer's event writes a record too. Its member's records longer than the recording's MTU (1,408 bytes)
/// and than matching's largest (2,048) come in fragments, on the live stream and in the recording, and are
/// read back whole by [OutputStreamReader] and [OutputRecordingReader]. (market-aggregation's `OutputFollower`
/// is not on this module's test path; market-aggregation tests it.) The gap filler makes the same records again
/// over a log that holds a timer event, and a member restarted from its log fires no timer twice.
@Tag("cluster-spike")
class ShardServiceSizesTest {

    private static final int MAX_REQUEST = 65_536;
    private static final int MAX_RECORD = 32_768;
    private static final RecordShape SHAPE = new RecordShape(Long.BYTES, MAX_RECORD);
    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int PRODUCER = 5;
    /// A command asks for a record of the length it names.
    private static final long RECORD = 0L;
    /// A command asks for a timer of the correlation id and delay it names.
    private static final long TIMER = 1L;
    private static final int TIMER_RECORD_BODY = 3_000;
    private static final long TIMER_DELAY_MS = 300L;
    private static final long NANOS_PER_MILLI = 1_000_000L;

    /// A service whose records are as long as its requests ask, and whose timers write records.
    static final class Echo extends ShardService {
        private long applied;
        private long fired;

        Echo(final String channel) {
            super(channel, List.of(), ClusterProtocol.OUTPUT_STREAM_ID, 1 << 8, new EventWriter() {
                @Override
                public int write(final Object message, final UnsafeBuffer buffer, final int offset) {
                    if (!(message instanceof byte[] body)) {
                        return -1;
                    }
                    buffer.putBytes(offset, body);
                    return body.length;
                }

                @Override
                public int maxRecordLength() {
                    return MAX_RECORD;
                }
            });
            shard(6);
        }

        @Override
        protected String serviceName() {
            return "Echo service";
        }

        @Override
        protected boolean wholeServiceEntry(final int kind, final DirectBuffer buffer, final int offset,
                final int length) {
            return kind != ClusterProtocol.COMMAND || length >= ClusterProtocol.HEADER_LENGTH + 3 * Long.BYTES;
        }

        @Override
        protected boolean isServiceNumbered(final int kind) {
            return kind == ClusterProtocol.COMMAND;
        }

        @Override
        protected int applyServiceRequest(final int kind, final DirectBuffer buffer, final int body,
                final int bodyLength) {
            applied++;
            long op = buffer.getLong(body);
            long first = buffer.getLong(body + Long.BYTES);
            long second = buffer.getLong(body + 2 * Long.BYTES);
            if (op == TIMER) {
                scheduleTimer(first, logTime() + second * NANOS_PER_MILLI);
            } else {
                output().send(body((int) first, applied));
            }
            return ClusterProtocol.APPLIED;
        }

        @Override
        protected void applyServiceTimer(final long correlationId, final long number, final long timestamp) {
            fired++;
            output().send(body(TIMER_RECORD_BODY, -correlationId));
        }

        @Override
        protected boolean applyServiceUnnumbered(final int kind, final DirectBuffer buffer, final int offset,
                final int length, final long position) {
            return false;
        }

        @Override
        protected void createService() {
            applied = 0L;
            fired = 0L;
        }

        @Override
        protected void startService() {
            // nothing to start
        }

        @Override
        protected void writeServiceSettings(final SnapshotBuffer out) {
            // none
        }

        @Override
        protected void readServiceSettings(final SnapshotBuffer in) {
            // none
        }

        @Override
        protected void writeServiceState(final SnapshotBuffer out) {
            out.putLong(applied).putLong(fired);
        }

        @Override
        protected void readServiceState(final SnapshotBuffer in, final byte[] bytes) {
            applied = in.getLong();
            fired = in.getLong();
        }

        @Override
        protected int snapshotVersion() {
            return 1;
        }

        @Override
        protected byte[] canonicalState() {
            return SnapshotBuffer.forWriting().reset(true).putLong(applied).putLong(fired).toByteArray();
        }

        @Override
        protected Echo detachedCopy() {
            return new Echo(outputChannel());
        }

        @Override
        protected RecordShape recordShape() {
            return SHAPE;
        }

        @Override
        protected int maxRequestLength() {
            return MAX_REQUEST;
        }
    }

    /// An event body of a length, its first long the tag and the rest a pattern of the tag.
    static byte[] body(final int length, final long tag) {
        byte[] body = new byte[length];
        ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).putLong(tag);
        for (int i = Long.BYTES; i < length; i++) {
            body[i] = (byte) (i * 31 + tag);
        }
        return body;
    }

    /// A request: its kind, two longs, and filler up to its length.
    static byte[] request(final long op, final long first, final long second, final int length) {
        byte[] request = new byte[Math.max(length, 3 * Long.BYTES)];
        ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).putLong(op).putLong(first).putLong(second);
        return request;
    }

    /// Reads an event's body whole.
    static final class Bodies implements EventReader<byte[]> {
        @Override
        public byte[] read(final DirectBuffer buffer, final int offset, final int length) {
            byte[] body = new byte[length];
            buffer.getBytes(offset, body);
            return body;
        }

        @Override
        public int shortestBody() {
            return Long.BYTES;
        }

        @Override
        public int maxRecordLength() {
            return MAX_RECORD;
        }
    }

    @Test
    @DisplayName("T-0614: requests and records above matching's sizes, and a cluster timer, are read back whole; "
            + "the gap filler makes them again over the timer's entry; a restart fires no timer twice")
    void largeRequestsRecordsAndTimers() {
        File dir = SpikeCluster.workDir("t0614-shard-sizes").toFile();
        int basePort = SpikeCluster.freePortBlock(30);
        String output = "aeron:udp?endpoint=localhost:" + (basePort + 21);
        ShardMember.Spec spec = new ShardMember.Spec(0, List.of("localhost"), basePort, new File(dir, "member-0"),
                true, "backoff", 2_000);
        ShardMember.Recording recording = new ShardMember.Recording(true, 0L, OutputRecording.TERM_LENGTH,
                ShardMember.Recording.LOG_TERM_LENGTH, 0L);
        List<byte[]> expected = new ArrayList<>();
        long[] last = {0L};
        ShardMember<Echo> member = ShardMember.launch(spec, new Echo(output), recording);
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(new File(dir, "client-driver").getAbsolutePath())
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
                Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            List<byte[]> live = new ArrayList<>();
            List<Integer> outcomes = new ArrayList<>();
            List<Long> applied = new ArrayList<>();
            List<Long> entries = new ArrayList<>();
            Object lock = new Object();
            // The client is closed before its driver: one left open ends the process when the driver goes.
            try (ShardClient<byte[]> client = ShardClient.connect(driver.aeronDirectoryName(), spec.ingressEndpoints(),
                    "aeron:udp?endpoint=localhost:0", 4243, new CommandWriter<byte[]>() {
                        @Override
                        public int write(final byte[] command, final UnsafeBuffer buffer, final int offset) {
                            buffer.putBytes(offset, command);
                            return command.length;
                        }

                        @Override
                        public int maxRequestLength() {
                            return MAX_REQUEST;
                        }
                    }, PRODUCER, 1 << 6, Duration.ofSeconds(2).toNanos(),
                    (request, outcome, command) -> {
                        outcomes.add(outcome);
                        applied.add(command);
                    });
                    OutputStreamReader<byte[]> reader = new OutputStreamReader<>(aeron, output,
                    ClusterProtocol.OUTPUT_STREAM_ID, new Bodies(), (number, command, body) -> {
                        live.add(body);
                        entries.add(command);
                    },
                    client::requestReplay)) {
                client.follow(reader, lock);
                Runnable work = () -> {
                    client.poll();
                    reader.poll(64);
                };
                int[] lengths = {100, 1_500, 3_000, 20_000, MAX_RECORD - ClusterProtocol.OUT_BODY_OFFSET};
                int[] requestLengths = {3 * Long.BYTES, 5_000, 60_000, MAX_REQUEST - ClusterProtocol.HEADER_LENGTH,
                    2_100};
                for (int i = 0; i < lengths.length; i++) {
                    byte[] sent = request(RECORD, lengths[i], 0L, requestLengths[i]);
                    SpikeCluster.await(() -> client.send(sent) > 0, TIMEOUT, work, "room");
                    expected.add(body(lengths[i], i + 1));
                }
                byte[] timer = request(TIMER, 77L, TIMER_DELAY_MS, 3 * Long.BYTES);
                SpikeCluster.await(() -> client.send(timer) > 0, TIMEOUT, work, "room");
                expected.add(body(TIMER_RECORD_BODY, -77L));
                SpikeCluster.await(() -> client.unacknowledged() == 0 && live.size() == expected.size(), TIMEOUT,
                        work, "the records and the timer's");
                assertThat(outcomes).as("every request, the longest included, applied")
                        .containsOnly(ClusterProtocol.APPLIED).hasSize(lengths.length + 1);
                assertSame(live, expected, "the live stream");
                assertThat(member.service().fired).isOne();
                assertThat(entries.getLast()).as("the timer's event: an entry of its own, after the request's")
                        .isEqualTo(applied.getLast() + 1);
                assertThat(member.service().malformedRequests()).isZero();

                OutputRecorder recorder = member.recorder();
                last[0] = member.service().eventNumber();
                SpikeCluster.await(() -> recorder.behind() == 0L, TIMEOUT, work, "the recording");
                assertSame(recorded(aeron, spec, expected.size()), expected, "the recording");

                long fills = recorder.fills();
                recorder.fillNow();
                SpikeCluster.await(() -> recorder.fills() > fills && recorder.state() == OutputRecorder.WRITING,
                        TIMEOUT, work, "a fill by the detached copy, over the timer's entry");
                assertThat(recorder.refusal()).isNull();
                assertSame(recorded(aeron, spec, expected.size()), expected, "the recording after the fill");
            }
        } finally {
            member.close();
        }
        ShardMember<Echo> restarted = ShardMember.launch(spec.restart(), new Echo(output), recording);
        try {
            SpikeCluster.await(restarted::isJoined, TIMEOUT, () -> { }, "the restart");
            SpikeCluster.await(() -> restarted.service().eventNumber() == last[0], TIMEOUT, () -> { },
                    "the log applied again");
            SpikeCluster.pause(3 * TIMER_DELAY_MS);
            assertThat(restarted.service().fired).as("the timer's event replayed, never fired again").isOne();
            assertThat(restarted.service().eventNumber()).isEqualTo(last[0]);
        } finally {
            restarted.close();
        }
    }

    private static void assertSame(final List<byte[]> actual, final List<byte[]> expected, final String what) {
        assertThat(actual).as(what).hasSameSizeAs(expected);
        for (int i = 0; i < expected.size(); i++) {
            assertThat(Arrays.equals(actual.get(i), expected.get(i)))
                    .as("%s: event %d, %d bytes, read back whole", what, i, expected.get(i).length).isTrue();
        }
    }

    /// The event bodies of the member's output recording, read from the start until `count` have come.
    private static List<byte[]> recorded(final Aeron aeron, final ShardMember.Spec spec, final int count) {
        List<byte[]> events = new ArrayList<>();
        try (AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron)
                .ownsAeronClient(false)
                .controlRequestChannel("aeron:udp?endpoint=localhost:" + (spec.basePort() + 5))
                .controlResponseChannel("aeron:udp?endpoint=localhost:0"));
                OutputRecordingReader reader = OutputRecordingReader.open(archive,
                        "aeron:udp?endpoint=localhost:" + (spec.basePort() + 25), 4610, null,
                        (place, buffer, offset, length) -> {
                            if (ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET))
                                    == ClusterProtocol.OUT_EVENT) {
                                events.add(new Bodies().read(buffer, offset + ClusterProtocol.OUT_BODY_OFFSET,
                                        length - ClusterProtocol.OUT_BODY_OFFSET));
                            }
                        }, SHAPE)) {
            SpikeCluster.await(() -> events.size() >= count, TIMEOUT, reader::poll, "the recording's records");
        }
        return events;
    }
}
