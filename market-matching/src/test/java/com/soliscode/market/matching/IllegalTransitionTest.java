/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0244 — a trading-state transition the table does not allow changes nothing, and a
/// scheduled open reaches `CONTINUOUS` by allowed transitions only.
///
/// Before, such a transition left the state store as it was but still switched the matching
/// gate and announced the target state: after the first scheduled close the market traded
/// again at the open while its state store stayed `CLOSED`.
@Tag("unit")
class IllegalTransitionTest {

    private static final int INSTRUMENT = TestVenue.INSTRUMENT;
    private static final long TOKEN = 77L;

    /// The transition table, as F-016 Rule PH-1 gives it (and `InstrumentStateStore` holds it).
    private static final Map<TradingState, Set<TradingState>> TABLE = Map.of(
            TradingState.CLOSED, EnumSet.of(TradingState.PRE_OPEN, TradingState.POST_CLOSE),
            TradingState.PRE_OPEN, EnumSet.of(TradingState.OPENING_AUCTION, TradingState.CONTINUOUS,
                    TradingState.HALTED, TradingState.SUSPENDED),
            TradingState.OPENING_AUCTION, EnumSet.of(TradingState.CONTINUOUS, TradingState.HALTED,
                    TradingState.SUSPENDED),
            TradingState.CONTINUOUS, EnumSet.of(TradingState.INTRADAY_AUCTION, TradingState.PRE_CLOSE,
                    TradingState.CLOSING_AUCTION, TradingState.HALTED, TradingState.SUSPENDED, TradingState.CLOSED),
            TradingState.INTRADAY_AUCTION, EnumSet.of(TradingState.CONTINUOUS, TradingState.HALTED,
                    TradingState.SUSPENDED),
            TradingState.PRE_CLOSE, EnumSet.of(TradingState.CLOSING_AUCTION, TradingState.HALTED,
                    TradingState.SUSPENDED),
            TradingState.CLOSING_AUCTION, EnumSet.of(TradingState.POST_CLOSE, TradingState.CLOSED,
                    TradingState.HALTED, TradingState.SUSPENDED),
            TradingState.POST_CLOSE, EnumSet.of(TradingState.CLOSED),
            TradingState.HALTED, EnumSet.of(TradingState.CONTINUOUS, TradingState.OPENING_AUCTION,
                    TradingState.INTRADAY_AUCTION, TradingState.SUSPENDED),
            TradingState.SUSPENDED, EnumSet.of(TradingState.CONTINUOUS, TradingState.HALTED));

    private static boolean allowed(final TradingState from, final TradingState to) {
        return from == to || TABLE.get(from).contains(to);
    }

    /// Every pair of states: the scheduler and the admin commands can ask for any target from
    /// any state.
    @ParameterizedTest
    @EnumSource(TradingState.class)
    @DisplayName("a transition the table does not allow changes nothing and the current state is announced")
    void aTransitionTheTableDoesNotAllowChangesNothingAndTheCurrentStateIsAnnounced(final TradingState from) {
        for (final TradingState to : TradingState.values()) {
            TestVenue venue = new TestVenue(from, MaxVolumeAuctionStrategy.INSTANCE);
            boolean matchingBefore = venue.engine().isMatchingEnabled();
            long deadlineBefore = venue.processor().stateStore().getAuctionUncrossDeadlineNanos();

            venue.apply(transition(to).stopPrice(TOKEN).price(5_000L));

            List<long[]> announced = phaseChanges(venue);
            if (allowed(from, to)) {
                assertThat(venue.state()).as("%s -> %s is allowed", from, to).isEqualTo(to);
                continue;
            }
            assertThat(venue.state()).as("%s -> %s is not allowed: the state stays", from, to).isEqualTo(from);
            assertThat(venue.engine().isMatchingEnabled()).as("%s -> %s: the matching gate stays", from, to)
                    .isEqualTo(matchingBefore);
            assertThat(venue.processor().stateStore().getAuctionUncrossDeadlineNanos())
                    .as("%s -> %s: the auction deadline stays", from, to).isEqualTo(deadlineBefore);
            assertThat(announced).as("%s -> %s: one announcement, of the state it is in", from, to).hasSize(1);
            assertThat(TradingState.fromWireValue((int) announced.get(0)[2])).isEqualTo(from);
            assertThat(announced.get(0)[6]).as("with the admin token, so the operator is answered").isEqualTo(TOKEN);
        }
    }

