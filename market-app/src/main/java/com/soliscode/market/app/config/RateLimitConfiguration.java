package com.soliscode.market.app.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.FirmTokenBucket;
import com.soliscode.market.session.FirmTokenBucketRegistry;
import com.soliscode.market.session.MessageWeightTable;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RateLimitConfigReloader;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.RateLimitKeysRegistrar;
import com.soliscode.market.session.RateLimitSettings;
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
///
/// T-0159 (Feature 039 runtime reconfig): the session- and firm-level caps
/// are held in a shared mutable [RateLimitSettings] bean and exposed as
/// runtime-adjustable typed [RateLimitKeys]. A [RateLimitConfigReloader]
/// copies operator-pushed config changes into the settings holder, and
/// every token bucket reads its caps live from that holder — so the venue
/// no longer needs a reboot to change a rate-limit cap, and the
/// `topology-a-ratelimit` system-test profile is retired in favour of
/// runtime reconfig on the shared `topology-a` context.
@Configuration
@Profile({"session-active", "rfq-active", "rfq-standby", "admin-active", "admin-standby"})
@ConditionalOnProperty(name = "market.rate-limit.enabled", havingValue = "true")
public class RateLimitConfiguration {

    private static final int DEFAULT_SESSION_CAPACITY = 100;
    private static final int DEFAULT_SESSION_REFILL = 50;
    private static final int DEFAULT_FIRM_CAPACITY = 100;
    private static final int DEFAULT_FIRM_REFILL = 50;

    /// Creates rate limit configuration.
    public RateLimitConfiguration() {}

    /// Shared, mutable holder for the runtime-adjustable session/firm caps,
    /// seeded from the boot-time YAML values.
    ///
    /// @param rateLimit rate-limit properties
    /// @return the live rate-limit settings holder
    @Bean
    public RateLimitSettings rateLimitSettings(final RateLimitProperties rateLimit) {
        return new RateLimitSettings(
                sessionCapacity(rateLimit),
                sessionRefill(rateLimit),
                firmCapacity(rateLimit),
                firmRefill(rateLimit),
                otrMaxRatio(rateLimit),
                otrAction(rateLimit),
                warningThresholdPct(rateLimit));
    }

    /// Typed `ConfigKey` instances for the runtime-adjustable caps, with
    /// `defaultValue` seeded from the boot-time YAML so a RESET restores the
    /// booted configuration.
    ///
    /// @param rateLimit rate-limit properties
    /// @return the boot-seeded rate-limit keys
    @Bean
    public RateLimitKeys rateLimitKeys(final RateLimitProperties rateLimit) {
        return new RateLimitKeys(
                sessionCapacity(rateLimit),
                sessionRefill(rateLimit),
                firmCapacity(rateLimit),
                firmRefill(rateLimit),
                otrMaxRatio(rateLimit),
                otrAction(rateLimit),
                warningThresholdPct(rateLimit));
    }

    /// Registers the rate-limit caps with the typed-key catalog. Declared
    /// as a `@Bean` (not `@Component`) because `market-session` stays
    /// annotation-free per the constitution.
    ///
    /// @param keys the boot-seeded rate-limit keys
    /// @return the rate-limit keys registrar
    @Bean
    public ConfigKeyRegistrar rateLimitKeysRegistrar(final RateLimitKeys keys) {
        return new RateLimitKeysRegistrar(keys);
    }

    /// Subscribes the live settings holder to runtime changes of the
    /// rate-limit keys and registers the listeners eagerly.
    ///
    /// @param systemConfigService the typed-config service
    /// @param keys the rate-limit keys
    /// @param settings the live settings holder
    /// @return the registered reloader
    @Bean
    public RateLimitConfigReloader rateLimitConfigReloader(
            final SystemConfigService systemConfigService,
            final RateLimitKeys keys,
            final RateLimitSettings settings) {
        RateLimitConfigReloader reloader =
                new RateLimitConfigReloader(systemConfigService, keys, settings);
        reloader.register();
        return reloader;
    }

