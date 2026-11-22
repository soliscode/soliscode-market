/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/// T-0158 fork-affinity group 2 of 4. Surefire's includes pattern runs
/// ONLY the four `ForkGroup*Suite` classes; with `forkCount=4` each suite
/// lands in its own fork JVM, so every Spring context config boots exactly
/// once per run (vs ~64 boots under dynamic class distribution) and engines
/// live for the fork's lifetime. Groups are config-affine (all classes of a
/// context config stay together; the dominant topology-c-relay family is
/// split across groups 1+2 for balance) and time-balanced (~305 s each,
/// from surefire timings).
///
/// **Adding a test class?** Add it to exactly one group — same config
/// family as its base class. `ForkGroupMembershipTest` (group 4) fails the
/// build if a `*SystemTest` class is in no group or in two.
@Suite
@SelectClasses({
        ExecInstCancelReplacePolicySystemTest.class,
        FullyRestrictedVenueSystemTest.class,
        MarketDataRelayTopologyCSystemTest.class,
        TopologyCAuctionStateGateSystemTest.class,
        TopologyCCancelOnDisconnectSystemTest.class,
        TopologyCCancelReplaceSystemTest.class,
        TopologyCDropCopySystemTest.class,
        TopologyCEndOfDaySystemTest.class,
        TopologyCEodResetSystemTest.class,
        TopologyCIcebergOrderSystemTest.class,
        TopologyCKillSwitchSystemTest.class,
        TopologyCMarketDataAfterFillSystemTest.class,
        TopologyCMarketDataLifecycleSystemTest.class,
        TopologyCNewOrderSystemTest.class,
        TopologyCOrderCancelReplaceSystemTest.class,
        TopologyCOrderCancelSystemTest.class,
        TopologyCOtrRejectSystemTest.class,
        TopologyCPriceTimePrioritySystemTest.class,
        TopologyCRfqSystemTest.class,
        TopologyCSessionLogonLogoutSystemTest.class,
        TopologyCSmpSystemTest.class,
        TopologyCTradingStateSystemTest.class
})
public class ForkGroup2Suite {

    /// JUnit suite holder — no instances beyond the platform's.
    public ForkGroup2Suite() {
        // intentionally empty
    }
}
