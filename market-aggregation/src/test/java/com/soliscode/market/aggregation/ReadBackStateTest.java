/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.REPLACE;
import static com.soliscode.market.aggregation.RecordFeed.block;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static com.soliscode.market.aggregation.RecordFeed.refusal;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 3): the used `ClOrdID`s, each producer's highest count and latest fence
/// record, and each session's state in each shard, as output records and their entries make them.
/// The retention here is 1,000 and the hold 100, in the log's time.
@Tag("unit")
class ReadBackStateTest {

    private static final long RETENTION = 1_000;

    @TempDir
    private Path dir;

    private final RecordFeed feed = new RecordFeed(new OrderRecords(2, RETENTION, 100));

    private static ReadBackState.UsedKey key(final String sender, final String clOrdId, final int shard,
            final long orderId) {
        return new ReadBackState.UsedKey(sender, clOrdId, shard, orderId);
    }

    /// The used `ClOrdID`s, each with its producer, in the order of their keys.
    private Map<ReadBackState.UsedKey, Integer> producers() {
        Map<ReadBackState.UsedKey, Integer> producers = new LinkedHashMap<>();
        feed.readBack().used().forEach((key, used) -> producers.put(key, used.producerId()));
        return producers;
    }

    private void cancel(final int shard, final int producer, final long time, final long orderId,
            final String clOrdId) {
        feed.event(shard, command(producer, 1, time, CANCEL, null), exec(orderId, ExecType.CANCELLED, 0, 0, 0,
                clOrdId));
    }

    // --- Used ClOrdIDs ---

