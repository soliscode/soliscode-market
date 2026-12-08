/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.aeron.AeronTransport;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 spike — the latency of a new order's acknowledgement, through today's Aeron matching
/// channel (one matching process, T-0092) and through a three-member cluster (three processes on
/// one host), under the same paced flow: a resting limit order and a cancel of an older one per
/// tick, at 1 000 and then 5 000 orders a second. Latency runs from an order's scheduled send time
/// (so a stall counts against every order behind it) to its `New` event at the consumer. Reports
/// percentiles, bytes allocated by the matching thread per command, and GC.
///
/// The members' idle strategy is `-Dspike.idle` (`backoff` by default; `yield`, `busy`).
@Tag("cluster-spike-processes")
class MatchingClusterLatencyBenchmark {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterLatencyBenchmark.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String IDLE = System.getProperty("spike.idle", "backoff");
    private static final int WARM_UP_SECONDS = Integer.getInteger("spike.warmup", 10);
    private static final int RUN_SECONDS = Integer.getInteger("spike.seconds", 20);
    /// T-0533: the leader fills its output recording from the log every so many milliseconds while
    /// the cluster is measured (`-Dspike.fillEveryMs`; 0 for never).
    private static final int FILL_EVERY_MS = Integer.getInteger("spike.fillEveryMs", 0);
    /// T-0533: a reader scans the leader's output recording from its start, again and again, while
    /// the cluster is measured (`-Dspike.scan=true`).
    private static final boolean SCAN = Boolean.getBoolean("spike.scan");
    /// T-0539: a reader follows the output recording of the follower with the highest id, with its
    /// blocks, as an aggregation replica does: one bounded replay of the log at most each 20 ms
    /// (`-Dspike.follow=true`). With `-Dspike.followAlone=true` the other follower is stopped first,
    /// so that the follower that is read is the only one, and the leader's quorum needs it.
    private static final boolean FOLLOW = Boolean.getBoolean("spike.follow");
    private static final boolean FOLLOW_ALONE = Boolean.getBoolean("spike.followAlone");
    /// T-0524 (ADR 063, I-7): with `-Dspike.follow=true`, how many readers follow the same follower's recording
    /// with their blocks (aggregation replicas, `-Dspike.blockReaders`, 1 by default) and without (settlement,
    /// audit and the event feed, `-Dspike.plainReaders`, 0 by default), each with its own replay.
    private static final int BLOCK_READERS = Integer.getInteger("spike.blockReaders", 1);
    private static final int PLAIN_READERS = Integer.getInteger("spike.plainReaders", 0);
    /// T-0520: the length of the client block that each new order carries on the cluster's path
    /// (`-Dspike.clientBlock`; 0 for none, the command alone as before T-0520).
    private static final byte[] CLIENT_BLOCK = clientBlock(ClientBlock.TYPE_ORDER,
            Integer.getInteger("spike.clientBlock", 0));
    /// T-0543: each order is replaced once (its quantity, from 10 to 9) before it is cancelled, and
    /// every request carries a client sequence number that is not 0 (`-Dspike.replace=true`). On the
    /// cluster's path the replace carries a client block of type [ClientBlock#TYPE_REPLACE], of the
    /// length that `-Dspike.clientBlock` gives (none if that is 0). The measured hop stays the new
    /// order's; the replace's send to its `Replaced` report is logged as a second series.
    private static final boolean REPLACE = Boolean.getBoolean("spike.replace");
    private static final byte[] NO_BLOCK = new byte[0];
    private static final byte[] REPLACE_BLOCK = clientBlock(ClientBlock.TYPE_REPLACE,
            Integer.getInteger("spike.clientBlock", 0));

    /// A path from the session side to the matching engine and back.
    private interface OrderPath extends AutoCloseable {
        void send(MatchingCommand command);

        void poll();

        long unacknowledged();

        @Override
        void close();
    }

