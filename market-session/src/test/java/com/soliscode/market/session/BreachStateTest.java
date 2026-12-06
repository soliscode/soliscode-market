/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587: whether a shard's last record states a state.
@Tag("unit")
class BreachStateTest {

    private static final BreachState STATE = new BreachState(0b11L, BreachAction.THROTTLE, 5L, 40L, 9L);

    @Test
    @DisplayName("a record states a state only when every value is equal; no record states none")
    void aRecordStatesAState() {
        assertThat(STATE.reportedBy(breach(0b11L, BreachAction.THROTTLE, 5L, 40L, 9L))).isTrue();
        assertThat(STATE.reportedBy(breach(0b01L, BreachAction.THROTTLE, 5L, 40L, 9L))).isFalse();
        assertThat(STATE.reportedBy(breach(0b11L, BreachAction.ALERT, 5L, 40L, 9L))).isFalse();
        assertThat(STATE.reportedBy(breach(0b11L, BreachAction.THROTTLE, 6L, 40L, 9L))).isFalse();
        assertThat(STATE.reportedBy(breach(0b11L, BreachAction.THROTTLE, 5L, 41L, 9L))).isFalse();
        assertThat(STATE.reportedBy(breach(0b11L, BreachAction.THROTTLE, 5L, 40L, 8L))).isFalse();
        assertThat(STATE.reportedBy(null)).isFalse();
        assertThat(BreachState.NONE.reportedBy(null)).isTrue();
        assertThat(BreachState.NONE.reportedBy(breach(0L, BreachAction.NONE, 0L, 0L, 9L))).isTrue();
        assertThat(BreachState.NONE.reportedBy(breach(0L, BreachAction.HALT, 0L, 0L, 9L))).isFalse();
        assertThat(BreachState.of(null)).isEqualTo(BreachState.NONE);
        assertThat(BreachState.of(breach(0b11L, BreachAction.THROTTLE, 5L, 40L, 9L))).isEqualTo(STATE);
    }

    private static LogBlocks.Breach breach(final long bits, final BreachAction action, final long gap,
            final long operatorLimit, final long digest) {
        return new LogBlocks.Breach(bits, action, gap, operatorLimit, digest, 1L, 0L);
    }
}