    @Test
    @DisplayName("a ClOrdID is used by a new order's block, a suspended order's, a replace's block (accepted or "
            + "refused) and a cancel's report (applied or refused by the engine), each under its sender, shard and "
            + "order id, with the producer")
    void whereUsedClOrdIdsComeFrom() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.record(0, RecordFeed.suspended(5, 2, 11, block(ClientBlock.TYPE_SUSPENDED, 41, "S1", "G", 25)),
                ClusterProtocol.OUT_SUSPENDED);
        feed.order(0, 6, 1, 12, block(ClientBlock.TYPE_ORDER, 42, "S2", "B", 100));
        feed.event(0, command(5, 2, 13, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80)),
                exec(40, ExecType.REPLACE, 0, 0, 80, "A2"));
        feed.event(0, command(5, 2, 14, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "A3", 70)),
                refusal(40, REPLACE, "A3"));
        feed.event(0, command(6, 1, 15, CANCEL, null), refusal(42, CANCEL, "X1"));
        Map<ReadBackState.UsedKey, Integer> beforeTheCancel = producers();
        cancel(0, 6, 16, 42, "X2");

        assertThat(beforeTheCancel).containsExactly(Map.entry(key("S1", "A", 0, 40), 5),
                Map.entry(key("S1", "A2", 0, 40), 5), Map.entry(key("S1", "A3", 0, 40), 5),
                Map.entry(key("S1", "G", 0, 41), 5), Map.entry(key("S2", "B", 0, 42), 6),
                Map.entry(key("S2", "X1", 0, 42), 6));
        assertThat(producers()).hasSize(7).containsEntry(key("S2", "X2", 0, 42), 6);
        // A cancel for an order with no record names no session: it is not kept.
        cancel(0, 6, 17, 77, "X3");
        assertThat(producers()).hasSize(7);
        assertThat(feed.records().reportsPassedBy(0)).isEqualTo(1);
    }

    @Test
    @DisplayName("a new order's and a replace's ClOrdID is the whole one of their block: a report that carries "
            + "only its first 64 characters adds no second one, for a replace that is applied or refused; a "
            + "cancel's report, whose entry has no block, still adds the cancel's")
    void aLongClOrdIdIsKeptOnceAsItsBlockHasIt() {
        String first = "A".repeat(64) + "-first";
        String applied = "B".repeat(64) + "-apply";
        String refused = "C".repeat(64) + "-refus";
        assertThat(first).hasSize(70);

        // The reports carry the matching command's ClOrdID, which holds 64 bytes of it.
        feed.event(0, RecordFeed.order(5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", first, 100)),
                exec(40, ExecType.NEW, 0, 0, 100, first.substring(0, 64)));
        assertThat(producers()).containsExactly(Map.entry(key("S1", first, 0, 40), 5));

        feed.event(0, command(5, 2, 11, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", applied, 80)),
                exec(40, ExecType.REPLACE, 0, 0, 80, applied.substring(0, 64)));
        feed.event(0, command(5, 2, 12, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", refused, 70)),
                refusal(40, REPLACE, refused.substring(0, 64)));

        assertThat(producers()).as("one for each request, the whole text").containsExactly(
                Map.entry(key("S1", first, 0, 40), 5), Map.entry(key("S1", applied, 0, 40), 5),
                Map.entry(key("S1", refused, 0, 40), 5));
        OrderRecord record = feed.records().find("S1", applied).get(0);
        assertThat(record.previousClOrdId()).isEqualTo(first);
        assertThat(feed.records().find("S1", applied.substring(0, 64))).isEmpty();
        assertThat(feed.readBack().session(0, "S1").tail()).as("the refusal is still in the tail").hasSize(3);

        // A cancel has no block: its report's ClOrdID is the only place that has it.
        feed.event(0, command(5, 2, 13, CANCEL, null), refusal(40, CANCEL, "X1"));
        cancel(0, 5, 14, 40, "X2");

        assertThat(producers().keySet()).containsExactly(key("S1", first, 0, 40), key("S1", applied, 0, 40),
                key("S1", refused, 0, 40), key("S1", "X1", 0, 40), key("S1", "X2", 0, 40));
        assertThat(feed.readBack().used().values()).allMatch(ReadBackState.Used::closed);
    }

    @Test
    @DisplayName("a replace whose entry has no block is known by its report alone: the report's ClOrdID is kept")
    void aReplaceWithoutABlockKeepsItsReportsClOrdId() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.order(0, 5, 2, 11, block(ClientBlock.TYPE_ORDER, 41, "S1", "B", 100));

        feed.event(0, command(1, 1, 12, REPLACE, null), exec(40, ExecType.REPLACE, 0, 0, 60, "A2"));
        // A report of another order in an entry with a block: the block is not that order's.
        feed.event(0, command(5, 2, 13, REPLACE, block(ClientBlock.TYPE_REPLACE, 41, "S1", "B2", 80)),
                exec(40, ExecType.CANCELLED, 0, 0, 0, "X"));

        assertThat(producers()).containsExactly(Map.entry(key("S1", "A", 0, 40), 5),
                Map.entry(key("S1", "A2", 0, 40), 1), Map.entry(key("S1", "B", 0, 41), 5),
                Map.entry(key("S1", "B2", 0, 41), 5), Map.entry(key("S1", "X", 0, 40), 5));
    }

    @Test
    @DisplayName("every ClOrdID of an order is marked closed, with the shard's log time, when the order's record "
            + "ends, and none before")
    void usedClOrdIdsCloseWithTheirOrder() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.order(0, 5, 2, 11, block(ClientBlock.TYPE_ORDER, 41, "S1", "B", 100));
        feed.event(0, command(5, 2, 13, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80)),
                exec(40, ExecType.REPLACE, 0, 0, 80, "A2"));
        assertThat(feed.readBack().used().values()).allSatisfy(used -> {
            assertThat(used.closed()).isFalse();
            assertThat(used.closedAt()).isZero();
        });

        cancel(0, 5, 500, 40, "X");

        for (final String clOrdId : new String[] {"A", "A2", "X"}) {
            ReadBackState.Used used = feed.readBack().used().get(key("S1", clOrdId, 0, 40));
            assertThat(used.closed()).as(clOrdId).isTrue();
            assertThat(used.closedAt()).as(clOrdId).isEqualTo(500);
        }
        assertThat(feed.readBack().used().get(key("S1", "B", 0, 41)).closed()).as("the open order's").isFalse();
    }

    @Test
    @DisplayName("a closed order's ClOrdIDs are dropped once the shard's log time is more than the retention past "
            + "the close, and not at the retention; a state read from a checkpoint drops them at the same entry")
    void usedClOrdIdsAreDroppedAfterTheRetention() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.order(0, 5, 2, 11, block(ClientBlock.TYPE_ORDER, 41, "S1", "B", 100));
        cancel(0, 5, 500, 40, "X");
        cancel(0, 5, 600, 41, "Y");

        feed.alive(0, 9, 1, 500 + RETENTION);
        assertThat(feed.readBack().used()).as("exactly at the retention").hasSize(4);
        Path file = dir.resolve("at-the-retention.ckpt");
        CheckpointFile.write(feed.records(), file);
        OrderRecords read = CheckpointFile.read(file, 2);

        feed.alive(0, 9, 1, 500 + RETENTION + 1);
        assertThat(feed.readBack().used().keySet()).containsExactly(key("S1", "B", 0, 41), key("S1", "Y", 0, 41));
        feed.alive(0, 9, 1, 600 + RETENTION + 1);
        assertThat(feed.readBack().used()).isEmpty();

        RecordFeed restarted = new RecordFeed(read);
        restarted.alive(0, 9, 1, 500 + RETENTION + 1);
        assertThat(read.readBack().used().keySet()).containsExactly(key("S1", "B", 0, 41), key("S1", "Y", 0, 41));
        restarted.alive(0, 9, 1, 600 + RETENTION + 1);
        assertThat(read.readBack().used()).isEmpty();
    }

    @Test
    @DisplayName("a ClOrdID that closed in one shard and is used in another is kept by each shard's own time")
    void eachShardsOwnTime() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.order(1, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.order(1, 5, 2, 11, block(ClientBlock.TYPE_ORDER, 41, "S1", "C", 100));
        cancel(0, 5, 500, 40, "");
        cancel(1, 5, 100, 40, "");

        feed.alive(1, 9, 1, 5_000); // shard 1 is far past the retention of both closes, in its own time

        assertThat(feed.readBack().used().keySet()).as("shard 0's is kept by shard 0's time")
                .containsExactly(key("S1", "A", 0, 40), key("S1", "C", 1, 41));
        assertThat(feed.readBack().shardTime(0)).isEqualTo(500);
        assertThat(feed.readBack().shardTime(1)).isEqualTo(5_000);

        feed.alive(0, 9, 1, 500 + RETENTION);
        assertThat(feed.readBack().used()).hasSize(2);
        feed.alive(0, 9, 1, 500 + RETENTION + 1);
        assertThat(feed.readBack().used().keySet()).containsExactly(key("S1", "C", 1, 41));
    }

    @Test
    @DisplayName("an order that is still open keeps its ClOrdIDs, however far the shard's time goes")
    void anOpenOrdersClOrdIdsAreNeverDropped() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.event(0, command(5, 2, 13, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80)),
                exec(40, ExecType.REPLACE, 0, 0, 80, "A2"));

        feed.alive(0, 5, 2, 1_000_000_000_000_000L);

        assertThat(feed.readBack().used().keySet()).containsExactly(key("S1", "A", 0, 40), key("S1", "A2", 0, 40));
    }

    @Test
    @DisplayName("a replace's ClOrdID for an order that has no open record any more is kept as a closed order's, "
            + "with its producer, from the shard's time at that entry, and is dropped after the retention, also "
            + "by a state read from a checkpoint written in between")
    void aLateReplacesClOrdIdExpires() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.event(0, command(6, 1, 20, CANCEL, null), exec(40, ExecType.FILL, 100, 1_000, 0, ""));

        // The replace lost the race against its order's last fill: the engine refuses it.
        feed.event(0, command(5, 2, 30, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "LATE", 80)),
                refusal(40, REPLACE, "LATE"));

        ReadBackState.Used late = feed.readBack().used().get(key("S1", "LATE", 0, 40));
        assertThat(late.closed()).isTrue();
        assertThat(late.closedAt()).isEqualTo(30);
        assertThat(late.producerId()).isEqualTo(5);
        assertThat(feed.records().size()).isZero();
        assertThat(feed.records().reportsPassedBy(0)).as("the refusal names no record").isEqualTo(1);

        feed.alive(0, 9, 1, 20 + RETENTION + 1);
        assertThat(feed.readBack().used().keySet()).as("the order's own is past the retention")
                .containsExactly(key("S1", "LATE", 0, 40));
        feed.alive(0, 9, 1, 30 + RETENTION);
        assertThat(feed.readBack().used()).as("exactly at the retention").hasSize(1);
        Path file = dir.resolve("late.ckpt");
        CheckpointFile.write(feed.records(), file);
        OrderRecords read = CheckpointFile.read(file, 2);
        ReadBackState.Used restored = read.readBack().used().get(key("S1", "LATE", 0, 40));
        assertThat(restored.closed()).isTrue();
        assertThat(restored.closedAt()).isEqualTo(30);
        assertThat(restored.producerId()).isEqualTo(5);

        feed.alive(0, 9, 1, 30 + RETENTION + 1);
        assertThat(feed.readBack().used()).isEmpty();
        new RecordFeed(read).alive(0, 9, 1, 30 + RETENTION + 1);
        assertThat(read.readBack().used()).isEmpty();
    }

    @Test
    @DisplayName("a refused replace's ClOrdID for an order that is still open is kept as an open order's, and "
            + "closes with the order")
    void aRefusedReplacesClOrdIdClosesWithItsOrder() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.event(0, command(5, 2, 30, REPLACE, block(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80)),
                refusal(40, REPLACE, "A2"));

        feed.alive(0, 9, 1, 1_000_000);
        ReadBackState.Used used = feed.readBack().used().get(key("S1", "A2", 0, 40));
        assertThat(used.closed()).as("kept while the order is open, however long").isFalse();
        assertThat(used.closedAt()).isZero();

        cancel(0, 5, 1_000_500, 40, "X");
        assertThat(used.closed()).isTrue();
        assertThat(used.closedAt()).isEqualTo(1_000_500);
        feed.alive(0, 9, 1, 1_000_500 + RETENTION + 1);
        assertThat(feed.readBack().used()).isEmpty();
    }

    @Test
    @DisplayName("the ClOrdID of the client's cancel that a suspended order's end carries is a used one, under "
            + "the order's sender and with the end's producer; it closes with the order at that entry and is "
            + "dropped after the retention; an expiry's end adds none")
    void aSuspendedOrdersCancelsClOrdId() {
        feed.record(0, RecordFeed.suspended(5, 2, 10, block(ClientBlock.TYPE_SUSPENDED, 41, "S1", "G", 25)),
                ClusterProtocol.OUT_SUSPENDED);
        feed.record(0, RecordFeed.suspended(5, 2, 11, block(ClientBlock.TYPE_SUSPENDED, 42, "S2", "H", 25)),
                ClusterProtocol.OUT_SUSPENDED);

        feed.record(0, RecordFeed.cancelled(6, 3, 500, 41, "XG"), ClusterProtocol.OUT_SUSPENDED_END);
        feed.record(0, RecordFeed.end(5, 2, 600, 42), ClusterProtocol.OUT_SUSPENDED_END);

        assertThat(feed.records().size()).isZero();
        assertThat(producers()).as("the expiry's end adds no ClOrdID").containsExactly(
                Map.entry(key("S1", "G", 0, 41), 5), Map.entry(key("S1", "XG", 0, 41), 6),
                Map.entry(key("S2", "H", 0, 42), 5));
        for (final String clOrdId : new String[] {"G", "XG"}) {
            ReadBackState.Used used = feed.readBack().used().get(key("S1", clOrdId, 0, 41));
            assertThat(used.closed()).as(clOrdId).isTrue();
            assertThat(used.closedAt()).as(clOrdId).isEqualTo(500);
        }
        assertThat(feed.readBack().used().get(key("S2", "H", 0, 42)).closedAt()).isEqualTo(600);

        feed.alive(0, 9, 1, 500 + RETENTION);
        assertThat(feed.readBack().used()).as("exactly at the retention").hasSize(3);
        feed.alive(0, 9, 1, 500 + RETENTION + 1);
        assertThat(feed.readBack().used().keySet()).containsExactly(key("S2", "H", 0, 42));
    }

    @Test
    @DisplayName("an end with a cancel's ClOrdID for an order with no record, or for one that is not suspended, "
            + "changes nothing and keeps no ClOrdID")
    void anEndThatNamesNoSuspendedOrderKeepsNoClOrdId() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.record(0, RecordFeed.suspended(5, 2, 11, block(ClientBlock.TYPE_SUSPENDED, 41, "S1", "G", 25)),
                ClusterProtocol.OUT_SUSPENDED);
        feed.record(0, RecordFeed.cancelled(5, 2, 12, 41, "XG"), ClusterProtocol.OUT_SUSPENDED_END);
        Map<ReadBackState.UsedKey, Integer> before = producers();

        feed.record(0, RecordFeed.cancelled(5, 2, 20, 99, "X99"), ClusterProtocol.OUT_SUSPENDED_END);
        feed.record(0, RecordFeed.cancelled(5, 2, 21, 40, "X40"), ClusterProtocol.OUT_SUSPENDED_END);
        feed.record(0, RecordFeed.cancelled(5, 2, 22, 41, "AGAIN"), ClusterProtocol.OUT_SUSPENDED_END);
        feed.record(1, RecordFeed.cancelled(5, 2, 23, 41, "OTHER-SHARD"), ClusterProtocol.OUT_SUSPENDED_END);

        assertThat(producers()).isEqualTo(before).hasSize(3);
        assertThat(feed.records().size()).as("the order that is not suspended stays").isEqualTo(1);
        assertThat(feed.readBack().used().get(key("S1", "A", 0, 40)).closed()).isFalse();
    }

    // --- The incarnations of the applied records ---

    @Test
    @DisplayName("a state keeps the first record that it applied in each incarnation of a shard: one entry for "
            + "each incarnation however many records, the incarnation of any record number from it, and 0 before "
            + "its first applied record; a checkpoint holds it")
    void theIncarnationsOfTheAppliedRecords() throws IOException {
        long forked = 0x7272L;
        for (int record = 1; record <= 4; record++) {
            feed.alive(0, 5, 2, record);
        }
        assertThat(feed.readBack().lineage(0)).containsExactly(Map.entry(1L, RecordFeed.FIRST));

        feed.incarnation(0, forked);
        Place fork = feed.alive(0, 5, 2, 5);
        feed.alive(0, 5, 2, 6);
        feed.order(0, 5, 2, 7, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        // Shard 1's first applied record is 40: a state that started there has nothing before it.
        feed.records().applied(1, new Place(RecordFeed.FIRST, RecordFeed.FIRST, 9, 40, 1, 40, 4_096));

        assertThat(fork.recordNumber()).isEqualTo(5);
        ReadBackState state = feed.readBack();
        assertThat(state.lineage(0)).as("one entry for each incarnation")
                .containsExactly(Map.entry(1L, RecordFeed.FIRST), Map.entry(5L, forked));
        assertThat(state.incarnationAt(0, 0)).as("before the first record").isZero();
        assertThat(state.incarnationAt(0, 1)).isEqualTo(RecordFeed.FIRST);
        assertThat(state.incarnationAt(0, 4)).as("the last record before the fork").isEqualTo(RecordFeed.FIRST);
        assertThat(state.incarnationAt(0, 5)).as("the fork's first record").isEqualTo(forked);
        assertThat(state.incarnationAt(0, 7)).isEqualTo(forked);
        assertThat(state.lineage(1)).containsExactly(Map.entry(40L, RecordFeed.FIRST));
        assertThat(state.incarnationAt(1, 39)).as("before the state's first applied record").isZero();
        assertThat(state.incarnationAt(1, 40)).isEqualTo(RecordFeed.FIRST);

        Path file = dir.resolve("lineage.ckpt");
        CheckpointFile.write(feed.records(), file);
        OrderRecords read = CheckpointFile.read(file, 2);
        assertThat(read.readBack().lineage(0)).isEqualTo(state.lineage(0));
        assertThat(read.readBack().lineage(1)).isEqualTo(state.lineage(1));
        assertThat(read.readBack().incarnationAt(0, 4)).isEqualTo(RecordFeed.FIRST);
        assertThat(read.readBack().incarnationAt(0, 5)).isEqualTo(forked);
        assertThat(read.place(0)).isEqualTo(feed.records().place(0));
        Path again = dir.resolve("lineage-again.ckpt");
        CheckpointFile.write(read, again);
        assertThat(Files.readAllBytes(again)).isEqualTo(Files.readAllBytes(file));

        // The state that was read goes on in the same incarnation, and adds no entry; a fork adds one.
        RecordFeed restarted = new RecordFeed(read);
        restarted.incarnation(1, RecordFeed.FIRST);
        read.applied(1, new Place(RecordFeed.FIRST, RecordFeed.FIRST, 9, 41, 1, 41, 4_224));
        read.applied(1, new Place(RecordFeed.FIRST, forked, 9, 42, 1, 42, 4_352));
        assertThat(read.readBack().lineage(1)).containsExactly(Map.entry(40L, RecordFeed.FIRST),
                Map.entry(42L, forked));
        assertThat(read.readBack().lineage(0)).hasSize(2);
    }

    // --- Producers ---

    @Test
    @DisplayName("a producer's highest count is the highest low-48-bit value among the order ids of its entries "
            + "with a block in that shard, whatever the session number above it")
    void theHighestCount() {
        feed.order(0, 5, 2, 10, block(ClientBlock.TYPE_ORDER, (2L << 48) | 7, "S1", "A", 100));
        feed.order(0, 5, 2, 11, block(ClientBlock.TYPE_ORDER, (1L << 48) | 9, "S1", "B", 100));
        feed.order(0, 5, 2, 12, block(ClientBlock.TYPE_ORDER, (3L << 48) | 4, "S1", "C", 100));
        assertThat(feed.readBack().producerOf(0, 5).highestCount())
                .as("session 3 has the highest id and a lower count").isEqualTo(9);

        feed.record(0, RecordFeed.suspended(5, 2, 13, block(ClientBlock.TYPE_SUSPENDED, (1L << 48) | 11, "S1", "G",
                25)), ClusterProtocol.OUT_SUSPENDED);
        feed.order(0, 6, 1, 14, block(ClientBlock.TYPE_ORDER, (1L << 48) | 3, "S2", "D", 100));
        feed.order(1, 5, 2, 15, block(ClientBlock.TYPE_ORDER, (1L << 48) | 2, "S1", "E", 100));
        // An entry with no block counts nothing, whatever order its report names.
        feed.event(0, command(5, 2, 16, CANCEL, null), exec((1L << 48) | 500, ExecType.CANCELLED, 0, 0, 0, "X"));

        assertThat(feed.readBack().producerOf(0, 5).highestCount()).as("a suspended order's block counts")
                .isEqualTo(11);
        assertThat(feed.readBack().producerOf(0, 6).highestCount()).isEqualTo(3);
        assertThat(feed.readBack().producerOf(1, 5).highestCount()).isEqualTo(2);
        assertThat(feed.readBack().producerOf(1, 6)).isNull();
    }

    @Test
    @DisplayName("a producer's latest fence record is the last one applied in the shard, by incarnation, number "
            + "and epoch; a fence of another producer or in another shard changes nothing of it")
    void theLatestFenceRecord() {
        Place first = feed.fence(0, 5, 3, 10);
        ReadBackState.Producer producer = feed.readBack().producerOf(0, 5);
        assertThat(producer.fenceRecord()).isEqualTo(first.recordNumber());
        assertThat(producer.fenceIncarnation()).isEqualTo(RecordFeed.FIRST);
        assertThat(producer.fenceEpoch()).isEqualTo(3);

        feed.order(0, 5, 3, 11, block(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100));
        feed.fence(0, 6, 9, 12);
        feed.fence(1, 5, 8, 13);
        assertThat(producer.fenceRecord()).isEqualTo(first.recordNumber());
        assertThat(producer.fenceEpoch()).isEqualTo(3);
        assertThat(producer.highestCount()).as("a fence keeps the count").isEqualTo(40);

        feed.incarnation(0, 0x7272L);
        Place second = feed.fence(0, 5, 4, 14);
        assertThat(producer.fenceRecord()).isEqualTo(second.recordNumber()).isGreaterThan(first.recordNumber());
        assertThat(producer.fenceIncarnation()).isEqualTo(0x7272L);
        assertThat(producer.fenceEpoch()).isEqualTo(4);
        assertThat(feed.readBack().producerOf(0, 6).fenceEpoch()).isEqualTo(9);
        assertThat(feed.readBack().producerOf(1, 5).fenceEpoch()).isEqualTo(8);
        assertThat(feed.records().place(0)).as("a fence record is applied").isEqualTo(second);
    }

    // --- Sessions ---

    @Test
    @DisplayName("a logon logs a session on with its number, producer, epoch and record, and a logoff logs it off")
    void logonAndLogoff() {
        Place logon = feed.logon(0, 5, 2, 10, 3, "S1");

        ReadBackState.Session session = feed.readBack().session(0, "S1");
        assertThat(session.loggedOn()).isTrue();
        assertThat(session.number()).isEqualTo(3);
        assertThat(session.producerId()).isEqualTo(5);
        assertThat(session.producerEpoch()).isEqualTo(2);
        assertThat(session.sinceRecord()).isEqualTo(logon.recordNumber());
        assertThat(session.sinceTime()).isEqualTo(10);
        assertThat(feed.readBack().session(1, "S1")).as("a session's state is each shard's own").isNull();

        Place logoff = feed.logoff(0, 5, 2, 20, 3, "S1");

        assertThat(session.loggedOn()).isFalse();
        assertThat(session.sinceRecord()).isEqualTo(logoff.recordNumber());
        assertThat(session.sinceTime()).isEqualTo(20);
        assertThat(session.number()).as("the last logon's values stay").isEqualTo(3);
        assertThat(session.producerId()).isEqualTo(5);
    }

    @Test
    @DisplayName("a logoff that names another number or another producer than the last logon, a displaced "
            + "connection's, changes nothing")
    void aDisplacedConnectionsLogoff() {
        feed.logon(0, 5, 2, 10, 3, "S1");
        Place logon = feed.logon(0, 5, 2, 11, 4, "S1"); // the new connection displaces number 3

        feed.logoff(0, 5, 2, 12, 3, "S1");
        feed.logoff(0, 6, 2, 13, 4, "S1");

        ReadBackState.Session session = feed.readBack().session(0, "S1");
        assertThat(session.loggedOn()).isTrue();
        assertThat(session.number()).isEqualTo(4);
        assertThat(session.sinceRecord()).isEqualTo(logon.recordNumber());
        assertThat(session.sinceTime()).isEqualTo(11);

        feed.logoff(0, 5, 2, 14, 4, "S1");
        assertThat(session.loggedOn()).isFalse();
    }

    @Test
    @DisplayName("a fence record logs off every session of its producer in its shard, and none of another "
            + "producer or of another shard")
    void aFenceLogsOffTheProducersSessions() {
        feed.logon(0, 5, 2, 10, 1, "S1");
        feed.logon(0, 5, 2, 11, 2, "S2");
        Place other = feed.logon(0, 6, 2, 12, 1, "S3");
        Place otherShard = feed.logon(1, 5, 2, 13, 1, "S1");

        Place fence = feed.fence(0, 5, 3, 20);

        for (final String sender : new String[] {"S1", "S2"}) {
            ReadBackState.Session session = feed.readBack().session(0, sender);
            assertThat(session.loggedOn()).as(sender).isFalse();
            assertThat(session.sinceRecord()).as(sender).isEqualTo(fence.recordNumber());
            assertThat(session.sinceTime()).as(sender).isEqualTo(20);
        }
        assertThat(feed.readBack().session(0, "S3").loggedOn()).as("another producer's").isTrue();
        assertThat(feed.readBack().session(0, "S3").sinceRecord()).isEqualTo(other.recordNumber());
        assertThat(feed.readBack().session(1, "S1").loggedOn()).as("the producer's, in another shard").isTrue();
        assertThat(feed.readBack().session(1, "S1").sinceRecord()).isEqualTo(otherShard.recordNumber());
        assertThat(feed.readBack().sessions()).hasSize(4);
    }
}
