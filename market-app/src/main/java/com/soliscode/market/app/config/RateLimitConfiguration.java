/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import com.soliscode.market.api.ConfigKeyRegistrar;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.session.MessageWeightTable;
import com.soliscode.market.session.RateLimitChecker;
import com.soliscode.market.session.RateLimitConfigReloader;
import com.soliscode.market.session.RateLimitKeys;
import com.soliscode.market.session.RateLimitKeysRegistrar;
import com.soliscode.market.session.RateLimitMetrics;
import com.soliscode.market.session.RateLimitSettings;
import com.soliscode.market.session.SessionRateLimitContextFactory;
import com.soliscode.market.session.SessionRateLimitOverride;
import com.soliscode.market.session.SessionRateLimitOverrides;

import io.micrometer.core.instrument.MeterRegistry;

/// Wires the message-rate throttle and order-to-trade ratio monitoring (Feature 027).
///
/// T-0375: wired whatever `market.rate-limit.enabled` says (Rule RL-11). The switch is a field of
/// the [RateLimitSettings], read on each message and adjustable at runtime; every session gets its
/// throttle state at logon. Order-to-trade monitoring runs when `otr.max-ratio` is set, whatever
/// the switch says.
///
/// The venue defaults and each configured session's overrides (Rule RL-3) are runtime-adjustable
/// typed keys ([RateLimitKeys], Rule RL-19), copied into the live settings by the
/// [RateLimitConfigReloader].
@Configuration
@Profile({"session-active", "rfq-active", "rfq-standby", "admin-active", "admin-standby"})
public class RateLimitConfiguration {

    /// The venue's CompID on a session when neither the session nor `market.sessions` names one.
    static final String DEFAULT_ACCEPTOR_COMP_ID = "MARKET";

    /// Creates rate limit configuration.
    public RateLimitConfiguration() {}

    /// The venue defaults, live, seeded from the boot configuration.
    ///
    /// @param rateLimit rate-limit properties
    /// @return the live rate-limit settings holder
    @Bean
    public RateLimitSettings rateLimitSettings(final RateLimitProperties rateLimit) {
        return new RateLimitSettings(rateLimit.defaults());
    }

    /// The configured order-entry sessions' overrides, from `market.firms[].sessions[]` and
    /// `market.sessions.list[]`, each session present whether or not it overrides anything.
    ///
    /// @param firms firm properties
    /// @param sessions session properties
    /// @return the overrides
    @Bean
    public SessionRateLimitOverrides sessionRateLimitOverrides(final FirmsProperties firms,
                                                               final SessionsProperties sessions) {
        String acceptor = sessions.acceptorCompId() != null ? sessions.acceptorCompId() : DEFAULT_ACCEPTOR_COMP_ID;
        List<SessionRateLimitOverrides.Entry> entries = new ArrayList<>();
        if (firms.firms() != null) {
            for (final FirmsProperties.Firm firm : firms.firms()) {
                if (firm.sessions() != null) {
                    for (final SessionsProperties.SessionConfig s : firm.sessions()) {
                        add(entries, acceptor, s);
                    }
                }
            }
        }
        if (sessions.list() != null) {
            for (final SessionsProperties.SessionConfig s : sessions.list()) {
                add(entries, acceptor, s);
            }
        }
        return new SessionRateLimitOverrides(entries);
    }

    /// The runtime keys of the venue defaults and the per-session overrides, their defaults the
    /// boot values, so that a RESET restores the booted configuration.
    ///
    /// @param rateLimit rate-limit properties
    /// @param overrides the configured sessions' overrides
    /// @return the keys
    @Bean
    public RateLimitKeys rateLimitKeys(final RateLimitProperties rateLimit,
                                       final SessionRateLimitOverrides overrides) {
        return new RateLimitKeys(rateLimit.defaults(), overrides);
    }

    /// Registers the rate-limit keys with the typed-key catalog. Declared as a `@Bean` (not
    /// `@Component`) because `market-session` stays annotation-free per the constitution.
    ///
    /// @param keys the boot-seeded rate-limit keys
    /// @return the rate-limit keys registrar
    @Bean
    public ConfigKeyRegistrar rateLimitKeysRegistrar(final RateLimitKeys keys) {
        return new RateLimitKeysRegistrar(keys);
    }

