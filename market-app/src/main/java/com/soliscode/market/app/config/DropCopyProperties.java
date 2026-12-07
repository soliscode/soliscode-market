/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import com.soliscode.market.session.DropCopyService;

/// `market.drop-copy.*` drop copy settings (T-0145 — formerly the `MarketProperties.DropCopy` nested record;
/// T-0606, ADR 064: the window, recovery and partition settings; `queue-size` and `store-path` retired).
///
/// @param enabled whether drop copy runs in this process (a gateway off a matching cluster; the drop-copy role
///        runs it by its profile)
/// @param port drop copy FIX port
/// @param replayDays how many trading dates the window keeps, at least 2
/// @param resendMargin a report made up to this after a Logon or request is marked `PossResend=Y`
/// @param recoveryMargin how far, in venue time, a TradeCaptureReportRequest's start is moved back
/// @param defaultSubscription `current-date` (every report of the current trading date at Logon) or `none`
/// @param recovery how a session recovers: `subscription` (TradeCaptureReportRequest); T-0611 adds `sequence`
/// @param partition the drop-copy role's partition (the orchestrator sets it)
/// @param firms the firms the drop-copy role's partition serves (the orchestrator sets them)
@ConfigurationProperties(prefix = "market.drop-copy")
public record DropCopyProperties(
        boolean enabled,
        int port,
        @DefaultValue("2") int replayDays,
        @DefaultValue("1s") Duration resendMargin,
        @DefaultValue("1m") Duration recoveryMargin,
        @DefaultValue("current-date") String defaultSubscription,
        @DefaultValue("subscription") String recovery,
        @DefaultValue("0") int partition,
        @Nullable List<Integer> firms
) {

    /// The settings drop copy's service takes, checked.
    ///
    /// @return the settings
    public DropCopyService.Settings serviceSettings() {
        if (!"subscription".equals(recovery)) {
            throw new IllegalStateException("market.drop-copy.recovery must be subscription (T-0611 adds sequence): "
                    + recovery);
        }
        boolean currentDate = switch (defaultSubscription) {
            case "current-date" -> true;
            case "none" -> false;
            default -> throw new IllegalStateException(
                    "market.drop-copy.default-subscription must be current-date or none: " + defaultSubscription);
        };
        return new DropCopyService.Settings(replayDays, resendMargin.toNanos(), recoveryMargin.toMillis(),
                currentDate);
    }
}