    @Test
    @DisplayName("the old half application is gone a closed instrument asked to trade stays shut")
    void theOldHalfApplicationIsGoneAClosedInstrumentAskedToTradeStaysShut() {
        TestVenue venue = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(transition(TradingState.CONTINUOUS));
        venue.apply(order(1L, 0, 100_0000L, 10L));
        venue.apply(order(2L, 1, 100_0000L, 10L));

        assertThat(venue.state()).isEqualTo(TradingState.CLOSED);
        assertThat(venue.engine().isMatchingEnabled()).isFalse();
        assertThat(venue.fills(1L)).as("nothing trades in a closed instrument").isZero();
    }

    // ---- the scheduled open ----

    @Test
    @DisplayName("a scheduled open takes a closed instrument through pre open to continuous")
    void aScheduledOpenTakesAClosedInstrumentThroughPreOpenToContinuous() {
        TestVenue venue = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(scheduledOpen(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isMatchingEnabled()).isTrue();
        assertThat(announcedStates(venue)).containsExactly(TradingState.PRE_OPEN, TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a scheduled open of an instrument already in pre open goes straight to continuous")
    void aScheduledOpenOfAnInstrumentAlreadyInPreOpenGoesStraightToContinuous() {
        // Where the end-of-day run left it.
        TestVenue venue = new TestVenue(TradingState.PRE_OPEN, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(scheduledOpen(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(announcedStates(venue)).containsExactly(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a scheduled opening uncross runs the opening auction from closed or from pre open")
    void aScheduledOpeningUncrossRunsTheOpeningAuctionFromClosedOrFromPreOpen() {
        for (final TradingState night : new TradingState[] {TradingState.CLOSED, TradingState.PRE_OPEN}) {
            TestVenue venue = new TestVenue(TradingState.PRE_OPEN, MaxVolumeAuctionStrategy.INSTANCE);
            // Orders entered before the open, which cross.
            venue.apply(order(1L, 0, 105_0000L, 10L));
            venue.apply(order(2L, 1, 100_0000L, 10L));
            if (night == TradingState.CLOSED) {
                venue.processor().stateStore().force(TradingState.CLOSED, AuctionSubPhase.NONE);
            }

            venue.apply(scheduledOpen(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING));

            assertThat(venue.state()).as("from %s: the uncross ends in continuous trading", night)
                    .isEqualTo(TradingState.CONTINUOUS);
            assertThat(venue.fills(1L)).as("from %s: the opening auction traded", night).isEqualTo(10L);
            assertThat(venue.fills(2L)).isEqualTo(10L);
        }
    }

    @Test
    @DisplayName("a scheduled open of an instrument already trading changes nothing about it")
    void aScheduledOpenOfAnInstrumentAlreadyTradingChangesNothingAboutIt() {
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(scheduledOpen(TradingState.CONTINUOUS, AuctionSubPhase.NONE));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(announcedStates(venue)).as("no detour through PRE_OPEN").containsExactly(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a scheduled opening uncross after the open is refused the instrument keeps trading")
    void aScheduledOpeningUncrossAfterTheOpenIsRefusedTheInstrumentKeepsTrading() {
        // The default schedule opens at 09:30:00 and has its opening uncross at 09:30:30.
        TestVenue venue = new TestVenue(TradingState.CONTINUOUS, MaxVolumeAuctionStrategy.INSTANCE);

        venue.apply(scheduledOpen(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING));

        assertThat(venue.state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(venue.engine().isMatchingEnabled()).isTrue();
        assertThat(announcedStates(venue)).containsExactly(TradingState.CONTINUOUS);
    }

    // ---- the whole day, and what a snapshot records ----

    @Test
    @DisplayName("the scheduled day from closed through the open to closed uses allowed transitions only")
    void theScheduledDayFromClosedThroughTheOpenToClosedUsesAllowedTransitionsOnly() {
        TestVenue venue = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);
        List<TradingState> states = new ArrayList<>();

        // Two days, the first night spent in CLOSED, the second in PRE_OPEN (after end of day).
        for (int day = 0; day < 2; day++) {
            venue.apply(scheduledOpen(TradingState.CONTINUOUS, AuctionSubPhase.NONE));            // open
            states.add(venue.state());
            venue.apply(scheduledOpen(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING)); // 30 s later
            states.add(venue.state());
            venue.apply(transition(TradingState.PRE_CLOSE));                                      // pre-close
            venue.apply(transition(TradingState.CLOSING_AUCTION).displayQuantity(
                    AuctionSubPhase.COLLECTING.wireValue() + 1L));
            states.add(venue.state());
            venue.apply(transition(TradingState.CLOSING_AUCTION).displayQuantity(
                    AuctionSubPhase.UNCROSSING.wireValue() + 1L));                                // closing uncross
            states.add(venue.state());
            venue.apply(transition(TradingState.CLOSED));                                         // post-close end
            states.add(venue.state());
            venue.apply(transition(TradingState.PRE_OPEN));                                       // end of day
            states.add(venue.state());
        }

        List<TradingState> oneDay = List.of(TradingState.CONTINUOUS, TradingState.CONTINUOUS,
                TradingState.CLOSING_AUCTION, TradingState.CLOSED, TradingState.CLOSED, TradingState.PRE_OPEN);
        List<TradingState> twoDays = new ArrayList<>(oneDay);
        twoDays.addAll(oneDay);
        assertThat(states).isEqualTo(twoDays);
    }

    @Test
    @DisplayName("a snapshot taken after the scheduled open records the state the instrument trades in")
    void aSnapshotTakenAfterTheScheduledOpenRecordsTheStateTheInstrumentTradesIn() {
        TestVenue venue = new TestVenue(TradingState.CLOSED, MaxVolumeAuctionStrategy.INSTANCE);
        venue.apply(scheduledOpen(TradingState.CONTINUOUS, AuctionSubPhase.NONE));
        venue.apply(order(1L, 0, 99_0000L, 10L));

        SnapshotBuffer out = SnapshotBuffer.forWriting().reset(true);
        venue.processor().stateStore().writeSnapshot(out);
        InstrumentStateStore restored = new InstrumentStateStore(INSTRUMENT, TradingState.CLOSED);
        byte[] bytes = out.toByteArray();
        restored.restoreSnapshot(SnapshotBuffer.forReading(bytes, 0, bytes.length));

        assertThat(restored.getState()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(restored.getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
    }

    // ---- helpers ----

    private static List<long[]> phaseChanges(final TestVenue venue) {
        return venue.events.stream().filter(e -> e[0] == EventType.PHASE_CHANGE.wireValue()).toList();
    }

    private static List<TradingState> announcedStates(final TestVenue venue) {
        return phaseChanges(venue).stream().map(e -> TradingState.fromWireValue((int) e[2])).toList();
    }

    private static MutableMatchingCommand transition(final TradingState state) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(INSTRUMENT).quantity(state.wireValue())
                .displayQuantity(AuctionSubPhase.NONE.wireValue() + 1L);
    }

    /// A transition as the trading scheduler sends it at the open: marked to go through
    /// `PRE_OPEN` if the instrument is still `CLOSED`.
    private static MutableMatchingCommand scheduledOpen(final TradingState state, final AuctionSubPhase subPhase) {
        return transition(state).displayQuantity(subPhase.wireValue() + 1L)
                .minQuantity(ScheduleReconcile.VIA_PRE_OPEN);
    }

    private static MutableMatchingCommand order(final long orderId, final int side, final long price,
            final long qty) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(INSTRUMENT).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(qty).accountId((int) orderId).firmId((int) orderId);
    }
}
