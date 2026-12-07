/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.agrona.IoUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.audit.AuditMetrics;
import com.soliscode.market.audit.AuditStore;
import com.soliscode.market.audit.AuditTradeRecorder;
import com.soliscode.market.audit.FileAuditStore;
import com.soliscode.market.audit.TradeDateFunction;
import com.soliscode.market.audit.TradeRecordFormatter;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.ShardLogForks;
import com.soliscode.market.cluster.SpikeCluster;
import com.soliscode.market.cluster.SpikeVenue;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0524 (ADR 063, sections 1 to 3; #524's boxes 1, 2 and 5) — audit from a real shard's output recording, as
/// gateway 1 runs it ([ClusterAuditSource]), into the file store:
///
/// - with no place kept, it records every trade from the recording's first record (box 2);
/// - started again, it reads on from its place and records nothing twice;
/// - after a new log (new directories: a new first incarnation), it records the new log's trades from its first
///   record, and every trade of both logs is in the files once (box 1);
/// - after a restore and a fork, a recorder whose place is in the lost end stops at the fork (R4); with the fork
///   listed in `market.output.resume-after-fork` it takes up at the fork's record, and every trade is recorded
///   once, the lost end's included, each with its own identity (boxes 1 and 5).
@org.junit.jupiter.api.Tag("integration")
class AuditFromTheOutputClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int PRODUCER = 1;
    private static final int INSTRUMENT = 1;
    private static final OutputFollower.ForkList NONE = (shard, incarnation) -> false;

    private long nextOrderId = 1;
    private int port;

    @Test
    @DisplayName("every trade once: from the first record kept, after a restart, and after a new log")
    void everyTradeOnceAcrossARestartAndANewLog(@TempDir final Path audit) throws Exception {
        try (SpikeCluster first = shard("audit-output-first");
                ClusterCommandClient client = first.client(PRODUCER, (request, outcome, command) -> { })) {
            trade(client, 10);
            trade(client, 20);
            applied(client);
            record(first, audit, NONE, 2); // no place kept: from the first record
            trade(client, 30);
            applied(client);
            record(first, audit, NONE, 3); // started again: after its place
        }
        try (SpikeCluster second = shard("audit-output-second");
                ClusterCommandClient client = second.client(PRODUCER, (request, outcome, command) -> { })) {
            trade(client, 40);
            applied(client);
            record(second, audit, NONE, 4); // a new log: from its first record
        }

        assertThat(quantities(audit)).as("each trade's two sides, once").containsExactlyInAnyOrder(10L, 10L, 20L,
                20L, 30L, 30L, 40L, 40L);
        assertThat(identities(audit)).as("no identity twice").doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("after a restore: a place in the lost end stops at the fork, and with the fork listed every trade "
            + "is recorded once")
    void afterARestoreEveryTradeOnceWithTheForkListed(@TempDir final Path audit) throws Exception {
        Path dir = SpikeCluster.workDir("audit-output-restored");
        Path saved = dir.resolveSibling("audit-output-restored-saved");
        try (SpikeCluster cluster = new SpikeCluster(dir, 3, new SpikeVenue(new int[] {INSTRUMENT}, 1 << 10, 0),
                "backoff", 2_000, 1 << 14)) {
            cluster.awaitLeader(TIMEOUT);
            try (ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) -> { })) {
                trade(client, 10);
                applied(client);
            }
            record(cluster, audit, NONE, 1);
            // A backup, then a trade that the restore loses, which audit records.
            List.of(0, 1, 2).forEach(cluster::stop);
            copy(dir, saved);
            List.of(0, 1, 2).forEach(cluster::restart);
            cluster.awaitLeader(TIMEOUT);
            try (ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) -> { })) {
                trade(client, 20);
                applied(client);
            }
            record(cluster, audit, NONE, 2);
            // The restore, and the fork.
            List.of(0, 1, 2).forEach(cluster::stop);
            for (int i = 0; i < 3; i++) {
                IoUtil.delete(dir.resolve("member-" + i).toFile(), false);
            }
            copy(saved, dir);
            List.of(0, 1, 2).forEach(cluster::restart);
            int leader = cluster.awaitLeader(TIMEOUT);
            assertThat(ShardLogForks.run(cluster.ingressEndpoints(),
                    "aeron:udp?endpoint=localhost:0", "9")).isZero();
            long forked = cluster.service(leader).incarnation();
            try (ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) -> { })) {
                trade(client, 30);
                applied(client);
            }
            // Its place is in the lost end: it stops at the fork, and records nothing more.
            assertThat(recordStopped(cluster, audit)).contains("restore boundary");
            assertThat(quantities(audit)).hasSize(4);
            // The operator lists the fork: it takes up at the fork's record.
            record(cluster, audit, (shard, incarnation) -> shard == 0 && incarnation == forked, 3);
        } finally {
            IoUtil.delete(saved.toFile(), true);
        }

        assertThat(quantities(audit)).as("the lost end's trade is kept; every trade once").containsExactlyInAnyOrder(
                10L, 10L, 20L, 20L, 30L, 30L);
        assertThat(identities(audit)).doesNotHaveDuplicates();
    }

    /// Runs audit as gateway 1 does until the files hold `trades` trades' two sides, then stops it.
    private void record(final SpikeCluster cluster, final Path dir, final OutputFollower.ForkList forks,
            final int trades) throws Exception {
        try (Running running = new Running(cluster, dir, forks)) {
            SpikeCluster.await(() -> {
                running.recorder.pollOnce();
                return quantities(dir).size() >= 2 * trades;
            }, TIMEOUT, () -> { }, trades + " trades recorded");
            // A little more reading: nothing more, and nothing twice, is written.
            for (int i = 0; i < 200; i++) {
                running.recorder.pollOnce();
            }
        }
    }

    /// Runs audit until its shard's reader stops, and gives the error it logs.
    private String recordStopped(final SpikeCluster cluster, final Path dir) throws Exception {
        try (Running running = new Running(cluster, dir, NONE)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (System.nanoTime() < deadline) {
                running.recorder.pollOnce();
                String failure = running.source.failure(0);
                if (failure != null) {
                    return failure;
                }
            }
        }
        throw new AssertionError("the reader did not stop");
    }

    /// The recorder over a cluster's output and a file store.
    private final class Running implements AutoCloseable {
        private final ClusterAuditSource source;
        private final AuditTradeRecorder recorder;
        private final AuditStore store;

        Running(final SpikeCluster cluster, final Path dir, final OutputFollower.ForkList forks) {
            String host = SpikeCluster.host();
            OutputFollower.Settings settings = new OutputFollower.Settings(
                    List.of(ShardSource.ofIngressEndpoints(cluster.ingressEndpoints())), cluster.clientAeronDirectory(),
                    host + ":" + cluster.sparePort(port++), host + ":0", host + ":0");
            source = new ClusterAuditSource(() -> settings, forks, TradeDateFunction.UTC);
            source.release();
            store = new FileAuditStore(dir, TradeRecordFormatter.Format.CSV);
            recorder = new AuditTradeRecorder(List.of(source), store, new AuditMetrics(), 256, 1_000_000L);
        }

        @Override
        public void close() {
            source.close();
            store.close();
        }
    }

    private static SpikeCluster shard(final String name) {
        SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir(name), 3,
                new SpikeVenue(new int[] {INSTRUMENT}, 1 << 10, 0), "backoff", 2_000, 1 << 14);
        cluster.awaitLeader(TIMEOUT);
        return cluster;
    }

    /// A trade: a buy that rests and a sell that takes it.
    private void trade(final ClusterCommandClient client, final long quantity) {
        send(client, order(0, quantity));
        send(client, order(1, quantity));
    }

    private MutableMatchingCommand order(final int side, final long quantity) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(INSTRUMENT).orderId(nextOrderId++).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(100L).quantity(quantity).timeInForce(TimeInForce.GTC.wireValue()).accountId(7).firmId(1)
                .clOrdId("");
    }

    private static void send(final ClusterCommandClient client, final MutableMatchingCommand command) {
        SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, client::poll, "room");
    }

    private static void applied(final ClusterCommandClient client) {
        SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the requests applied");
    }

    /// Every line's quantity, in every trade file.
    private static List<Long> quantities(final Path dir) {
        List<Long> quantities = new ArrayList<>();
        for (final String line : lines(dir)) {
            quantities.add(Long.parseLong(line.split(",")[9]));
        }
        return quantities;
    }

    /// Every line's identity: shard, command number, incarnation and count.
    private static List<String> identities(final Path dir) {
        List<String> identities = new ArrayList<>();
        for (final String line : lines(dir)) {
            String[] cells = line.split(",");
            identities.add(cells[14] + ":" + cells[15] + ":" + cells[16] + ":" + cells[17]);
        }
        return identities;
    }

    private static List<String> lines(final Path dir) {
        List<String> lines = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (final Path file : files.filter(f -> f.getFileName().toString().startsWith("trades-")).toList()) {
                lines.addAll(Files.readAllLines(file));
            }
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
        return lines;
    }

    /// Copies each member's directories (its marker, cluster log and archive), not the drivers'.
    private static void copy(final Path from, final Path to) {
        for (int i = 0; i < 3; i++) {
            Path source = from.resolve("member-" + i);
            Path target = to.resolve("member-" + i);
            try (Stream<Path> paths = Files.walk(source)) {
                for (final Path path : (Iterable<Path>) paths::iterator) {
                    Path relative = source.relativize(path);
                    if (relative.startsWith("driver")) {
                        continue;
                    }
                    Path copied = target.resolve(relative);
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(copied);
                    } else {
                        Files.createDirectories(copied.getParent());
                        Files.copy(path, copied, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
