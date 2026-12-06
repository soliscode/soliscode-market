/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.KillSwitchScope;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0587 (ADR 059, sections 3 and 5): the shards' records of blocks and breach levels, and what the
/// order path and the sweep read of them.
@Tag("unit")
class LogBlocksTest {

    private final LogBlocks blocks = new LogBlocks();

    private void level(final int shard, final int firm, final BreachLimit limit, final BreachAction action,
            final long gap, final long record) {
        blocks.breach(shard, firm, limit, action == BreachAction.NONE ? 0L : 1L, action, gap, 0L, 9L, record);
    }

    @Test
    void aTargetIsBlockedWhileAnyShardHoldsItBlocked() {
        blocks.killSwitch(0, KillSwitchScope.FIRM, 7, true, 10L);
        blocks.killSwitch(1, KillSwitchScope.FIRM, 7, true, 12L);
        assertThat(blocks.view().isBlocked(1, 7, 0)).isTrue();

        blocks.killSwitch(0, KillSwitchScope.FIRM, 7, false, 20L);
        assertThat(blocks.view().isBlocked(1, 7, 0)).as("shard 1 still holds it").isTrue();

        blocks.killSwitch(1, KillSwitchScope.FIRM, 7, false, 21L);
        assertThat(blocks.view().isBlocked(1, 7, 0)).isFalse();
        assertThat(blocks.view().isEmpty()).isTrue();
    }

    @Test
    void sessionsFirmsAndAccountsAreBlockedApart() {
        blocks.killSwitch(0, KillSwitchScope.SESSION, 3, true, 1L);
        blocks.killSwitch(0, KillSwitchScope.ACCOUNT, 5, true, 2L);
        LogBlocks.View view = blocks.view();
        assertThat(view.isBlocked(3, 0, 0)).isTrue();
        assertThat(view.isBlocked(4, 3, 3)).as("firm 3 and account 3 are not session 3").isFalse();
        assertThat(view.isBlocked(4, 0, 5)).isTrue();
        assertThat(view.isBlocked(4, 5, 0)).isFalse();
        assertThat(blocks.blockedTargets(KillSwitchScope.SESSION)).containsExactly(3);
        assertThat(blocks.blockedTargets(KillSwitchScope.ACCOUNT)).containsExactly(5);
    }

    @Test
    void aRepeatDoesNotMoveTheFirstRecordAndAReleaseEndsIt() {
        blocks.killSwitch(2, KillSwitchScope.ACCOUNT, 5, true, 100L);
        blocks.killSwitch(2, KillSwitchScope.ACCOUNT, 5, true, 150L);
        assertThat(blocks.view().killSwitchSince(2, KillSwitchScope.ACCOUNT, 5)).isEqualTo(100L);
        assertThat(blocks.view().killSwitchSince(1, KillSwitchScope.ACCOUNT, 5)).isEqualTo(LogBlocks.NOT_BLOCKED);

        blocks.killSwitch(2, KillSwitchScope.ACCOUNT, 5, false, 200L);
        blocks.killSwitch(2, KillSwitchScope.ACCOUNT, 5, true, 250L);
        assertThat(blocks.view().killSwitchSince(2, KillSwitchScope.ACCOUNT, 5)).isEqualTo(250L);
    }

    @Test
    void aFirmsActionIsTheStrongestOverBothLimitsAndEveryShard() {
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.ALERT, 0L, 1L);
        level(1, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW, 0L, 2L);
        level(0, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.THROTTLE, 500L, 3L);
        assertThat(blocks.view().firmAction(7)).isEqualTo(BreachAction.REJECT_NEW);
        assertThat(blocks.firmsAt(BreachAction.REJECT_NEW)).isEqualTo(1);

