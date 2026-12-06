/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.risk.breach-levels.*` (T-0587, ADR 059 section 1): what passing a firm-wide limit does,
/// as a list of levels for each limit. Off by default: with no list, no level is ever set. Read at
/// start only, on the deciding gateway (gateway 1 on a matching cluster, the session process
/// elsewhere); [BreachLevelSettings] checks and resolves them.
///
/// @param firmOpenExposure the venue's levels of each firm's open exposure (Rule N-2F), in ascending
///        `at`, at most 8; none by default
/// @param firmRestingOrders the venue's levels of each firm's resting orders (Rule R-2's firm
///        layer), in ascending `at`, at most 8; none by default
/// @param firms a firm's own lists, by firm id: each list it sets replaces the venue's list for that
///        limit whole, and an empty one (`firms.<firmId>.firm-open-exposure=`) turns that limit's
///        levels off for the firm
@ConfigurationProperties(prefix = "market.risk.breach-levels")
public record BreachLevelsProperties(
        @Nullable List<Level> firmOpenExposure,
        @Nullable List<Level> firmRestingOrders,
        @Nullable Map<Integer, FirmLevels> firms
) {

    /// One level.
    ///
    /// @param at the threshold, a percentage of the firm's resolved limit from 1 to 1,000: the level
    ///        is set when the firm's total is above it (strictly); required
    /// @param action alert, throttle, reject-new, cancel-all or halt; required
    /// @param gap the throttle's least time between the firm's requests that are not cancels, 1 ms to
    ///        60 s; required with throttle, and set with it only
    /// @param release auto (alert and throttle only: the level ends when the total is at or below
    ///        release-below) or operator (it ends by an operator's BREACH_RELEASE or a raised limit);
    ///        required
    /// @param releaseBelow with release auto, the percentage of the limit at or below which the level
    ///        ends; below at; required with auto, and set with it only
    public record Level(
            @Nullable Integer at,
            @Nullable String action,
            @Nullable Duration gap,
            @Nullable String release,
            @Nullable Integer releaseBelow
    ) { }

    /// A firm's own lists.
    ///
    /// @param firmOpenExposure the firm's levels of its open exposure, in place of the venue's; empty
    ///        for none
    /// @param firmRestingOrders the firm's levels of its resting orders, in place of the venue's;
    ///        empty for none
    public record FirmLevels(
            @Nullable List<Level> firmOpenExposure,
            @Nullable List<Level> firmRestingOrders
    ) { }
}
