/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;

/// T-0158 fork-affinity group 3 of 4. Surefire's includes pattern runs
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
        AdminApiSystemTest.class,
        AdminHaltResumeSystemTest.class,
        AdminInstrumentRestSystemTest.class,
        AdminKillSwitchRestTargetSystemTest.class,
        AdminMembershipRestSystemTest.class,
        AdminRestAuthSystemTest.class,
        BreachLevelsSystemTest.class,
        AonRestingSystemTest.class,
        AuctionLifecycleSystemTest.class,
        AuctionStateGateSystemTest.class,
        AuctionTifsSystemTest.class,
        CancelOnDisconnectSystemTest.class,
        CancelReplaceFieldValidationSystemTest.class,
        CrossInstrumentIsolationSystemTest.class,
        DropCopySystemTest.class,
        DynamicSessionAcceptanceSystemTest.class,
        EndOfDaySystemTest.class,
        EodResetSystemTest.class,
        FOKOrderSystemTest.class,
        FullMatchSystemTest.class,
        HaltLifecycleSystemTest.class,
        IOCOrderSystemTest.class,
        IcebergOrderSystemTest.class,
        InexactValueRejectSystemTest.class,
        BinaryTickPriceSystemTest.class,
        JdbcConfigSourceSystemTest.class,
        TreasuryWeekSystemTest.class,
        PartialScheduleSystemTest.class,
        BestPricesSystemTest.class,
        RfqAcceptanceSystemTest.class,
        RfqAutoBestSystemTest.class,
        RfqLifecycleSystemTest.class,
        RfqQuoteStatusSystemTest.class,
        RfqSettingsSystemTest.class,
        RfqNoDealerListRejectSystemTest.class,
        RfqDealerSelectionSystemTest.class,
        RfqRiskSystemTest.class,
        RfqRiskAutoBestSystemTest.class,
        RfqBestExecutionSystemTest.class,
        RfqListSystemTest.class,
        RfqWholeListSystemTest.class,
        RfqListDealerSelectionSystemTest.class,
        RfqDisclosureSystemTest.class,
        RfqDealerFeedbackSystemTest.class,
        RfqTwoWaySystemTest.class,
        RfqCounterSystemTest.class,
        RfqPartialSizeSystemTest.class,
        RfqClientTimersSystemTest.class,
        InstrumentReferenceSystemTest.class,
        LargeSecurityListSystemTest.class,
        KillSwitchSystemTest.class,
        MarketDataAfterFillSystemTest.class,
        MarketDataDepthSystemTest.class,
        MarketDataHaFailoverSystemTest.class,
        MarketDataLifecycleSystemTest.class,
        MarketDataRelayTopologySystemTest.class,
        TopologyBRelayRfqPrintSystemTest.class,
        MembershipServiceB2ITest.class,
        MinQtyOrderSystemTest.class,
        MultiSessionSystemTest.class,
        NewOrderSystemTest.class,
        OrderCancelReplaceSystemTest.class,
        OrderCancelSystemTest.class,
        PartialMatchSystemTest.class,
        PerInstrumentRfqWindowSystemTest.class,
        OfflineExecutionReportSystemTest.class,
        BurstOfAggressiveOrdersSystemTest.class,
        MissingEventsRestartSystemTest.class,
        OutboundEventJournalSystemTest.class,
        PendingRequestRestartSystemTest.class,
        PercentOfParNotionalSystemTest.class,
        FixpOrderEntryRestartSystemTest.class,
        PersistenceRestartSystemTest.class,
        RfqRestartSystemTest.class,
        SbeFeedSystemTest.class,
        RecoveryRestoresBooksSystemTest.class,
        PreTradeCheckSystemTest.class,
        PreTradeRiskLimitSystemTest.class,
        PriceTimePrioritySystemTest.class,
        RateLimitSystemTest.class,
        RfqMinDealerWindowSystemTest.class,
        RfqAuthorizationSystemTest.class,
        RfqSystemTest.class,
        RfqQuoteTypeSystemTest.class,
        RfqMessagesSystemTest.class,
        RfqStandardFix44SystemTest.class,
        SelfMatchPreventionSystemTest.class,
        SessionHaFailoverCrashAndPromoteSystemTest.class,
        SessionLogonLogoutSystemTest.class,
        StopOrderSystemTest.class,
        SystemConfigServiceB2ITest.class,
        TopologyCGtcPersistenceSystemTest.class,
        TopologyCOrderIdUniquenessSystemTest.class,
        TopologyCRecoveryMixedQueueAndBookSystemTest.class,
        TopologyCStagedAuctionRecoverySystemTest.class,
        TradeBustSystemTest.class,
        TradingStateSystemTest.class,
        VenueClockSystemTest.class,
        GtdExpirySystemTest.class,
        TradingCalendarSystemTest.class,
        EndOfDayTriggerSystemTest.class,
        HaltAcrossTheScheduleSystemTest.class,
        SettlementSystemTest.class,
        RfqDownstreamSystemTest.class,
        RestingOrderLimitsSystemTest.class,
        StandaloneVenueSystemTest.class,
        ContinuousTradingModeSystemTest.class,
        MarketDataScaleSystemTest.class,
        MarketDataManyInstrumentsSystemTest.class,
        PostLogonOrderSystemTest.class,
        LibraryTimeoutOrderSystemTest.class,
        LibraryTimeoutReportSystemTest.class,
        MarketDataSessionSettingsSystemTest.class,
        MarketDataFixt11SoleLibraryLogonSystemTest.class,
        VenueWorkDirSystemTest.class,
        ExternalPluginSystemTest.class,
        OeDialectNegotiationSystemTest.class,
        Fix50Sp2OrderEntrySystemTest.class,
        PriceTypeSystemTest.class,
        QtyTypeSystemTest.class,
        TradingSessionSystemTest.class,
        MassCancelScopeSystemTest.class,
        Fix50Sp2RfqSystemTest.class,
        Fix50Sp2ThrottleExtensionSystemTest.class,
        MovedParticipantSystemTest.class,
        OrderOwnershipSystemTest.class
})
public class ForkGroup3Suite {

    /// JUnit suite holder — no instances beyond the platform's.
    public ForkGroup3Suite() {
        // intentionally empty
    }
}
