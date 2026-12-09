/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.PublishedTotals.Pair;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Side;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.cluster.ShardFreshness;

import static com.soliscode.market.aggregation.RecordFeed.CANCEL;
import static com.soliscode.market.aggregation.RecordFeed.command;
import static com.soliscode.market.aggregation.RecordFeed.exec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/// T-0617 (ADR 067, section 10): a replica counts RFQ's trade legs into its totals under RFQ's own producer slot
/// (producer 0) and RFQ's source slot (the one after the matching shards), each leg's notional on its own basis; an
/// `EOD_CUT` marker ends RFQ's slot's day; RFQ's place is in the checkpoint; and the publications and the read-back
/// answers leave RFQ's rows out, so that what a gateway holds is what it held without them.
@Tag("unit")
class RfqTotalsTest {

    private static final long LOG = 0x5151L;
    private static final int ACCOUNT_REQUESTER = 21;
    private static final int ACCOUNT_DEALER = 22;
    private static final int INSTRUMENT = 4;
    private static final int BUY = Side.BUY.wireValue();
    private static final int SELL = Side.SELL.wireValue();
    private static final NotionalBasis BOND = new NotionalBasis(PriceBasis.PERCENT_OF_PAR, 10L);

    @TempDir
    private Path dir;

    /// An RFQ event as the output gives it.
    private record Event(int eventType, int accountId, int instrumentId, int side, long quantity, long price,
            PriceBasis priceBasis, long multiplier) implements RfqEvent {

        @Override
        public int targetSessionId() {
            return 0;
        }

        @Override
        public int status() {
            return 0;
        }

        @Override
        public long rfqId() {
            return 1L;
        }

        @Override
        public long quoteId() {
            return 1L;
        }
    }

    private static Event leg(final int account, final int side, final long quantity, final long price,
            final NotionalBasis basis) {
        return new Event(RfqEvent.TRADE_EXECUTED, account, INSTRUMENT, side, quantity, price, basis.priceBasis(),
                basis.multiplier());
    }

    private static Event other(final int type) {
        return new Event(type, 0, 0, 0, 20_261_209L, 20_261_209L, PriceBasis.PER_UNIT, 1L);
    }

    private static Place place(final long recordNumber) {
        return new Place(LOG, LOG, RfqProtocol.SHARD, recordNumber, 1, recordNumber, recordNumber * 64);
    }

    /// A state of two matching shards with a fill of producer 5 on shard 0, then one RFQ trade (both legs).
    private static OrderRecords state() {
        RecordFeed feed = new RecordFeed(new OrderRecords(2, 1_000, 100));
        feed.order(0, 5, 2, 10, RecordFeed.counted(ClientBlock.TYPE_ORDER, (5L << 32) | 40, "S1", "A", 100, BUY,
                ACCOUNT_REQUESTER, 100L, true, NotionalBasis.DEFAULT));
        feed.event(0, command(6, 2, 13, CANCEL, null), exec((5L << 32) | 40, ExecType.PARTIAL_FILL, 10, 1_000L, 90,
                ""));
        OrderRecords records = feed.records();
        records.rfqApplied(place(3), leg(ACCOUNT_REQUESTER, BUY, 40, 99_500L, BOND));
        records.rfqApplied(place(4), leg(ACCOUNT_DEALER, SELL, 40, 99_500L, BOND));
        return records;
    }

