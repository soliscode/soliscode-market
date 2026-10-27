package com.soliscode.market.app.config;


import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.session.BestPriceCache;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.FirmOpenOrderTracker;
import com.soliscode.market.session.KillSwitchRegistry;
import com.soliscode.market.session.LastTradePriceCache;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OpenOrderTrackers;
import com.soliscode.market.session.PositionStore;
import com.soliscode.market.session.PreTradeValidator;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RestingOrderCounts;
import com.soliscode.market.session.SessionRegistry;
import com.soliscode.market.session.SessionTradingStateCache;

/// Wires all pre-trade validation beans (Feature 018).
///
/// `PreTradeValidator` is the sole bean that applies all pre-trade checks.
/// Not duplicated in `SessionConfiguration`.
///
/// Phase B.1 of `docs/implementation-gap-plan.md` added the
/// `OpenOrderTracker`, `FirmOpenOrderTracker`, and
/// `LimitResolver` beans from `RiskBeansConfiguration` so that
/// `PreTradeValidator` steps 23–24a are no longer no-ops.
/// `PositionStore` and `DailyVolumeStore` remain null (deferred
/// to Phase B.1.5).
@Configuration
@Profile("session-active")
public class PreTradeConfiguration {

    /// Creates pre-trade configuration.
    public PreTradeConfiguration() {}

    /// Creates the pre-trade validator with all validation dependencies.
    ///
    /// @param instrumentService instrument service
    /// @param lastTradePriceCache last trade price cache
    /// @param bestPriceCache best price cache
    /// @param marketStateManager market state manager
    /// @param sessionTradingStateCache session trading state cache
    /// @param sessionRegistry session registry
    /// @param killSwitchRegistry kill switch registry
    /// @param membershipService firm / account entity registry
    /// @param rateLimitChecker rate limit checker (optional)
    /// @param openOrderTracker open order tracker
    /// @param restingOrderCounts the resting-order counts (Rule R-2, T-0260)
    /// @param firmOpenOrderTracker firm open order tracker
    /// @param limitResolver limit resolver
    /// @param positionStore position store
    /// @param dailyVolumeStore daily volume store
    /// @param preTrade pre-trade properties
    /// @param matching matching properties
    /// @param tradingSchedule trading schedule properties (the venue's time zone)
    /// @return pre-trade validator
    @Bean
    public PreTradeValidator preTradeValidator(
            final InstrumentService instrumentService,
            final LastTradePriceCache lastTradePriceCache,
            final BestPriceCache bestPriceCache,
            final MarketStateManager marketStateManager,
            final SessionTradingStateCache sessionTradingStateCache,
            final SessionRegistry sessionRegistry,
            final KillSwitchRegistry killSwitchRegistry,
            final MembershipService membershipService,
            final @Autowired(required = false) RateLimitChecker rateLimitChecker,
            final OpenOrderTrackers openOrderTracker,
            final RestingOrderCounts restingOrderCounts,
            final FirmOpenOrderTracker firmOpenOrderTracker,
            final LimitResolver limitResolver,
            final PositionStore positionStore,
            final DailyVolumeStore dailyVolumeStore,
            final PreTradeProperties preTrade,
            final MatchingProperties matching,
            final TradingScheduleProperties tradingSchedule) {

        int maxRestingOrders = preTrade.maxRestingOrders() > 0
                ? preTrade.maxRestingOrders()
                : 1000;
        long transactTimeStalenessMs = 30_000L;
        long transactTimeFutureSkewMs = 5_000L;

        // Feature 035 — pass the venue-wide auction entry policy.
        EntryPolicy entryPolicy = matching.auction().resolvedEntryPolicy();

        PreTradeValidator validator = new PreTradeValidator(
                instrumentService,
                lastTradePriceCache,
                bestPriceCache,
                marketStateManager,
                sessionTradingStateCache,
                sessionRegistry,
                killSwitchRegistry,
                membershipService,
                rateLimitChecker,
                positionStore,
                dailyVolumeStore,
                openOrderTracker,
                firmOpenOrderTracker,
                limitResolver,
                transactTimeStalenessMs,
                transactTimeFutureSkewMs,
                maxRestingOrders,
                entryPolicy);

        // T-0260: the resting-order limits, per session, per firm and for the venue (Rule R-2).
        validator.setRestingOrderCounts(restingOrderCounts);

        // T-0236: how far ahead a good-till-date expiry may fall (Rule T-4).
        if (preTrade.maxGtdDays() != null && preTrade.maxGtdDays() > 0) {
            validator.setMaxGtdDays(preTrade.maxGtdDays(), tradingSchedule.zoneId());
        }

        // Feature 025: wire peg config if present
        if (matching.peg() != null) {
            validator.setPegConfig(MatchingPolicyResolver.buildPegConfig(matching.peg()));
        }
        return validator;
    }
}
