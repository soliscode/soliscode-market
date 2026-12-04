/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.info.Info;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.SessionDispatcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// T-0242 (ADR-040 rule 2.7) — every timed task says when it next fires and what it last did.
@Tag("unit")
class TimedTasksTest {

    @Test
    @DisplayName("the tasks of every component are collected as they are when asked")
    void theTasksOfEveryComponentAreCollectedAsTheyAreWhenAsked() {
        TimedTasks tasks = new TimedTasks();
        List<TimedTaskStatus> first = new java.util.ArrayList<>(
                List.of(new TimedTaskStatus("a/1/x", null, null, TimedTaskStatus.NOT_YET)));
        tasks.add(() -> first);
        tasks.add(() -> List.of(new TimedTaskStatus("b/1/y", Instant.EPOCH, null, "ok")));

        assertThat(tasks.all()).extracting(TimedTaskStatus::name).containsExactly("a/1/x", "b/1/y");

        first.add(new TimedTaskStatus("a/2/x", null, null, "ok"));
        assertThat(tasks.all()).as("asked again, the sources are read again").hasSize(3);
    }

    @Test
    @DisplayName("the expiry monitor is a timed task due at its earliest expiry")
    void theExpiryMonitorIsATimedTaskDueAtItsEarliestExpiry() {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent> transport = mock(Transport.class);
        when(transport.send(any(), anyLong())).thenReturn(true); // T-0543: with the client's sequence number
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {transport};
        GtdExpiryMonitor monitor = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0}),
                (sessionId, instrumentId, orderId) -> mock(MatchingCommand.class), () -> 10_000L);

        TimedTaskStatus idle = TimedTasksConfiguration.gtdExpiry(monitor);
        assertThat(idle.name()).isEqualTo("gtd-expiry/monitor/0-registered");
        assertThat(idle.nextFiring()).isNull();
        assertThat(idle.lastOutcome()).isEqualTo(TimedTaskStatus.NOT_YET);

        monitor.register(20_000L, 7L, 3, 1);
        monitor.register(40_000L, 8L, 3, 1);
        monitor.expireDueBefore(1, 30_000L);

        TimedTaskStatus busy = TimedTasksConfiguration.gtdExpiry(monitor);
        assertThat(busy.name()).isEqualTo("gtd-expiry/monitor/1-registered");
        assertThat(busy.nextFiring()).isEqualTo(Instant.ofEpochMilli(40_000L));
        assertThat(busy.lastFired()).isEqualTo(Instant.ofEpochMilli(10_000L));
        assertThat(busy.lastOutcome()).isEqualTo("expiry of order 7 sent");
    }

    @Test
    @DisplayName("the tasks are exposed on the info endpoint")
    void theTasksAreExposedOnTheInfoEndpoint() {
        TimedTasks tasks = new TimedTasks();
        tasks.add(() -> List.of(
                new TimedTaskStatus("schedule/1/OPEN", Instant.parse("2026-01-06T09:30:00Z"),
                        Instant.parse("2026-01-05T09:30:00Z"), "fired"),
                new TimedTaskStatus("poll/end-of-day/admin-cut-check", null, null, TimedTaskStatus.NOT_YET)));
        Info.Builder builder = new Info.Builder();

        new TimedTasksInfoContributor(tasks).contribute(builder);

        Object detail = builder.build().getDetails().get("timedTasks");
        assertThat(detail).isEqualTo(List.of(
                Map.of("name", "schedule/1/OPEN", "nextFiring", "2026-01-06T09:30:00Z",
                        "lastFired", "2026-01-05T09:30:00Z", "lastOutcome", "fired"),
                Map.of("name", "poll/end-of-day/admin-cut-check", "lastOutcome", "not fired yet")));
    }
}
