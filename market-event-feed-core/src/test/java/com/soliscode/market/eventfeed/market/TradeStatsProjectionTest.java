/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.market;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Side;
import com.soliscode.market.eventfeed.EventId;
import com.soliscode.market.eventfeed.FeedRow;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.CommandLogRecords;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0191 — the conflated `trade-stats` table: golden values across fills, busts and corrections.
/// T-0307 — RFQ trades from the RFQ event journal: their `trades` records, counted once, and the
/// figures kept per mechanism.
class TradeStatsProjectionTest {

    private static final int INSTRUMENT = 7;
    private static final long F1 = 5L << 20 | 1L;
    private static final long F2 = 9L << 20 | 1L;
    private static final int OTHER_INSTRUMENT = 8;
    private static final long NANOS_PER_MILLI = 1_000_000L;
    /// T-0617 (ADR 067, section 8): RFQ's source gives each record's identity: here incarnation `abc`, command
    /// number ten times the record number, count 2.
    private static final EventId.Current RFQ_IDS = srcSeq -> EventId.ofOutput(0xabcL, 15, srcSeq * 10, 2);

    private final SbeCodec codec = new SbeCodec();
    private final AtomicLong now = new AtomicLong(1_000L);
    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final TradeStatsProjection projection = new TradeStatsProjection(codec, 0L, 64, now::get)
            .rfqEventIds(RFQ_IDS);
    private long seq;

    @Test
    @DisplayName("fills busts and corrections give the golden values")
    void fillsBustsAndCorrectionsGiveTheGoldenValues() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        order(3, Side.BUY);
        order(4, Side.SELL);

