package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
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
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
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
    void halt_isSequencedAsAStateTransition_andMirroredToTheSessionCache() {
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
    void transitionForAllInstruments_mirrorsEveryConfiguredInstrument() {
        handler.handle(command(AdminCommandType.SUSPEND_INSTRUMENT).withInstrumentId(-1));

        assertThat(matching.only().instrumentId()).isEqualTo(-1);
        assertThat(cache.getState(1)).isEqualTo(TradingState.SUSPENDED);
        assertThat(cache.getState(2)).isEqualTo(TradingState.SUSPENDED);
    }

    @Test
    void killSwitch_isSequencedWithItsTarget() {
        handler.handle(command(AdminCommandType.KILL_SWITCH_ACCOUNT).withAccountId(9));

        MatchingCommand sent = matching.only();
        assertThat(sent.commandType()).isEqualTo(CommandType.KILL_SWITCH_ACCOUNT.wireValue());
        assertThat(sent.accountId()).isEqualTo(9);
    }

    @Test
    void unblock_isSequencedAsARelease_withScopeAndTarget() {
        handler.handle(command(AdminCommandType.UNBLOCK_TARGET)
                .withParameter(KillSwitchScope.SESSION.wireValue()).withSessionId(4));

        MatchingCommand sent = matching.only();
        assertThat(sent.commandType()).isEqualTo(CommandType.KILL_SWITCH_RELEASE.wireValue());
        assertThat(sent.quantity()).isEqualTo(KillSwitchScope.SESSION.wireValue());
        assertThat(sent.sessionId()).isEqualTo(4);
    }

    @Test
    void unblockWithoutScope_isRejected_andNothingIsSequenced() {
        AdminResponse response = handler.handle(command(AdminCommandType.UNBLOCK_TARGET));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.BAD_REQUEST.wireValue());
        assertThat(matching.sent).isEmpty();
    }

    @Test
    void fullMatchingQueue_isAnError_andTheCacheIsNotChanged() {
        matching.accept = false;

        AdminResponse response = handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(1));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(cache.getState(1)).isNotEqualTo(TradingState.HALTED);
    }

    @Test
    void transitions_carryIncreasingTokens() {
        handler.handle(command(AdminCommandType.HALT_INSTRUMENT).withInstrumentId(1));
        handler.handle(command(AdminCommandType.RESUME_INSTRUMENT).withInstrumentId(1));

        assertThat(matching.sent.get(0).stopPrice()).isPositive();
        assertThat(matching.sent.get(1).stopPrice()).isGreaterThan(matching.sent.get(0).stopPrice());
    }

    @Test
    void withAPhaseChangeFeed_theHandlerWaitsForItsPhaseChange_insteadOfWritingTheCache() {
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
    void aTransitionTheMatchingLayerRefuses_isAnsweredInvalidState_andTheCacheKeepsTheRealState() {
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
    void aTransitionForAllInstruments_refusedForSome_namesThem() {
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
    void withAPhaseChangeFeed_thatNeverAnswers_theCacheIsWrittenAfterTheTimeout() {
        cache.attachPhaseChangeFeed();
        SequencerAdminCommandHandler quick = new SequencerAdminCommandHandler(
                new AdminCommandProcessor(MatchingInstruments.of(), null, 0, null), cache, List.of(1, 2), matching,
                Duration.ofMillis(20));

        quick.handle(command(AdminCommandType.SUSPEND_INSTRUMENT).withInstrumentId(-1));

        assertThat(cache.getState(1)).isEqualTo(TradingState.SUSPENDED);
        assertThat(cache.getState(2)).isEqualTo(TradingState.SUSPENDED);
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
