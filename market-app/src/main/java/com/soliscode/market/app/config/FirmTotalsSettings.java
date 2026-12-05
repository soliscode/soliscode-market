/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

import org.springframework.core.env.Environment;

import com.soliscode.market.session.PublishedTotalsGuard;

/// T-0584 (ADR 058, "Settings") — a gateway's settings for its copy of the published totals, read
/// on a matching cluster with more than one gateway.
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `market.session.firm-totals.max-age` | 1 s | the copy's largest age before `when-stale` applies; 10 ms to 1 s |
/// | `market.session.firm-totals.when-stale` | `reject` | `reject` or `continue` |
public final class FirmTotalsSettings {

    /// The largest allowed age of the copy.
    public static final String MAX_AGE = "market.session.firm-totals.max-age";
    /// What a stale copy does.
    public static final String WHEN_STALE = "market.session.firm-totals.when-stale";
    /// The default largest age.
    public static final Duration DEFAULT_MAX_AGE = Duration.ofSeconds(1);
    private static final Duration LEAST_MAX_AGE = Duration.ofMillis(10);

    private FirmTotalsSettings() {
    }

    /// The largest allowed age of the copy.
    ///
    /// @param environment the venue's configuration
    /// @return the age
    public static Duration maxAge(final Environment environment) {
        return environment.getProperty(MAX_AGE, Duration.class, DEFAULT_MAX_AGE);
    }

    /// What a stale copy does.
    ///
    /// @param environment the venue's configuration
    /// @return the setting
    /// @throws IllegalArgumentException if it is neither `reject` nor `continue`
    public static PublishedTotalsGuard.WhenStale whenStale(final Environment environment) {
        return PublishedTotalsGuard.WhenStale.valueOf(
                environment.getProperty(WHEN_STALE, "reject").trim().toUpperCase(Locale.ROOT));
    }

    /// Adds a message to `errors` for each setting that is out of its range.
    ///
    /// @param environment the venue's configuration
    /// @param errors where the messages go
    public static void validate(final Environment environment, final List<String> errors) {
        Duration age;
        try {
            age = maxAge(environment);
        } catch (final RuntimeException e) { // Spring's conversion failure, or an illegal argument
            errors.add(MAX_AGE + " is not a duration: " + e.getMessage());
            return;
        }
        if (age.compareTo(LEAST_MAX_AGE) < 0 || age.compareTo(DEFAULT_MAX_AGE) > 0) {
            errors.add(MAX_AGE + " is " + age + "; it must be from 10 ms to 1 s (ADR 058, section 5)");
        }
        try {
            whenStale(environment);
        } catch (final IllegalArgumentException e) {
            errors.add(WHEN_STALE + " is '" + environment.getProperty(WHEN_STALE) + "'; it must be reject or "
                    + "continue");
        }
    }
}