        // A release of one limit in one shard does not end what another holds.
        level(1, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.NONE, 0L, 4L);
        assertThat(blocks.view().firmAction(7)).isEqualTo(BreachAction.THROTTLE);
        level(0, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.NONE, 0L, 5L);
        assertThat(blocks.view().firmAction(7)).isEqualTo(BreachAction.ALERT);
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.NONE, 0L, 6L);
        assertThat(blocks.view().firmAction(7)).isEqualTo(BreachAction.NONE);
        assertThat(blocks.view().firmState(7)).isZero();
        assertThat(blocks.firmsAt(BreachAction.REJECT_NEW)).isZero();
    }

    @Test
    void theGapIsTheLargestAmongTheThrottleRecords() {
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 300L, 1L);
        level(1, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.THROTTLE, 800L, 2L);
        level(2, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.ALERT, 5_000L, 3L); // not a throttle record
        long state = blocks.view().firmState(7);
        assertThat(LogBlocks.actionOf(state)).isEqualTo(BreachAction.THROTTLE);
        assertThat(LogBlocks.gapOf(state)).isEqualTo(800L);
    }

    @Test
    void aShardRefusesFromTheRecordThatBeganItsRefusingState() {
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.THROTTLE, 100L, 5L);
        assertThat(blocks.view().refusingSince(0, 7)).isEqualTo(LogBlocks.NOT_BLOCKED);
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW, 0L, 10L);
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 0L, 20L); // stronger: not moved
        assertThat(blocks.view().refusingSince(0, 7)).isEqualTo(10L);
        level(0, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.CANCEL_ALL, 0L, 15L);
        assertThat(blocks.view().refusingSince(0, 7)).as("the firm already refused").isEqualTo(10L);
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.ALERT, 0L, 30L);
        assertThat(blocks.view().refusingSince(0, 7)).as("the firm never stopped refusing").isEqualTo(10L);
        assertThat(blocks.view().refusingSince(1, 7)).isEqualTo(LogBlocks.NOT_BLOCKED);
        level(0, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.THROTTLE, 5L, 40L);
        assertThat(blocks.view().refusingSince(0, 7)).as("neither refuses").isEqualTo(LogBlocks.NOT_BLOCKED);
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW, 0L, 50L);
        assertThat(blocks.view().refusingSince(0, 7)).as("a new interval").isEqualTo(50L);
    }

    @Test
    void theRefusingStartHoldsAcrossOverlappingLimits() {
        // T-0587 review: exposure refuses from 10, resting orders from 20, exposure is released at 30.
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.REJECT_NEW, 0L, 10L);
        level(0, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.REJECT_NEW, 0L, 20L);
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.NONE, 0L, 30L);
        assertThat(blocks.view().refusingSince(0, 7)).isEqualTo(10L);
        assertThat(Objects.requireNonNull(blocks.breachOf(0, 7, BreachLimit.FIRM_RESTING_ORDERS)).refusingSince())
                .isEqualTo(10L);
        // Exposure refuses again while resting orders still do: the start is kept.
        level(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.HALT, 0L, 35L);
        assertThat(Objects.requireNonNull(blocks.breachOf(0, 7, BreachLimit.FIRM_OPEN_EXPOSURE)).refusingSince())
                .isEqualTo(10L);
    }

    @Test
    void aReadBackStartIsTakenByALimitThatRefusesLater() {
        blocks.installBreach(1, 7, BreachLimit.FIRM_RESTING_ORDERS,
                new LogBlocks.Breach(1L, BreachAction.REJECT_NEW, 0L, 0L, 9L, 60L, 50L));
        level(1, 7, BreachLimit.FIRM_OPEN_EXPOSURE, BreachAction.CANCEL_ALL, 0L, 70L);
        level(1, 7, BreachLimit.FIRM_RESTING_ORDERS, BreachAction.NONE, 0L, 80L);
        assertThat(blocks.view().refusingSince(1, 7)).isEqualTo(50L);
    }

    @Test
    void aReadBackInstallsBlocksAndBreachesWithTheirRecords() {
        blocks.installBlock(1, KillSwitchScope.SESSION, 3, 40L);
        blocks.installBreach(1, 7, BreachLimit.FIRM_OPEN_EXPOSURE,
                new LogBlocks.Breach(1L, BreachAction.CANCEL_ALL, 0L, 0L, 9L, 60L, 50L));
        assertThat(blocks.view().killSwitchSince(1, KillSwitchScope.SESSION, 3)).isEqualTo(40L);
        assertThat(blocks.view().refusingSince(1, 7)).isEqualTo(50L);
        assertThat(blocks.view().firmAction(7)).isEqualTo(BreachAction.CANCEL_ALL);

        blocks.clear();
        assertThat(blocks.view().isEmpty()).isTrue();
    }

    @Test
    void aReleaseRecordIsToldToTheListener() {
        List<String> released = new ArrayList<>();
        blocks.onRelease((scope, target) -> released.add(scope + " " + target));
        blocks.killSwitch(0, KillSwitchScope.FIRM, 7, true, 1L);
        blocks.killSwitch(0, KillSwitchScope.FIRM, 7, false, 2L);
        assertThat(released).containsExactly("FIRM 7");
    }

    @Test
    void refusalsAreCountedByAction() {
        blocks.refused(BreachAction.HALT);
        blocks.refused(BreachAction.HALT);
        blocks.refused(BreachAction.THROTTLE);
        assertThat(blocks.refusedCount(BreachAction.HALT)).isEqualTo(2L);
        assertThat(blocks.refusedCount(BreachAction.THROTTLE)).isEqualTo(1L);
        assertThat(blocks.refusedCount(BreachAction.REJECT_NEW)).isZero();
    }
}
