/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.AuctionStrategy;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0242 (ADR-040) — reconciling an instrument's trading state to its schedule at start-up.
@Tag("unit")
class ScheduleReconcileTest {

    private static final int INSTRUMENT = TestVenue.INSTRUMENT;

    @ParameterizedTest
    @EnumSource(value = TradingState.class, names = {"HALTED", "SUSPENDED"}, mode = EnumSource.Mode.EXCLUDE)
    @DisplayName("an instrument left in any scheduled state is put into the state the schedule gives")
    void anInstrumentLeftInAnyScheduledStateIsPutIntoTheStateTheScheduleGives(final TradingState left) {
        for (final TradingState scheduled : new TradingState[] {TradingState.CLOSED, TradingState.CONTINUOUS}) {
            TestVenue venue = new TestVenue(left, MaxVolumeAuctionStrategy.INSTANCE);

            venue.apply(reconcile(scheduled, AuctionSubPhase.NONE, 0L));

            // T-0238: PRE_OPEN, where the end-of-day run leaves an instrument, stands for CLOSED.
            boolean alreadyThere = left == scheduled
                    || (left == TradingState.PRE_OPEN && scheduled == TradingState.CLOSED);
            assertThat(venue.state()).as("left %s, scheduled %s", left, scheduled)
                    .isEqualTo(alreadyThere ? left : scheduled);
            assertThat(venue.engine().isMatchingEnabled()).isEqualTo(scheduled == TradingState.CONTINUOUS);
            assertThat(phaseChanges(venue)).as("announced once, unless it was already there")
                    .isEqualTo(alreadyThere ? List.of() : List.of(scheduled));
        }
    }

