/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/// T-0158 fork-affinity group 4 of 4. Surefire's includes pattern runs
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
        ForkGroupMembershipTest.class,
        MachineSuspendGuardTest.class,
        AeronArchiveLateJoinerSystemTest.class,
        AeronClientTerminationSystemTest.class,
        AuctionTifsStagedSystemTest.class,
        FatFingerSystemTest.class,
        MarketDataDeliveryContractSystemTest.class,
        MarketDataFixt11ReplaySystemTest.class,
        MarketDataFixt11SystemTest.class,
        MarketDataIncrementalSystemTest.class,
        MarketDataReplaySystemTest.class,
        MarketDataStockDecoderSystemTest.class,
        MarketDataVenueDisconnectSystemTest.class,
        MarketPhasesAuctionsSystemTest.class,
        MatchingHaFailoverSystemTest.class,
        OtrRejectSystemTest.class,
        PegOrderSystemTest.class,
        PersistenceRecoverySystemTest.class,
        SessionHaFailoverSystemTest.class,
        SessionLayerWarmStandbyRtoSystemTest.class,
        SessionRecoverySystemTest.class,
        TopologyBCancelReplaceSystemTest.class,
        TopologyBMarketDataDepthSystemTest.class,
        TopologyBMarketFeedSystemTest.class,
        TopologyBMultiProcessSystemTest.class,
        TopologyCSystemTest.class,
        TopologyDSystemTest.class,
        GatewayReadBackSystemTest.class,
        SeveralGatewaysSystemTest.class,
        DropCopyRoleSystemTest.class,
        RfqOutputConsumersSystemTest.class,
        FailoverRtoSystemTest.class,
        RfqClusterSystemTest.class,
        AggregationReplicaSystemTest.class,
        FencedGatewaySystemTest.class,
        RollingDeploySystemTest.class,
        MigrationDuringTradingSystemTest.class,
        MarketDataLayerSystemTest.class,
        TopologyBReferenceDataFeedSystemTest.class,
        TopologyBSmokeTest.class,
        TopologyBSmpSystemTest.class,
        TopologyBStopOrderSystemTest.class,
        TopologyBVenueStateFeedSystemTest.class,
        TopologyBVenuePluginDevModeSystemTest.class,
        TopologyCAdminApiSystemTest.class,
        TopologyCAdminInstrumentRestSystemTest.class,
        TopologyCAdminMembershipRestSystemTest.class,
        TopologyCAdminRestAuthSystemTest.class,
        TopologyCCancelAllParticipantIsolationSystemTest.class,
        TopologyCRecoveryNoReconnectSystemTest.class
})
public class ForkGroup4Suite {

    /// JUnit suite holder — no instances beyond the platform's.
    public ForkGroup4Suite() {
        // intentionally empty
    }
}
