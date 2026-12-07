/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/// T-0606 (ADR 064, section 1): every fill carries its own order's `ClOrdID`, `ExecInst` flags and firm, and the
/// time it was made in epoch nanoseconds, for the aggressor and the resting order alike, on every path that makes
/// one: a plain order, a replace (in place and by resting again), a triggered stop, an all-or-none order the
/// engine re-evaluates, and an auction. A snapshot carries what the fills need.
@Tag("unit")
class FillCarriesItsOrderTest {

    private static final int BUY = 0;
    private static final int SELL = 1;
    /// 2020-01-01 in epoch nanoseconds: a stamp after it is epoch time, not `System.nanoTime()`.
    private static final long EPOCH_2020_NS = 1_577_836_800_000_000_000L;

    /// One fill as recorded: order, ClOrdID, firm, flags, time.
    private record Fill(long orderId, String clOrdId, int firm, int flags, long timeNs) {
    }

    @Test
    @DisplayName("both legs of a continuous fill carry their own order's ClOrdID, flags, firm and an epoch time")
    void bothLegsCarryTheirOwnOrder() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1, SELL, 100, 10).clOrdId("REST-1").firmId(7).execInstFlags(ExecInstFlags.DNR));
        venue.apply(order(2, BUY, 100, 4).clOrdId("AGG-2").firmId(9));

        List<Fill> fills = fills(venue);
        assertThat(fills).containsExactly(
                new Fill(2, "AGG-2", 9, 0, fills.get(0).timeNs()),
                new Fill(1, "REST-1", 7, ExecInstFlags.DNR, fills.get(1).timeNs()));
        assertThat(fills).allSatisfy(f -> assertThat(f.timeNs()).isGreaterThan(EPOCH_2020_NS));
    }

    @Test
    @DisplayName("after a replace, in place or resting again, the order's fills carry the replace's ClOrdID")
    void aReplaceSetsTheClOrdIdOfLaterFills() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1, SELL, 100, 10).clOrdId("A").firmId(7));
        venue.apply(order(2, SELL, 101, 10).clOrdId("B").firmId(7));
        venue.apply(replace(1, 100, 8).clOrdId("A2").firmId(7)); // in place: quantity down, same price
        venue.apply(replace(2, 102, 10).clOrdId("B2").firmId(7).execInstFlags(ExecInstFlags.DNI)); // rests again

        venue.apply(order(3, BUY, 102, 18).clOrdId("C").firmId(9));

        assertThat(fills(venue)).extracting(Fill::orderId, Fill::clOrdId, Fill::flags).containsExactly(
                tuple(3L, "C", 0),
                tuple(1L, "A2", 0),
                tuple(3L, "C", 0),
                tuple(2L, "B2", ExecInstFlags.DNI));
    }

    @Test
    @DisplayName("a triggered stop's fills carry the ClOrdID it was entered with, not the engine's synthetic one")
    void aTriggeredStopKeepsItsClOrdId() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1, SELL, 100, 1).clOrdId("S1").firmId(7));
        venue.apply(order(2, SELL, 101, 5).clOrdId("S2").firmId(7));
        venue.apply(MatchingCommandFixtures.stopBuy(3, 100, 5).instrumentId(TestVenue.INSTRUMENT).sessionId(1)
                .clOrdId("STOP-3").firmId(8));

        venue.apply(order(4, BUY, 100, 1).clOrdId("T4").firmId(9)); // trades at 100: the stop triggers

        assertThat(fills(venue)).filteredOn(f -> f.orderId() == 3).isNotEmpty()
                .allSatisfy(f -> assertThat(f.clOrdId()).isEqualTo("STOP-3"))
                .allSatisfy(f -> assertThat(f.firm()).isEqualTo(8));
        assertThat(fills(venue)).filteredOn(f -> f.orderId() == 2)
                .allSatisfy(f -> assertThat(f.clOrdId()).isEqualTo("S2"));
    }

    @Test
    @DisplayName("an all-or-none order the engine re-evaluates carries its ClOrdID and AON flag")
    void anAllOrNoneOrderKeepsItsClOrdIdAndFlags() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1, BUY, 100, 10).clOrdId("AON-1").firmId(7).execInstFlags(ExecInstFlags.AON));
        venue.apply(order(2, SELL, 100, 4).clOrdId("S2").firmId(9)); // not enough: the AON order waits
        venue.apply(order(3, SELL, 100, 6).clOrdId("S3").firmId(9)); // now enough: it is re-evaluated

        assertThat(fills(venue)).filteredOn(f -> f.orderId() == 1).isNotEmpty()
                .allSatisfy(f -> assertThat(f.clOrdId()).isEqualTo("AON-1"))
                .allSatisfy(f -> assertThat(f.flags()).isEqualTo(ExecInstFlags.AON));
    }

    @Test
    @DisplayName("an auction's fills carry each order's ClOrdID, firm and an epoch time")
    void anAuctionsFillsCarryTheirOrders() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING));
        venue.apply(order(1, BUY, 105, 10).clOrdId("B1").firmId(7));
        venue.apply(order(2, SELL, 100, 10).clOrdId("S2").firmId(9));

        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING));

        List<Fill> fills = fills(venue);
        assertThat(fills).extracting(Fill::orderId, Fill::clOrdId, Fill::firm).containsExactly(
                tuple(1L, "B1", 7),
                tuple(2L, "S2", 9));
        assertThat(fills).allSatisfy(f -> assertThat(f.timeNs()).isGreaterThan(EPOCH_2020_NS));
    }

    @Test
    @DisplayName("a snapshot carries a resting order's ClOrdID and flags, so its fills after a restore carry them")
    void aSnapshotCarriesTheClOrdId() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1, SELL, 100, 10).clOrdId("REST-1").firmId(7).execInstFlags(ExecInstFlags.DNR));
        OrderManager orders = venue.processor().orderManager;
        SnapshotBuffer out = SnapshotBuffer.forWriting();
        orders.writeSnapshot(out);
        byte[] bytes = out.toByteArray();

        OrderState restored = readFirstState(bytes, venue);

        assertThat(new String(restored.clOrdIdBytes(), 0, restored.clOrdIdLength(),
                StandardCharsets.US_ASCII)).isEqualTo("REST-1");
        assertThat(restored.execInstFlags()).isEqualTo(ExecInstFlags.DNR);
    }

    private static OrderState readFirstState(final byte[] bytes, final TestVenue venue) {
        OrderStatePool pool = new OrderStatePool(4);
        StopList stops = new StopList(64, 4, new StopEntryPool(4), new ArrayDequePool<>(4, 4), 8);
        OrderManager copy = new OrderManager(4, pool, stops);
        copy.restoreSnapshot(SnapshotBuffer.forReading(bytes, 0, bytes.length), venue.engine().orderEntryPool());
        OrderState state = copy.getState(1L);
        assertThat(state).isNotNull();
        return state;
    }

    private static List<Fill> fills(final TestVenue venue) {
        List<Fill> fills = new ArrayList<>();
        for (int i = 0; i < venue.events.size(); i++) {
            long[] e = venue.events.get(i);
            boolean fill = e[2] == ExecType.FILL.wireValue() || e[2] == ExecType.PARTIAL_FILL.wireValue();
            if (e[0] == 1 && fill) {
                fills.add(new Fill(e[1], venue.clOrdIds.get(i), (int) e[12], (int) e[13], venue.times.get(i)));
            }
        }
        return fills;
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(orderId).side(side)
                .orderType(OrderType.LIMIT.wireValue()).price(price).quantity(qty).accountId(1);
    }

    private static MutableMatchingCommand replace(final long orderId, final long price, final long qty) {
        return MatchingCommandFixtures.cancelReplace(orderId, price, qty).instrumentId(TestVenue.INSTRUMENT)
                .sessionId(1).side(SELL).orderType(OrderType.LIMIT.wireValue()).accountId(1);
    }

    private static MutableMatchingCommand transition(final TradingState state, final AuctionSubPhase phase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(TestVenue.INSTRUMENT).quantity(state.wireValue())
                .displayQuantity(phase.wireValue() + 1L);
    }
}
