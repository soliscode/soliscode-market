/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.ClusterProtocol;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.REPLACE;
import static com.soliscode.market.aggregation.RecordFeed.block;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static com.soliscode.market.aggregation.RecordFeed.refusal;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 3; ADR 055's rule): two replicas at the same places hold checkpoints
/// that are equal byte for byte, with everything that a gateway reads back in them. One script of
/// two shards' records is applied in several orders between the shards, through restarts from
/// checkpoints written after every record, and with the tails touched at every record or never.
///
/// The retention is 1,000 and the hold 100, in the log's time. In shard 0, gateway 5 has the
/// sessions S1 and S3, and gateway 6 has S2 and is fenced; in shard 1, gateway 7 has S4 and sends
/// nothing after its second entry.
@Tag("unit")
class CheckpointBytesTest {

    private static final int FAR = 1_000_000;
    private static final long FORKED = 0x7272L;

    @TempDir
    private Path dir;

    private final List<Step> script = script();
    private int files;

    /// One output record of a shard.
    record Step(int shard, Consumer<RecordFeed> record) {
    }

    private static ClientBlock.Order order(final long orderId, final String sender, final String clOrdId) {
        return block(ClientBlock.TYPE_ORDER, orderId, sender, clOrdId, 100);
    }

    /// The records of shard 0.
    private static void shardZero(final List<Step> steps) {
        steps.add(new Step(0, feed -> feed.logon(0, 5, 2, 1_000, 1, "S1")));
        steps.add(new Step(0, feed -> feed.logon(0, 6, 1, 1_001, 1, "S2")));
        steps.add(new Step(0, feed -> feed.logon(0, 5, 2, 1_002, 2, "S3")));
        steps.add(new Step(0, feed -> feed.order(0, 5, 2, 1_010, order(40, "S1", "A"))));
        steps.add(new Step(0, feed -> feed.order(0, 6, 1, 1_011, order(41, "S2", "B"))));
        ClientBlockReader.Entry suspended = RecordFeed.suspended(5, 2, 1_012, block(ClientBlock.TYPE_SUSPENDED, 44,
                "S1", "G", 25));
        steps.add(new Step(0, feed -> feed.record(0, suspended, ClusterProtocol.OUT_SUSPENDED)));
        steps.add(new Step(0, feed -> feed.order(0, 5, 2, 1_013, order(45, "S3", "E"))));
        // An order of S2 that fills against S1's: three records of one entry.
        ClientBlockReader.Entry hit = RecordFeed.order(6, 1, 1_020, order(42, "S2", "C"));
        steps.add(new Step(0, feed -> feed.event(0, hit, exec(42, ExecType.NEW, 0, 0, 100, "C"))));
        steps.add(new Step(0, feed -> feed.event(0, hit, exec(42, ExecType.PARTIAL_FILL, 30, 1_000, 70, ""))));
        steps.add(new Step(0, feed -> feed.event(0, hit, exec(40, ExecType.PARTIAL_FILL, 30, 1_000, 70, ""))));
        // A replace of S1's order that fills at once: its own fill, the other side's, then its report.
        ClientBlockReader.Entry replace = command(5, 2, 1_030, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1",
                "A2", 90));
        steps.add(new Step(0, feed -> feed.event(0, replace, exec(40, ExecType.PARTIAL_FILL, 20, 1_010, 40, "")
                .replaceFill(true))));
        steps.add(new Step(0, feed -> feed.event(0, replace, exec(41, ExecType.PARTIAL_FILL, 20, 1_010, 80, ""))));
        steps.add(new Step(0, feed -> feed.event(0, replace, exec(40, ExecType.REPLACE, 0, 0, 40, "A2"))));
        steps.add(new Step(0, feed -> feed.event(0, command(6, 1, 1_040, CANCEL, null), refusal(41, CANCEL, "X1"))));
        steps.add(new Step(0, feed -> feed.event(0, command(6, 1, 1_050, CANCEL, null),
                exec(42, ExecType.CANCELLED, 0, 0, 0, "X2")))); // gateway 6's last entry
        steps.add(new Step(0, feed -> feed.logoff(0, 5, 2, 1_060, 2, "S3")));
        ClientBlockReader.Entry second = RecordFeed.order(5, 2, 1_070, order(43, "S1", "D"));
        steps.add(new Step(0, feed -> feed.event(0, second, exec(43, ExecType.NEW, 0, 0, 100, "D"))));
        steps.add(new Step(0, feed -> feed.event(0, second, exec(43, ExecType.PARTIAL_FILL, 10, 1_010, 90, ""))));
        steps.add(new Step(0, feed -> feed.event(0, second, exec(41, ExecType.PARTIAL_FILL, 10, 1_010, 70, ""))));
        steps.add(new Step(0, feed -> feed.alive(0, 5, 2, 1_115))); // S1's first reports are past the hold
        // The suspended order's end by its client's cancel, which carries the cancel's ClOrdID.
        steps.add(new Step(0, feed -> feed.record(0, RecordFeed.cancelled(5, 2, 1_150, 44, "XG"),
                ClusterProtocol.OUT_SUSPENDED_END)));
        steps.add(new Step(0, feed -> feed.fence(0, 6, 5, 1_200))); // S2 is logged off, its tail intact
        steps.add(new Step(0, feed -> feed.alive(0, 9, 1, 2_051))); // order 42's ClOrdIDs are past the retention
        steps.add(new Step(0, feed -> feed.event(0, command(9, 1, 2_060, 0, null),
                RecordFeed.dayEnd(DayClose.CLOSED))));
        ClientBlockReader.Entry third = RecordFeed.order(5, 2, 2_070, order(47, "S1", "F"));
        steps.add(new Step(0, feed -> feed.event(0, third, exec(47, ExecType.NEW, 0, 0, 100, "F"))));
        steps.add(new Step(0, feed -> feed.event(0, third, exec(47, ExecType.PARTIAL_FILL, 10, 1_010, 90, ""))));
        steps.add(new Step(0, feed -> feed.event(0, third, exec(41, ExecType.PARTIAL_FILL, 10, 1_010, 60, ""))));
        // A replace of order 42, which closed long ago: its ClOrdID is kept as a closed order's.
        steps.add(new Step(0, feed -> feed.event(0, command(6, 5, 2_071, REPLACE, block(ClientBlock.TYPE_REPLACE, 42,
                "S2", "LATE", 50)), refusal(42, REPLACE, "LATE"))));
    }

    /// The records of shard 1, whose times are its own.
    private static void shardOne(final List<Step> steps) {
        steps.add(new Step(1, feed -> feed.logon(1, 7, 1, 50, 1, "S4")));
        steps.add(new Step(1, feed -> feed.order(1, 7, 1, 60, order(40, "S4", "A")))); // gateway 7's last entry
        steps.add(new Step(1, feed -> feed.order(1, 5, 2, 61, order(41, "S1", "N"))));
        ClientBlockReader.Entry hit = RecordFeed.order(5, 2, 70, order(42, "S1", "N2"));
        steps.add(new Step(1, feed -> feed.event(1, hit, exec(42, ExecType.NEW, 0, 0, 100, "N2"))));
        steps.add(new Step(1, feed -> feed.event(1, hit, exec(42, ExecType.FILL, 100, 1_000, 0, ""))));
        steps.add(new Step(1, feed -> feed.event(1, hit, exec(40, ExecType.PARTIAL_FILL, 60, 1_000, 40, ""))));
        // A replace that lost the race against order 42's fill: kept, and past the retention later on.
        steps.add(new Step(1, feed -> feed.event(1, command(5, 2, 80, REPLACE, block(ClientBlock.TYPE_REPLACE, 42,
                "S1", "LATE", 50)), refusal(42, REPLACE, "LATE"))));
        // Shard 1's log is forked here: its records are of another incarnation from this one on.
        steps.add(new Step(1, feed -> {
            feed.incarnation(1, FORKED);
            feed.alive(1, 5, 2, 3_000);
        }));
        steps.add(new Step(1, feed -> feed.event(1, command(5, 2, 3_001, CANCEL, null),
                exec(41, ExecType.CANCELLED, 0, 0, 0, "X"))));
        steps.add(new Step(1, feed -> feed.alive(1, 9, 1, 5_000)));
        steps.add(new Step(1, feed -> feed.event(1, command(9, 1, 5_001, 0, null),
                RecordFeed.dayEnd(DayClose.CLOSED))));
        steps.add(new Step(1, feed -> feed.order(1, 5, 2, 5_002, order(46, "S1", "P"))));
    }

    private static List<Step> script() {
        List<Step> steps = new ArrayList<>();
        shardZero(steps);
        shardOne(steps);
        return steps;
    }

    /// The script's records with the shards interleaved: runs of shard 0's and of shard 1's in turn.
    private List<Step> interleaved(final int runOfZero, final int runOfOne) {
        ArrayDeque<Step> zero = new ArrayDeque<>(script.stream().filter(step -> step.shard() == 0).toList());
        ArrayDeque<Step> one = new ArrayDeque<>(script.stream().filter(step -> step.shard() == 1).toList());
        List<Step> order = new ArrayList<>();
        while (!zero.isEmpty() || !one.isEmpty()) {
            for (int i = 0; i < runOfZero && !zero.isEmpty(); i++) {
                order.add(zero.poll());
            }
            for (int i = 0; i < runOfOne && !one.isEmpty(); i++) {
                order.add(one.poll());
            }
            if (one.isEmpty()) {
                order.addAll(zero);
                zero.clear();
            }
        }
        assertThat(order).hasSameSizeAs(script);
        return order;
    }

    private static OrderRecords empty() {
        return new OrderRecords(2, 1_000, 100);
    }

    private static RecordFeed applied(final List<Step> order) {
        RecordFeed feed = new RecordFeed(empty());
        order.forEach(step -> step.record().accept(feed));
        return feed;
    }

    private byte[] checkpoint(final OrderRecords records) {
        Path file = dir.resolve("state-" + files++ + ".ckpt");
        CheckpointFile.write(records, file);
        try {
            return Files.readAllBytes(file);
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Long> times(final OrderRecords records, final int shard, final String sender) {
        return records.readBack().session(shard, sender).tail().stream().map(ReadBackState.Report::time).toList();
    }

    @Test
    @DisplayName("the script leaves what it is meant to: a replaced order, expired and kept ClOrdIDs, a fenced "
            + "gateway's sessions, reports that left at the hold and reports that stay after a gateway's last "
            + "entry, and tails cut at the day end")
    void whatTheScriptLeaves() {
        OrderRecords records = applied(script).records();
        records.readBack().settle();
        ReadBackState state = records.readBack();

        OrderRecord replaced = records.find("S1", "A2").get(0);
        assertThat(replaced.previousClOrdId()).isEqualTo("A");
        assertThat(replaced.doneQuantity()).isEqualTo(50);
        assertThat(replaced.fillValue()).isEqualTo(30 * 1_000 + 20 * 1_010);
        assertThat(state.used().keySet()).extracting(key -> key.shard() + "/" + key.orderId() + "/" + key.clOrdId())
                .as("order 42 of shard 0 and the closed orders of shard 1 are past the retention")
                .containsExactlyInAnyOrder("0/40/A", "0/40/A2", "0/41/B", "0/41/X1", "0/42/LATE", "0/43/D", "0/44/G",
                        "0/44/XG", "0/45/E", "0/47/F", "1/40/A", "1/46/P");
        ReadBackState.Used cancel = state.used().get(new ReadBackState.UsedKey("S1", "XG", 0, 44));
        assertThat(cancel.closed()).as("the ClOrdID of the cancel of the suspended order").isTrue();
        assertThat(cancel.closedAt()).isEqualTo(1_150);
        ReadBackState.Used late = state.used().get(new ReadBackState.UsedKey("S2", "LATE", 0, 42));
        assertThat(late.closed()).as("a late replace's, kept as a closed order's").isTrue();
        assertThat(late.closedAt()).isEqualTo(2_071);
        assertThat(late.producerId()).isEqualTo(6);
        assertThat(state.used().get(new ReadBackState.UsedKey("S1", "G", 0, 44)).closed()).isTrue();
        assertThat(state.producerOf(0, 6).fenceEpoch()).isEqualTo(5);
        assertThat(state.session(0, "S2").loggedOn()).as("its gateway was fenced").isFalse();
        assertThat(state.session(0, "S1").loggedOn()).isTrue();
        assertThat(times(records, 0, "S1")).as("the reports before the hold have left").containsExactly(2_070L,
                2_070L);
        assertThat(times(records, 0, "S2")).as("cut at the day end, and kept after it").containsExactly(2_070L);
        assertThat(times(records, 0, "S3")).isEmpty();
        assertThat(times(records, 1, "S4")).as("nothing leaves after gateway 7's last entry, nor at the day end")
                .containsExactly(60L, 70L);
        assertThat(times(records, 1, "S1")).containsExactly(5_002L);
        assertThat(records.clashes(0) + records.clashes(1)).isZero();
        assertThat(state.lineage(0)).as("shard 0 has one incarnation").hasSize(1);
        assertThat(state.lineage(1)).as("shard 1 was forked at its eighth record")
                .containsExactly(java.util.Map.entry(1L, RecordFeed.FIRST), java.util.Map.entry(8L, FORKED));
        assertThat(records.place(1).incarnation()).isEqualTo(FORKED);
        assertThat(records.readBack().session(1, "S1").tail().get(0).incarnation()).isEqualTo(FORKED);
    }

    @Test
    @DisplayName("two states that were given the same records of each shard hold equal checkpoints, byte for "
            + "byte, however the shards were interleaved")
    void theShardsOrderChangesNothing() {
        byte[] zeroFirst = checkpoint(applied(interleaved(FAR, FAR)).records());

        assertThat(checkpoint(applied(interleaved(0, FAR)).records())).as("shard 1 first").isEqualTo(zeroFirst);
        assertThat(checkpoint(applied(interleaved(1, 1)).records())).as("in turn").isEqualTo(zeroFirst);
        assertThat(checkpoint(applied(interleaved(5, 2)).records())).as("in runs").isEqualTo(zeroFirst);
        assertThat(checkpoint(applied(interleaved(2, 3)).records())).isEqualTo(zeroFirst);
        assertThat(zeroFirst.length).as("the read-back state is in the file").isGreaterThan(4_000);
    }

    @Test
    @DisplayName("a state read from a checkpoint and written again gives the same bytes, and so does one that "
            + "was restarted from a checkpoint after any record, in the middle of an entry too")
    void aRestartChangesNothing() {
        List<Step> order = interleaved(3, 1);
        byte[] straight = checkpoint(applied(order).records());

        assertThat(checkpoint(CheckpointFile.read(dir.resolve("state-0.ckpt"), 2))).as("read and written again")
                .isEqualTo(straight);
        for (int stop = 1; stop < order.size(); stop++) {
            RecordFeed feed = applied(order.subList(0, stop));
            byte[] middle = checkpoint(feed.records());
            Path file = dir.resolve("state-" + (files - 1) + ".ckpt");
            assertThat(checkpoint(CheckpointFile.read(file, 2))).as("the checkpoint after record " + stop
                    + ", read and written again").isEqualTo(middle);
            feed.on(CheckpointFile.read(file, 2));
            order.subList(stop, order.size()).forEach(step -> step.record().accept(feed));
            assertThat(checkpoint(feed.records())).as("restarted after record " + stop + " of " + order.size())
                    .isEqualTo(straight);
        }
    }

    @Test
    @DisplayName("a state whose tails were settled and read after every record gives the same bytes as one that "
            + "was never touched, and writing a checkpoint changes nothing of the next one")
    void touchingChangesNothing() {
        List<Step> order = interleaved(2, 1);
        byte[] untouched = checkpoint(applied(order).records());

        RecordFeed touched = new RecordFeed(empty());
        for (final Step step : order) {
            step.record().accept(touched);
            touched.readBack().settle();
            touched.readBack().sessions().values().forEach(session -> assertThat(session.tail()).isNotNull());
            touched.readBack().settle();
        }
        assertThat(checkpoint(touched.records())).isEqualTo(untouched);

        RecordFeed written = new RecordFeed(empty());
        for (final Step step : order) {
            step.record().accept(written);
            checkpoint(written.records());
        }
        assertThat(checkpoint(written.records())).isEqualTo(untouched);
        assertThat(checkpoint(written.records())).as("written twice").isEqualTo(untouched);
    }
}
