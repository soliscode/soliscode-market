/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0250 (Feature 016 Rule PH-9) — the schedule never moves an instrument that is halted or
/// suspended, and an operator's resume puts it into the state the schedule gives for the moment.
@Tag("unit")
class ScheduleHoldsAHaltTest {

    private static final int INSTRUMENT = TestVenue.INSTRUMENT;
    private static final long TOKEN = 77L;

    /// Every move the schedule makes, as the trading scheduler and the end-of-day run send it.
    static Stream<Arguments> everyBoundaryFromEveryStop() {
        Object[][] boundaries = {
            {"open", TradingState.CONTINUOUS, AuctionSubPhase.NONE, ScheduleReconcile.VIA_PRE_OPEN},
            {"opening uncross", TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING,
                ScheduleReconcile.VIA_PRE_OPEN},
            {"intraday auction", TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING,
                ScheduleReconcile.SCHEDULED},
            {"pre-close", TradingState.PRE_CLOSE, AuctionSubPhase.NONE, ScheduleReconcile.SCHEDULED},
            {"closing auction call", TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING,
                ScheduleReconcile.SCHEDULED},
            {"closing uncross", TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING,
                ScheduleReconcile.SCHEDULED},
            {"post-close end", TradingState.CLOSED, AuctionSubPhase.NONE, ScheduleReconcile.SCHEDULED},
            {"end of day", TradingState.PRE_OPEN, AuctionSubPhase.NONE, ScheduleReconcile.SCHEDULED},
        };
        return Stream.of(TradingState.HALTED, TradingState.SUSPENDED).flatMap(stop -> Stream.of(boundaries)
                .map(b -> Arguments.of(stop, b[0], b[1], b[2], b[3])));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("everyBoundaryFromEveryStop")
    @DisplayName("a boundary does not move a stopped instrument")
    void aBoundaryDoesNotMoveAStoppedInstrument(final TradingState stop, final String boundary,
            final TradingState target, final AuctionSubPhase subPhase, final long marker) {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1L, 0, 100_0000L, 10L));
        venue.apply(transition(stop, AuctionSubPhase.NONE, 0L));
        int before = venue.events.size();

        venue.apply(transition(target, subPhase, marker).price(5_000L));

        assertThat(venue.state()).as(boundary).isEqualTo(stop);
        assertThat(venue.processor().stateStore().getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
        assertThat(venue.execTypes(1L)).as("the resting order is untouched").hasSize(1);
        // The state it stays in is announced, once; the end of the trading day says so.
        List<long[]> announced = venue.events.subList(before, venue.events.size()).stream()
                .filter(e -> e[0] == EventType.PHASE_CHANGE.wireValue()).toList();
        assertThat(announced).hasSize(1);
        assertThat(TradingState.fromWireValue((int) announced.get(0)[2])).isEqualTo(stop);
        assertThat(announced.get(0)[7]).as("trading day ended")
                .isEqualTo(target == TradingState.CLOSED ? MatchingEvent.PHASE_CHANGE_TRADING_DAY_ENDED : 0L);
    }

