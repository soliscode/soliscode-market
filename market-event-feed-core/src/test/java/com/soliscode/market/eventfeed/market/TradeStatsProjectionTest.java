package com.soliscode.market.eventfeed.market;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.Side;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.CommandLogRecords;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0191 — the conflated `trade-stats` table: golden values across fills, busts and corrections.
class TradeStatsProjectionTest {

    private static final int INSTRUMENT = 7;
    private static final long F1 = 5L << 20 | 1L;
    private static final long F2 = 9L << 20 | 1L;

    private final SbeCodec codec = new SbeCodec();
    private final AtomicLong now = new AtomicLong(1_000L);
    private final InMemoryFeedSink sink = new InMemoryFeedSink();
    private final TradeStatsProjection projection = new TradeStatsProjection(codec, 0L, 64, now::get);
    private long seq;

    @Test
    void fills_busts_andCorrections_giveTheGoldenValues() {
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
    void auctionFills_withoutAFillId_areCountedOnce_onTheBuySide() {
        order(1, Side.BUY);
        order(2, Side.SELL);

        trade(1, 2, 50, 6, 0L, 0);

        assertThat(row()).containsEntry("tradeCount", 1L).containsEntry("volume", 6L).containsEntry("vwap", px(50L));
    }

    @Test
    void aFillReadBeforeItsOrdersCommand_isAppliedWhenTheCommandIsRead() {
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
    void aRefusedCancelOrReplace_isNotTheEndOfTheOrder_norATradeRecord() {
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
    void aBustOfAFillOlderThanTheHistory_isSkipped() {
        TradeStatsProjection small = new TradeStatsProjection(codec, 0L, 2, now::get);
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
    void everyReport_isATradeRecord_withItsSideAndEventSeqNo() {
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
    void aBustOfAFillOlderThanTheHistory_isStillRecorded_withoutInstrumentOrSide() {
        event(projection, ExecType.BUST_CANCEL, 42, 100, 1, F1, 0);

        assertThat(trades()).containsExactly("1 BUY BUST_CANCEL " + F1 + " 100 1 0");
    }

    @Test
    void anEventLogReset_clearsTheTable() {
        order(1, Side.BUY);
        order(2, Side.SELL);
        trade(1, 2, 100, 10, F1, 0);

        projection.eventLog().onSourceReset(OpenResult.COLD_START, sink);

        assertThat(sink.rows(TradeStatsProjection.ENTITY)).isEmpty();
    }

    @Test
    void rowsAreConflatedPerInterval() {
        TradeStatsProjection conflated = new TradeStatsProjection(codec, 250L, 64, now::get);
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
    void savingAndRestoringTheState_atAnyPoint_givesTheUninterruptedResult() {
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

    /// Runs the steps, saving and restoring into a fresh projection after `cut` steps (-1: never).
    private Map<String, Object> run(final List<Consumer<TradeStatsProjection>> steps, final int cut) {
        InMemoryFeedSink out = new InMemoryFeedSink();
        TradeStatsProjection target = new TradeStatsProjection(codec, 0L, 64, now::get);
        for (int i = 0; i < steps.size(); i++) {
            if (i == cut) {
                byte[] state = target.saveState();
                target = new TradeStatsProjection(codec, 0L, 64, now::get);
                target.restoreState(state);
            }
            steps.get(i).accept(target);
        }
        target.eventLog().onTick(now.get(), out);
        Map<String, Object> row = new java.util.TreeMap<>(
                out.row(TradeStatsProjection.ENTITY, Integer.toString(INSTRUMENT)).orElseThrow().fields());
        row.remove("srcSeq");
        return row;
    }

    // ------------------------------------------------------------------

    private Map<String, Object> row() {
        projection.eventLog().onTick(now.get(), sink);
        return sink.row(TradeStatsProjection.ENTITY, Integer.toString(INSTRUMENT)).orElseThrow().fields();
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
            assertThat(r.get("px")).isInstanceOf(String.class);
            long px = PriceScale.parse((String) r.get("px"));
            return r.get("eventSeqNo") + " " + r.get("side") + " " + r.get("execType") + " "
                    + r.get("fillId") + " " + px + " " + r.get("qty") + " " + r.get("instrumentId");
        }).toList();
    }

    /// A price as the feed writes it: a decimal string (T-0290, row v2).
    private static String px(final long price) {
        return PriceScale.format(price);
    }
}