    @Test
    @DisplayName("the state is reached even where the usual transitions do not lead there")
    void theStateIsReachedEvenWhereTheUsualTransitionsDoNotLeadThere() {
        // CLOSED leads only to PRE_OPEN and POST_CLOSE: an ordinary transition to CONTINUOUS is
        // not taken by the state store. The reconciliation is.
        TestVenue ordinary = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);
        ordinary.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE));
        assertThat(ordinary.state()).isEqualTo(TradingState.CLOSED);

        TestVenue reconciled = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);
        reconciled.apply(reconcile(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));
        assertThat(reconciled.state()).isEqualTo(TradingState.CONTINUOUS);
    }

    @ParameterizedTest
    @EnumSource(value = TradingState.class, names = {"HALTED", "SUSPENDED"})
    @DisplayName("an instrument an operator stopped stays stopped")
    void anInstrumentAnOperatorStoppedStaysStopped(final TradingState stopped) {
        for (final TradingState scheduled : new TradingState[] {TradingState.CLOSED, TradingState.CONTINUOUS}) {
            TestVenue venue = new TestVenue(stopped, MaxVolumeAuctionStrategy.INSTANCE);

            venue.apply(reconcile(scheduled, AuctionSubPhase.NONE, 0L));

            assertThat(venue.state()).isEqualTo(stopped);
            assertThat(venue.engine().isMatchingEnabled()).isFalse();
            assertThat(phaseChanges(venue)).isEmpty();
        }
    }

    @Test
    @DisplayName("an instrument inside its closing auction window is put into the call with the new deadline")
    void anInstrumentInsideItsClosingAuctionWindowIsPutIntoTheCallWithTheNewDeadline() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(reconcile(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 5_000L));

        InstrumentStateStore store = venue.processor().stateStore();
        assertThat(store.getState()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(store.getSubPhase()).isEqualTo(AuctionSubPhase.COLLECTING);
        assertThat(store.getAuctionUncrossDeadlineNanos()).isEqualTo(5_000L);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
        assertThat(phaseChanges(venue)).containsExactly(TradingState.CLOSING_AUCTION);

        // Recovered in the call already: only the deadline, a `nanoTime` of this process, changes.
        venue.apply(reconcile(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 9_000L));

        assertThat(store.getAuctionUncrossDeadlineNanos()).isEqualTo(9_000L);
        assertThat(phaseChanges(venue)).as("nothing more is announced").hasSize(1);
    }

    @Test
    @DisplayName("matching is not switched on over a crossed book the book is uncrossed first")
    void matchingIsNotSwitchedOnOverACrossedBookTheBookIsUncrossedFirst() {
        // Orders that cross rest while the instrument is closed to matching.
        TestVenue venue = new TestVenue(TradingState.PRE_OPEN, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(order(1L, 0, 105_0000L, 10L));
        venue.apply(order(2L, 1, 100_0000L, 10L));
        assertThat(venue.engine().isCrossed()).isTrue();

        venue.apply(reconcile(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isCrossed()).isFalse();
        assertThat(venue.fills(1L)).isEqualTo(10L);
        assertThat(venue.fills(2L)).isEqualTo(10L);
    }

    @Test
    @DisplayName("an ordinary transition is not a reconciliation")
    void anOrdinaryTransitionIsNotAReconciliation() {
        // Without the marker a transition to the state the instrument is in is announced, as before.
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(phaseChanges(venue)).containsExactly(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a replay of the same commands reaches the same state")
    void aReplayOfTheSameCommandsReachesTheSameState() {
        List<MutableMatchingCommand> commands = List.of(
                order(1L, 0, 99_0000L, 10L),
                reconcile(TradingState.CLOSED, AuctionSubPhase.NONE, 0L),
                reconcile(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L),
                order(2L, 1, 99_0000L, 4L));
        TestVenue first = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        TestVenue second = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        commands.forEach(first::apply);
        commands.forEach(second::apply);

        assertThat(second.canonical()).isEqualTo(first.canonical());
        assertThat(second.eventStrings()).isEqualTo(first.eventStrings());
        assertThat(first.fills(2L)).as("it trades after the reconciled open").isEqualTo(4L);
    }

    @Test
    @DisplayName("a schedule that arrives while an auction uncrosses changes nothing")
    void aScheduleThatArrivesWhileAnAuctionUncrossesChangesNothing() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.processor().stateStore().transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.UNCROSSING);

        venue.apply(reconcile(TradingState.CLOSED, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(venue.processor().stateStore().getSubPhase()).isEqualTo(AuctionSubPhase.UNCROSSING);
        assertThat(phaseChanges(venue)).isEmpty();
    }

    @Test
    @DisplayName("a schedule giving the state the instrument is in changes nothing and keeps a call's deadline")
    void aScheduleGivingTheStateTheInstrumentIsInChangesNothingAndKeepsACallsDeadline() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(reconcile(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));
        assertThat(phaseChanges(venue)).isEmpty();

        venue.apply(reconcile(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 5_000L));
        venue.apply(reconcile(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING, 0L));

        assertThat(venue.processor().stateStore().getAuctionUncrossDeadlineNanos())
                .as("no new deadline given").isEqualTo(5_000L);
        assertThat(phaseChanges(venue)).containsExactly(TradingState.CLOSING_AUCTION);
    }

    @Test
    @DisplayName("an instrument whose crossed book cannot be uncrossed is not put into continuous")
    void anInstrumentWhoseCrossedBookCannotBeUncrossedIsNotPutIntoContinuous() {
        AuctionStrategy noUncross = (bids, asks, referencePrice) -> new MutableAuctionResult();
        TestVenue venue = new TestVenue(TradingState.PRE_OPEN, noUncross);
        venue.apply(order(1L, 0, 101_0000L, 10));
        venue.apply(order(2L, 1, 100_0000L, 10));

        venue.apply(reconcile(TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L));

        assertThat(venue.state()).isEqualTo(TradingState.PRE_OPEN);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
        assertThat(phaseChanges(venue)).isEmpty();
    }

    private static List<TradingState> phaseChanges(final TestVenue venue) {
        return venue.events.stream().filter(e -> e[0] == EventType.PHASE_CHANGE.wireValue())
                .map(e -> TradingState.fromWireValue((int) e[2])).toList();
    }

    private static MutableMatchingCommand reconcile(final TradingState state, final AuctionSubPhase subPhase,
            final long deadlineNanos) {
        return transition(state, subPhase).price(deadlineNanos).minQuantity(ScheduleReconcile.MARKER);
    }

    private static MutableMatchingCommand transition(final TradingState state, final AuctionSubPhase subPhase) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT).quantity(state.wireValue()).displayQuantity(subPhase.wireValue() + 1L);
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(INSTRUMENT).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(qty).accountId((int) orderId).firmId((int) orderId);
    }
}
