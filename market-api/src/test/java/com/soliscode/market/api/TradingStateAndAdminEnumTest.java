/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class TradingStateAndAdminEnumTest {

    // ------------------------------------------------------------------
    // TradingState
    // ------------------------------------------------------------------

    @Test
    @DisplayName("matching active is true only for continuous and post close")
    void matchingActiveIsTrueOnlyForContinuousAndPostClose() {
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
    @DisplayName("accepts limit orders is false for closed halted suspended")
    void acceptsLimitOrdersIsFalseForClosedHaltedSuspended() {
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
    @DisplayName("book frozen is true only for halted and suspended")
    void bookFrozenIsTrueOnlyForHaltedAndSuspended() {
        assertThat(TradingState.HALTED.bookFrozen()).isTrue();
        assertThat(TradingState.SUSPENDED.bookFrozen()).isTrue();

        assertThat(TradingState.CLOSED.bookFrozen()).isFalse();
        assertThat(TradingState.CONTINUOUS.bookFrozen()).isFalse();
        assertThat(TradingState.PRE_OPEN.bookFrozen()).isFalse();
        assertThat(TradingState.POST_CLOSE.bookFrozen()).isFalse();
    }

    @Test
    @DisplayName("trading state wire value round trips all constants")
    void tradingStateWireValueRoundTripsAllConstants() {
        for (final TradingState s : TradingState.values()) {
            assertThat(TradingState.fromWireValue(s.wireValue()))
                    .as("round-trip %s", s)
                    .isEqualTo(s);
        }
    }

    @Test
    @DisplayName("trading state wire values are distinct and contiguous")
    void tradingStateWireValuesAreDistinctAndContiguous() {
        long distinct = Arrays.stream(TradingState.values())
                .mapToInt(TradingState::wireValue)
                .distinct()
                .count();
        assertThat(distinct).isEqualTo(TradingState.values().length);
        assertThat(TradingState.CLOSED.wireValue()).isZero();
        assertThat(TradingState.SUSPENDED.wireValue()).isEqualTo(9);
    }

    @Test
    @DisplayName("trading state from wire value out of range is null")
    void tradingStateFromWireValueOutOfRangeIsNull() {
        assertThat(TradingState.fromWireValue(-1)).isNull();
        assertThat(TradingState.fromWireValue(10)).isNull();
    }

    // ------------------------------------------------------------------
    // AuctionSubPhase
    // ------------------------------------------------------------------

    @Test
    @DisplayName("auction sub phase wire value round trips all constants")
    void auctionSubPhaseWireValueRoundTripsAllConstants() {
        for (final AuctionSubPhase p : AuctionSubPhase.values()) {
            assertThat(AuctionSubPhase.fromWireValue(p.wireValue()))
                    .as("round-trip %s", p)
                    .isEqualTo(p);
        }
    }

    @Test
    @DisplayName("auction sub phase from wire value out of range is null")
    void auctionSubPhaseFromWireValueOutOfRangeIsNull() {
        assertThat(AuctionSubPhase.fromWireValue(-1)).isNull();
        assertThat(AuctionSubPhase.fromWireValue(3)).isNull();
    }

    // ------------------------------------------------------------------
    // AdminCommandType
    // ------------------------------------------------------------------

    @Test
    @DisplayName("admin command type wire values are distinct")
    void adminCommandTypeWireValuesAreDistinct() {
        long distinctWireValues = Arrays.stream(AdminCommandType.values())
                .mapToInt(AdminCommandType::wireValue)
                .distinct()
                .count();
        assertThat(distinctWireValues).isEqualTo(AdminCommandType.values().length);
    }

    @Test
    @DisplayName("admin command type halt instrument is sequenced and state mutating not kill switch")
    void adminCommandTypeHaltInstrumentIsSequencedAndStateMutatingNotKillSwitch() {
        AdminCommandType t = AdminCommandType.HALT_INSTRUMENT;
        assertThat(t.wireValue()).isEqualTo(1);
        assertThat(t.isSequenced()).isTrue();
        assertThat(t.isStateMutating()).isTrue();
        assertThat(t.isKillSwitch()).isFalse();
        assertThat(t.isRateLimited()).isTrue(); // same as isStateMutating
    }

    @Test
    @DisplayName("admin command type kill switch session is kill switch")
    void adminCommandTypeKillSwitchSessionIsKillSwitch() {
        AdminCommandType t = AdminCommandType.KILL_SWITCH_SESSION;
        assertThat(t.wireValue()).isEqualTo(7);
        assertThat(t.isKillSwitch()).isTrue();
        assertThat(t.isSequenced()).isTrue();
        assertThat(t.isStateMutating()).isTrue();
    }

    @Test
    @DisplayName("admin command type query instrument state is read only")
    void adminCommandTypeQueryInstrumentStateIsReadOnly() {
        AdminCommandType t = AdminCommandType.QUERY_INSTRUMENT_STATE;
        assertThat(t.wireValue()).isEqualTo(20);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isFalse();
        assertThat(t.isKillSwitch()).isFalse();
    }

    @Test
    @DisplayName("admin command type suspend participant is not sequenced but state mutating")
    void adminCommandTypeSuspendParticipantIsNotSequencedButStateMutating() {
        AdminCommandType t = AdminCommandType.SUSPEND_PARTICIPANT;
        assertThat(t.wireValue()).isEqualTo(10);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isTrue();
    }

    @Test
    @DisplayName("admin command type update config typed wire value")
    void adminCommandTypeUpdateConfigTypedWireValue() {
        assertThat(AdminCommandType.UPDATE_CONFIG_TYPED.wireValue()).isEqualTo(41);
        assertThat(AdminCommandType.RESET_CONFIG_TYPED.wireValue()).isEqualTo(42);
    }

    @Test
    @DisplayName("admin command type create instrument is not sequenced")
    void adminCommandTypeCreateInstrumentIsNotSequenced() {
        AdminCommandType t = AdminCommandType.CREATE_INSTRUMENT;
        assertThat(t.wireValue()).isEqualTo(60);
        assertThat(t.isSequenced()).isFalse();
        assertThat(t.isStateMutating()).isTrue();
    }

    // ------------------------------------------------------------------
    // AdminResponseStatus
    // ------------------------------------------------------------------

    @Test
    @DisplayName("admin response status wire values are distinct")
    void adminResponseStatusWireValuesAreDistinct() {
        long distinct = Arrays.stream(AdminResponseStatus.values())
                .mapToInt(AdminResponseStatus::wireValue)
                .distinct()
                .count();
        assertThat(distinct).isEqualTo(AdminResponseStatus.values().length);
    }

    @Test
    @DisplayName("admin response status ok is zero")
    void adminResponseStatusOkIsZero() {
        assertThat(AdminResponseStatus.OK.wireValue()).isZero();
    }

    @Test
    @DisplayName("admin response status all constants have unique wire values")
    void adminResponseStatusAllConstantsHaveUniqueWireValues() {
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
