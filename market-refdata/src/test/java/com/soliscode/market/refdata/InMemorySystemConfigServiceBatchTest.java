/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.ConfigUpdate;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [InMemorySystemConfigService#applyAll] (all-or-nothing batches validated against
/// the proposed post-state) and the rejections of [InMemorySystemConfigService#reset].
@Tag("unit")
class InMemorySystemConfigServiceBatchTest {

    private static final ConfigKey<Long> LOW = new ConfigKey<>("test.band.low", Long.class, 10L,
            Mutability.LIVE, TakesEffect.IMMEDIATE, Validator.alwaysValid());

    /// Valid only when not below LOW, as LOW would be after the change.
    private static final ConfigKey<Long> HIGH = new ConfigKey<>("test.band.high", Long.class, 100L,
            Mutability.LIVE, TakesEffect.IMMEDIATE,
            (v, s) -> v >= s.get(LOW) ? ValidationResult.OK : ValidationResult.reject("BELOW_LOW", "below low"));

    private static final ConfigKey<Integer> FIXED = new ConfigKey<>("test.fixed", Integer.class, 1,
            Mutability.IMMUTABLE, TakesEffect.IMMEDIATE, Validator.alwaysValid());

    private static final ConfigKey<Long> RISK_ONLY = new ConfigKey<>("test.risk.only", Long.class, 5L,
            Mutability.LIVE, TakesEffect.IMMEDIATE, ConfigRole.RISK_ADMIN, Validator.alwaysValid());

    private final Principal operator = new Principal("alice", Set.of("VENUE_OPERATOR"), "rest:test");
    private final Principal nobody = new Principal("bob", Set.of(), "rest:test");

    private static Throwable causeOf(final CompletableFuture<Void> future) {
        try {
            future.get();
        } catch (final ExecutionException e) {
            return e.getCause();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
        throw new AssertionError("expected the future to fail");
    }

    @Test
    @DisplayName("applyAll needs a reason; an empty or null batch changes nothing")
    void applyAllReasonAndEmptyBatch() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        assertThat(causeOf(svc.applyAll(List.of(new ConfigUpdate<>(LOW, 20L)), operator, " ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("reason is mandatory for configuration changes");
        assertThat(causeOf(svc.applyAll(List.of(new ConfigUpdate<>(LOW, 20L)), operator, null)))
                .hasMessage("reason is mandatory for configuration changes");
        assertThat(svc.applyAll(List.of(), operator, "noop").get()).isNull();
        assertThat(svc.applyAll(null, operator, "noop").get()).isNull();
        assertThat(svc.get(LOW)).isEqualTo(10L);
    }

    @Test
    @DisplayName("applyAll validates each entry against the batch's post-state, then applies all and notifies")
    void applyAllSeesTheProposedPostState() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        List<String> heard = new ArrayList<>();
        svc.onChange(LOW, (k, o, n, src) -> heard.add("low " + o + "->" + n + " high=" + svc.get(HIGH)));
        svc.onChange(HIGH, (k, o, n, src) -> heard.add("high " + o + "->" + n));

        // HIGH 150 alone is valid against LOW 10; with LOW 200 in the same batch it is not.
        Throwable refused = causeOf(svc.applyAll(
                List.of(new ConfigUpdate<>(LOW, 200L), new ConfigUpdate<>(HIGH, 150L)), operator, "raise"));
        assertThat(refused).isInstanceOf(ConfigValidationException.class);
        assertThat(((ConfigValidationException) refused).result().code()).isEqualTo("BELOW_LOW");
        assertThat(svc.get(LOW)).isEqualTo(10L);
        assertThat(svc.get(HIGH)).isEqualTo(100L);
        assertThat(heard).isEmpty();

        // HIGH 50 against an unbatched LOW (its current 10) is valid; both apply before any listener runs.
        svc.applyAll(List.of(new ConfigUpdate<>(LOW, 40L), new ConfigUpdate<>(HIGH, 50L)), operator, "narrow").get();
        assertThat(svc.get(LOW)).isEqualTo(40L);
        assertThat(svc.get(HIGH)).isEqualTo(50L);
        assertThat(heard).containsExactly("low 10->40 high=50", "high 100->50");

        heard.clear();
        svc.applyAll(List.of(new ConfigUpdate<>(HIGH, 60L)), operator, "high only").get();
        assertThat(heard).containsExactly("high 50->60");
    }

    @Test
    @DisplayName("applyAll refuses the whole batch for an immutable key or a key the principal may not change")
    void applyAllRefusesImmutableAndForbiddenEntries() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();

        Throwable immutable = causeOf(svc.applyAll(
                List.of(new ConfigUpdate<>(LOW, 20L), new ConfigUpdate<>(FIXED, 2)), operator, "r"));
        assertThat(((ConfigValidationException) immutable).result().code()).isEqualTo("IMMUTABLE");
        assertThat(immutable).hasMessageContaining("key test.fixed is IMMUTABLE");

        Throwable forbidden = causeOf(svc.applyAll(List.of(new ConfigUpdate<>(RISK_ONLY, 6L)), nobody, "r"));
        assertThat(((ConfigValidationException) forbidden).result().code()).isEqualTo("FORBIDDEN");
        assertThat(forbidden).hasMessageContaining("principal lacks required role RISK_ADMIN for key test.risk.only");

        assertThat(svc.get(LOW)).isEqualTo(10L);
        assertThat(svc.get(RISK_ONLY)).isEqualTo(5L);
    }

    @Test
    @DisplayName("reset refuses a missing reason, an immutable key and a missing role, leaving the value")
    void resetRejections() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService();
        svc.set(RISK_ONLY, 7L, operator, "set").get();

        assertThatThrownBy(() -> svc.reset(RISK_ONLY, operator, "").get())
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reason is mandatory for configuration changes");
        Throwable immutable = causeOf(svc.reset(FIXED, operator, "r"));
        assertThat(((ConfigValidationException) immutable).result().code()).isEqualTo("IMMUTABLE");
        Throwable forbidden = causeOf(svc.reset(RISK_ONLY, nobody, "r"));
        assertThat(((ConfigValidationException) forbidden).result().code()).isEqualTo("FORBIDDEN");
        assertThat(svc.get(RISK_ONLY)).isEqualTo(7L);

        svc.reset(RISK_ONLY, operator, "r").get();
        assertThat(svc.get(RISK_ONLY)).isEqualTo(5L);
    }
}
