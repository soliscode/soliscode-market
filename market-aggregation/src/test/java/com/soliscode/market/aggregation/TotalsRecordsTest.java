/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.Side;
import com.soliscode.market.cluster.ClusterProtocol;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.REPLACE;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static com.soliscode.market.aggregation.RecordFeed.refusal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/// T-0584 (ADR 058, section 2, and acceptance box 1): the totals that a replica's records make, from
/// output records applied with their entries; a checkpoint keeps them, and two states that read the
/// same records write the same bytes and the same whole publications.
@Tag("unit")
class TotalsRecordsTest {

    private static final int GATEWAY = 5;
    private static final int OTHER = 6;
    private static final int EPOCH = 2;
    private static final int BUY = Side.BUY.wireValue();
    private static final int SELL = Side.SELL.wireValue();
    private static final NotionalBasis OF_PAR = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 100L);
    private static final Totals.FirmKey FIRM = new Totals.FirmKey(3, GATEWAY);
    private static final Totals.PositionKey POSITION = new Totals.PositionKey(7, 4, GATEWAY);
    /// How many steps [#step] has.
    private static final int STEPS = 12;

    @TempDir
    private Path dir;

    private final RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));

    private Totals totals() {
        return feed.records().totals();
    }

    /// A block of firm 3 and account 7 that counted `firmCounted` and a resting order.
    private static ClientBlock.Order counted(final int type, final long orderId, final String clOrdId,
            final long quantity, final int side, final long firmCounted) {
        return RecordFeed.counted(type, orderId, "S1", clOrdId, quantity, side, 7, firmCounted, true,
                NotionalBasis.DEFAULT);
    }

    @Test
    @DisplayName("a new order's block makes its firm's row under the order's producer")
    void aNewOrderMakesItsFirmsRow() {
        feed.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 100, BUY, 100_000L));
        feed.order(1, OTHER, EPOCH, 11, counted(ClientBlock.TYPE_ORDER, 41, "B", 10, SELL, 7_000L));
        feed.order(0, GATEWAY, EPOCH, 12, RecordFeed.counted(ClientBlock.TYPE_ORDER, 42, "S1", "C", 10, BUY, 7, 0L,
                false, NotionalBasis.DEFAULT)); // counted nothing

        assertThat(totals().firms()).containsExactly(
                entry(FIRM, new Totals.Values(100_000L, 1L)),
                entry(new Totals.FirmKey(3, OTHER), new Totals.Values(7_000L, 1L)));
    }

    @Test
    @DisplayName("an accepted replace's block replaces the counts at the engine's report; a refused one, or one "
            + "not reported yet, changes nothing")
    void aReplaceReplacesTheCounts() {
        feed.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 100, BUY, 100_000L));
        ClientBlock.Order refused = RecordFeed.counted(ClientBlock.TYPE_REPLACE, 40, "S1", "A1", 300, BUY, 7,
                300_000L, false, NotionalBasis.DEFAULT);
        feed.event(0, command(GATEWAY, EPOCH, 20, REPLACE, refused), refusal(40, REPLACE, "A1"));

        assertThat(totals().firms()).as("refused").containsExactly(entry(FIRM, new Totals.Values(100_000L, 1L)));

        ClientBlock.Order replace = RecordFeed.counted(ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 80, BUY, 7,
                80_000L, false, NotionalBasis.DEFAULT);
        // The replace's entry with another record first (market data): not reported yet.
        feed.record(0, command(GATEWAY, EPOCH, 30, REPLACE, replace), ClusterProtocol.OUT_MD, 7, 7);
        assertThat(totals().firms()).as("not reported").containsExactly(entry(FIRM, new Totals.Values(100_000L, 1L)));

        feed.event(0, command(GATEWAY, EPOCH, 30, REPLACE, replace), exec(40, ExecType.REPLACE, 0, 0, 80, "A2"));
        assertThat(totals().firms()).as("the old counts closed, the new opened")
                .containsExactly(entry(FIRM, new Totals.Values(80_000L, 0L)));
    }

    @Test
    @DisplayName("a fill adds to the positions and daily volumes of the record's producer, by the order's side, "
            + "on the block's basis; the fill that ends the order takes its firm counts away")
    void aFillCountsAndAnEndTakesTheCountsAway() {
        ClientBlock.Order sell = RecordFeed.counted(ClientBlock.TYPE_ORDER, 40, "S1", "A", 100, SELL, 7, 100_000L,
                true, OF_PAR);
        feed.order(1, GATEWAY, EPOCH, 10, sell);
        feed.event(1, command(OTHER, EPOCH, 11, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 30, 990_000L, 70, ""));
        feed.event(1, command(OTHER, EPOCH, 12, CANCEL, null), exec(40, ExecType.FILL, 70, 1_000_000L, 0, ""));

        assertThat(totals().positions()).as("the record's producer, not the entry's")
                .containsExactly(entry(POSITION, new Totals.Values(0L, 100L)));
        assertThat(totals().volumes()).containsExactly(entry(new Totals.VolumeKey(7, 4, GATEWAY, 1),
                new Totals.Values(100L, OF_PAR.notional(30, 990_000L) + OF_PAR.notional(70, 1_000_000L))));
        assertThat(totals().firms()).as("the filled order is no longer open").isEmpty();
        assertThat(feed.records().size()).isZero();
    }

    @Test
    @DisplayName("a cancel, an expiry and the engine's rejection each take the order's firm counts away")
    void eachEndTakesTheCountsAway() {
        feed.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 1, BUY, 1_000L));
        feed.order(0, GATEWAY, EPOCH, 11, counted(ClientBlock.TYPE_ORDER, 41, "B", 2, BUY, 2_000L));
        feed.order(0, GATEWAY, EPOCH, 12, counted(ClientBlock.TYPE_ORDER, 42, "C", 4, BUY, 4_000L));
        assertThat(totals().firms()).containsExactly(entry(FIRM, new Totals.Values(7_000L, 3L)));

        feed.event(0, command(GATEWAY, EPOCH, 13, CANCEL, null), exec(40, ExecType.CANCELLED, 0, 0, 0, "X"));
        assertThat(totals().firms()).containsExactly(entry(FIRM, new Totals.Values(6_000L, 2L)));
        feed.event(0, command(GATEWAY, EPOCH, 14, CANCEL, null), exec(41, ExecType.EXPIRED, 0, 0, 2, ""));
        assertThat(totals().firms()).containsExactly(entry(FIRM, new Totals.Values(4_000L, 1L)));
        feed.event(0, command(GATEWAY, EPOCH, 15, CANCEL, null), exec(42, ExecType.REJECTED, 0, 0, 4, ""));
        assertThat(totals().firms()).isEmpty();
        assertThat(totals().positions()).isEmpty();
    }

    @Test
    @DisplayName("a suspended order counts, as the live path counts it, until its end")
    void aSuspendedOrderCounts() {
        ClientBlock.Order suspended = counted(ClientBlock.TYPE_SUSPENDED, 41, "G", 25, BUY, 25_000L);
        feed.record(0, RecordFeed.suspended(GATEWAY, EPOCH, 10, suspended), ClusterProtocol.OUT_SUSPENDED);

        assertThat(feed.records().find("S1", "G").get(0).suspended()).isTrue();
        assertThat(totals().firms()).containsExactly(entry(FIRM, new Totals.Values(25_000L, 1L)));

        feed.record(0, RecordFeed.end(GATEWAY, EPOCH, 11, 41), ClusterProtocol.OUT_SUSPENDED_END);
        assertThat(totals().firms()).isEmpty();
    }

    @Test
    @DisplayName("a shard's end-of-day cut sets only that shard's daily volumes to 0; positions stay")
    void aCutOnOneShard() {
        feed.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 100, BUY, 100_000L));
        feed.order(1, GATEWAY, EPOCH, 11, counted(ClientBlock.TYPE_ORDER, 41, "B", 100, BUY, 100_000L));
        feed.event(0, command(OTHER, EPOCH, 12, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 10, 1_000L, 90, ""));
        feed.event(1, command(OTHER, EPOCH, 13, CANCEL, null), exec(41, ExecType.PARTIAL_FILL, 20, 1_000L, 80, ""));

        feed.event(0, command(OTHER, EPOCH, 14, 0, null), RecordFeed.dayEnd(DayClose.CLOSED));

        assertThat(totals().volumes()).containsOnlyKeys(new Totals.VolumeKey(7, 4, GATEWAY, 1));
        assertThat(totals().volumes().get(new Totals.VolumeKey(7, 4, GATEWAY, 1)).first()).isEqualTo(20L);
        assertThat(totals().positions()).containsExactly(entry(POSITION, new Totals.Values(30L, 0L)));
        assertThat(totals().firms()).as("open orders are not changed by the cut")
                .containsExactly(entry(FIRM, new Totals.Values(200_000L, 2L)));
    }

    @Test
    @DisplayName("a move's fence ends the instrument's records, so their exposure leaves; positions and volumes "
            + "stay")
    void aMoveEndsTheExposureAndKeepsThePositions() {
        feed.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 100, BUY, 100_000L));
        feed.event(0, command(OTHER, EPOCH, 11, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 10, 1_000L, 90, ""));

        feed.record(0, command(OTHER, EPOCH, 12, CANCEL, null), ClusterProtocol.OUT_MIGRATION,
                ClusterProtocol.MIG_FENCED, 4);

        assertThat(feed.records().size()).isZero();
        assertThat(totals().firms()).isEmpty();
        assertThat(totals().positions()).containsExactly(entry(POSITION, new Totals.Values(10L, 0L)));
        assertThat(totals().volumes()).hasSize(1);
    }

    @Test
    @DisplayName("a fill of an order with no record, and a bust, change no total")
    void aRecordlessFillAndABustChangeNothing() {
        feed.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 100, BUY, 100_000L));
        feed.event(0, command(OTHER, EPOCH, 11, CANCEL, null), exec(40, ExecType.PARTIAL_FILL, 10, 1_000L, 90, ""));
        String before = String.valueOf(totals().firms()) + totals().positions() + totals().volumes();

        feed.event(0, command(OTHER, EPOCH, 12, CANCEL, null), exec(999, ExecType.FILL, 5, 1_000L, 0, ""));
        feed.event(0, command(OTHER, EPOCH, 13, CANCEL, null), exec(40, ExecType.BUST_CANCEL, 10, 1_000L, 100, ""));

        assertThat(feed.records().reportsPassedBy(0)).isEqualTo(1);
        assertThat(String.valueOf(totals().firms()) + totals().positions() + totals().volumes()).isEqualTo(before);
    }

    // --- Equal places, equal totals ---

    /// A day of two producers on two shards: opens, a replace, fills, a cut, a suspended order and a
    /// move, as calls of the feed that a test may split in two.
    private static void step(final RecordFeed to, final int step) {
        Consumer<RecordFeed> each = switch (step) {
            case 0 -> f -> f.order(0, GATEWAY, EPOCH, 10, counted(ClientBlock.TYPE_ORDER, 40, "A", 100, BUY, 100L));
            case 1 -> f -> f.order(1, OTHER, EPOCH, 11, RecordFeed.counted(ClientBlock.TYPE_ORDER, 41, "S2", "B", 50,
                    SELL, 8, 50L, true, OF_PAR));
            case 2 -> f -> f.event(0, command(OTHER, EPOCH, 12, CANCEL, null),
                    exec(40, ExecType.PARTIAL_FILL, 30, 990_000L, 70, ""));
            case 3 -> f -> f.event(1, command(GATEWAY, EPOCH, 13, CANCEL, null),
                    exec(41, ExecType.PARTIAL_FILL, 20, 990_000L, 30, ""));
            case 4 -> f -> f.event(0, command(GATEWAY, EPOCH, 14, REPLACE, RecordFeed.counted(
                    ClientBlock.TYPE_REPLACE, 40, "S1", "A2", 60, BUY, 7, 60L, false, NotionalBasis.DEFAULT)),
                    exec(40, ExecType.REPLACE, 0, 0, 60, "A2"));
            case 5 -> f -> f.event(1, command(OTHER, EPOCH, 15, 0, null), RecordFeed.dayEnd(DayClose.CLOSED));
            case 6 -> f -> f.record(0, RecordFeed.suspended(OTHER, EPOCH, 16,
                    counted(ClientBlock.TYPE_SUSPENDED, 42, "G", 25, BUY, 25L)), ClusterProtocol.OUT_SUSPENDED);
            case 7 -> f -> f.event(1, command(GATEWAY, EPOCH, 17, CANCEL, null),
                    exec(41, ExecType.PARTIAL_FILL, 5, 1_000_000L, 25, ""));
            case 8 -> f -> f.event(0, command(OTHER, EPOCH, 18, CANCEL, null),
                    exec(40, ExecType.PARTIAL_FILL, 10, 1_000_000L, 50, ""));
            case 9 -> f -> f.order(1, GATEWAY, EPOCH, 19, counted(ClientBlock.TYPE_ORDER, 43, "D", 9, SELL, 9L));
            case 10 -> f -> f.record(1, command(OTHER, EPOCH, 20, CANCEL, null), ClusterProtocol.OUT_MIGRATION,
                    ClusterProtocol.MIG_FENCED, 4);
            default -> f -> f.alive(0, GATEWAY, EPOCH, 21);
        };
        each.accept(to);
    }

    @Test
    @DisplayName("a checkpoint keeps the totals exactly; two states fed the same records, one through a restart "
            + "from a checkpoint midway, write the same bytes and the same whole publications")
    void equalPlacesEqualTotals() throws IOException {
        for (int step = 0; step < STEPS; step++) {
            step(feed, step);
        }
        OrderRecords straight = feed.records();
        assertThat(straight.totals().firms()).isNotEmpty();
        assertThat(straight.totals().positions()).hasSize(2);
        assertThat(straight.totals().volumes()).isNotEmpty();

        // Round trip: the tables read back as they were written.
        Path file = dir.resolve("straight.ckpt");
        CheckpointFile.write(straight, file);
        OrderRecords read = CheckpointFile.read(file, 2);
        assertThat(read.totals().firms()).isEqualTo(straight.totals().firms());
        assertThat(read.totals().positions()).isEqualTo(straight.totals().positions());
        assertThat(read.totals().volumes()).isEqualTo(straight.totals().volumes());

        // A second state, restarted from a checkpoint after half of the records.
        RecordFeed other = new RecordFeed(new OrderRecords(2, 1_000, 100));
        for (int step = 0; step < STEPS / 2; step++) {
            step(other, step);
        }
        Path mid = dir.resolve("mid.ckpt");
        CheckpointFile.write(other.records(), mid);
        other.on(CheckpointFile.read(mid, 2));
        for (int step = STEPS / 2; step < STEPS; step++) {
            step(other, step);
        }
        Path restarted = dir.resolve("restarted.ckpt");
        CheckpointFile.write(other.records(), restarted);
        assertThat(Files.readAllBytes(restarted)).isEqualTo(Files.readAllBytes(file));

        TotalsProtocol.Snapshot one = TotalsProtocol.whole(straight);
        TotalsProtocol.Snapshot two = TotalsProtocol.whole(other.records());
        for (final int producer : new int[] {GATEWAY, OTHER, 99}) {
            assertThat(two.bodyFor(producer)).as("producer " + producer).isEqualTo(one.bodyFor(producer));
        }
        TotalsProtocol.Body forGateway = TotalsProtocol.readBody(one.bodyFor(GATEWAY));
        assertThat(forGateway.firms()).isNotEmpty().allSatisfy(row -> assertThat(row.key().producer())
                .isNotEqualTo(GATEWAY));
        assertThat(forGateway.positions()).isNotEmpty().allSatisfy(row -> assertThat(row.key().producer())
                .isNotEqualTo(GATEWAY));
        assertThat(forGateway.volumes()).allSatisfy(row -> assertThat(row.key().producer()).isNotEqualTo(GATEWAY));
        TotalsProtocol.Body forNoOne = TotalsProtocol.readBody(one.bodyFor(99));
        assertThat(forNoOne.firms()).hasSize(straight.totals().firms().size());
        assertThat(forNoOne.positions()).hasSize(straight.totals().positions().size());
        assertThat(forNoOne.volumes()).hasSize(straight.totals().volumes().size());
        assertThat(forNoOne.records()).containsExactly(straight.place(0).recordNumber(),
                straight.place(1).recordNumber());
    }
}
