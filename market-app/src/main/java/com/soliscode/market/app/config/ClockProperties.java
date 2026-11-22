/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.Instant;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.clock.*` — the venue clock (T-0218). With nothing set, the venue runs on the system
/// clock. Setting any of `start`, `offset` or `rate` starts it on a custom clock:
///
/// ```
/// venue time = start + (real time − anchor) × rate
/// ```
///
/// Every process of one venue, and any system that must share the venue's time, is given the
/// same `start` (or `offset`), `rate` and `anchor`.
///
/// @param start the venue time at the anchor (ISO-8601 instant); excludes `offset`
/// @param offset how far from the anchor the venue time starts (ISO-8601 duration, e.g. `-PT6H`,
///        or Spring's short form, e.g. `-6h`); excludes `start`
/// @param rate venue seconds per real second (default 1; 0 stops the clock)
/// @param anchor the real instant the clock counts from (ISO-8601 instant); defaults to the
///        moment this process creates the clock, which is only right for a single process
@ConfigurationProperties(prefix = "market.clock")
public record ClockProperties(
        @Nullable Instant start,
        @Nullable Duration offset,
        @Nullable Double rate,
        @Nullable Instant anchor
) {

    /// Whether any setting asks for a custom clock.
    ///
    /// @return `true` if the venue does not run on the system clock
    public boolean custom() {
        return start != null || offset != null || rate != null || anchor != null;
    }
}