    @Test
    @DisplayName("a boundary still moves an instrument that is not stopped")
    void aBoundaryStillMovesAnInstrumentThatIsNotStopped() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(transition(TradingState.PRE_CLOSE, AuctionSubPhase.NONE, ScheduleReconcile.SCHEDULED));
        venue.apply(transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, ScheduleReconcile.SCHEDULED)
                .price(5_000L));

        assertThat(venue.state()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(venue.processor().stateStore().getAuctionUncrossDeadlineNanos()).isEqualTo(5_000L);
        assertThat(phaseChanges(venue)).allSatisfy(e -> assertThat(e[7]).isZero());
    }

    @Test
    @DisplayName("an ordinary transition still lifts a halt")
    void anOrdinaryTransitionStillLiftsAHalt() {
        // An unmarked transition is an operator's (or a test's): the table decides, as before.
        TestVenue venue = new TestVenue(TradingState.HALTED, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a resume inside trading hours goes to continuous trading")
    void aResumeInsideTradingHoursGoesToContinuousTrading() {
        TestVenue venue = new TestVenue(TradingState.HALTED, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(resume(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isMatchingEnabled()).isTrue();
        assertThat(phaseChanges(venue)).singleElement().satisfies(e -> {
            assertThat(TradingState.fromWireValue((int) e[2])).isEqualTo(TradingState.CONTINUOUS);
            assertThat(e[6]).as("the operator's token").isEqualTo(TOKEN);
        });
    }

    @Test
    @DisplayName("a resume in the closing window goes into the closing auction call with its deadline")
    void aResumeInTheClosingWindowGoesIntoTheClosingAuctionCallWithItsDeadline() {
        // HALTED -> CLOSING_AUCTION is not in the transition table: a resume reaches it even so.
        TestVenue venue = new TestVenue(TradingState.SUSPENDED, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(resume(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 9_000L));

        InstrumentStateStore store = venue.processor().stateStore();
        assertThat(store.getState()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(store.getSubPhase()).isEqualTo(AuctionSubPhase.COLLECTING);
        assertThat(store.getAuctionUncrossDeadlineNanos()).isEqualTo(9_000L);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
    }

    @Test
    @DisplayName("a resume outside trading hours closes the instrument")
    void aResumeOutsideTradingHoursClosesTheInstrument() {
        // HALTED -> CLOSED is not in the transition table either.
        TestVenue venue = new TestVenue(TradingState.HALTED, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(resume(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.CLOSED);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
        // And the next scheduled open takes it through PRE_OPEN.
        venue.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE, ScheduleReconcile.VIA_PRE_OPEN));
        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a resume over a crossed book uncrosses it first")
    void aResumeOverACrossedBookUncrossesItFirst() {
        // Orders that cross rest while the instrument is halted (a halt taken during a call).
        TestVenue venue = new TestVenue(TradingState.PRE_OPEN, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1L, 0, 105_0000L, 10L));
        venue.apply(order(2L, 1, 100_0000L, 10L));
        venue.apply(transition(TradingState.HALTED, AuctionSubPhase.NONE, 0L));
        assertThat(venue.engine().isCrossed()).isTrue();

        venue.apply(resume(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isCrossed()).isFalse();
        assertThat(venue.fills(1L)).isEqualTo(10L);
    }

    @Test
    @DisplayName("a resume of an instrument that is not stopped is an ordinary transition")
    void aResumeOfAnInstrumentThatIsNotStoppedIsAnOrdinaryTransition() {
        TestVenue venue = new TestVenue(TradingState.PRE_OPEN, MaxVolumeAuctionStrategy.INSTANCE);

        // PRE_OPEN -> CLOSED is not in the table: refused, as an unmarked transition would be.
        venue.apply(resume(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.PRE_OPEN);
    }

    @Test
    @DisplayName("a replay of the same commands reaches the same state")
    void aReplayOfTheSameCommandsReachesTheSameState() {
        List<MutableMatchingCommand> commands = List.of(
                order(1L, 0, 99_0000L, 10L),
                transition(TradingState.HALTED, AuctionSubPhase.NONE, 0L),
                transition(TradingState.CLOSED, AuctionSubPhase.NONE, ScheduleReconcile.SCHEDULED),
                transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE, ScheduleReconcile.VIA_PRE_OPEN),
                resume(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L),
                order(2L, 1, 99_0000L, 4L));
        TestVenue first = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        TestVenue second = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        commands.forEach(first::apply);
        commands.forEach(second::apply);

        assertThat(second.canonical()).isEqualTo(first.canonical());
        assertThat(second.eventStrings()).isEqualTo(first.eventStrings());
        assertThat(first.fills(2L)).as("it trades once resumed").isEqualTo(4L);
    }

    private static List<long[]> phaseChanges(final TestVenue venue) {
        return venue.events.stream().filter(e -> e[0] == EventType.PHASE_CHANGE.wireValue()).toList();
    }

    private static MutableMatchingCommand resume(final TradingState state, final AuctionSubPhase subPhase,
            final long deadlineNanos) {
        return transition(state, subPhase, ScheduleReconcile.RESUME).price(deadlineNanos).stopPrice(TOKEN);
    }

    private static MutableMatchingCommand transition(final TradingState state, final AuctionSubPhase subPhase,
            final long marker) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT).quantity(state.wireValue()).displayQuantity(subPhase.wireValue() + 1L)
                .minQuantity(marker);
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(INSTRUMENT).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(qty).accountId((int) orderId).firmId((int) orderId);
    }
}
