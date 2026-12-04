/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.ClientBlockReader;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static com.soliscode.market.aggregation.RecordFeed.REPLACE;
import static com.soliscode.market.aggregation.RecordFeed.block;
import static com.soliscode.market.aggregation.RecordFeed.bytes;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static com.soliscode.market.aggregation.RecordFeed.refusal;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 3, "Order records"): what an order's record takes from a replace, from
/// its fills and their busts, and from a suspended order's end.
@Tag("unit")
class ReplacedAndFilledRecordsTest {

    private static final int GATEWAY = 5;
    private static final int EPOCH = 2;

    @TempDir
    private Path dir;

    private RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));

    private OrderRecord only(final String clOrdId) {
        List<OrderRecord> found = feed.records().find("S1", clOrdId);
        assertThat(found).as("the open records of S1/" + clOrdId).hasSize(1);
        return found.get(0);
    }

    private List<ReadBackState.Report> tail() {
        feed.readBack().settle();
        ReadBackState.Session session = feed.readBack().session(0, "S1");
        assertThat(session).isNotNull();
        return session.tail();
    }

    /// Order 40 of S1, `ClOrdID` "A", for 100, acknowledged.
    private ClientBlock.Order resting() {
        ClientBlock.Order order = block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100);
        feed.order(0, GATEWAY, EPOCH, 10, order);
        return order;
    }

    @Test
    @DisplayName("an accepted replace's block becomes the record's at the replace's report, and the ClOrdID that "
            + "the record had becomes its previous one")
    void aReplacesBlockBecomesTheRecordsAtItsReport() {
        ClientBlock.Order first = resting();
        OrderRecord record = only("A");
        assertThat(record.block()).isEqualTo(bytes(first));
        assertThat(record.previousClOrdId()).isEmpty();
        assertThat(record.replacePosition()).isZero();

        ClientBlock.Order replace = block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80);
        Place report = feed.event(0, command(GATEWAY, EPOCH, 20, REPLACE, replace),
                exec(40, ExecType.REPLACE, 0, 0, 80, "A2"));

        assertThat(feed.records().find("S1", "A")).isEmpty();
        assertThat(only("A2")).isSameAs(record);
        assertThat(record.clOrdId()).isEqualTo("A2");
        assertThat(record.previousClOrdId()).isEqualTo("A");
        assertThat(record.block()).as("the replace's block, not the order's").isEqualTo(bytes(replace))
                .isNotEqualTo(bytes(first));
        assertThat(record.replaced()).isTrue();
        assertThat(record.openQuantity()).isEqualTo(80);
        assertThat(record.replacePosition()).isEqualTo(report.logPosition());
        assertThat(record.origin().logPosition()).as("the record keeps its own entry").isLessThan(report.logPosition());

        // The next accepted replace switches again: the previous ClOrdID is the last replace's.
        ClientBlock.Order again = block(ClientBlock.TYPE_REPLACE, 40, "S1", "A3", 60);
        feed.event(0, command(GATEWAY, EPOCH, 30, REPLACE, again), exec(40, ExecType.REPLACE, 0, 0, 60, "A3"));
        assertThat(record.clOrdId()).isEqualTo("A3");
        assertThat(record.previousClOrdId()).isEqualTo("A2");
        assertThat(record.block()).isEqualTo(bytes(again));
    }

    /// A replace that fills at once: the fill that the replace made, a fill of the order that it hit,
    /// and the replace's own report, in the engine's order.
    private void replaceThatFills(final RecordFeed to, final ClientBlockReader.Entry entry, final int from,
            final int through) {
        if (from <= 1 && through >= 1) {
            to.event(0, entry, exec(40, ExecType.PARTIAL_FILL, 30, 1_000, 50, "").replaceFill(true));
        }
        if (from <= 2 && through >= 2) {
            to.event(0, entry, exec(41, ExecType.PARTIAL_FILL, 30, 1_000, 20, ""));
        }
        if (from <= 3 && through >= 3) {
            to.event(0, entry, exec(40, ExecType.REPLACE, 0, 0, 50, "A2"));
        }
    }

    @Test
    @DisplayName("the switch is made at a fill that the replace itself made, before its report, and not again at "
            + "the report; the order that the replace hit keeps its block")
    void theSwitchIsMadeAtTheReplacesOwnFill() {
        resting();
        ClientBlock.Order other = block(ClientBlock.TYPE_ORDER, 41, "S1", "B", 50);
        feed.order(0, GATEWAY, EPOCH, 11, other);
        ClientBlock.Order replace = block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80);
        ClientBlockReader.Entry entry = command(GATEWAY, EPOCH, 20, REPLACE, replace);

        replaceThatFills(feed, entry, 1, 1);

        OrderRecord record = only("A2");
        assertThat(record.previousClOrdId()).as("switched at the fill").isEqualTo("A");
        assertThat(record.block()).isEqualTo(bytes(replace));
        assertThat(record.doneQuantity()).isEqualTo(30);
        assertThat(record.openQuantity()).isEqualTo(50);
        assertThat(tail().get(tail().size() - 1).after().clOrdId()).as("the fill's snapshot has the replace's")
                .isEqualTo("A2");

        replaceThatFills(feed, entry, 2, 3);

        assertThat(record.clOrdId()).isEqualTo("A2");
        assertThat(record.previousClOrdId()).as("one switch for one entry: not A2 over A2").isEqualTo("A");
        assertThat(record.openQuantity()).isEqualTo(50);
        assertThat(record.doneQuantity()).isEqualTo(30);
        OrderRecord hit = only("B");
        assertThat(hit.block()).as("the entry's block is the replaced order's alone").isEqualTo(bytes(other));
        assertThat(hit.previousClOrdId()).isEmpty();
        assertThat(hit.replaced()).isFalse();
        assertThat(hit.doneQuantity()).isEqualTo(30);
        assertThat(feed.records().clashes(0)).isZero();
    }

    @Test
    @DisplayName("after a restart from a checkpoint written between a replace's fill and its report, the report "
            + "does not switch again, and the checkpoint is that of the straight run")
    void oneSwitchAcrossARestart() throws IOException {
        ClientBlock.Order replace = block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80);
        ClientBlockReader.Entry entry = command(GATEWAY, EPOCH, 20, REPLACE, replace);
        resting();
        feed.order(0, GATEWAY, EPOCH, 11, block(ClientBlock.TYPE_ORDER, 41, "S1", "B", 50));
        replaceThatFills(feed, entry, 1, 1);
        Path middle = dir.resolve("middle.ckpt");
        CheckpointFile.write(feed.records(), middle);

        feed.on(CheckpointFile.read(middle, 2));
        replaceThatFills(feed, entry, 2, 3);

        OrderRecord record = only("A2");
        assertThat(record.previousClOrdId()).isEqualTo("A");
        assertThat(record.block()).isEqualTo(bytes(replace));
        assertThat(record.openQuantity()).isEqualTo(50);
        Path restarted = dir.resolve("restarted.ckpt");
        CheckpointFile.write(feed.records(), restarted);

        feed = new RecordFeed(new OrderRecords(2, 1_000, 100));
        resting();
        feed.order(0, GATEWAY, EPOCH, 11, block(ClientBlock.TYPE_ORDER, 41, "S1", "B", 50));
        replaceThatFills(feed, entry, 1, 3);
        Path straight = dir.resolve("straight.ckpt");
        CheckpointFile.write(feed.records(), straight);
        assertThat(Files.readAllBytes(restarted)).isEqualTo(Files.readAllBytes(straight));
    }

    @Test
    @DisplayName("a refused replace changes nothing of the record; its ClOrdID is a used one, and the refusal is "
            + "in the session's tail with the order's ClOrdID at that time")
    void aRefusedReplaceChangesNothing() {
        ClientBlock.Order first = resting();
        ClientBlock.Order replace = block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80);

        Place refused = feed.event(0, command(GATEWAY, EPOCH, 20, REPLACE, replace), refusal(40, REPLACE, "A2"));

        OrderRecord record = only("A");
        assertThat(feed.records().find("S1", "A2")).isEmpty();
        assertThat(record.block()).isEqualTo(bytes(first));
        assertThat(record.previousClOrdId()).isEmpty();
        assertThat(record.replaced()).isFalse();
        assertThat(record.replacePosition()).isZero();
        assertThat(record.openQuantity()).isEqualTo(100);
        assertThat(feed.readBack().used().keySet()).containsExactly(new ReadBackState.UsedKey("S1", "A", 0, 40),
                new ReadBackState.UsedKey("S1", "A2", 0, 40));
        ReadBackState.Report last = tail().get(1);
        assertThat(tail()).hasSize(2);
        assertThat(last.recordNumber()).isEqualTo(refused.recordNumber());
        assertThat(last.record()).isEqualTo(feed.lastRecord());
        assertThat(last.after().clOrdId()).as("the reply's OrigClOrdID").isEqualTo("A");
        assertThat(last.after().block()).isEqualTo(bytes(first));
    }

    @Test
    @DisplayName("a replace whose entry has no block keeps the record's block and takes the report's ClOrdID, "
            + "with the previous one set")
    void aReplaceWithoutABlockKeepsTheBlock() {
        ClientBlock.Order first = resting();

        feed.event(0, command(1, 1, 20, REPLACE, null), exec(40, ExecType.REPLACE, 0, 0, 60, "A2"));

        OrderRecord record = only("A2");
        assertThat(record.block()).isEqualTo(bytes(first));
        assertThat(record.previousClOrdId()).isEqualTo("A");
        assertThat(record.replaced()).isTrue();
        assertThat(record.openQuantity()).isEqualTo(60);
        assertThat(record.replacePosition()).as("no replace's block was taken").isZero();
        assertThat(feed.records().find("S1", "A")).isEmpty();
    }

    @Test
    @DisplayName("the fills' value is the sum of price times quantity, and a final fill is in the tail's snapshot "
            + "though it ends the record")
    void theFillsValue() {
        resting();
        ClientBlockReader.Entry other = command(6, 1, 20, RecordFeed.CANCEL, null);
        feed.event(0, other, exec(40, ExecType.PARTIAL_FILL, 30, 1_000, 70, ""));
        feed.event(0, other, exec(40, ExecType.PARTIAL_FILL, 20, 1_010, 50, ""));

        OrderRecord record = only("A");
        assertThat(record.doneQuantity()).isEqualTo(50);
        assertThat(record.fillValue()).isEqualTo(30 * 1_000 + 20 * 1_010);

        feed.event(0, other, exec(40, ExecType.FILL, 50, 990, 0, ""));

        assertThat(feed.records().size()).isZero();
        ReadBackState.After after = tail().get(3).after();
        assertThat(after.doneQuantity()).isEqualTo(100);
        assertThat(after.openQuantity()).isZero();
        assertThat(after.fillValue()).isEqualTo(30 * 1_000 + 20 * 1_010 + 50 * 990);
        assertThat(tail().get(2).after().fillValue()).as("each report has the order right after it")
                .isEqualTo(30 * 1_000 + 20 * 1_010);
    }

    @Test
    @DisplayName("a bust of a fill takes the fill's quantity and value back, and a bust's correction changes "
            + "neither")
    void aBustTakesTheFillBack() {
        resting();
        ClientBlockReader.Entry other = command(6, 1, 20, RecordFeed.CANCEL, null);
        feed.event(0, other, exec(40, ExecType.PARTIAL_FILL, 30, 1_000, 70, ""));
        feed.event(0, other, exec(40, ExecType.PARTIAL_FILL, 20, 1_010, 50, ""));
        OrderRecord record = only("A");

        feed.event(0, command(9, 1, 30, 0, null), exec(40, ExecType.BUST_CANCEL, 20, 1_010, 0, ""));

        assertThat(record.doneQuantity()).isEqualTo(30);
        assertThat(record.fillValue()).isEqualTo(30 * 1_000);
        assertThat(record.openQuantity()).as("a bust opens nothing again").isEqualTo(50);

        feed.event(0, command(9, 1, 31, 0, null), exec(40, ExecType.BUST_CORRECT, 30, 900, 0, ""));

        assertThat(record.doneQuantity()).isEqualTo(30);
        assertThat(record.fillValue()).isEqualTo(30 * 1_000);
        assertThat(record.openQuantity()).isEqualTo(50);
        assertThat(feed.records().all()).containsExactly(record);
        assertThat(tail().get(tail().size() - 2).after().doneQuantity()).as("the bust's own snapshot").isEqualTo(30);
    }

    @Test
    @DisplayName("a suspended order's end ends its record; an end for an order with no record, or for one that is "
            + "not suspended, changes nothing")
    void aSuspendedOrdersEnd() {
        resting();
        feed.record(0, RecordFeed.suspended(GATEWAY, EPOCH, 11, block(ClientBlock.TYPE_SUSPENDED, 41, "S1", "G",
                25)), ClusterProtocol.OUT_SUSPENDED);
        assertThat(only("G").suspended()).isTrue();

        feed.record(0, RecordFeed.end(GATEWAY, EPOCH, 20, 99), ClusterProtocol.OUT_SUSPENDED_END);
        feed.record(0, RecordFeed.end(GATEWAY, EPOCH, 21, 40), ClusterProtocol.OUT_SUSPENDED_END);
        assertThat(feed.records().size()).as("no record of 99, and 40 is not suspended").isEqualTo(2);
        assertThat(feed.records().endSuspended(1, 41, "X", 5)).as("another shard's order 41 is another order")
                .isFalse();

        Place end = feed.record(0, RecordFeed.end(GATEWAY, EPOCH, 22, 41), ClusterProtocol.OUT_SUSPENDED_END);

        assertThat(feed.records().find("S1", "G")).isEmpty();
        assertThat(feed.records().all()).containsExactly(only("A"));
        assertThat(feed.records().place(0)).isEqualTo(end);
        ReadBackState.Used used = feed.readBack().used().get(new ReadBackState.UsedKey("S1", "G", 0, 41));
        assertThat(used.closed()).as("its ClOrdID's retention starts at the end").isTrue();
        assertThat(used.closedAt()).isEqualTo(22);

        // An order that expires and is then cancelled sends two ends: the second names no record.
        feed.record(0, RecordFeed.end(GATEWAY, EPOCH, 23, 41), ClusterProtocol.OUT_SUSPENDED_END);
        assertThat(feed.records().size()).isEqualTo(1);
        assertThat(feed.records().reportsPassedBy(0)).isZero();
    }
}