    @Test
    @DisplayName("each leg counts under producer 0: the position by its side, the daily volume under RFQ's slot "
            + "with the leg's own basis; the firms' table is untouched and other events only move RFQ's place")
    void legsCountUnderProducerZero() {
        OrderRecords records = new OrderRecords(2);
        assertThat(records.rfqSlot()).as("the slot after the matching shards").isEqualTo(2);
        assertThat(records.rfqPlace()).isNull();

        records.rfqApplied(place(1), other(RfqEvent.REQUEST_ACCEPTED));
        assertThat(records.rfqPlace()).isEqualTo(place(1));
        assertThat(records.totals().changed()).isFalse();
        records.rfqApplied(place(3), leg(ACCOUNT_REQUESTER, BUY, 40, 99_500L, BOND));
        records.rfqApplied(place(4), leg(ACCOUNT_DEALER, SELL, 40, 99_500L, BOND));
        records.rfqApplied(place(9), leg(ACCOUNT_REQUESTER, BUY, 5, 1_000L, NotionalBasis.DEFAULT));

        Totals totals = records.totals();
        assertThat(totals.positions()).containsExactly(
                entry(new Totals.PositionKey(ACCOUNT_REQUESTER, INSTRUMENT, Totals.RFQ_PRODUCER),
                        new Totals.Values(45L, 0L)),
                entry(new Totals.PositionKey(ACCOUNT_DEALER, INSTRUMENT, Totals.RFQ_PRODUCER),
                        new Totals.Values(0L, 40L)));
        long bond = BOND.notional(40, 99_500L);
        assertThat(bond).as("the leg's basis, not the default's").isNotEqualTo(NotionalBasis.DEFAULT
                .notional(40, 99_500L));
        assertThat(totals.volumes()).containsExactly(
                entry(new Totals.VolumeKey(ACCOUNT_REQUESTER, INSTRUMENT, Totals.RFQ_PRODUCER, 2),
                        new Totals.Values(45L, bond + NotionalBasis.DEFAULT.notional(5, 1_000L))),
                entry(new Totals.VolumeKey(ACCOUNT_DEALER, INSTRUMENT, Totals.RFQ_PRODUCER, 2),
                        new Totals.Values(40L, bond)));
        assertThat(totals.firms()).as("RFQ's legs do not enter the firms' table").isEmpty();
        assertThat(records.rfqPlace()).isEqualTo(place(9));
        assertThat(records.place(0)).as("no matching shard's place moves").isNull();
    }

    @Test
    @DisplayName("an EOD_CUT marker ends RFQ's slot's day: its daily volumes go, the positions and the matching "
            + "shards' volumes stay")
    void aCutEndsRfqsDay() {
        OrderRecords records = state();
        Totals.VolumeKey matching = new Totals.VolumeKey(ACCOUNT_REQUESTER, INSTRUMENT, 5, 0);
        assertThat(records.totals().volumes()).hasSize(3).containsKey(matching);

        records.rfqApplied(place(5), other(RfqEvent.EOD_CUT));

        assertThat(records.totals().volumes()).containsOnlyKeys(matching);
        assertThat(records.totals().positions()).containsKeys(
                new Totals.PositionKey(ACCOUNT_REQUESTER, INSTRUMENT, Totals.RFQ_PRODUCER),
                new Totals.PositionKey(ACCOUNT_DEALER, INSTRUMENT, Totals.RFQ_PRODUCER),
                new Totals.PositionKey(ACCOUNT_REQUESTER, INSTRUMENT, 5));
        assertThat(records.rfqPlace()).isEqualTo(place(5));
    }

    @Test
    @DisplayName("a publication, whole or of changes, leaves out RFQ's rows: a gateway's copy is what it was "
            + "without them")
    void publicationsLeaveOutRfq() {
        OrderRecords with = state();
        RecordFeed plain = new RecordFeed(new OrderRecords(2, 1_000, 100));
        plain.order(0, 5, 2, 10, RecordFeed.counted(ClientBlock.TYPE_ORDER, (5L << 32) | 40, "S1", "A", 100, BUY,
                ACCOUNT_REQUESTER, 100L, true, NotionalBasis.DEFAULT));
        plain.event(0, command(6, 2, 13, CANCEL, null), exec((5L << 32) | 40, ExecType.PARTIAL_FILL, 10, 1_000L, 90,
                ""));

        TotalsProtocol.Body whole = TotalsProtocol.readBody(TotalsProtocol.whole(with).bodyFor(6));
        TotalsProtocol.Body changes = TotalsProtocol.readBody(TotalsProtocol.changes(with).bodyFor(6));
        TotalsProtocol.Body without = TotalsProtocol.readBody(TotalsProtocol.whole(plain.records()).bodyFor(6));

        assertThat(TotalsProtocol.whole(with).positions()).as("the snapshot holds them")
                .anyMatch(row -> row.key().producer() == Totals.RFQ_PRODUCER);
        for (final TotalsProtocol.Body body : List.of(whole, changes)) {
            assertThat(body.positions()).isEqualTo(without.positions()).isNotEmpty();
            assertThat(body.volumes()).isEqualTo(without.volumes()).isNotEmpty();
            assertThat(body.firms()).isEqualTo(without.firms());
            assertThat(body.records()).as("RFQ's place is no shard's").hasSize(2);
        }
        assertThat(TotalsProtocol.published(Totals.RFQ_PRODUCER, 6)).isFalse();
        assertThat(TotalsProtocol.published(5, 6)).isTrue();
        assertThat(TotalsProtocol.published(6, 6)).isFalse();

        TotalsCopy copy = new TotalsCopy(List.of(new ShardFreshness(), new ShardFreshness()));
        copy.applyWhole(whole, 1L);
        assertThat(copy.position(ACCOUNT_REQUESTER, INSTRUMENT)).as("producer 5's fill alone")
                .isEqualTo(new Pair(10L, 0L));
        assertThat(copy.dailyVolume(ACCOUNT_REQUESTER, INSTRUMENT))
                .isEqualTo(new Pair(10L, NotionalBasis.DEFAULT.notional(10, 1_000L)));
        assertThat(copy.position(ACCOUNT_DEALER, INSTRUMENT)).isEqualTo(Pair.ZERO);
    }

