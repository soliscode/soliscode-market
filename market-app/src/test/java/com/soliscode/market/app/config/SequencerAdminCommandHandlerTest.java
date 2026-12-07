/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.KillSwitchScope;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0190 — admin commands that change matching state are sequenced as matching commands.
@Tag("unit")
class SequencerAdminCommandHandlerTest {

    private final CapturingTransport matching = new CapturingTransport();
    private final SessionTradingStateCache cache = new SessionTradingStateCache();
    private final SequencerAdminCommandHandler handler = new SequencerAdminCommandHandler(
            new AdminCommandProcessor(MatchingInstruments.of(), null, 0, null), cache, List.of(1, 2), matching);

    @Test
    @DisplayName("halt is sequenced as a state transition and mirrored to the session cache")
    void haltIsSequencedAsAStateTransitionAndMirroredToTheSessionCache() {
        AdminResponse response = handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(2));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        MatchingCommand sent = matching.only();
        assertThat(sent.commandType()).isEqualTo(CommandType.STATE_TRANSITION.wireValue());
        assertThat(sent.instrumentId()).isEqualTo(2);
        assertThat(sent.quantity()).isEqualTo(TradingState.HALTED.wireValue());
        assertThat(cache.getState(2)).isEqualTo(TradingState.HALTED);
        assertThat(cache.getState(1)).isNotEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("transition for all instruments mirrors every configured instrument")
    void transitionForAllInstrumentsMirrorsEveryConfiguredInstrument() {
        handler.handle(command(AdminCommandType.SUSPEND_INSTRUMENT).withInstrumentId(-1));

        assertThat(matching.only().instrumentId()).isEqualTo(-1);
        assertThat(cache.getState(1)).isEqualTo(TradingState.SUSPENDED);
        assertThat(cache.getState(2)).isEqualTo(TradingState.SUSPENDED);
    }

