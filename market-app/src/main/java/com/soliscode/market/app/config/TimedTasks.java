/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/// The venue's timed tasks, as each component that owns some reports them (ADR-040 rule 2.7).
/// Timers stay with their components; this only collects what they say about themselves, for
/// `GET /actuator/info` and for tests.
///
/// Thread safety: safe for concurrent use.
public final class TimedTasks {

    private final List<Supplier<List<TimedTaskStatus>>> sources = new CopyOnWriteArrayList<>();

    /// Creates an empty collection.
    public TimedTasks() {}

    /// Adds a component's tasks.
    ///
    /// @param source reports the component's tasks as they are when asked
    public void add(final Supplier<List<TimedTaskStatus>> source) {
        sources.add(source);
    }

    /// Every timed task known in this process, as it is now.
    ///
    /// @return the tasks
    public List<TimedTaskStatus> all() {
        List<TimedTaskStatus> all = new ArrayList<>();
        for (final Supplier<List<TimedTaskStatus>> source : sources) {
            all.addAll(source.get());
        }
        return all;
    }
}