    /// Creates the message weight table from configuration.
    ///
    /// @param rateLimit rate-limit properties
    /// @return message weight table
    @Bean
    public MessageWeightTable messageWeightTable(final RateLimitProperties rateLimit) {
        if (rateLimit.weights() == null) {
            return MessageWeightTable.allOnes();
        }
        RateLimitProperties.Weights w = rateLimit.weights();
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
    /// Buckets read their caps live from [RateLimitSettings] so runtime
    /// reconfig applies to the eagerly-created firm buckets too.
    ///
    /// @param rateLimit rate-limit properties
    /// @param sessionRegistry participant registry
    /// @param settings the live settings holder
    /// @return firm token bucket registry
    @Bean
    public FirmTokenBucketRegistry firmTokenBucketRegistry(
            final RateLimitProperties rateLimit,
            final SessionRegistry sessionRegistry,
            final RateLimitSettings settings) {
        FirmTokenBucketRegistry registry = new FirmTokenBucketRegistry();
        // Eagerly create a firm bucket for every firm known from the YAML
        // session list. FirmIds are assigned sequentially (1..N) by
        // SessionRegistryConfiguration.
        if (rateLimit.firm() != null && rateLimit.firm().enabled()) {
            for (int firmId = 1; firmId <= sessionRegistry.size(); firmId++) {
                registry.register(firmId, new FirmTokenBucket(
                        settings::firmCapacity,
                        settings::firmRefillPerSecond,
                        settings::generation));
            }
        }
        return registry;
    }

    /// Creates the rate limit checker.
    ///
    /// @param rateLimit rate-limit properties
    /// @param messageWeightTable message weight table
    /// @param firmTokenBucketRegistry firm bucket registry
    /// @param settings the live rate-limit settings holder (runtime-adjustable)
    /// @return rate limit checker
    @Bean
    public RateLimitChecker rateLimitChecker(
            final RateLimitProperties rateLimit,
            final MessageWeightTable messageWeightTable,
            final FirmTokenBucketRegistry firmTokenBucketRegistry,
            final RateLimitSettings settings) {

        boolean firmEnabled = rateLimit.firm() != null && rateLimit.firm().enabled();
        // Warning threshold and OTR threshold/action are read live from the
        // shared settings holder (T-0161), so they are runtime-adjustable.
        return new RateLimitChecker(
                messageWeightTable,
                firmTokenBucketRegistry,
                firmEnabled,
                settings);
    }

    /// Factory for per-session rate-limit contexts. Injected into
    /// `MarketAcceptor` to replace the hard-coded `rateLimitCtx = null`
    /// in `onLogon`. The factory eagerly creates firm buckets from the YAML
    /// session list and supports lazy creation at runtime when
    /// `market.rate-limit.firm.allow-lazy-buckets=true`. Buckets are bound
    /// to the live [RateLimitSettings] holder.
    ///
    /// @param rl rate-limit properties
    /// @param firmBucketRegistry firm bucket registry
    /// @param settings the live settings holder
    /// @return session rate limit context factory
    @Bean
    public SessionRateLimitContextFactory sessionRateLimitContextFactory(
            final RateLimitProperties rl,
            final FirmTokenBucketRegistry firmBucketRegistry,
            final RateLimitSettings settings) {

        int otrWindow = rl.otr() != null ? rl.otr().windowSeconds() : RateLimitProperties.Otr.DEFAULT_WINDOW_SECONDS;
        boolean otrEnabled = rl.otr() != null && rl.otr().maxRatio() != null;
        boolean firmEnabled = rl.firm() != null && rl.firm().enabled();
        boolean allowLazy = rl.firm() != null && rl.firm().allowLazyBuckets();

        return new SessionRateLimitContextFactory(
                settings, otrWindow, otrEnabled,
                firmBucketRegistry, firmEnabled, allowLazy);
    }

    private static int sessionCapacity(final RateLimitProperties rl) {
        return rl.session() != null && rl.session().capacity() != null
                ? rl.session().capacity() : DEFAULT_SESSION_CAPACITY;
    }

    private static int sessionRefill(final RateLimitProperties rl) {
        return rl.session() != null && rl.session().refillPerSecond() != null
                ? rl.session().refillPerSecond() : DEFAULT_SESSION_REFILL;
    }

    private static int firmCapacity(final RateLimitProperties rl) {
        return rl.firm() != null && rl.firm().capacity() != null
                ? rl.firm().capacity() : DEFAULT_FIRM_CAPACITY;
    }

    private static int firmRefill(final RateLimitProperties rl) {
        return rl.firm() != null && rl.firm().refillPerSecond() != null
                ? rl.firm().refillPerSecond() : DEFAULT_FIRM_REFILL;
    }

    private static double otrMaxRatio(final RateLimitProperties rl) {
        // A disabled-OTR deployment has no per-session monitor, so this value
        // is never consulted; fall back to "effectively never breaches".
        if (rl.otr() != null && rl.otr().maxRatio() != null) {
            return rl.otr().maxRatio();
        }
        return Double.MAX_VALUE;
    }

    private static RateLimitChecker.OtrAction otrAction(final RateLimitProperties rl) {
        if (rl.otr() != null && rl.otr().action() != null) {
            return rl.otr().action();
        }
        return RateLimitChecker.OtrAction.MONITOR;
    }

    private static double warningThresholdPct(final RateLimitProperties rl) {
        Double v = rl.warningThresholdPct();
        return v != null ? v : 0.0;
    }
}
