/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059, sections 2 and 4): the evaluation of a firm's levels of one limit.
@Tag("unit")
class BreachEvaluationTest {

    private static final BreachLevelList LIST = BreachLevelFixtures.eurex();
    private static final long ALERT = 0b0001L;
    private static final long THROTTLE = 0b0010L;
    private static final long REJECT = 0b0100L;
    private static final long CANCEL = 0b1000L;

    @Test
    @DisplayName("a level is set strictly above its at, not at it")
    void aLevelIsSetStrictlyAboveItsAt() {
        assertThat(eval(0L, 0L, 800, 1_000).bits()).isZero();
        assertThat(eval(0L, 0L, 801, 1_000).bits()).isEqualTo(ALERT);
        assertThat(eval(0L, 0L, 900, 1_000).bits()).isEqualTo(ALERT);
        assertThat(eval(0L, 0L, 901, 1_000).bits()).isEqualTo(ALERT | THROTTLE);
        assertThat(eval(0L, 0L, 1_000, 1_000).bits()).as("admission reaches 100 % and sets no level there")
                .isEqualTo(ALERT | THROTTLE);
        assertThat(eval(0L, 0L, 1_101, 1_000).bits()).isEqualTo(ALERT | THROTTLE | REJECT | CANCEL);
    }

    @Test
    @DisplayName("an auto level ends at its release-below, not between it and at")
    void anAutoLevelEndsAtItsReleaseBelow() {
        assertThat(eval(ALERT, 0L, 760, 1_000).bits()).as("between 75 and 80 %").isEqualTo(ALERT);
        assertThat(eval(ALERT, 0L, 751, 1_000).bits()).isEqualTo(ALERT);
        assertThat(eval(ALERT, 0L, 750, 1_000).bits()).as("at 75 %").isZero();
        assertThat(eval(ALERT | THROTTLE, 0L, 860, 1_000).bits()).isEqualTo(ALERT | THROTTLE);
        assertThat(eval(ALERT | THROTTLE, 0L, 850, 1_000).bits()).isEqualTo(ALERT);
    }

    @Test
    @DisplayName("an operator level is set under the limit of the time, and held after the total falls, its own "
            + "cancel-all's fall too")
    void anOperatorLevelIsHeldAfterTheTotalFalls() {
        BreachEvaluation.Outcome set = eval(0L, 0L, 1_001, 1_000);
        assertThat(set.bits()).isEqualTo(ALERT | THROTTLE | REJECT);
        assertThat(set.operatorLimit()).isEqualTo(1_000);

        BreachEvaluation.Outcome fallen = eval(set.bits(), set.operatorLimit(), 0, 1_000);
        assertThat(fallen.bits()).as("the auto levels end, the operator level stays").isEqualTo(REJECT);
        assertThat(fallen.operatorLimit()).isEqualTo(1_000);

        BreachEvaluation.Outcome cancelAll = eval(fallen.bits(), fallen.operatorLimit(), 1_200, 1_000);
        assertThat(cancelAll.bits()).isEqualTo(ALERT | THROTTLE | REJECT | CANCEL);
        BreachEvaluation.Outcome afterCancels = eval(cancelAll.bits(), cancelAll.operatorLimit(), 0, 1_000);
        assertThat(afterCancels.bits()).as("the firm's orders cancelled by its own cancel-all: no release")
                .isEqualTo(REJECT | CANCEL);
    }

    @Test
    @DisplayName("a raised limit above the highest set-under limit ends the operator levels at or below their at; "
            + "one at or below that limit does not")
    void aRaisedLimitEndsTheOperatorLevels() {
        assertThat(eval(REJECT | CANCEL, 1_000, 0, 1_000).bits()).as("the same limit").isEqualTo(REJECT | CANCEL);
        assertThat(eval(REJECT | CANCEL, 1_000, 0, 1_001).bits()).as("raised").isZero();
        assertThat(eval(REJECT | CANCEL, 1_000, 0, 1_001).operatorLimit()).isZero();

        BreachEvaluation.Outcome partly = eval(REJECT | CANCEL, 1_000, 1_150, 1_050);
        assertThat(partly.bits()).as("1,150 is above 100 % of 1,050 but not above 110 %: the reject-new level stays")
                .isEqualTo(ALERT | THROTTLE | REJECT);
        assertThat(partly.operatorLimit()).as("the level kept was set under 1,000").isEqualTo(1_000);
    }

