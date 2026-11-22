/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayDeque;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0229 — an auction fill is a trade like any other: it updates the order's state, keeps a
/// partly filled order's place in the queue, and is reported with the order's true open and
/// cumulative quantity.
///
/// Before T-0229 an uncross changed only the book: a fully filled order stayed open in the
/// order manager and could still be cancelled, every auction fill was reported as a complete
/// fill, a partly filled order went to the back of its level, and filled entries never
/// returned to the pool.
@Tag("unit")
class AuctionFillBookkeepingTest {

    private static final int BUY = 0;
    private static final int SELL = 1;
    private static final long P105 = 105_0000L;
    private static final long P100 = 100_0000L;

    private TestVenue venue;

    @BeforeEach
    void anAuctionCall() {
        venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING));
    }

    @Test
    @DisplayName("a fully filled order is no longer open and a cancel is refused")
    void aFullyFilledOrderIsNoLongerOpenAndACancelIsRefused() {
        venue.apply(order(1, BUY, P105, 10));
        venue.apply(order(2, SELL, P100, 10));

        uncross();

        assertThat(lastEvent(1)).as("bid: fill, leaves 0, cum 10").containsExactly(fill(ExecType.FILL, 10, 0, 10));
        assertThat(lastEvent(2)).containsExactly(fill(ExecType.FILL, 10, 0, 10));
        assertThat(venue.processor().orderManager.getState(1)).isNull();
        assertThat(venue.processor().orderManager.getState(2)).isNull();
        assertThat(venue.processor().orderManager.liveOrderCount()).isZero();
        assertThat(venue.engine().bids().isEmpty()).isTrue();

        venue.events.clear();
        venue.apply(cancel(1));

        assertThat(venue.execTypes(1)).as("a refusal, not a cancellation of a filled order")
                .containsExactly(ExecType.REJECTED.wireValue());
        assertThat(venue.reasons(1)).containsExactly(RefusalReason.ORDER_NOT_OPEN.wireValue());
    }

    @Test
    @DisplayName("a partly filled order is reported partly filled stays open and its remainder can be cancelled")
    void aPartlyFilledOrderIsReportedPartlyFilledStaysOpenAndItsRemainderCanBeCancelled() {
        venue.apply(order(1, BUY, P105, 10));
        venue.apply(order(2, SELL, P100, 4));

        uncross();

        assertThat(lastEvent(1)).containsExactly(fill(ExecType.PARTIAL_FILL, 4, 6, 4));
        assertThat(lastEvent(2)).containsExactly(fill(ExecType.FILL, 4, 0, 4));
        OrderState bid = venue.processor().orderManager.getState(1);
        assertThat(bid).isNotNull();
        assertThat(bid.leavesQty()).isEqualTo(6);
        assertThat(bid.cumQty()).isEqualTo(4);
        assertThat(venue.engine().bids().findById(1).quantity()).isEqualTo(6);

        venue.events.clear();
        venue.apply(cancel(1));

        assertThat(venue.execTypes(1)).containsExactly(ExecType.CANCELLED.wireValue());
        assertThat(venue.engine().bids().isEmpty()).isTrue();
        assertThat(venue.processor().orderManager.liveOrderCount()).isZero();
    }

    @Test
    @DisplayName("an order filled by two counterparties reports running quantities")
    void anOrderFilledByTwoCounterpartiesReportsRunningQuantities() {
        venue.apply(order(1, BUY, P105, 10));
        venue.apply(order(2, SELL, P100, 4));
        venue.apply(order(3, SELL, P100, 6));

        uncross();

        List<long[]> bidFills = venue.eventsOf(1).stream()
                .filter(e -> e[2] != ExecType.NEW.wireValue()).map(AuctionFillBookkeepingTest::fillFields).toList();
        assertThat(bidFills).containsExactly(
                fill(ExecType.PARTIAL_FILL, 4, 6, 4), fill(ExecType.FILL, 6, 0, 10));
        assertThat(venue.processor().orderManager.liveOrderCount()).isZero();
    }

    @Test
    @DisplayName("a part auction fill then a continuous fill completes the order")
    void aPartAuctionFillThenAContinuousFillCompletesTheOrder() {
        venue.apply(order(1, BUY, P105, 10));
        venue.apply(order(2, SELL, P100, 4));
        uncross();
        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);

        venue.apply(order(3, SELL, P105, 6));

        assertThat(venue.fills(1)).as("4 in the auction, 6 in continuous trading").isEqualTo(10);
        assertThat(venue.fills(3)).isEqualTo(6);
        assertThat(venue.processor().orderManager.getState(1)).isNull();
        assertThat(venue.processor().orderManager.liveOrderCount()).isZero();
    }

    @Test
    @DisplayName("a partly filled order keeps its place ahead of later orders at its price")
    void aPartlyFilledOrderKeepsItsPlaceAheadOfLaterOrdersAtItsPrice() {
        venue.apply(order(1, BUY, P105, 10));
        venue.apply(order(2, BUY, P105, 10));
        venue.apply(order(3, BUY, P105, 10));
        venue.apply(order(4, SELL, P100, 15));

        uncross();

        ArrayDeque<OrderEntry> level = venue.engine().bids().levels().valueAt(0);
        assertThat(level.stream().map(OrderEntry::orderId).toList()).as("time priority at the level")
                .containsExactly(2L, 3L);
        assertThat(level.peekFirst().quantity()).isEqualTo(5);
        assertThat(lastEvent(2)).containsExactly(fill(ExecType.PARTIAL_FILL, 5, 5, 5));
        assertThat(venue.execTypes(3)).as("order 3 did not trade").containsExactly(ExecType.NEW.wireValue());
    }

    @Test
    @DisplayName("filled entries return to the pool")
    void filledEntriesReturnToThePool() {
        int before = venue.engine().orderEntryPool().available();
        venue.apply(order(1, BUY, P105, 10));
        venue.apply(order(2, SELL, P100, 10));
        assertThat(venue.engine().orderEntryPool().available()).isEqualTo(before - 2);

        uncross();

        assertThat(venue.engine().orderEntryPool().available()).isEqualTo(before);
    }

    /// An iceberg rests as it does in continuous matching, and a fill of part of what it has in
    /// the book leaves the rest there: partly filled, still open, same place in the queue.
    @Test
    @DisplayName("an iceberg filled in part stays open with what it has left in the book")
    void anIcebergFilledInPartStaysOpenWithWhatItHasLeftInTheBook() {
        venue.apply(MatchingCommandFixtures.icebergLimitBuy(1, P105, 30, 10));
        venue.apply(order(2, SELL, P100, 10));
        long restingBefore = venue.engine().bids().findById(1).quantity();

        uncross();

        OrderState iceberg = venue.processor().orderManager.getState(1);
        assertThat(iceberg).as("still open").isNotNull();
        assertThat(iceberg.cumQty()).isEqualTo(10);
        assertThat(iceberg.leavesQty()).isEqualTo(restingBefore - 10);
        assertThat(venue.engine().bids().findById(1).quantity()).isEqualTo(restingBefore - 10);
        assertThat(lastEvent(1)).containsExactly(fill(ExecType.PARTIAL_FILL, 10, restingBefore - 10, 10));
    }

    /// An iceberg whose book entry is filled in full is refilled from its hidden quantity. (The
    /// auction strategy counts only an iceberg's displayed quantity towards the volume, so one
    /// uncross does not empty the entry; the fill is applied directly here.)
    @Test
    @DisplayName("an iceberg whose entry is filled in full is refilled from its hidden quantity")
    void anIcebergWhoseEntryIsFilledInFullIsRefilledFromItsHiddenQuantity() {
        venue.apply(MatchingCommandFixtures.icebergLimitBuy(1, P105, 30, 10));
        OrderManager orders = venue.processor().orderManager;
        OrderState iceberg = orders.getState(1);
        long resting = venue.engine().bids().findById(1).quantity();
        long hiddenBefore = iceberg.hiddenQty();
        long clip = Math.min(iceberg.displayQty(), hiddenBefore);

        long leaves = orders.applyAuctionFill(1, resting, venue.engine().bids(), venue.engine().orderEntryPool(),
                System.nanoTime());

        assertThat(leaves).as("the next clip is what is open in the book").isEqualTo(clip);
        assertThat(orders.getState(1)).as("still open").isSameAs(iceberg);
        assertThat(venue.engine().bids().findById(1).quantity()).isEqualTo(clip);
        assertThat(iceberg.hiddenQty()).isEqualTo(hiddenBefore - clip);
        assertThat(orders.lastAuctionFillCumQty()).isEqualTo(resting);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private void uncross() {
        venue.apply(transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING));
    }

    /// The last event of an order as `{execType, fillQty, leaves, cum}`, in a one-element list.
    private List<long[]> lastEvent(final long orderId) {
        List<long[]> events = venue.eventsOf(orderId);
        return List.of(fillFields(events.get(events.size() - 1)));
    }

    private static long[] fillFields(final long[] event) {
        return new long[] {event[2], event[4], event[6], event[7]};
    }

    private static long[] fill(final ExecType type, final long qty, final long leaves, final long cum) {
        return new long[] {type.wireValue(), qty, leaves, cum};
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(orderId).side(side)
                .orderType(OrderType.LIMIT.wireValue()).price(price).quantity(qty)
                .accountId((int) orderId).firmId((int) orderId);
    }

    private static MutableMatchingCommand cancel(final long orderId) {
        return new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue()).sessionId(1)
                .instrumentId(TestVenue.INSTRUMENT).orderId(orderId);
    }

    private static MutableMatchingCommand transition(final TradingState state, final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(TestVenue.INSTRUMENT).quantity(state.wireValue())
                .displayQuantity(subPhase.wireValue() + 1L);
    }
}