    @Test
    @DisplayName("T-0523: on a cluster a kill switch and a change of every instrument go through the venue sender")
    void onAClusterVenueCommandsGoThroughTheVenueSender() {
        List<MatchingCommand> viaSender = new ArrayList<>();
        VenueCommandSender sender = VenueCommandSender.cluster(2, new VenueCommandSender.Shards() {
            @Override
            public int count() {
                return 1;
            }

            @Override
            public int offer(final int shard, final MatchingCommand command) {
                viaSender.add(command);
                return com.soliscode.market.cluster.ClusterSessionTransport.OFFERED;
            }
        });
        try {
            sender.takeUp(0L, List.of());
            handler.setVenueCommands(sender);
            handler.handle(command(AdminCommandType.KILL_SWITCH_ACCOUNT).withAccountId(9));
            handler.handle(command(AdminCommandType.SUSPEND_INSTRUMENT).withInstrumentId(-1));
            handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(2));
            assertThat(viaSender).extracting(MatchingCommand::commandType).containsExactly(
                    CommandType.KILL_SWITCH_ACCOUNT.wireValue(), CommandType.STATE_TRANSITION.wireValue());
            assertThat(viaSender).allSatisfy(c -> assertThat(c.orderId()).as("a venue id").isPositive());
            assertThat(matching.only().instrumentId()).as("one instrument's change as before").isEqualTo(2);

            handler.setVenueCommands(VenueCommandSender.direct(matching, 1L));
            handler.handle(command(AdminCommandType.KILL_SWITCH_ACCOUNT).withAccountId(9));
            assertThat(viaSender).as("off a cluster, the transport").hasSize(2);
        } finally {
            sender.stop();
        }
    }

    @Test
    @DisplayName("kill switch is sequenced with its target")
    void killSwitchIsSequencedWithItsTarget() {
        handler.handle(command(AdminCommandType.KILL_SWITCH_ACCOUNT).withAccountId(9));

        MatchingCommand sent = matching.only();
        assertThat(sent.commandType()).isEqualTo(CommandType.KILL_SWITCH_ACCOUNT.wireValue());
        assertThat(sent.accountId()).isEqualTo(9);
    }

    @Test
    @DisplayName("unblock is sequenced as a release with scope and target")
    void unblockIsSequencedAsAReleaseWithScopeAndTarget() {
        handler.handle(command(AdminCommandType.UNBLOCK_TARGET)
                .withParameter(KillSwitchScope.SESSION.wireValue()).withSessionId(4));

        MatchingCommand sent = matching.only();
        assertThat(sent.commandType()).isEqualTo(CommandType.KILL_SWITCH_RELEASE.wireValue());
        assertThat(sent.quantity()).isEqualTo(KillSwitchScope.SESSION.wireValue());
        assertThat(sent.sessionId()).isEqualTo(4);
    }

    @Test
    @DisplayName("unblock without scope is rejected and nothing is sequenced")
    void unblockWithoutScopeIsRejectedAndNothingIsSequenced() {
        AdminResponse response = handler.handle(command(AdminCommandType.UNBLOCK_TARGET));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.BAD_REQUEST.wireValue());
        assertThat(matching.sent).isEmpty();
    }

    @Test
    @DisplayName("full matching queue is an error and the cache is not changed")
    void fullMatchingQueueIsAnErrorAndTheCacheIsNotChanged() {
        matching.accept = false;

        AdminResponse response = handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(1));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(cache.getState(1)).isNotEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("transitions carry increasing tokens")
    void transitionsCarryIncreasingTokens() {
        handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(1));
        handler.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        assertThat(matching.sent.get(0).stopPrice()).isPositive();
        assertThat(matching.sent.get(1).stopPrice()).isGreaterThan(matching.sent.get(0).stopPrice());
    }

    @Test
    @DisplayName("with a phase change feed the handler waits for its phase change instead of writing the cache")
    void withAPhaseChangeFeedTheHandlerWaitsForItsPhaseChangeInsteadOfWritingTheCache() {
        cache.attachPhaseChangeFeed();
        AtomicInteger writes = new AtomicInteger();
        cache.addTransitionListener((id, state, reason, nanos) -> writes.incrementAndGet());
        // The matching layer + poller: apply the transition's PHASE_CHANGE and record its token.
        matching.onSend = sent -> {
            cache.updateFromPhaseChange(sent.instrumentId(), TradingState.HALTED,
                    AuctionSubPhase.NONE, 0L, 0L);
            cache.recordTransitionToken(sent.instrumentId(), sent.stopPrice());
        };

        handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(1));

        assertThat(cache.getState(1)).isEqualTo(TradingState.HALTED);
        assertThat(writes).as("only the PHASE_CHANGE wrote the cache").hasValue(1);
    }

    /// T-0244: the matching layer refuses a transition the table does not allow and announces,
    /// under the transition's token, the state the instrument stays in. The operator is told.
    @Test
    @DisplayName("a transition the matching layer refuses is answered invalid state and the cache keeps the real state")
    void aTransitionTheMatchingLayerRefusesIsAnsweredInvalidStateAndTheCacheKeepsTheRealState() {
        cache.attachPhaseChangeFeed();
        cache.updateFromPhaseChange(1, TradingState.CLOSED, AuctionSubPhase.NONE, 0L, 0L);
        // The matching layer: a halt of a closed instrument is not allowed; it re-announces CLOSED.
        matching.onSend = sent -> {
            cache.updateFromPhaseChange(sent.instrumentId(), TradingState.CLOSED, AuctionSubPhase.NONE, 0L, 0L);
            cache.recordTransitionToken(sent.instrumentId(), sent.stopPrice());
        };

        AdminResponse response = handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(1));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.INVALID_STATE.wireValue());
        assertThat(response.payload()).isEqualTo("not moved to HALTED: instrument 1 stays CLOSED");
        assertThat(cache.getState(1)).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("a transition for all instruments refused for some names them")
    void aTransitionForAllInstrumentsRefusedForSomeNamesThem() {
        cache.attachPhaseChangeFeed();
        cache.updateFromPhaseChange(2, TradingState.CLOSED, AuctionSubPhase.NONE, 0L, 0L);
        // Instrument 1 is halted; instrument 2, closed, is not.
        matching.onSend = sent -> {
            cache.updateFromPhaseChange(1, TradingState.HALTED, AuctionSubPhase.NONE, 0L, 0L);
            cache.recordTransitionToken(1, sent.stopPrice());
            cache.updateFromPhaseChange(2, TradingState.CLOSED, AuctionSubPhase.NONE, 0L, 0L);
            cache.recordTransitionToken(2, sent.stopPrice());
        };

        AdminResponse response = handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(-1));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.INVALID_STATE.wireValue());
        assertThat(response.payload()).isEqualTo("not moved to HALTED: instrument 2 stays CLOSED");
        assertThat(cache.getState(1)).isEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("with a phase change feed that never answers the cache is written after the timeout")
    void withAPhaseChangeFeedThatNeverAnswersTheCacheIsWrittenAfterTheTimeout() {
        cache.attachPhaseChangeFeed();
        SequencerAdminCommandHandler quick = new SequencerAdminCommandHandler(
                new AdminCommandProcessor(MatchingInstruments.of(), null, 0, null), cache, List.of(1, 2), matching,
                Duration.ofMillis(20));

        quick.handle(command(AdminCommandType.SUSPEND_INSTRUMENT).withInstrumentId(-1));

        assertThat(cache.getState(1)).isEqualTo(TradingState.SUSPENDED);
        assertThat(cache.getState(2)).isEqualTo(TradingState.SUSPENDED);
    }

    // ---------------------------------------------------------------------------------------------
    // T-0250 (Feature 016 Rule PH-9): a resume goes to the state the schedule gives for the moment.
    // The default schedule, in UTC: open 09:30, pre-close 15:55, closing uncross 16:00.
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a resume inside trading hours goes to continuous trading as before")
    void aResumeInsideTradingHoursGoesToContinuousTradingAsBefore() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T12:00:00Z");
        cache.setState(1, TradingState.HALTED);

        scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        MatchingCommand sent = matching.only();
        assertThat(sent.quantity()).isEqualTo(TradingState.CONTINUOUS.wireValue());
        assertThat(sent.minQuantity()).as("an ordinary transition").isZero();
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a resume in the closing window goes into the closing auction call")
    void aResumeInTheClosingWindowGoesIntoTheClosingAuctionCall() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T15:57:00Z");
        cache.setState(1, TradingState.HALTED);

        scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        MatchingCommand sent = matching.only();
        assertThat(sent.quantity()).isEqualTo(TradingState.CLOSING_AUCTION.wireValue());
        assertThat(sent.displayQuantity()).isEqualTo(AuctionSubPhase.COLLECTING.wireValue() + 1L);
        assertThat(sent.price()).as("the closing uncross deadline").isPositive();
        assertThat(sent.minQuantity()).as("ScheduleReconcile.RESUME").isEqualTo(4L);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CLOSING_AUCTION);
    }

    @Test
    @DisplayName("a resume outside trading hours closes the instrument and so does an unsuspend")
    void aResumeOutsideTradingHoursClosesTheInstrumentAndSoDoesAnUnsuspend() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T18:00:00Z");
        cache.setState(1, TradingState.HALTED);
        cache.setState(2, TradingState.SUSPENDED);

        scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));
        scheduled.handle(command(AdminCommandType.UNSUSPEND_INSTRUMENT).withInstrumentId(2));

        assertThat(matching.sent).hasSize(2).allSatisfy(sent -> {
            assertThat(sent.quantity()).isEqualTo(TradingState.CLOSED.wireValue());
            assertThat(sent.minQuantity()).isEqualTo(4L);
        });
        assertThat(cache.getState(1)).isEqualTo(TradingState.CLOSED);
        assertThat(cache.getState(2)).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("a resume via an auction outside trading hours closes the instrument inside them runs the auction")
    void aResumeViaAnAuctionOutsideTradingHoursClosesTheInstrumentInsideThemRunsTheAuction() {
        SequencerAdminCommandHandler late = scheduledAt("2026-01-05T18:00:00Z");
        cache.setState(1, TradingState.HALTED);
        late.handle(command(AdminCommandType.RESUME_INSTRUMENT_AUCTION).withInstrumentId(1));
        assertThat(matching.only().quantity()).isEqualTo(TradingState.CLOSED.wireValue());

        matching.sent.clear();
        SequencerAdminCommandHandler inSession = scheduledAt("2026-01-05T12:00:00Z");
        cache.setState(1, TradingState.HALTED);
        inSession.handle(command(AdminCommandType.RESUME_INSTRUMENT_AUCTION).withInstrumentId(1));
        assertThat(matching.only().quantity()).isEqualTo(TradingState.OPENING_AUCTION.wireValue());
        assertThat(matching.only().minQuantity()).isZero();
    }

    @Test
    @DisplayName("a resume of an instrument that is not stopped is as before whatever the time")
    void aResumeOfAnInstrumentThatIsNotStoppedIsAsBeforeWhateverTheTime() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T18:00:00Z");
        cache.setState(1, TradingState.CONTINUOUS);

        scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        assertThat(matching.only().quantity()).isEqualTo(TradingState.CONTINUOUS.wireValue());
        assertThat(matching.only().minQuantity()).isZero();
    }

    @Test
    @DisplayName("a resume of every instrument is sent for each with its own target")
    void aResumeOfEveryInstrumentIsSentForEachWithItsOwnTarget() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T18:00:00Z");
        cache.setState(1, TradingState.HALTED);
        cache.setState(2, TradingState.PRE_OPEN);

        scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(-1));

        assertThat(matching.sent).extracting(MatchingCommand::instrumentId).containsExactly(1, 2);
        assertThat(matching.sent.get(0).quantity()).isEqualTo(TradingState.CLOSED.wireValue());
        assertThat(matching.sent.get(1).quantity()).isEqualTo(TradingState.CONTINUOUS.wireValue());
        assertThat(matching.sent.get(0).stopPrice()).isEqualTo(matching.sent.get(1).stopPrice());
    }

    @Test
    @DisplayName("a resume the matching layer refuses is answered invalid state")
    void aResumeTheMatchingLayerRefusesIsAnsweredInvalidState() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T12:00:00Z");
        cache.attachPhaseChangeFeed();
        cache.updateFromPhaseChange(1, TradingState.HALTED, AuctionSubPhase.NONE, 0L, 0L);
        // The book cannot be uncrossed: the matching layer announces HALTED again.
        matching.onSend = sent -> {
            cache.updateFromPhaseChange(1, TradingState.HALTED, AuctionSubPhase.NONE, 0L, 0L);
            cache.recordTransitionToken(1, sent.stopPrice());
        };

        AdminResponse response = scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.INVALID_STATE.wireValue());
        assertThat(response.payload()).isEqualTo("not resumed: instrument 1 stays HALTED");
    }

    @Test
    @DisplayName("a resume the matching queue does not take is an error and the cache is not changed")
    void aResumeTheMatchingQueueDoesNotTakeIsAnErrorAndTheCacheIsNotChanged() {
        SequencerAdminCommandHandler scheduled = scheduledAt("2026-01-05T12:00:00Z");
        cache.setState(1, TradingState.HALTED);
        matching.accept = false;

        AdminResponse response = scheduled.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(response.payload()).isEqualTo("Matching inbound queue full");
        assertThat(cache.getState(1)).isEqualTo(TradingState.HALTED);
    }

    private SequencerAdminCommandHandler scheduledAt(final String instant) {
        SequencerAdminCommandHandler scheduled = new SequencerAdminCommandHandler(
                new AdminCommandProcessor(MatchingInstruments.of(), null, 0, null), cache, List.of(1, 2), matching);
        scheduled.setSchedule(new TradingSessions(instrumentId -> Schedule.equityDefaults(), ZoneOffset.UTC,
                () -> TradingCalendar.WEEKDAYS), VenueClock.of(Clock.fixed(Instant.parse(instant), ZoneOffset.UTC)));
        return scheduled;
    }

    private static SimpleAdminCommand command(final AdminCommandType type) {
        return new SimpleAdminCommand().withCommandType(type.wireValue()).withCorrelationId(1L);
    }

    private static final class CapturingTransport implements Transport<MatchingCommand, MatchingEvent> {
        private final List<MatchingCommand> sent = new ArrayList<>();
        private boolean accept = true;
        private Consumer<MatchingCommand> onSend = command -> { };

        @Override
        public boolean send(final MatchingCommand command) {
            if (accept) {
                sent.add(command);
                onSend.accept(command);
            }
            return accept;
        }

        MatchingCommand only() {
            assertThat(sent).hasSize(1);
            return sent.get(0);
        }

        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