    @Test
    @DisplayName("a limit lowered between two operator levels keeps the older, higher limit")
    void aLimitLoweredBetweenTwoLevelsKeepsTheOlder() {
        BreachEvaluation.Outcome first = eval(0L, 0L, 1_001, 1_000);
        assertThat(first.operatorLimit()).isEqualTo(1_000);
        BreachEvaluation.Outcome second = eval(first.bits(), first.operatorLimit(), 1_000, 900);
        assertThat(second.bits() & CANCEL).as("1,000 is above 110 % of 900").isEqualTo(CANCEL);
        assertThat(second.operatorLimit()).as("the highest limit of the active operator levels").isEqualTo(1_000);

        assertThat(eval(second.bits(), second.operatorLimit(), 0, 950).bits())
                .as("950 is not above 1,000: no release").isEqualTo(REJECT | CANCEL);
        assertThat(eval(second.bits(), second.operatorLimit(), 0, 1_001).bits()).isZero();
    }

    @Test
    @DisplayName("a firm with no resolved limit, or no list, has no levels")
    void noLimitNoLevels() {
        assertThat(eval(REJECT | CANCEL, 1_000, 5_000, 0).bits()).isZero();
        assertThat(eval(REJECT | CANCEL, 1_000, 5_000, -1).bits()).isZero();
        assertThat(BreachEvaluation.evaluate(BreachLevelList.EMPTY, 0L, 0L, 5_000, 1_000).bits()).isZero();
    }

    @Test
    @DisplayName("the comparison is exact for the largest values")
    void theComparisonIsExact() {
        long limit = Long.MAX_VALUE / 10;
        assertThat(BreachEvaluation.above(limit, 100, limit)).isFalse();
        assertThat(BreachEvaluation.above(limit + 1, 100, limit)).isTrue();
        assertThat(BreachEvaluation.above(Long.MAX_VALUE, 1_000, limit)).isTrue();
        assertThat(BreachEvaluation.above(-5, 1, 1)).isFalse();
    }

    @Test
    @DisplayName("the list derives the action, the gap and the operator mask from the bits")
    void theListDerivesTheActionAndTheGap() {
        assertThat(LIST.actionOf(0L)).isEqualTo(BreachAction.NONE);
        assertThat(LIST.actionOf(ALERT | THROTTLE)).isEqualTo(BreachAction.THROTTLE);
        assertThat(LIST.actionOf(CANCEL | ALERT)).isEqualTo(BreachAction.CANCEL_ALL);
        assertThat(LIST.gapOf(ALERT | THROTTLE)).isEqualTo(BreachLevelFixtures.GAP);
        assertThat(LIST.gapOf(ALERT | REJECT)).isZero();
        assertThat(LIST.operatorMask()).isEqualTo(REJECT | CANCEL);
        BreachLevelList two = new BreachLevelList(List.of(
                new BreachLevel(50, BreachAction.THROTTLE, 100L, BreachLevel.Release.AUTO, 40),
                new BreachLevel(60, BreachAction.THROTTLE, 300L, BreachLevel.Release.AUTO, 55)));
        assertThat(two.gapOf(0b11L)).as("the largest of the active throttles").isEqualTo(300L);
    }

    private static BreachEvaluation.Outcome eval(final long bits, final long operatorLimit, final long total,
            final long limit) {
        return BreachEvaluation.evaluate(LIST, bits, operatorLimit, total, limit);
    }
}
