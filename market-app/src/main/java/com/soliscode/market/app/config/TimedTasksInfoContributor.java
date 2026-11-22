/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.actuate.info.Info;
import org.springframework.boot.actuate.info.InfoContributor;

/// Actuator `InfoContributor` that adds a `timedTasks` array to `GET /actuator/info`: for each
/// timed task of this process, its name, when it next fires, when it last fired and what that
/// firing did (ADR-040 rule 2.7).
public final class TimedTasksInfoContributor implements InfoContributor {

    private final TimedTasks timedTasks;

    /// Creates the contributor.
    ///
    /// @param timedTasksArg the timed tasks to expose
    public TimedTasksInfoContributor(final TimedTasks timedTasksArg) {
        this.timedTasks = timedTasksArg;
    }

    @Override
    public void contribute(final Info.Builder builder) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (final TimedTaskStatus task : timedTasks.all()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", task.name());
            if (task.nextFiring() != null) {
                entry.put("nextFiring", task.nextFiring().toString());
            }
            if (task.lastFired() != null) {
                entry.put("lastFired", task.lastFired().toString());
            }
            entry.put("lastOutcome", task.lastOutcome());
            entries.add(entry);
        }
        builder.withDetail("timedTasks", entries);
    }
}