    /// A client block of a length: an order whose `ClOrdID` fills what its numbers and other texts
    /// leave. The service reads none of it, so one block serves every order.
    private static byte[] clientBlock(final int type, final int length) {
        if (length == 0) {
            return new byte[0];
        }
        String account = "ACC-0001";
        String sender = "SENDER01";
        int clOrdId = length - ClientBlock.MIN_LENGTH - account.length() - sender.length();
        ClientBlock block = new ClientBlock();
        OrderContext order = new OrderContext(1L, "C".repeat(Math.max(0, clOrdId)), 1, 1, 0, 2, 0, 1_000L, 10L, 0L, 0L,
                1, 1, 0L, 0L, null, 0L, (byte) 0, 0, 0L, 0);
        if (clOrdId < 0 || !block.encode(type, order, account, sender, null)) {
            throw new IllegalArgumentException("-Dspike.clientBlock=" + length + ": a block is "
                    + (ClientBlock.MIN_LENGTH + account.length() + sender.length()) + " to " + ClientBlock.MAX_LENGTH);
        }
        return Arrays.copyOf(block.bytes(), block.length());
    }

    @Test
    @DisplayName("new order ack latency baseline and cluster")
    void newOrderAckLatencyBaselineAndCluster() {
        Result baseline;
        try (SpikeProcesses processes = new SpikeProcesses(SpikeCluster.workDir("latency-baseline"), 1, IDLE, 2_000)) {
            processes.startBaseline();
            Ack ack = new Ack();
            AeronTransport<MatchingCommand, MatchingEvent> transport = AeronTransport.sessionSide(
                    processes.clientAeron(), new SbeCodec(),
                    new AeronTransport.Endpoint("aeron:udp?endpoint=localhost:" + processes.commandsPort()
                            + SpikeProcessMain.WINDOW, 10),
                    new AeronTransport.Endpoint("aeron:udp?endpoint=localhost:" + processes.eventsPort()
                            + SpikeProcessMain.WINDOW, 11), 5_000);
            Consumer<MatchingEvent> onEvent = event -> ack.onEvent(event);
            OrderPath path = new OrderPath() {
                @Override public void send(final MatchingCommand command) {
                    transport.send(command);
                }
                @Override public void poll() {
                    transport.drain(onEvent, 256);
                }
                @Override public long unacknowledged() {
                    return 0;
                }
                @Override public void close() {
                    transport.close();
                }
            };
            SpikeCluster.await(transport::isConnected, TIMEOUT, () -> SpikeCluster.pause(10), "the baseline");
            baseline = run("baseline", path, ack, processes, 0);
            path.close();
        }
        Result cluster;
        try (SpikeProcesses processes = new SpikeProcesses(SpikeCluster.workDir("latency-cluster"), 3, IDLE, 2_000)) {
            processes.startCluster();
            int leader = processes.awaitLeader(TIMEOUT, () -> { });
            Ack ack = new Ack();
            ClusterCommandClient client = processes.client(1, (request, outcome, command) -> { });
            OutputStreamReader<MatchingEvent> reader = new OutputStreamReader<>(processes.clientAeron(),
                    processes.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, new MatchingEventReader(), (eventNumber, command,
                            event) -> ack.onEvent(event),
                    client::requestReplay);
            client.onNewLeader(reader::onNewLeader);
            long[] clientSequence = {0L};
            OrderPath path = new OrderPath() {
                @Override public void send(final MatchingCommand command) {
                    byte[] block = blockOf(command);
                    // T-0543: with replaces, every request has a client sequence number; without, 0.
                    long sequence = REPLACE ? ++clientSequence[0] : 0L;
                    while ((block.length > 0 ? client.send(command, block, block.length, sequence)
                            : client.send(command, sequence)) < 0) {
                        poll();
                    }
                }
                @Override public void poll() {
                    client.poll();
                    reader.poll(256);
                }
                @Override public long unacknowledged() {
                    return client.unacknowledged();
                }
                @Override public void close() {
                    client.close();
                    reader.close();
                }
            };
            SpikeCluster.await(reader::isConnected, TIMEOUT, path::poll, "the output stream");
            try (RecordingLoad load = new RecordingLoad(processes, leader)) {
                cluster = run("cluster", path, ack, processes, leader);
                LOG.info("cluster: the leader's output recording: {} fills asked, {} scans of the recording "
                        + "({} records read)", load.fillsAsked, load.scans, load.recordsRead);
            }
            long logBytes = processes.number(leader, "logPosition");
            long commands = processes.number(leader, "commandNumber");
            LOG.info("cluster: {} bytes of log for {} commands ({} per command); leader output offers given up {}",
                    logBytes, commands, commands > 0 ? logBytes / commands : 0,
                    processes.number(leader, "outputOfferFailures"));
            path.close();
        }
        for (final Phase phase : List.of(Phase.SLOW, Phase.FAST)) {
            LOG.info("Spike {} orders/s, idle {}: baseline {} | cluster {} | p99 difference {} µs", phase.rate, IDLE,
                    baseline.of(phase), cluster.of(phase),
                    (cluster.of(phase).p99 - baseline.of(phase).p99) / 1_000);
        }
        assertThat(cluster.of(Phase.FAST).received).as("every order acknowledged")
                .isEqualTo(cluster.of(Phase.FAST).sent);
    }