    /// The message weights (Rule RL-2).
    ///
    /// @param rateLimit rate-limit properties
    /// @return message weight table
    @Bean
    public MessageWeightTable messageWeightTable(final RateLimitProperties rateLimit) {
        RateLimitProperties.Weights w = rateLimit.weights();
        if (w == null) {
            return MessageWeightTable.defaults();
        }
        return MessageWeightTable.of(w.newOrder(), w.cancel(), w.cancelReplace(), w.massCancel(),
                w.quoteRequest(), w.quote(), w.quoteResponse(), w.quoteCancel());
    }

    /// The rate-limit metrics (Rule RL-9), in Micrometer when a registry is present.
    ///
    /// @param meterRegistry the meter registry, if any
    /// @return the metrics
    @Bean
    public RateLimitMetrics rateLimitMetrics(final ObjectProvider<MeterRegistry> meterRegistry) {
        MeterRegistry registry = meterRegistry.getIfAvailable();
        return registry != null ? new MicrometerRateLimitMetrics(registry) : RateLimitMetrics.NOOP;
    }

    /// The throttle's decisions.
    ///
    /// @param messageWeightTable message weight table
    /// @param settings the live rate-limit settings holder
    /// @param metrics the rate-limit metrics
    /// @return rate limit checker
    @Bean
    public RateLimitChecker rateLimitChecker(final MessageWeightTable messageWeightTable,
                                             final RateLimitSettings settings, final RateLimitMetrics metrics) {
        return new RateLimitChecker(messageWeightTable, settings, metrics);
    }

    /// Creates each session's rate-limit state at logon. Logs, at boot, each capacity below the
    /// largest weight.
    ///
    /// @param rl rate-limit properties
    /// @param settings the live settings holder
    /// @param checker the throttle's decisions
    /// @param overrides the configured sessions' overrides
    /// @return session rate limit context factory
    @Bean
    public SessionRateLimitContextFactory sessionRateLimitContextFactory(
            final RateLimitProperties rl, final RateLimitSettings settings, final RateLimitChecker checker,
            final SessionRateLimitOverrides overrides) {
        SessionRateLimitContextFactory factory = new SessionRateLimitContextFactory(settings, checker, overrides,
                rl.otrWindowSeconds(), rl.otrEnabled(), rl.extensionDefaults());
        factory.warnIfCapacityBelowWeights();
        return factory;
    }

    /// Subscribes the live settings and overrides to runtime changes of the rate-limit keys.
    ///
    /// @param systemConfigService the typed-config service
    /// @param keys the rate-limit keys
    /// @param settings the live settings holder
    /// @param factory logs a capacity below the largest weight after a change
    /// @return the registered reloader
    @Bean
    public RateLimitConfigReloader rateLimitConfigReloader(
            final SystemConfigService systemConfigService,
            final RateLimitKeys keys,
            final RateLimitSettings settings,
            final SessionRateLimitContextFactory factory) {
        RateLimitConfigReloader reloader = new RateLimitConfigReloader(systemConfigService, keys, settings,
                factory::warnIfCapacityBelowWeights);
        reloader.register();
        return reloader;
    }

    private static void add(final List<SessionRateLimitOverrides.Entry> entries, final String acceptor,
                            final SessionsProperties.SessionConfig s) {
        String type = s.sessionType() != null ? s.sessionType().toUpperCase(Locale.ROOT) : "ORDER_ENTRY";
        if ("DROP_COPY".equals(type) || "MARKET_DATA".equals(type)) {
            return;
        }
        String sender = s.senderCompId() != null ? s.senderCompId() : acceptor;
        SessionRateLimitProperties rl = s.rateLimit();
        SessionRateLimitOverride.Values values = rl != null ? rl.values() : SessionRateLimitOverride.Values.NONE;
        entries.add(SessionRateLimitOverrides.Entry.of(sender, s.targetCompId(), values));
    }
}
