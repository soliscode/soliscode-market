package com.soliscode.market.api;

import java.util.Arrays;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TradingStateAndAdminEnumTest {

    // ------------------------------------------------------------------
    // TradingState
    // ------------------------------------------------------------------

    @Test
    void matchingActive_isTrueOnlyFor_continuousAndPostClose() {
        assertThat(TradingState.CONTINUOUS.matchingActive()).isTrue();
        assertThat(TradingState.POST_CLOSE.matchingActive()).isTrue();

        assertThat(TradingState.CLOSED.matchingActive()).isFalse();
        assertThat(TradingState.PRE_OPEN.matchingActive()).isFalse();
        assertThat(TradingState.OPENING_AUCTION.matchingActive()).isFalse();
        assertThat(TradingState.INTRADAY_AUCTION.matchingActive()).isFalse();
        assertThat(TradingState.PRE_CLOSE.matchingActive()).isFalse();
        assertThat(TradingState.CLOSING_AUCTION.matchingActive()).isFalse();
        assertThat(TradingState.HALTED.matchingActive()).isFalse();
        assertThat(TradingState.SUSPENDED.matchingActive()).isFalse();
    }

    @Test
    void acceptsLimitOrders_isFalseFor_closedHaltedSuspended() {
        assertThat(TradingState.CLOSED.acceptsLimitOrders()).isFalse();
        assertThat(TradingState.HALTED.acceptsLimitOrders()).isFalse();
        assertThat(TradingState.SUSPENDED.acceptsLimitOrders()).isFalse();

        assertThat(TradingState.CONTINUOUS.acceptsLimitOrders()).isTrue();
        assertThat(TradingState.PRE_OPEN.acceptsLimitOrders()).isTrue();
        assertThat(TradingState.OPENING_AUCTION.acceptsLimitOrders()).isTrue();
        assertThat(TradingState.INTRADAY_AUCTION.acceptsLimitOrders()).isTrue();
        assertThat(TradingState.PRE_CLOSE.acceptsLimitOrders()).isTrue();
        assertThat(TradingState.CLOSING_AUCTION.acceptsLimitOrders()).isTrue();
        assertThat(TradingState.POST_CLOSE.acceptsLimitOrders()).isTrue();
    }

    @Test
    void bookFrozen_isTrueOnlyFor_haltedAndSuspended() {
        assertThat(TradingState.HALTED.bookFrozen()).isTrue();
        assertThat(TradingState.SUSPENDED.bookFrozen()).isTrue();

        assertThat(TradingState.CLOSED.bookFrozen()).isFalse();
        assertThat(TradingState.CONTINUOUS.bookFrozen()).isFalse();
        assertThat(TradingState.PRE_OPEN.bookFrozen()).isFalse();
        assertThat(TradingState.POST_CLOSE.bookFrozen()).isFalse();
    }

    @Test
    void tradingState_wireValue_roundTripsAllConstants() {
        for (TradingState s : TradingState.values()) {
            assertThat(TradingState.fromWireValue(s.wireValue()))
                    .as("round-trip %s", s)
                    .isEqualTo(s);
        }
    }

    @Test
    void tradingState_wireValues_areDistinctAndContiguous() {
        long distinct = Arrays.stream(TradingState.values())
                .mapToInt(TradingState::wireValue)
                .distinct()
                .count();
        assertThat(distinct).isEqualTo(TradingState.values().length);
        assertThat(TradingState.CLOSED.wireValue()).isZero();
        assertThat(TradingState.SUSPENDED.wireValue()).isEqualTo(9);
    }

    @Test
    void tradingState_fromWireValue_outOfRange_isNull() {
        assertThat(TradingState.fromWireValue(-1)).isNull();
        assertThat(TradingState.fromWireValue(10)).isNull();
    }

    // ------------------------------------------------------------------
    // AuctionSubPhase
    // ------------------------------------------------------------------

    @Test
    void auctionSubPhase_wireValue_roundTripsAllConstants() {
        for (AuctionSubPhase p : AuctionSubPhase.values()) {
            assertThat(AuctionSubPhase.fromWireValue(p.wireValue()))
                    .as("round-trip %s", p)
                    .isEqualTo(p);
        }
    }

    @Test
    void auctionSubPhase_fromWireValue_outOfRange_isNull() {
        assertThat(AuctionSubPhase.fromWireValue(-1)).isNull();
        assertThat(AuctionSubPhase.fromWireValue(3)).isNull();
    }

    // ------------------------------------------------------------------
    // AdminCommandType
    // ------------------------------------------------------------------

    @Test
    void adminCommandType_wireValues_areDistinct() {
        long distinctWireValues = Arrays.stream(AdminCommandType.values())
                .mapToInt(AdminCommandType::wireValue)
                .distinct()
                .count();
        assertThat(distinctWireValues).isEqualTo(AdminCommandType.values().length);
    }

    @Test
    void adminCommandType_haltInstrument_isSequenced_and_stateMutating_notKillSwitch() {
        AdminCommandType t = AdminCommandType.HALT_INSTRUMENT;
        assertThat(t.wireValue()).isEqualTo(1);
        assertThat(t.isSequenced()).isTrue();
        assertThat(t.isStateMutating()).isTrue();
        assertThat(t.isKillSwitch()).isFalse();
        assertThat(t.isRateLimited()).isTrue(); // same as isStateMutating
    }

    @Test
    void adminCommandType_killSwitchSession_isKillSwitch() {
        AdminCommandType t = AdminCommandType.KILL_SWITCH_SESSION;
        assertThat(t.wireValue()).isEqualTo(7);
        assertThat(t.isKillSwitch()).isTrue();
        assertThat(t.isSequenced()).isTrue();
        assertThat(t.isStateMutating()).isTrue();
    }

    @Test
    void adminCommandType_queryInstrumentState_isReadOnly() {
        AdminCommandType t = AdminCommandType.QUERY_INSTRUMENT_STATE;
        assertThat(t.wireValue()).isEqualTo(20);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isFalse();
        assertThat(t.isKillSwitch()).isFalse();
    }

    @Test
    void adminCommandType_suspendParticipant_isNotSequenced_butStateMutating() {
        AdminCommandType t = AdminCommandType.SUSPEND_PARTICIPANT;
        assertThat(t.wireValue()).isEqualTo(10);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isTrue();
    }

    @Test
    void adminCommandType_updateConfigTyped_wireValue() {
        assertThat(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()).isEqualTo(41);
        assertThat(AdminCommandType.RESET_CONFIG_TYPED.wireValue()).isEqualTo(42);
    }

    @Test
    void adminCommandType_createInstrument_isNotSequenced() {
        AdminCommandType t = AdminCommandType.CREATE_INSTRUMENT;
        assertThat(t.wireValue()).isEqualTo(60);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isTrue();
    }

    // ------------------------------------------------------------------
    // AdminResponseStatus
    // ------------------------------------------------------------------

    @Test
    void adminResponseStatus_wireValues_areDistinct() {
        long distinct = Arrays.stream(AdminResponseStatus.values())
                .mapToInt(AdminResponseStatus::wireValue)
                .distinct()
                .count();
        assertThat(distinct).isEqualTo(AdminResponseStatus.values().length);
    }

    @Test
    void adminResponseStatus_ok_isZero() {
        assertThat(AdminResponseStatus.OK.wireValue()).isZero();
    }

    @Test
    void adminResponseStatus_allConstants_haveUniqueWireValues() {
        assertThat(AdminResponseStatus.ERROR.wireValue()).isEqualTo(1);
        assertThat(AdminResponseStatus.INVALID_STATE.wireValue()).isEqualTo(2);
        assertThat(AdminResponseStatus.NOT_FOUND.wireValue()).isEqualTo(3);
        assertThat(AdminResponseStatus.TIMEOUT.wireValue()).isEqualTo(4);
        assertThat(AdminResponseStatus.NOT_LEADER.wireValue()).isEqualTo(5);
        assertThat(AdminResponseStatus.UNAUTHORIZED.wireValue()).isEqualTo(6);
        assertThat(AdminResponseStatus.BAD_REQUEST.wireValue()).isEqualTo(7);
        assertThat(AdminResponseStatus.RATE_LIMITED.wireValue()).isEqualTo(8);
    }
}
