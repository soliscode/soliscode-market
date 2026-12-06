/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;
import java.util.concurrent.TimeUnit;

import com.soliscode.market.api.BreachAction;

/// T-0587: the levels the breach-level tests use, after ADR 059's example profile (after Eurex).
final class BreachLevelFixtures {

    /// The throttle's gap.
    static final long GAP = TimeUnit.MILLISECONDS.toNanos(500);

    private BreachLevelFixtures() {
    }

    /// Above 80 % alert (auto at or below 75 %), above 90 % throttle 500 ms (auto at or below 85 %),
    /// above 100 % reject-new (operator), above 110 % cancel-all (operator).
    ///
    /// @return the list
    static BreachLevelList eurex() {
        return new BreachLevelList(List.of(
                new BreachLevel(80, BreachAction.ALERT, 0L, BreachLevel.Release.AUTO, 75),
                new BreachLevel(90, BreachAction.THROTTLE, GAP, BreachLevel.Release.AUTO, 85),
                new BreachLevel(100, BreachAction.REJECT_NEW, 0L, BreachLevel.Release.OPERATOR, 0),
                new BreachLevel(110, BreachAction.CANCEL_ALL, 0L, BreachLevel.Release.OPERATOR, 0)));
    }
}
