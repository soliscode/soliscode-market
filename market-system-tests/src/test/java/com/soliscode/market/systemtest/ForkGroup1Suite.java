/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/// T-0158 fork-affinity group 1 of 4. Surefire's includes pattern runs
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
        FixpOrderEntrySystemTest.class,
        FixpParitySystemTest.class,
        MassCancelConfirmedSystemTest.class,
        MassCancelDispatchedSystemTest.class,
        TopologyCAdminHaltResumeSystemTest.class,
        TopologyCAuctionLifecycleSystemTest.class,
        TopologyCCancelReplaceFieldValidationSystemTest.class,
        TopologyCDynamicSessionAcceptanceSystemTest.class,
        TopologyCFOKOrderSystemTest.class,
        TopologyCFatFingerSystemTest.class,
        TopologyCFullMatchSystemTest.class,
        TopologyCIOCOrderSystemTest.class,
        TopologyCMarketDataDepthSystemTest.class,
        TopologyCMarketPhasesAuctionsSystemTest.class,
        TopologyCMinQtyOrderSystemTest.class,
        TopologyCMultiSessionSystemTest.class,
        TopologyCPartialMatchSystemTest.class,
        TopologyCPegOrderSystemTest.class,
        TopologyCPreTradeCheckSystemTest.class,
        TopologyCPreTradeRiskLimitSystemTest.class,
        TopologyCRateLimitSystemTest.class,
        TopologyCRfqMinDealerWindowSystemTest.class,
        TopologyCSmokeTest.class,
        TopologyCStopOrderSystemTest.class,
        TopologyCTradeBustSystemTest.class
})
public class ForkGroup1Suite {

    /// JUnit suite holder — no instances beyond the platform's.
    public ForkGroup1Suite() {
        // intentionally empty
    }
}