    @Test
    @DisplayName("a read-back answer carries no RFQ row: a gateway's own rows are what they were without RFQ, and "
            + "an answer to producer 0 has none")
    void readBackLeavesOutRfq() {
        OrderRecords records = state();

        ReadBackProtocol.State five = ReadBackProtocol.readState(ReadBackProtocol.state(records, true, 5));
        assertThat(five.positions()).containsExactly(new ReadBackProtocol.OwnPosition(ACCOUNT_REQUESTER, INSTRUMENT,
                10L, 0L));
        assertThat(five.volumes()).containsExactly(new ReadBackProtocol.OwnVolume(ACCOUNT_REQUESTER, INSTRUMENT, 0,
                10L, NotionalBasis.DEFAULT.notional(10, 1_000L)));

        ReadBackProtocol.State rfq = ReadBackProtocol.readState(ReadBackProtocol.state(records, true,
                Totals.RFQ_PRODUCER));
        assertThat(rfq.positions()).isEmpty();
        assertThat(rfq.volumes()).isEmpty();
    }

    @Test
    @DisplayName("the checkpoint holds RFQ's place and rows; a replica set to read more shards has RFQ's volumes "
            + "in its own RFQ slot; a checkpoint with no RFQ place reads back with none")
    void theCheckpointHoldsRfqsPlace() {
        Path file = dir.resolve("rfq.ckpt");
        CheckpointFile.write(state(), file);

        OrderRecords read = CheckpointFile.read(file, 2);
        assertThat(read.rfqPlace()).isEqualTo(place(4));
        assertThat(read.totals().positions()).isEqualTo(state().totals().positions());
        assertThat(read.totals().volumes()).isEqualTo(state().totals().volumes());

        OrderRecords wider = CheckpointFile.read(file, 3);
        assertThat(wider.rfqSlot()).isEqualTo(3);
        assertThat(wider.totals().volumes().keySet()).containsExactly(
                new Totals.VolumeKey(ACCOUNT_REQUESTER, INSTRUMENT, Totals.RFQ_PRODUCER, 3),
                new Totals.VolumeKey(ACCOUNT_REQUESTER, INSTRUMENT, 5, 0),
                new Totals.VolumeKey(ACCOUNT_DEALER, INSTRUMENT, Totals.RFQ_PRODUCER, 3));
        wider.rfqApplied(place(5), other(RfqEvent.EOD_CUT));
        assertThat(wider.totals().volumes()).as("RFQ's cut finds them in its slot")
                .containsOnlyKeys(new Totals.VolumeKey(ACCOUNT_REQUESTER, INSTRUMENT, 5, 0));

        Path none = dir.resolve("none.ckpt");
        CheckpointFile.write(new OrderRecords(2), none);
        assertThat(CheckpointFile.read(none, 2).rfqPlace()).isNull();
    }

    @Test
    @DisplayName("a saved RFQ place is used only in the log it is of: another log is read from its first record")
    void aPlaceOfAnotherLogIsNotUsed() {
        assertThat(Replica.ofLog(place(4), LOG)).isEqualTo(place(4));
        assertThat(Replica.ofLog(place(4), LOG + 1)).isNull();
        assertThat(Replica.ofLog(null, LOG)).isNull();
    }
}
