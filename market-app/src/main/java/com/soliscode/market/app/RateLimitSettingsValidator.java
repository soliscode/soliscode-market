/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.RateLimitProperties;
import com.soliscode.market.app.config.SessionRateLimitProperties;
import com.soliscode.market.app.config.SessionsProperties;
import com.soliscode.market.session.RateLimitRanges;
import com.soliscode.market.session.RateLimitSettings;

/// Feature 027's start-up checks of the throttle's settings (T-0375), reported by
/// [MarketConfigValidator] with its others:
///
///  - the retired `market.rate-limit.firm.*` keys are refused, whatever the master switch says
///    (Rule RL-4);
///  - each venue default, weight and per-session override is within its range (Rule RL-3), a
///    per-session refusal naming the session and the field.
final class RateLimitSettingsValidator {

    /// The retired firm-bucket keys (Rule RL-4), refused like `SettlementModes.RETIRED_KEYS`; any other
    /// name under their prefix is refused too.
    static final List<String> FIRM_KEYS = List.of("market.rate-limit.firm.enabled", "market.rate-limit.firm.capacity",
            "market.rate-limit.firm.refill-per-second", "market.rate-limit.firm.allow-lazy-buckets");

    private static final String DEFAULT_ACCEPTOR = "MARKET";

    private final RateLimitProperties rateLimit;
    private final SessionsProperties sessions;
    private final @Nullable FirmsProperties firms;
    private final @Nullable Environment environment;

    RateLimitSettingsValidator(final RateLimitProperties rateLimitArg, final SessionsProperties sessionsArg,
                               final @Nullable FirmsProperties firmsArg, final @Nullable Environment environmentArg) {
        this.rateLimit = rateLimitArg;
        this.sessions = sessionsArg;
        this.firms = firmsArg;
        this.environment = environmentArg;
    }

    /// Adds a refusal for each setting out of its range, and for each retired key set.
    ///
    /// @param errors the refusals
    void validate(final List<String> errors) {
        for (final String key : retiredKeysSet()) {
            errors.add(key + " was retired by T-0375 (Feature 027 Rule RL-4): the FIX session is the only key "
                    + "of the message-rate throttle; remove the market.rate-limit.firm block");
        }
        RateLimitSettings.Defaults d = rateLimit.defaults();
        add(errors, RateLimitRanges.atLeastOne("market.rate-limit.session.capacity", (long) d.capacity()));
        add(errors, RateLimitRanges.atLeastOne("market.rate-limit.session.refill-per-second",
                (long) d.refillPerSecond()));
        add(errors, RateLimitRanges.atLeastOne("market.rate-limit.session.queue.max-messages", d.queueMaxMessages()));
        add(errors, RateLimitRanges.atLeastOne("market.rate-limit.session.queue.max-wait-millis",
                d.queueMaxWaitMillis()));
        add(errors, RateLimitRanges.atLeastOne("market.rate-limit.session.disconnect.max-throttled",
                d.disconnectMaxThrottled()));
        add(errors, RateLimitRanges.atLeastOne("market.rate-limit.session.disconnect.window-seconds",
                d.disconnectWindowSeconds()));
        add(errors, RateLimitRanges.warningThreshold("market.rate-limit.warning-threshold-pct",
                d.warningThresholdPct()));
        RateLimitProperties.Weights w = rateLimit.weights();
        if (w != null) {
            weight(errors, "new-order", w.newOrder());
            weight(errors, "cancel", w.cancel());
            weight(errors, "cancel-replace", w.cancelReplace());
            weight(errors, "mass-cancel", w.massCancel());
            weight(errors, "quote-request", w.quoteRequest());
            weight(errors, "quote", w.quote());
            weight(errors, "quote-response", w.quoteResponse());
            weight(errors, "quote-cancel", w.quoteCancel());
        }
        String acceptor = sessions.acceptorCompId() != null ? sessions.acceptorCompId() : DEFAULT_ACCEPTOR;
        for (final SessionsProperties.SessionConfig s : configuredSessions()) {
            SessionRateLimitProperties o = s.rateLimit();
            if (o != null) {
                String who = "session " + (s.senderCompId() != null ? s.senderCompId() : acceptor) + "->"
                        + s.targetCompId() + " rate-limit.";
                overrides(errors, who, o);
            }
        }
    }

    private void overrides(final List<String> errors, final String who, final SessionRateLimitProperties o) {
        positive(errors, who + "capacity", o.capacity());
        positive(errors, who + "refill-per-second", o.refillPerSecond());
        RateLimitProperties.Queue q = o.queue();
        if (q != null) {
            positive(errors, who + "queue.max-messages", q.maxMessages());
            positive(errors, who + "queue.max-wait-millis", q.maxWaitMillis());
        }
        RateLimitProperties.Disconnect dc = o.disconnect();
        if (dc != null) {
            positive(errors, who + "disconnect.max-throttled", dc.maxThrottled());
            positive(errors, who + "disconnect.window-seconds", dc.windowSeconds());
        }
        Double pct = o.warningThresholdPct();
        if (pct != null) {
            add(errors, RateLimitRanges.warningThreshold(who + "warning-threshold-pct", pct));
        }
    }

    private List<SessionsProperties.SessionConfig> configuredSessions() {
        List<SessionsProperties.SessionConfig> all = new ArrayList<>();
        FirmsProperties f = firms;
        if (f != null && f.firms() != null) {
            for (final FirmsProperties.Firm firm : f.firms()) {
                if (firm.sessions() != null) {
                    all.addAll(firm.sessions());
                }
            }
        }
        if (sessions.list() != null) {
            all.addAll(sessions.list());
        }
        return all;
    }

    /// Returns the retired firm-bucket keys the environment sets, by name.
    private Set<String> retiredKeysSet() {
        Set<String> found = new TreeSet<>();
        Environment env = environment;
        if (env == null) {
            return found;
        }
        for (final String key : FIRM_KEYS) {
            if (env.containsProperty(key)) {
                found.add(key);
            }
        }
        if (env instanceof ConfigurableEnvironment ce) {
            for (final PropertySource<?> source : ce.getPropertySources()) {
                if (source instanceof EnumerablePropertySource<?> e) {
                    for (final String name : e.getPropertyNames()) {
                        String lower = name.toLowerCase(Locale.ROOT);
                        if (lower.startsWith("market.rate-limit.firm.") || lower.startsWith("market.ratelimit.firm.")
                                || lower.startsWith("market_ratelimit_firm_")) {
                            found.add(name);
                        }
                    }
                }
            }
        }
        return found;
    }

    private static void weight(final List<String> errors, final String name, final @Nullable Double v) {
        if (v != null) {
            add(errors, RateLimitRanges.weight("market.rate-limit.weights." + name, v));
        }
    }

    private static void positive(final List<String> errors, final String field, final @Nullable Integer v) {
        if (v != null) {
            add(errors, RateLimitRanges.atLeastOne(field, v));
        }
    }

    private static void add(final List<String> errors, final @Nullable String refusal) {
        if (refusal != null) {
            errors.add(refusal);
        }
    }
}
