/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.soliscode.market.api.VenueClock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0248 (Feature 029 Rule EOD-1): the administrative-cut poll asks the end-of-day run, where there is
/// one with that trigger, and its timed task says what it last did.
@Tag("unit")
class SchedulingConfigurationTest {

    private static final Instant AT = Instant.parse("2026-01-05T21:00:00Z");
    private static final VenueClock CLOCK = VenueClock.of(Clock.fixed(AT, ZoneOffset.UTC));

    private static SchedulingConfiguration polls(final @Nullable EndOfDayRun run) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (run != null) {
            beans.addBean("endOfDayRun", run);
        }
        ObjectProvider<EndOfDayRun> provider = beans.getBeanProvider(EndOfDayRun.class);
        return new SchedulingConfiguration(provider, CLOCK);
    }

    private static String outcome(final SchedulingConfiguration polls) {
        TimedTaskStatus status = polls.timedTasks().getFirst();
        assertThat(status.name()).isEqualTo("poll/end-of-day/admin-cut-check");
        return status.lastOutcome();
    }

    private static EndOfDayRun run(final EndOfDayRun.Trigger trigger) {
        EndOfDayRun run = mock(EndOfDayRun.class);
        when(run.trigger()).thenReturn(trigger);
        return run;
    }

    @Test
    void beforeThePollHasRunItHasNotFired() {
        TimedTaskStatus status = polls(null).timedTasks().getFirst();

        assertThat(status.lastFired()).isNull();
        assertThat(status.lastOutcome()).isEqualTo(TimedTaskStatus.NOT_YET);
    }

    @Test
    void withoutARunThereIsNothingToCheck() {
        SchedulingConfiguration polls = polls(null);

        polls.checkEodAdminCut();

        assertThat(outcome(polls)).isEqualTo("no end-of-day run in this process");
        assertThat(polls.timedTasks().getFirst().lastFired()).isEqualTo(AT);
    }

    @Test
    void anotherTriggerIsNotAsked() {
        SchedulingConfiguration polls = polls(run(EndOfDayRun.Trigger.SCHEDULE));

        polls.checkEodAdminCut();

        assertThat(outcome(polls)).isEqualTo("the end-of-day trigger is SCHEDULE, not ADMIN_CUT");
    }

    @Test
    void theAdminCutTriggerIsAskedWhetherACutIsDue() {
        EndOfDayRun run = run(EndOfDayRun.Trigger.ADMIN_CUT);
        SchedulingConfiguration polls = polls(run);

        polls.checkEodAdminCut();
        assertThat(outcome(polls)).isEqualTo("no administrative cut due");

        when(run.onAdminCutCheck()).thenReturn(new EndOfDayRun.Result(EndOfDayRun.Outcome.COMPLETED,
                LocalDate.of(2026, 1, 5), "Day orders cancelled"));
        polls.checkEodAdminCut();
        assertThat(outcome(polls)).isEqualTo("COMPLETED for 2026-01-05: Day orders cancelled");
    }

    @Test
    void aFailedCheckIsRecordedAndThrown() {
        EndOfDayRun run = run(EndOfDayRun.Trigger.ADMIN_CUT);
        when(run.onAdminCutCheck()).thenThrow(new IllegalStateException("ledger unreadable"));
        SchedulingConfiguration polls = polls(run);

        assertThatThrownBy(polls::checkEodAdminCut).hasMessage("ledger unreadable");

        assertThat(outcome(polls)).isEqualTo("failed: java.lang.IllegalStateException: ledger unreadable");
    }
}