    /// The client block that a command carries on the cluster's path: a new order's, a replace's
    /// (T-0543), or none.
    private static byte[] blockOf(final MatchingCommand command) {
        if (command.commandType() == CommandType.NEW_ORDER.wireValue()) {
            return CLIENT_BLOCK;
        }
        return command.commandType() == CommandType.CANCEL_REPLACE.wireValue() ? REPLACE_BLOCK : NO_BLOCK;
    }

    private enum Phase {
        WARM_UP(1_000), SLOW(1_000), FAST(5_000);

        private final int rate;

        Phase(final int rateArg) {
            this.rate = rateArg;
        }
    }

    private Result run(final String name, final OrderPath path, final Ack ack, final SpikeProcesses processes,
            final int matching) {
        Result result = new Result();
        long nextOrderId = 1_000_000L;
        for (final Phase phase : Phase.values()) {
            int seconds = phase == Phase.WARM_UP ? WARM_UP_SECONDS : RUN_SECONDS;
            int orders = phase.rate * seconds;
            ack.start(nextOrderId, orders);
            long lagSumBefore = processes.number(matching, "recordingLagSumBytes");
            long lagSamplesBefore = processes.number(matching, "recordingLagSamples");
            long allocatedBefore = processes.number(matching, "matchingAllocatedBytes");
            long commandsBefore = processes.number(matching, "commandNumber");
            long gcBefore = gcCount(processes);
            long gcMillisBefore = gcMillis(processes);
            com.sun.management.ThreadMXBean threads =
                    (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            long clientAllocatedBefore = threads.getCurrentThreadAllocatedBytes();
            MutableMatchingCommand command = new MutableMatchingCommand();
            long interval = 1_000_000_000L / phase.rate;
            long start = System.nanoTime() + 1_000_000L;
            for (int i = 0; i < orders; i++) {
                long scheduled = start + i * interval;
                while (System.nanoTime() < scheduled) {
                    path.poll();
                }
                long orderId = nextOrderId + i;
                ack.scheduled(i, scheduled);
                int side = (int) (orderId & 1);
                command.reset();
                command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                        .instrumentId(1 + (int) (orderId % 4)).orderId(orderId).side(side)
                        .orderType(OrderType.LIMIT.wireValue()).price(side == 0 ? 900 + (i % 90) : 1_010 + (i % 90))
                        .quantity(10).accountId(1).firmId(1).clOrdId("");
                path.send(command);
                if (i >= 100) {
                    long old = orderId - 100;
                    replace(path, ack, command, old, i - 100);
                    command.reset();
                    command.commandType(CommandType.CANCEL.wireValue()).sessionId(1)
                            .instrumentId(1 + (int) (old % 4)).orderId(old).clOrdId("");
                    path.send(command);
                }
                path.poll();
            }
            SpikeCluster.await(() -> ack.received == orders, TIMEOUT, path::poll, name + " acks");
            long clientAllocated = threads.getCurrentThreadAllocatedBytes() - clientAllocatedBefore;
            SpikeCluster.await(() -> path.unacknowledged() == 0, TIMEOUT, path::poll, name + " requests");
            // Cancel what is left of this phase, so the next starts from an empty book.
            for (long old = nextOrderId + Math.max(0, orders - 100); old < nextOrderId + orders; old++) {
                command.reset();
                command.commandType(CommandType.CANCEL.wireValue()).sessionId(1).instrumentId(1 + (int) (old % 4))
                        .orderId(old).clOrdId("");
                path.send(command);
                path.poll();
            }
            SpikeCluster.await(() -> path.unacknowledged() == 0, TIMEOUT, path::poll, name + " cleanup");
            SpikeCluster.pause(200); // let the status files catch up
            long commands = processes.number(matching, "commandNumber") - commandsBefore;
            long allocated = processes.number(matching, "matchingAllocatedBytes") - allocatedBefore;
            Stats stats = ack.stats(orders);
            stats.bytesPerCommand = commands > 0 ? allocated / commands : -1;
            stats.clientBytesPerOrder = clientAllocated / orders;
            stats.gcs = gcCount(processes) - gcBefore;
            stats.gcMillis = gcMillis(processes) - gcMillisBefore;
            LOG.info("{} {} ({} orders/s): {}", name, phase, phase.rate, stats);
            logReplaces(name, phase, ack, orders);
            long lagSamples = processes.number(matching, "recordingLagSamples") - lagSamplesBefore;
            if (lagSamples > 0) {
                // T-0533: the recorder's lag on the member measured, sampled every millisecond.
                LOG.info("{} {}: output recording lag: mean {} B over {} samples, max since start {} B; {} offers "
                        + "made again from the ring, {} fills, {} records behind, state {}", name, phase,
                        (processes.number(matching, "recordingLagSumBytes") - lagSumBefore) / lagSamples, lagSamples,
                        processes.number(matching, "recordingLagMaxBytes"),
                        processes.number(matching, "recordingStalledOffers"),
                        processes.number(matching, "recordingFills"), processes.number(matching, "recordingBehind"),
                        processes.number(matching, "recordingState"));
                LOG.info("{} {}: leader output offers given up so far {}", name, phase,
                        processes.number(matching, "outputOfferFailures"));
            }
            result.put(phase, stats);
            nextOrderId += 10_000_000L;
        }
        return result;
    }

    /// T-0543: with `-Dspike.replace=true`, replaces an order (one less in quantity, at its price)
    /// before it is cancelled, and notes when the replace was sent.
    private static void replace(final OrderPath path, final Ack ack, final MutableMatchingCommand command,
            final long orderId, final int index) {
        if (!REPLACE) {
            return;
        }
        int side = (int) (orderId & 1);
        command.reset();
        command.commandType(CommandType.CANCEL_REPLACE.wireValue()).sessionId(1)
                .instrumentId(1 + (int) (orderId % 4)).orderId(orderId).side(side)
                .orderType(OrderType.LIMIT.wireValue()).price(side == 0 ? 900 + (index % 90) : 1_010 + (index % 90))
                .quantity(9).accountId(1).firmId(1).clOrdId("");
        ack.replaceSent(index, System.nanoTime());
        path.send(command);
    }

    private static void logReplaces(final String name, final Phase phase, final Ack ack, final int orders) {
        if (REPLACE) {
            LOG.info("{} {} ({} orders/s): replace sent to its Replaced report: {}", name, phase, phase.rate,
                    ack.replaceStats(Math.max(0, orders - 100)));
        }
    }

    private static long gcCount(final SpikeProcesses processes) {
        return processes.running().stream().mapToLong(i -> Math.max(0, processes.number(i, "gcCount"))).sum();
    }

    private static long gcMillis(final SpikeProcesses processes) {
        return processes.running().stream().mapToLong(i -> Math.max(0, processes.number(i, "gcMillis"))).sum();
    }

    /// T-0533: what else the leader's archive does while the cluster is measured: fills of the
    /// output recording from the log, and a reader that scans the recording from its start.
    private static final class RecordingLoad implements AutoCloseable {
        private final Thread thread;
        private volatile boolean stopped;
        private volatile long fillsAsked;
        private volatile long scans;
        private volatile long recordsRead;

        RecordingLoad(final SpikeProcesses processes, final int leader) {
            this.thread = new Thread(() -> run(processes, leader), "recording-load");
            thread.setDaemon(true);
            if (FILL_EVERY_MS > 0 || SCAN || FOLLOW) {
                thread.start();
            }
        }

        private void run(final SpikeProcesses processes, final int leader) {
            if (FOLLOW) {
                follow(processes, leader);
                return;
            }
            if (!SCAN) {
                while (!stopped) {
                    askFill(processes, leader);
                    SpikeCluster.pause(FILL_EVERY_MS);
                }
                return;
            }
            // A media driver of its own, so that the scan's replay does not load the measuring client's.
            String dir = SpikeCluster.workDir("latency-scan-driver").toString();
            try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir)
                    .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
                    Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
                    AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron)
                            .ownsAeronClient(false)
                            .controlRequestChannel(processes.archiveControlChannel(leader))
                            .controlResponseChannel("aeron:udp?endpoint=localhost:0"))) {
                long nextFill = System.nanoTime();
                while (!stopped) {
                    scan(archive, processes.replayChannel());
                    if (FILL_EVERY_MS > 0 && System.nanoTime() - nextFill > 0) {
                        askFill(processes, leader);
                        nextFill = System.nanoTime() + FILL_EVERY_MS * 1_000_000L;
                    }
                }
            }
        }

        /// T-0539: follows a follower's recording as a replica does, on a media driver of its own.
        private void follow(final SpikeProcesses processes, final int leader) {
            int follower = leader == 2 ? 1 : 2;
            if (FOLLOW_ALONE) {
                processes.kill(3 - leader - follower);
            }
            String dir = SpikeCluster.workDir("latency-follow-driver").toString();
            long[] read = {0L};
            try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(dir)
                    .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
                    Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
                    AeronArchive archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron)
                            .ownsAeronClient(false)
                            .controlRequestChannel(processes.archiveControlChannel(follower))
                            .controlResponseChannel("aeron:udp?endpoint=localhost:0"))) {
                java.util.List<OutputRecordingReader> readers = new java.util.ArrayList<>();
                try {
                    for (int i = 0; i < BLOCK_READERS; i++) {
                        readers.add(OutputRecordingReader.openFollowing(archive, processes.replayChannel(),
                                4400 + 2 * i, 4401 + 2 * i, null,
                                (place, buffer, offset, length, entry) -> read[0]++, 20_000_000L, 4096,
                                        MatchingEventReader.SHORTEST_BODY));
                    }
                    for (int i = 0; i < PLAIN_READERS; i++) {
                        readers.add(OutputRecordingReader.open(archive, processes.replayChannel(), 4500 + i, null,
                                (place, buffer, offset, length) -> read[0]++, MatchingEventReader.SHORTEST_BODY));
                    }
                    LOG.info("cluster: {} readers with blocks and {} without follow member {}'s recording{}",
                            BLOCK_READERS, PLAIN_READERS, follower, FOLLOW_ALONE ? "; the other follower is stopped"
                                    : "");
                    long started = System.nanoTime();
                    while (!stopped) {
                        int work = 0;
                        for (final OutputRecordingReader reader : readers) {
                            work += reader.poll();
                        }
                        if (work == 0) {
                            java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                        }
                        recordsRead = read[0];
                    }
                    LOG.info("cluster: the following readers read {} records in {} s, and {} waited for their "
                            + "entries at the end", read[0], (System.nanoTime() - started) / 1_000_000_000L,
                            readers.stream().mapToInt(OutputRecordingReader::held).sum());
                } finally {
                    readers.forEach(org.agrona.CloseHelper::quietClose);
                }
                LOG.info("cluster: the reader's media driver holds {} at the end", directoryUse(dir));
            }
        }

        /// The files of a media driver's directory: how many, and their lengths together (the
        /// images' terms are sparse files, so the lengths are not what they take).
        private static String directoryUse(final String dir) {
            long[] use = new long[2];
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.walk(
                    java.nio.file.Path.of(dir))) {
                files.filter(java.nio.file.Files::isRegularFile).forEach(file -> {
                    try {
                        long size = java.nio.file.Files.size(file);
                        use[0]++;
                        use[1] += size;
                    } catch (final java.io.IOException e) {
                        return; // a file that went away meanwhile
                    }
                });
            } catch (final java.io.IOException e) {
                return "nothing that can be read: " + e;
            }
            return use[0] + " files of " + (use[1] >> 20) + " MiB together in length (sparse: not what they take)";
        }

        private void askFill(final SpikeProcesses processes, final int leader) {
            processes.askFill(leader);
            long asked = fillsAsked + 1; // one writer, this thread
            fillsAsked = asked;
        }

        /// Reads the recording from its start until nothing more comes for 20 ms.
        private void scan(final AeronArchive archive, final String replayChannel) {
            long[] read = {0L};
            try (OutputRecordingReader reader = OutputRecordingReader.open(archive, replayChannel, 4400, null,
                    (place, buffer, offset, length) -> read[0]++, MatchingEventReader.SHORTEST_BODY)) {
                // Up to 2 s for the replay's first record, then until nothing more comes for 20 ms.
                long idleUntil = System.nanoTime() + 2_000_000_000L;
                while (!stopped && System.nanoTime() - idleUntil < 0) {
                    if (reader.poll() > 0) {
                        idleUntil = System.nanoTime() + 20_000_000L;
                    }
                }
            } catch (final OutputRecordingException e) {
                LOG.warn("scan ended: {}", e.getMessage()); // the recorder is between two publications
                SpikeCluster.pause(50);
            }
            long total = recordsRead + read[0]; // one writer, this thread
            recordsRead = total;
            long done = scans + 1;
            scans = done;
        }

        @Override
        public void close() {
            stopped = true;
            try {
                thread.join(5_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /// Each order's scheduled send time, and the latency of its `New` event.
    private static final class Ack {
        private long base;
        private long[] scheduled = new long[0];
        private long[] latency = new long[0];
        /// T-0543: when each order's replace was sent, and the latency of its `Replaced` report.
        private long[] replaceSent = new long[0];
        private long[] replaceLatency = new long[0];
        private volatile int received;

        void start(final long baseArg, final int orders) {
            base = baseArg;
            scheduled = new long[orders];
            latency = new long[orders];
            Arrays.fill(latency, -1L);
            replaceSent = new long[orders];
            replaceLatency = new long[orders];
            Arrays.fill(replaceLatency, -1L);
            received = 0;
        }

        void replaceSent(final int index, final long at) {
            replaceSent[index] = at;
        }

        void scheduled(final int index, final long at) {
            scheduled[index] = at;
        }

        void onEvent(final MatchingEvent event) {
            long index = event.orderId() - base;
            if (event.execType() == ExecType.NEW.wireValue() && index >= 0 && index < latency.length
                    && latency[(int) index] < 0 && scheduled[(int) index] > 0) {
                latency[(int) index] = System.nanoTime() - scheduled[(int) index];
                received++;
            } else if (event.execType() == ExecType.REPLACE.wireValue() && index >= 0 && index < latency.length
                    && replaceLatency[(int) index] < 0 && replaceSent[(int) index] > 0) {
                replaceLatency[(int) index] = System.nanoTime() - replaceSent[(int) index];
            }
        }

        Stats stats(final int sent) {
            return stats(latency, sent);
        }

        /// T-0543: the replaces' figures: from each one's send to its `Replaced` report.
        Stats replaceStats(final int sent) {
            return stats(replaceLatency, sent);
        }

        private static Stats stats(final long[] latencies, final int sent) {
            long[] values = Arrays.stream(latencies).filter(v -> v >= 0).sorted().toArray();
            Stats stats = new Stats();
            stats.sent = sent;
            stats.received = values.length;
            if (values.length > 0) {
                stats.p50 = values[(int) (values.length * 0.50)];
                stats.p90 = values[(int) (values.length * 0.90)];
                stats.p99 = values[(int) Math.min(values.length - 1, values.length * 0.99)];
                stats.p999 = values[(int) Math.min(values.length - 1, values.length * 0.999)];
                stats.max = values[values.length - 1];
            }
            return stats;
        }
    }

    /// One phase's figures.
    private static final class Stats {
        private int sent;
        private int received;
        private long p50;
        private long p90;
        private long p99;
        private long p999;
        private long max;
        private long bytesPerCommand;
        private long clientBytesPerOrder;
        private long gcs;
        private long gcMillis;

        @Override
        public String toString() {
            return String.format("p50 %d µs, p90 %d µs, p99 %d µs, p99.9 %d µs, max %d µs (%d/%d acked; %d B "
                    + "allocated per command on the matching thread, %d B per order on the session side "
                    + "(test harness included); %d GCs, %d ms)", p50 / 1_000, p90 / 1_000, p99 / 1_000,
                    p999 / 1_000, max / 1_000, received, sent, bytesPerCommand, clientBytesPerOrder, gcs, gcMillis);
        }
    }

    /// The figures of every phase.
    private static final class Result {
        private final Stats[] stats = new Stats[Phase.values().length];

        void put(final Phase phase, final Stats value) {
            stats[phase.ordinal()] = value;
        }

        Stats of(final Phase phase) {
            return stats[phase.ordinal()];
        }
    }
}
