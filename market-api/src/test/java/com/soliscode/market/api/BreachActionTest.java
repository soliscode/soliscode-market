/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059): the breach actions' and limits' wire values, and the command and event types.
@Tag("unit")
class BreachActionTest {

    @Test
    @DisplayName("the actions are ordered weakest to strongest by their wire values, 0 to 5")
    void theActionsAreOrderedByTheirWireValues() {
        assertThat(BreachAction.values()).extracting(BreachAction::wireValue).containsExactly(0, 1, 2, 3, 4, 5);
        assertThat(BreachAction.values()).containsExactly(BreachAction.NONE, BreachAction.ALERT,
                BreachAction.THROTTLE, BreachAction.REJECT_NEW, BreachAction.CANCEL_ALL, BreachAction.HALT);
    }

    @Test
    @DisplayName("only cancel-all and halt cancel; reject-new and stronger refuse new orders")
    void onlyCancelAllAndHaltCancel() {
        assertThat(BreachAction.values()).filteredOn(BreachAction::isCancelling)
                .containsExactly(BreachAction.CANCEL_ALL, BreachAction.HALT);
        assertThat(BreachAction.values()).filteredOn(BreachAction::refusesNew)
                .containsExactly(BreachAction.REJECT_NEW, BreachAction.CANCEL_ALL, BreachAction.HALT);
    }

    @Test
    @DisplayName("an action's wire value reads back, and an unknown one is null")
    void anActionsWireValueReadsBack() {
        for (final BreachAction action : BreachAction.values()) {
            assertThat(BreachAction.fromWireValue(action.wireValue())).isEqualTo(action);
        }
        assertThat(BreachAction.fromWireValue(-1)).isNull();
        assertThat(BreachAction.fromWireValue(6)).isNull();
        assertThat(BreachAction.fromWireValue(Long.MAX_VALUE)).isNull();
    }

    @Test
    @DisplayName("a limit's wire value reads back, and 0 or an unknown one is null")
    void aLimitsWireValueReadsBack() {
        assertThat(BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()).isEqualTo(1);
        assertThat(BreachLimit.FIRM_RESTING_ORDERS.wireValue()).isEqualTo(2);
        for (final BreachLimit limit : BreachLimit.values()) {
            assertThat(BreachLimit.fromWireValue(limit.wireValue())).isEqualTo(limit);
        }
        assertThat(BreachLimit.fromWireValue(0)).isNull();
        assertThat(BreachLimit.fromWireValue(3)).isNull();
    }

    @Test
    @DisplayName("BREACH_LEVEL is command type 13 and BREACH_LEVEL_ACK event type 9")
    void theCommandAndEventTypes() {
        assertThat(CommandType.BREACH_LEVEL.wireValue()).isEqualTo(13);
        assertThat(EventType.BREACH_LEVEL_ACK.wireValue()).isEqualTo(9);
        assertThat(EventType.isExecutionReport(EventType.BREACH_LEVEL_ACK.wireValue())).isFalse();
    }
}
