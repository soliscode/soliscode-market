/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Instant;

import org.jspecify.annotations.Nullable;

/// What is known about one timed task of the venue (ADR-040 rule 2.7): when it next fires and
/// what it did when it last fired, so that a task nothing triggers is visible without reading
/// the code.
///
/// @param name the task, as `<kind>/<subject>/<what>` (for example `schedule/1/PRE_CLOSE`)
/// @param nextFiring when it next fires, in venue time; `null` if it is not armed or has no
///        fixed next time
/// @param lastFired when it last fired, in venue time; `null` if it has not fired in this process
/// @param lastOutcome what the last firing did
public record TimedTaskStatus(String name, @Nullable Instant nextFiring, @Nullable Instant lastFired,
        String lastOutcome) {

    /// The outcome of a task that has not fired in this process.
    public static final String NOT_YET = "not fired yet";
}
