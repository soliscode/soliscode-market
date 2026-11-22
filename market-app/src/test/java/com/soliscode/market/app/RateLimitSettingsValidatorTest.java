/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.app.config.FirmsProperties;
import com.soliscode.market.app.config.RateLimitProperties;
import com.soliscode.market.app.config.SessionRateLimitProperties;
import com.soliscode.market.app.config.SessionsProperties;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0375 (Feature 027 Rules RL-3, RL-4): start-up refuses the retired firm-bucket keys and every
/// throttle setting out of its range, a per-session one naming the session and the field.
@Tag("unit")
class RateLimitSettingsValidatorTest {

    private final Map<String, Object> keys = new HashMap<>();
    private final List<SessionsProperties.SessionConfig> sessions = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private @Nullable FirmsProperties firms;

    private void run(final RateLimitProperties rl) {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", keys));
        new RateLimitSettingsValidator(rl,
                new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", sessions, null), firms, env)
                .validate(errors);
    }

    private static RateLimitProperties enabled(final boolean on) {
        return new RateLimitProperties(on, null, null, null, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("AC-RL-44: any market.rate-limit.firm key is refused, naming it, whatever the switch says")
    void firmKeysRefused(final boolean on) {
        keys.put("market.rate-limit.firm.enabled", "true");
        keys.put("market.rate-limit.firm.capacity", "20");
        run(enabled(on));
        assertThat(errors).hasSize(2);
        assertThat(errors).anyMatch(e -> e.startsWith("market.rate-limit.firm.enabled was retired"));
        assertThat(errors).anyMatch(e -> e.startsWith("market.rate-limit.firm.capacity was retired"));
    }

    @Test
    @DisplayName("AC-RL-44: a firm key in any of Spring's spellings is refused, naming it as set")
    void firmKeysRefusedInEverySpelling() {
        keys.put("market.ratelimit.firm.capacity", "20");
        keys.put("MARKET_RATELIMIT_FIRM_ENABLED", "true");
        keys.put("market.rate-limit.firm.anything", "x");
        keys.put("market.rate-limit.session.capacity", "20");
        run(enabled(true));
        assertThat(errors).extracting(e -> e.substring(0, e.indexOf(" was retired")))
                .containsExactlyInAnyOrder("market.ratelimit.firm.capacity", "MARKET_RATELIMIT_FIRM_ENABLED",
                        "market.rate-limit.firm.anything");
    }

    @Test
    @DisplayName("without an environment, or with one that lists no keys, only the bound settings are checked")
    void noEnvironmentOrAnUnlistedOne() {
        new RateLimitSettingsValidator(enabled(true),
                new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", sessions, null), null, null)
                .validate(errors);
        assertThat(errors).isEmpty();
        org.springframework.core.env.Environment plain = org.mockito.Mockito.mock(
                org.springframework.core.env.Environment.class);
        org.mockito.Mockito.when(plain.containsProperty("market.rate-limit.firm.enabled")).thenReturn(true);
        new RateLimitSettingsValidator(enabled(true),
                new SessionsProperties(null, null, null, 0, 0, 0, 0, "MARKET", sessions, null), null, plain)
                .validate(errors);
        assertThat(errors).singleElement().asString().startsWith("market.rate-limit.firm.enabled was retired");
    }

    @Test
    @DisplayName("the documented defaults start")
    void defaultsStart() {
        run(enabled(false));
        assertThat(errors).isEmpty();
    }

    @Test
    @DisplayName("a venue default out of range is refused, naming its key")
    void venueRanges() {
        RateLimitProperties rl = new RateLimitProperties(true,
                new RateLimitProperties.Session(0, 5, null, new RateLimitProperties.Queue(0, 1),
                        new RateLimitProperties.Disconnect(true, 1, 0), null),
                new RateLimitProperties.Weights(-1.0, null, null, null, null, null, null, null), 100.0, null);
        run(rl);
        assertThat(errors).anySatisfy(e -> assertThat(e).startsWith("market.rate-limit.session.capacity"))
                .anySatisfy(e -> assertThat(e).startsWith("market.rate-limit.session.queue.max-messages"))
                .anySatisfy(e -> assertThat(e).startsWith("market.rate-limit.session.disconnect.window-seconds"))
                .anySatisfy(e -> assertThat(e).startsWith("market.rate-limit.weights.new-order"))
                .anySatisfy(e -> assertThat(e).startsWith("market.rate-limit.warning-threshold-pct"))
                .hasSize(5);
    }

    @Test
    @DisplayName("AC-RL-43: a per-session override out of range is refused, naming the session and the field")
    void sessionRanges() {
        SessionRateLimitProperties bad = new SessionRateLimitProperties(null, 0, null, null,
                new RateLimitProperties.Queue(null, 0), null, 150.0, null);
        sessions.add(new SessionsProperties.SessionConfig(null, "HFT", 30, true, null, null, null, null, null,
                null, bad));
        firms = new FirmsProperties(List.of(new FirmsProperties.Firm("Firm", 1, false,
                List.of(new SessionsProperties.SessionConfig("VENUE", "F1", 30, true, null, null, null, null, null,
                        null, new SessionRateLimitProperties(null, null, -1, null, null, null, null, null))),
                null)));
        run(enabled(true));
        assertThat(errors).containsExactlyInAnyOrder(
                "session VENUE->F1 rate-limit.refill-per-second must be at least 1; got -1",
                "session MARKET->HFT rate-limit.capacity must be at least 1; got 0",
                "session MARKET->HFT rate-limit.queue.max-wait-millis must be at least 1; got 0",
                "session MARKET->HFT rate-limit.warning-threshold-pct must be 0, or greater than 0 and less than "
                        + "100; got 150.0");
    }
}
