/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.session.GtdExpiryMonitor;

/// Collects the timed tasks of whichever components this process hosts (ADR-040 rule 2.7) and
/// exposes them on `GET /actuator/info`.
@Configuration
public class TimedTasksConfiguration {

    /// Creates the timed-tasks configuration.
    public TimedTasksConfiguration() {}

    /// The timed tasks of this process: the trading scheduler's boundaries, the good-till-date
    /// expiry monitor, the settlement and end-of-day polls and the end-of-day run, each where
    /// it is present.
    ///
    /// @param scheduler the trading scheduler, where this process hosts it
    /// @param gtdExpiryMonitor the good-till-date expiry monitor, where this process hosts it
    /// @param polls the scheduled polls, where this process hosts them
    /// @param endOfDay the end-of-day run, where this process hosts it
    /// @return the timed tasks
    @Bean
    public TimedTasks timedTasks(
            final ObjectProvider<TradingScheduler> scheduler,
            final ObjectProvider<GtdExpiryMonitor> gtdExpiryMonitor,
            final ObjectProvider<SchedulingConfiguration> polls,
            final ObjectProvider<EndOfDayRun> endOfDay) {
        TimedTasks tasks = new TimedTasks();
        tasks.add(() -> {
            TradingScheduler s = scheduler.getIfAvailable();
            return s == null ? List.of() : s.timedTasks();
        });
        tasks.add(() -> {
            GtdExpiryMonitor monitor = gtdExpiryMonitor.getIfAvailable();
            return monitor == null ? List.of() : List.of(gtdExpiry(monitor));
        });
        tasks.add(() -> {
            SchedulingConfiguration p = polls.getIfAvailable();
            return p == null ? List.of() : p.timedTasks();
        });
        tasks.add(() -> {
            EndOfDayRun run = endOfDay.getIfAvailable();
            return run == null ? List.of() : List.of(run.timedTask());
        });
        return tasks;
    }

    /// Exposes the timed tasks on `GET /actuator/info`.
    ///
    /// @param timedTasks the timed tasks
    /// @return the contributor
    @Bean
    public TimedTasksInfoContributor timedTasksInfoContributor(final TimedTasks timedTasks) {
        return new TimedTasksInfoContributor(timedTasks);
    }

    /// The expiry monitor as a timed task: it next fires at the earliest registered expiry.
    ///
    /// @param monitor the monitor
    /// @return its status
    static TimedTaskStatus gtdExpiry(final GtdExpiryMonitor monitor) {
        long next = monitor.nextExpiryMillis();
        long last = monitor.lastDispatchMillis();
        return new TimedTaskStatus("gtd-expiry/monitor/" + monitor.pendingCount() + "-registered",
                next < 0 ? null : Instant.ofEpochMilli(next),
                last < 0 ? null : Instant.ofEpochMilli(last),
                last < 0 ? TimedTaskStatus.NOT_YET : monitor.lastDispatchOutcome());
    }
}