        trade(1, 2, 100, 10, F1, 0);
        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 10L)
                .containsEntry("vwap", px(100L)).containsEntry("lastPx", px(100L)).containsEntry("lastQty", 10L);

        trade(3, 4, 110, 30, F2, 0);
        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("volume", 40L)
                .containsEntry("vwap", px(108L)) // 107.5 units, rounded half up
                .containsEntry("lastPx", px(110L)).containsEntry("lastQty", 30L);

        both(ExecType.BUST_CANCEL, 3, 4, 110, 30, F2); // bust the last trade: "last" falls back
        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 10L)
                .containsEntry("vwap", px(100L)).containsEntry("lastPx", px(100L)).containsEntry("lastQty", 10L);

        both(ExecType.BUST_CORRECT, 1, 2, 105, 8, F1); // correct the first trade to 8 @ 105
        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 8L)
                .containsEntry("vwap", px(105L)).containsEntry("lastPx", px(105L)).containsEntry("lastQty", 8L);

        both(ExecType.BUST_CANCEL, 1, 2, 105, 8, F1 ^ Long.MIN_VALUE); // bust the corrected trade
        assertThat(row()).containsEntry("tradeCount", 0L).containsEntry("volume", 0L)
                .containsEntry("vwap", px(0L)).containsEntry("lastPx", px(0L)).containsEntry("lastQty", 0L);
    }

    @Test
    @DisplayName("auction fills without a fill id are counted once on the buy side")
    void auctionFillsWithoutAFillIdAreCountedOnceOnTheBuySide() {
        order(1, Side.BUY);
        order(2, Side.SELL);

        trade(1, 2, 50, 6, 0L, 0);

        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 6L).containsEntry("vwap", px(50L));
    }

    @Test
    @DisplayName("a fill read before its orders command is applied when the command is read")
    void aFillReadBeforeItsOrdersCommandIsAppliedWhenTheCommandIsRead() {
        order(2, Side.SELL);
        fill(1, 100, 10, F1, 0);           // order 1's command not read yet
        fill(2, 100, 10, F1, 0);           // counted now, via order 2
        order(1, Side.BUY);                // resolves the parked fill: same trade, not counted twice

        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 10L);

        fill(9, 101, 3, F2, 0);            // alone, and before its command
        projection.eventLog().onTick(now.get(), sink);
        assertThat(row()).containsEntry("tradeCount", 1L);
        order(9, Side.BUY);
        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("volume", 13L)
                .containsEntry("lastPx", px(101L));
    }

    @Test
    @DisplayName("a refused cancel or replace is not the end of the order nor a trade record")
    void aRefusedCancelOrReplaceIsNotTheEndOfTheOrderNorATradeRecord() {
        // T-0219: REJECTED with the refusal marker says a request was refused; the order is
        // still open, so a fill that follows is still joined to it.
        order(1, Side.BUY);
        order(2, Side.SELL);
        int recordsBefore = sink.events(TradeStatsProjection.TRADES).size();
        long index = ++seq;
        projection.eventLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(1).execType(ExecType.REJECTED.wireValue()).refusal(CommandType.CANCEL.wireValue(), 2),
                index, sink);
        assertThat(sink.events(TradeStatsProjection.TRADES)).as("no trade record for a refusal").hasSize(recordsBefore);

        trade(1, 2, 100, 10, F1, 0);
        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 10L);
    }

    @Test
    @DisplayName("a bust of a fill older than the history is skipped")
    void aBustOfAFillOlderThanTheHistoryIsSkipped() {
        TradeStatsProjection small = new TradeStatsProjection(codec, 0L, 2, now::get).rfqEventIds(RFQ_IDS);
        for (int i = 1; i <= 6; i++) {
            command(small, i, i % 2 == 1 ? Side.BUY : Side.SELL);
        }
        long[] ids = {F1, F2, F2 + 1};
        for (int t = 0; t < 3; t++) {
            event(small, ExecType.FILL, 2 * t + 1, 100, 1, ids[t], 0);
            event(small, ExecType.FILL, 2 * t + 2, 100, 1, ids[t], 0);
        }
        event(small, ExecType.BUST_CANCEL, 1, 100, 1, F1, 0); // F1 evicted by F2, F2+1

        small.eventLog().onTick(now.get(), sink);
        assertThat(row()).containsEntry("tradeCount", 3L).containsEntry("volume", 3L);
    }

    @Test
    @DisplayName("every report is a trade record with its side and event seq no")
    void everyReportIsATradeRecordWithItsSideAndEventSeqNo() {
        order(1, Side.BUY);   // seq 1
        order(2, Side.SELL);  // seq 2
        trade(1, 2, 100, 10, F1, 0);                   // seq 3, 4
        fill(3, 101, 4, F2, 0);                        // seq 5: order 3's command not read yet — parked
        order(3, Side.SELL);                           // seq 6: resolves it
        both(ExecType.BUST_CORRECT, 1, 2, 105, 8, F1); // seq 7, 8: sides from the fill history
        event(projection, ExecType.BUST_CANCEL, 3, 101, 4, F2, 0); // seq 9: the seller's side of F2

        assertThat(trades()).containsExactly(
                "3 BUY FILL " + F1 + " 100 10 7",
                "4 SELL FILL " + F1 + " 100 10 7",
                "5 SELL FILL " + F2 + " 101 4 7",
                "7 BUY BUST_CORRECT " + F1 + " 105 8 7",
                "8 SELL BUST_CORRECT " + F1 + " 105 8 7",
                "9 SELL BUST_CANCEL " + F2 + " 101 4 7");
        assertThat(row()).as("the stats are unchanged by the records").containsEntry("tradeCount", 1L)
                .containsEntry("volume", 8L);
    }

    @Test
    @DisplayName("a bust of a fill older than the history is still recorded without instrument or side")
    void aBustOfAFillOlderThanTheHistoryIsStillRecordedWithoutInstrumentOrSide() {
        event(projection, ExecType.BUST_CANCEL, 42, 100, 1, F1, 0);

        assertThat(trades()).containsExactly("1 BUY BUST_CANCEL " + F1 + " 100 1 0");
    }

    @Test
    @DisplayName("an event log reset clears the table")
    void anEventLogResetClearsTheTable() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        trade(1, 2, 100, 10, F1, 0);

        projection.eventLog().onSourceReset(OpenResult.COLD_START, sink);

        assertThat(sink.rows(TradeStatsProjection.ENTITY)).isEmpty();
    }

    @Test
    void rowsAreConflatedPerInterval() {
        TradeStatsProjection conflated = new TradeStatsProjection(codec, 250L, 64, now::get)
                .rfqEventIds(RFQ_IDS);
        command(conflated, 1, Side.BUY);
        command(conflated, 2, Side.SELL);
        long before = sink.operations();
        for (int i = 0; i < 100; i++) {
            event(conflated, ExecType.PARTIAL_FILL, 1, 100, 1, F1 + i, 1_000);
            now.addAndGet(1);
            conflated.eventLog().onTick(now.get(), sink);
        }
        long rows = sink.operations() - before - sink.events(TradeStatsProjection.TRADES).size();
        assertThat(rows).as("100 fills over 100 ms: one row").isEqualTo(1L);
        assertThat(sink.events(TradeStatsProjection.TRADES)).as("but every fill is a trade record").hasSize(100);
    }

    @Test
    @DisplayName("saving and restoring the state at any point gives the uninterrupted result")
    void savingAndRestoringTheStateAtAnyPointGivesTheUninterruptedResult() {
        List<Consumer<TradeStatsProjection>> steps = List.of(
                t -> command(t, 1, Side.BUY), t -> command(t, 2, Side.SELL),
                t -> command(t, 3, Side.BUY), t -> command(t, 4, Side.SELL),
                t -> event(t, ExecType.FILL, 1, 100, 10, F1, 0), t -> event(t, ExecType.FILL, 2, 100, 10, F1, 0),
                t -> event(t, ExecType.FILL, 3, 110, 30, F2, 0),
                t -> event(t, ExecType.FILL, 5, 90, 1, F2 + 7, 0), // parked: order 5's command comes later
                t -> event(t, ExecType.FILL, 4, 110, 30, F2, 0),
                t -> event(t, ExecType.BUST_CANCEL, 3, 110, 30, F2, 0),
                t -> event(t, ExecType.BUST_CORRECT, 1, 105, 8, F1, 0),
                t -> command(t, 5, Side.BUY));
        Map<String, Object> expected = run(steps, -1);
        for (int cut = 0; cut <= steps.size(); cut++) {
            assertThat(run(steps, cut)).as("restored after step %d", cut).isEqualTo(expected);
        }
    }

    // ---------------------------------------------------------------- T-0307: RFQ trades

    @Test
    @DisplayName("an rfq trades legs are two trade records with their fields")
    void anRfqTradesLegsAreTwoTradeRecordsWithTheirFields() {
        rfqLeg(projection, Side.BUY.wireValue(), 51L, 101, 25, 5_000L);  // seq 1
        rfqLeg(projection, Side.SELL.wireValue(), 51L, 101, 25, 5_000L); // seq 2

        List<InMemoryFeedSink.Event> records = sink.events(TradeStatsProjection.TRADES);
        assertThat(records).hasSize(2);
        for (int i = 0; i < 2; i++) {
            InMemoryFeedSink.Event record = records.get(i);
            assertThat(record.key()).isEqualTo(Integer.toString(INSTRUMENT));
            assertThat(record.record().version()).isEqualTo(4);
            assertThat(record.record().srcSeq()).as("srcSeq is the output record's number").isEqualTo(i + 1L);
            assertThat(record.record().fields()).containsEntry("mechanism", "RFQ")
                    .as("T-0617: the output record's identity")
                    .containsEntry("eventId", "abc:15:" + (i + 1L) * 10 + ":2")
                    .containsEntry("incarnation", "abc").containsEntry("shard", 15L)
                    .containsEntry("commandNo", (i + 1L) * 10).containsEntry("n", 2L)
                    .containsEntry("instrumentId", (long) INSTRUMENT)
                    .containsEntry("side", i == 0 ? "BUY" : "SELL").containsEntry("execType", "FILL")
                    .containsEntry("tradeId", 51L).containsEntry("rfqId", 151L).containsEntry("quoteId", 251L)
                    .containsEntry("px", px(101L)).containsEntry("qty", 25L).containsEntry("leavesQty", 0L)
                    .doesNotContainKeys("eventSeqNo", "rfqEventSeqNo", "orderId", "fillId");
        }
    }

    @Test
    @DisplayName("an rfq trade counts once and other rfq events are ignored")
    void anRfqTradeCountsOnceAndOtherRfqEventsAreIgnored() {
        rfqTrade(51L, 100, 10, 5_000L);
        projection.rfqEvents().onRecord(new RfqEventCodec.Journaled(RfqEvent.EOD_CUT, 0, 0, 0L, 0L, 0, 0,
                20_261_104L, 0L, 0L, 0L, 0L, 0L, -1, 0L, 0, 0L, "", 0, 0L), ++seq, sink);
        // T-0309: a best-execution record (journal-only, type 15) is ignored as well.
        projection.rfqEvents().onRecord(new RfqEventCodec.Journaled(RfqEvent.BEST_EXECUTION, 0, 0, 51L, 0L, 2, 0,
                0L, 0L, 0L, 0L, 0L, 0L, -1, 0L, 0, 0L, "", 0, 5_000L), ++seq, sink);
        rfqTrade(52L, 110, 30, 6_000L);

        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("volume", 40L)
                .containsEntry("vwap", px(108L)).containsEntry("lastPx", px(110L)).containsEntry("lastQty", 30L);
        assertThat(sink.events(TradeStatsProjection.TRADES)).hasSize(4);
    }

    @Test
    @DisplayName("the row combines both mechanisms last by trade time")
    void theRowCombinesBothMechanismsLastByTradeTime() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        order(3, Side.BUY);
        order(4, Side.SELL);
        tradeAt(1, 2, 100, 10, F1, 5, 1_000L);
        rfqTrade(51L, 110, 30, 2_000L);

        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("volume", 40L)
                .containsEntry("vwap", px(108L)) // (1000 + 3300) / 40 = 107.5, rounded half up
                .containsEntry("lastPx", px(110L)).containsEntry("lastQty", 30L);

        tradeAt(1, 2, 90, 2, F1 + 1, 3, 1_500L); // read later, but traded before the RFQ trade
        assertThat(row()).containsEntry("tradeCount", 3L).containsEntry("volume", 42L)
                .containsEntry("lastPx", px(110L)).containsEntry("lastQty", 30L);

        tradeAt(3, 4, 120, 1, F2, 0, 2_500L);
        assertThat(row()).containsEntry("tradeCount", 4L).containsEntry("volume", 43L)
                .containsEntry("lastPx", px(120L)).containsEntry("lastQty", 1L);
    }

    @Test
    @DisplayName("a feed resumed between an rfq trades legs does not count the second")
    void aFeedResumedBetweenAnRfqTradesLegsDoesNotCountTheSecond() {
        TradeStatsProjection before = new TradeStatsProjection(codec, 0L, 64, now::get).rfqEventIds(RFQ_IDS);
        rfqLeg(before, Side.BUY.wireValue(), 51L, 100, 10, 5_000L);
        byte[] state = before.saveState();

        TradeStatsProjection resumed = new TradeStatsProjection(codec, 0L, 64, now::get).rfqEventIds(RFQ_IDS);
        resumed.restoreState(state);
        rfqLeg(resumed, Side.SELL.wireValue(), 51L, 100, 10, 5_000L);
        resumed.rfqEvents().onTick(now.get(), sink);

        assertThat(rowOf(INSTRUMENT)).containsEntry("tradeCount", 1L).containsEntry("volume", 10L);
    }

    @Test
    @DisplayName("an rfq journal reset clears only the rfq part")
    void anRfqJournalResetClearsOnlyTheRfqPart() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        tradeAt(1, 2, 100, 10, F1, 0, 1_000L);
        rfqTrade(51L, 110, 30, 2_000L);
        rfqTradeOf(OTHER_INSTRUMENT, 52L, 200, 5, 2_000L);
        assertThat(row()).containsEntry("tradeCount", 2L);
        assertThat(rowOf(OTHER_INSTRUMENT)).containsEntry("tradeCount", 1L);

        projection.rfqEvents().onSourceReset(OpenResult.COLD_START, sink);

        assertThat(row()).as("the order book's figures, emitted again").containsEntry("tradeCount", 1L)
                .containsEntry("volume", 10L).containsEntry("vwap", px(100L)).containsEntry("lastPx", px(100L))
                .containsEntry("lastQty", 10L);
        assertThat(sink.row(TradeStatsProjection.ENTITY, Integer.toString(OTHER_INSTRUMENT)))
                .as("an instrument with RFQ trades alone").isEmpty();

        rfqTrade(51L, 110, 30, 2_000L); // the replay counts the RFQ trade once again
        rfqTrade(51L, 110, 30, 2_000L); // ... and the same legs read twice still once
        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("volume", 40L);
    }

    @Test
    @DisplayName("an event log reset clears only the order book part")
    void anEventLogResetClearsOnlyTheOrderBookPart() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        tradeAt(1, 2, 100, 10, F1, 0, 3_000L);
        rfqTrade(51L, 110, 30, 2_000L);
        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("lastPx", px(100L));

        projection.eventLog().onSourceReset(OpenResult.GAP, sink);

        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 30L)
                .containsEntry("vwap", px(110L)).containsEntry("lastPx", px(110L)).containsEntry("lastQty", 30L);
    }

    @Test
    @DisplayName("saving and restoring with both mechanisms gives the uninterrupted result")
    void savingAndRestoringWithBothMechanismsGivesTheUninterruptedResult() {
        List<Consumer<TradeStatsProjection>> steps = List.of(
                t -> command(t, 1, Side.BUY), t -> command(t, 2, Side.SELL),
                t -> eventAt(t, ExecType.FILL, 1, 100, 10, F1, 0, 1_000L),
                t -> rfqLeg(t, Side.BUY.wireValue(), 51L, 110, 30, 2_000L),
                t -> eventAt(t, ExecType.FILL, 2, 100, 10, F1, 0, 1_000L),
                t -> rfqLeg(t, Side.SELL.wireValue(), 51L, 110, 30, 2_000L),
                t -> rfqLeg(t, Side.BUY.wireValue(), 52L, 90, 5, 2_500L),
                t -> rfqLeg(t, Side.SELL.wireValue(), 52L, 90, 5, 2_500L));
        Map<String, Object> expected = run(steps, -1);
        assertThat(expected).containsEntry("tradeCount", 3L).containsEntry("volume", 45L)
                .containsEntry("lastPx", px(90L));
        for (int cut = 0; cut <= steps.size(); cut++) {
            assertThat(run(steps, cut)).as("restored after step %d", cut).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("a state saved before per mechanism figures is restored as the order book part")
    void aStateSavedBeforePerMechanismFiguresIsRestoredAsTheOrderBookPart() {
        int capacity = 64;
        StateCodec old = StateCodec.writer();
        old.putInt(0); // orders
        old.putInt(0); // pending
        old.putInt(capacity).putInt(0);
        for (int i = 0; i < capacity; i++) {
            old.putLong(0L).putInt(0).putLong(0L).putLong(0L).putBoolean(false).putLong(0L).putLong(0L);
        }
        old.putInt(0); // fill slots
        old.putInt(1); // stats
        old.putInt(INSTRUMENT).putLong(2L).putLong(40L).putDouble(100.0 * 10 + 110.0 * 30).putLong(110L)
                .putLong(30L).putLong(F2).putInt(0).putLong(9L).putBoolean(true).putLong(Long.MIN_VALUE / 2);
        for (int r = 0; r < 16; r++) {
            old.putLong(0L);
        }
        projection.restoreState(old.toByteArray());
        assertThat(row()).containsEntry("tradeCount", 2L).containsEntry("volume", 40L)
                .containsEntry("vwap", px(108L)).containsEntry("lastPx", px(110L));

        rfqTrade(51L, 50, 5, 2_000L);
        assertThat(row()).containsEntry("tradeCount", 3L).containsEntry("volume", 45L)
                .containsEntry("lastPx", px(50L));

        projection.rfqEvents().onSourceReset(OpenResult.COLD_START, sink);
        assertThat(row()).as("the restored figures are the order book's").containsEntry("tradeCount", 2L)
                .containsEntry("volume", 40L).containsEntry("lastPx", px(110L));
    }

    /// Runs the steps, saving and restoring into a fresh projection after `cut` steps (-1: never).
    private Map<String, Object> run(final List<Consumer<TradeStatsProjection>> steps, final int cut) {
        InMemoryFeedSink out = new InMemoryFeedSink();
        TradeStatsProjection target = new TradeStatsProjection(codec, 0L, 64, now::get).rfqEventIds(RFQ_IDS);
        for (int i = 0; i < steps.size(); i++) {
            if (i == cut) {
                byte[] state = target.saveState();
                target = new TradeStatsProjection(codec, 0L, 64, now::get).rfqEventIds(RFQ_IDS);
                target.restoreState(state);
            }
            steps.get(i).accept(target);
        }
        target.eventLog().onTick(now.get(), out);
        target.rfqEvents().onTick(now.get(), out);
        Map<String, Object> row = new java.util.TreeMap<>(
                out.row(TradeStatsProjection.ENTITY, Integer.toString(INSTRUMENT)).orElseThrow().fields());
        row.remove("srcSeq");
        return row;
    }

    @Test
    @Tag("unit")
    @DisplayName("partial fills count, an empty fill does not, and an ended order leaves the join")
    void partialFillsCountAndAnEndedOrderLeavesTheJoin() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        order(3, Side.BUY);
        both(ExecType.PARTIAL_FILL, 1, 2, 100, 4, F1);
        fill(1, 100, 0, F2, 6);
        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 4L);
        int records = sink.events(TradeStatsProjection.TRADES).size();
        assertThat(records).as("no record for the empty fill").isEqualTo(2);

        event(projection, ExecType.CANCELLED, 1, 0, 0, 0L, 0);
        event(projection, ExecType.EXPIRED, 2, 0, 0, 0L, 0);
        event(projection, ExecType.REJECTED, 3, 0, 0, 0L, 0);
        // Each is no longer joined: its fill waits for an order command that does not come.
        fill(1, 100, 5, F2, 1);
        fill(2, 100, 5, F2, 1);
        fill(3, 100, 5, 9L << 20 | 2L, 1);

        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 4L);
        assertThat(sink.events(TradeStatsProjection.TRADES)).hasSize(records);
    }

    @Test
    @Tag("unit")
    @DisplayName("an rfq leg of no quantity is no trade, and only the same trade rfq and quote is a second leg")
    void anRfqLegOfNoQuantityIsNoTradeAndOnlyTheSameIdsAreASecondLeg() {
        rfqLegWith(60L, 160L, 260L, 0L);
        rfqLegWith(61L, 161L, 261L, 10L);
        rfqLegWith(61L, 162L, 261L, 10L);    // another RFQ's trade 61
        rfqLegWith(61L, 162L, 262L, 10L);    // another quote of it
        rfqLegWith(61L, 162L, 262L, 10L);    // its other leg

        assertThat(row()).containsEntry("tradeCount", 3L).containsEntry("volume", 30L);
        assertThat(sink.events(TradeStatsProjection.TRADES)).hasSize(5);
    }

    private void rfqLegWith(final long tradeId, final long rfqId, final long quoteId, final long qty) {
        projection.rfqEvents().onRecord(new RfqEventCodec.Journaled(RfqEvent.TRADE_EXECUTED, 3, 0, rfqId, quoteId,
                INSTRUMENT, Side.BUY.wireValue(), 100, qty, 0L, 0L, 0L, 0L, -1, 0L, 1, tradeId, "", 1, 0L), ++seq,
                sink);
    }

    // ------------------------------------------------------------------

    private Map<String, Object> row() {
        return rowOf(INSTRUMENT);
    }

    private Map<String, Object> rowOf(final int instrumentId) {
        projection.eventLog().onTick(now.get(), sink);
        return sink.row(TradeStatsProjection.ENTITY, Integer.toString(instrumentId)).map(FeedRow::fields)
                .orElseThrow();
    }

    /// Both legs of RFQ trade `tradeId` of [#INSTRUMENT], the requester's (buy) first.
    private void rfqTrade(final long tradeId, final long px, final long qty, final long transactTimeMs) {
        rfqTradeOf(INSTRUMENT, tradeId, px, qty, transactTimeMs);
    }

    private void rfqTradeOf(final int instrumentId, final long tradeId, final long px, final long qty,
            final long transactTimeMs) {
        rfqLegOf(projection, instrumentId, Side.BUY.wireValue(), tradeId, px, qty, transactTimeMs);
        rfqLegOf(projection, instrumentId, Side.SELL.wireValue(), tradeId, px, qty, transactTimeMs);
    }

    private void rfqLeg(final TradeStatsProjection target, final int side, final long tradeId, final long px,
            final long qty, final long transactTimeMs) {
        rfqLegOf(target, INSTRUMENT, side, tradeId, px, qty, transactTimeMs);
    }

    /// One `TRADE_EXECUTED` leg: RFQ `tradeId + 100`, quote `tradeId + 200`; its index is `seq`.
    private void rfqLegOf(final TradeStatsProjection target, final int instrumentId, final int side,
            final long tradeId, final long px, final long qty, final long transactTimeMs) {
        long index = ++seq;
        target.rfqEvents().onRecord(new RfqEventCodec.Journaled(RfqEvent.TRADE_EXECUTED, 3, 0, tradeId + 100,
                tradeId + 200, instrumentId, side, px, qty, 0L, 0L, 0L, 0L, -1, 0L, 1, tradeId, "", 1,
                transactTimeMs), index, sink);
    }

    /// Both sides of one order-book trade executed at `timeMs`.
    private void tradeAt(final long buyOrder, final long sellOrder, final long px, final long qty,
            final long fillId, final long leaves, final long timeMs) {
        eventAt(projection, ExecType.FILL, buyOrder, px, qty, fillId, leaves, timeMs);
        eventAt(projection, ExecType.FILL, sellOrder, px, qty, fillId, leaves, timeMs);
    }

    private void eventAt(final TradeStatsProjection target, final ExecType type, final long orderId, final long px,
            final long qty, final long fillId, final long leaves, final long timeMs) {
        long index = ++seq;
        target.eventLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(orderId).execType(type.wireValue()).fillPrice(px).fillQuantity(qty)
                .leavesQuantity(leaves).fillId(fillId).executionTimestampNs(timeMs * NANOS_PER_MILLI), index, sink);
    }

    private void order(final long orderId, final Side side) {
        command(projection, orderId, side);
    }

    private void command(final TradeStatsProjection target, final long orderId, final Side side) {
        MutableMatchingCommand command = new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                .instrumentId(INSTRUMENT).orderId(orderId).side(side.wireValue()).price(100).quantity(10);
        ByteBuffer buffer = ByteBuffer.allocate(1024);
        int length = codec.encode(command, buffer, 0);
        target.commandLog().onRecord(CommandLogRecords.of(++seq, Arrays.copyOf(buffer.array(), length)), seq, sink);
    }

    /// Both sides of one trade.
    private void trade(final long buyOrder, final long sellOrder, final long px, final long qty, final long fillId,
            final long leaves) {
        fill(buyOrder, px, qty, fillId, leaves);
        fill(sellOrder, px, qty, fillId, leaves);
    }

    private void both(final ExecType type, final long buyOrder, final long sellOrder, final long px, final long qty,
            final long fillId) {
        event(projection, type, buyOrder, px, qty, fillId, 0);
        event(projection, type, sellOrder, px, qty, fillId, 0);
    }

    private void fill(final long orderId, final long px, final long qty, final long fillId, final long leaves) {
        event(projection, ExecType.FILL, orderId, px, qty, fillId, leaves);
    }

    // ---- T-0524 (ADR 063, section 4): a matching cluster's output

    @Test
    @DisplayName("T-0524: on a cluster a fill carries its instrument and side, so no command log is read, and each "
            + "trade record is known by its output record's identity")
    void onAClusterAFillCarriesItsInstrumentAndSide() {
        EventId[] current = new EventId[1];
        TradeStatsProjection output = new TradeStatsProjection(codec, 0L, 64, now::get)
                .eventIds(srcSeq -> current[0]);
        current[0] = EventId.ofOutput(0xabcL, 1, 33L, 1);
        output.outputLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(1L).execType(ExecType.FILL.wireValue()).fillPrice(100L).fillQuantity(10L).fillId(F1)
                .attribution(INSTRUMENT, Side.SELL.wireValue(), 0), 5L, sink);
        output.outputLog().onTick(now.get(), sink);

        InMemoryFeedSink.Event record = sink.events(TradeStatsProjection.TRADES).get(0);
        assertThat(record.key()).as("still keyed by instrument").isEqualTo(Integer.toString(INSTRUMENT));
        assertThat(record.record().version()).isEqualTo(4);
        assertThat(record.record().fields()).containsEntry("eventId", "abc:1:33:1")
                .containsEntry("incarnation", "abc")
                .containsEntry("shard", 1L).containsEntry("commandNo", 33L).containsEntry("n", 1L)
                .containsEntry("side", "SELL").containsEntry("instrumentId", (long) INSTRUMENT);
        assertThat(sink.row(TradeStatsProjection.ENTITY, Integer.toString(INSTRUMENT)).orElseThrow().fields())
                .containsEntry("tradeCount", 1L).containsEntry("volume", 10L);
    }

    @Test
    @DisplayName("T-0524 (Codex's review): on a cluster only fills join their order; a bust is recorded from the fill "
            + "history, and other events change nothing")
    void onAClusterOnlyFillsJoin() {
        TradeStatsProjection output = new TradeStatsProjection(codec, 0L, 64, now::get)
                .eventIds(srcSeq -> EventId.ofOutput(1L, 0, srcSeq, 1));
        output.outputLog().onRecord(new MutableMatchingEvent().eventType(EventType.PHASE_CHANGE.wireValue())
                .orderId(INSTRUMENT), 1L, sink);
        output.outputLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(1L).execType(ExecType.PARTIAL_FILL.wireValue()).fillPrice(100L).fillQuantity(4L)
                .leavesQuantity(6L).fillId(F1).attribution(INSTRUMENT, Side.BUY.wireValue(), 0), 2L, sink);
        output.outputLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(1L).execType(ExecType.BUST_CANCEL.wireValue()).fillPrice(100L).fillQuantity(4L)
                .fillId(F1).attribution(INSTRUMENT, Side.BUY.wireValue(), 0), 3L, sink);
        output.outputLog().onTick(now.get(), sink);

        assertThat(sink.events(TradeStatsProjection.TRADES)).extracting(e -> e.record().fields().get("execType"))
                .containsExactly("PARTIAL_FILL", "BUST_CANCEL");
        assertThat(sink.row(TradeStatsProjection.ENTITY, Integer.toString(INSTRUMENT)).orElseThrow().fields())
                .containsEntry("tradeCount", 0L);
    }

    @Test
    @DisplayName("T-0524: a fill sent again after a restart carries the same eventId, which a reader drops")
    void aRepeatCarriesTheSameEventId() {
        EventId id = EventId.ofOutput(0xabcL, 0, 7L, 2);
        TradeStatsProjection first = new TradeStatsProjection(codec, 0L, 64, now::get).eventIds(srcSeq -> id);
        TradeStatsProjection again = new TradeStatsProjection(codec, 0L, 64, now::get).eventIds(srcSeq -> id);
        for (final TradeStatsProjection target : List.of(first, again)) {
            target.outputLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                    .orderId(1L).execType(ExecType.FILL.wireValue()).fillPrice(100L).fillQuantity(10L).fillId(F1)
                    .attribution(INSTRUMENT, Side.BUY.wireValue(), 0), 5L, sink);
        }
        List<InMemoryFeedSink.Event> records = sink.events(TradeStatsProjection.TRADES);
        assertThat(records).hasSize(2);
        assertThat(records.get(0).key()).isEqualTo(records.get(1).key());
        assertThat(records.get(0).record().fields().get("eventId"))
                .isEqualTo(records.get(1).record().fields().get("eventId"));
    }

    @Test
    @DisplayName("T-0524: a parked report keeps its identity across a checkpoint, and a state saved before is read")
    void aParkedReportKeepsItsIdentityAcrossACheckpoint() {
        fill(3, 101, 4, F2, 0); // parked: order 3's command not read yet
        byte[] state = projection.saveState();
        TradeStatsProjection restored = new TradeStatsProjection(codec, 0L, 64, now::get).rfqEventIds(RFQ_IDS);
        restored.restoreState(state);
        command(restored, 3, Side.SELL);

        assertThat(sink.events(TradeStatsProjection.TRADES).get(0).record().fields())
                .containsEntry("eventId", "q:0:1");
    }

    private void event(final TradeStatsProjection target, final ExecType type, final long orderId, final long px,
            final long qty, final long fillId, final long leaves) {
        long index = ++seq;
        target.eventLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                .orderId(orderId).execType(type.wireValue()).fillPrice(px).fillQuantity(qty)
                .leavesQuantity(leaves).fillId(fillId), index, sink);
    }

    /// The trade records emitted so far, as "eventSeqNo side execType fillId px qty instrumentId"; the
    /// eventSeqNo is the report's event-log index (here, `seq`). The record's `px` is a decimal string
    /// (T-0290, version 2); it is shown here in price units.
    private List<String> trades() {
        return sink.events(TradeStatsProjection.TRADES).stream().map(e -> {
            Map<String, Object> r = e.record().fields();
            assertThat(e.key()).isEqualTo(r.get("instrumentId").toString());
            assertThat(e.record().version()).as("T-0524: eventId in place of eventSeqNo").isEqualTo(4);
            assertThat(r).containsEntry("mechanism", "ORDER_BOOK").doesNotContainKey("eventSeqNo");
            assertThat(r.get("px")).isInstanceOf(String.class);
            long px = PriceScale.parse((String) r.get("px"));
            // Off a cluster a record is its queue index: q:0:<index>, with incarnation 0 and count 0.
            String eventId = (String) r.get("eventId");
            assertThat(eventId).startsWith("q:0:");
            assertThat(r).containsEntry("incarnation", "0").containsEntry("shard", 0L).containsEntry("n", 0L)
                    .containsEntry("commandNo", Long.parseLong(eventId.substring(4)));
            return eventId.substring(4) + " " + r.get("side") + " " + r.get("execType") + " "
                    + r.get("fillId") + " " + px + " " + r.get("qty") + " " + r.get("instrumentId");
        }).toList();
    }

    /// A price as the feed writes it: a decimal string (T-0290, row v2).
    private static String px(final long price) {
        return PriceScale.format(price);
    }
}
