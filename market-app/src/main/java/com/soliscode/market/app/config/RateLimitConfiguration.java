package com.soliscode.market.app.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.session.FirmTokenBucket;
import com.soliscode.market.session.FirmTokenBucketRegistry;
import com.soliscode.market.session.MessageWeightTable;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.SessionRateLimitContextFactory;
import com.soliscode.market.session.SessionRegistry;

/// Wires rate-limiting beans (Feature 027).
///
/// Only instantiated when `market.rate-limit.enabled=true`.
/// When disabled, `RateLimitChecker` bean is absent;
/// `PreTradeConfiguration.preTradeValidator` receives `null` and
/// [com.soliscode.market.session.PreTradeValidator] skips step 11.
///
/// Phase B.2 of `docs/implementation-gap-plan.md` added
/// `SessionRateLimitContextFactory` and eager firm-bucket population.
@Configuration
@Profile({"session-active", "rfq-active", "rfq-standby", "admin-active", "admin-standby"})
@ConditionalOnProperty(name = "market.rate-limit.enabled", havingValue = "true")
public class RateLimitConfiguration {

    /// Creates rate limit configuration.
    public RateLimitConfiguration() {}

    /// Creates the message weight table from configuration.
    ///
    /// @param props market properties
    /// @return message weight table
    @Bean
    public MessageWeightTable messageWeightTable(final MarketProperties props) {
        if (props.rateLimit() == null || props.rateLimit().weights()
            == null) {
            return MessageWeightTable.allOnes();
        }
        MarketProperties.RateLimit.Weights w = props.rateLimit().weights();
        return MessageWeightTable.of(
                w.newOrder(),
                w.cancel(),
                w.cancelReplace(),
                w.quoteRequest(),
                w.quote(),
                w.quoteResponse(),
                w.quoteCancel());
    }

    /// Creates the firm token bucket registry with eager bucket population.
    ///
    /// @param props market properties
    /// @param sessionRegistry participant registry
    /// @return firm token bucket registry
    @Bean
    public FirmTokenBucketRegistry firmTokenBucketRegistry(
            final MarketProperties props, final SessionRegistry sessionRegistry) {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        /// Eagerly create a firm bucket for every firm known from the YAML session
        /// list. FirmIds are assigned sequentially (1..N) by SessionRegistryConfiguration.
        var rateLimit = props.rateLimit();
        if (rateLimit != null && rateLimit.firm() != null && rateLimit.firm().enabled()) {
            Integer cap = rateLimit.firm().capacity();
            double capacity = cap != null ? cap : 100.0;
            Integer ref = rateLimit.firm().refillPerSecond();
            double refill = ref != null ? ref : 50.0;
            for (int firmId = 1; firmId <= sessionRegistry.size(); firmId++) {
                registry.register(firmId, new FirmTokenBucket(capacity, refill));
            }
        }
        return registry;
    }

    /// Creates the rate limit checker.
    ///
    /// @param props market properties
    /// @param messageWeightTable message weight table
    /// @param firmTokenBucketRegistry firm bucket registry
    /// @return rate limit checker
    @Bean
    public RateLimitChecker rateLimitChecker(
            final MarketProperties props,
            final MessageWeightTable messageWeightTable,
            final FirmTokenBucketRegistry firmTokenBucketRegistry) {

        boolean firmEnabled = props.rateLimit() != null
                && props.rateLimit().firm() != null
                && props.rateLimit().firm().enabled();
        Double warningThresholdPct = props.rateLimit() != null
                ? props.rateLimit().warningThresholdPct()
                : null;
        Double otrMaxRatio = (props.rateLimit() != null && props.rateLimit().otr() != null)
                ? props.rateLimit().otr().maxRatio()
                : null;
        RateLimitChecker.OtrAction otrAction =
                (props.rateLimit() != null && props.rateLimit().otr() != null
                        && props.rateLimit().otr().action() != null)
                        ? props.rateLimit().otr().action()
                        : RateLimitChecker.OtrAction.MONITOR;

        return new RateLimitChecker(
                messageWeightTable,
                firmTokenBucketRegistry,
                firmEnabled,
                warningThresholdPct,
                otrMaxRatio,
                otrAction);
    }

    /// Factory for per-session rate-limit contexts. Injected into
    /// `MarketAcceptor` to replace the hard-coded `rateLimitCtx = null`
    /// in `onLogon`. The factory eagerly creates firm buckets from the YAML
    /// session list and supports lazy creation at runtime when
    /// `market.rate-limit.firm.allow-lazy-buckets=true`.
    ///
    /// @param props market properties
    /// @param firmBucketRegistry firm bucket registry
    /// @return session rate limit context factory
    @Bean
    public SessionRateLimitContextFactory sessionRateLimitContextFactory(
            final MarketProperties props, final FirmTokenBucketRegistry firmBucketRegistry) {

        MarketProperties.RateLimit rl = props.rateLimit();
        double sessionCapacity = rl != null && rl.session() != null && rl.session().capacity() != null
                ? rl.session().capacity() : 100;
        double sessionRefill = rl != null && rl.session() != null && rl.session().refillPerSecond() != null
                ? rl.session().refillPerSecond() : 50;

        int otrWindow = rl != null && rl.otr() != null ? rl.otr().windowSeconds() : 60;
        boolean otrEnabled = rl != null && rl.otr() != null && rl.otr().maxRatio() != null;

        boolean firmEnabled = rl != null && rl.firm() != null && rl.firm().enabled();
        double firmCapacity = rl != null && rl.firm() != null && rl.firm().capacity() != null
                ? rl.firm().capacity() : 100;
        double firmRefill = rl != null && rl.firm() != null && rl.firm().refillPerSecond() != null
                ? rl.firm().refillPerSecond() : 50;
        boolean allowLazy = rl != null && rl.firm() != null && rl.firm().allowLazyBuckets();

        return new SessionRateLimitContextFactory(
                sessionCapacity, sessionRefill,
                otrWindow, otrEnabled,
                firmBucketRegistry,
                firmCapacity, firmRefill,
                firmEnabled, allowLazy);
    }
}
