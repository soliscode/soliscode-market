/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.ConfigSnapshot;
import com.soliscode.market.api.ConfigValidationException;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Feature 031 Phase 1 unit coverage for `InMemorySystemConfigService`.
///
/// Validates the typed-key overlay, listener fan-out, validator
/// integration, mutability gating, mandatory-reason rejection, and the
/// legacy `ConfigProvider` back-compat bridge.
@Tag("unit")
class InMemorySystemConfigServiceTest {

    private static final ConfigKey<Long> LIMIT_KEY = new ConfigKey<>(
            "test.risk.max-order-notional",
            Long.class,
            1_000_000L,
            Mutability.LIVE,
            TakesEffect.PER_ORDER,
            (v, s) -> v > 0
                    ? ValidationResult.OK
                    : ValidationResult.reject("OUT_OF_RANGE", "must be positive"));

    private static final ConfigKey<Integer> IMMUTABLE_KEY = new ConfigKey<>(
            "test.matching.thread-count",
            Integer.class,
            4,
            Mutability.IMMUTABLE,
            TakesEffect.IMMEDIATE,
            Validator.alwaysValid());

    private static final ConfigKey<Boolean> FLAG_KEY = new ConfigKey<>(
            "test.rate-limit.enabled",
            Boolean.class,
            Boolean.FALSE,
            Mutability.LIVE,
            TakesEffect.IMMEDIATE,
            Validator.alwaysValid());

    private Principal admin;

    @BeforeEach
    void setUp() {
        admin = new Principal("alice", Set.of("VENUE_OPERATOR"), "rest:test");
    }

    @Test
    @DisplayName("get returns default when key unset")
    void getReturnsDefaultWhenKeyUnset() {
        SystemConfigService svc = new InMemorySystemConfigService();
        assertThat(svc.get(LIMIT_KEY)).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("set overrides default and fires listener")
    void setOverridesDefaultAndFiresListener() throws Exception {
        SystemConfigService svc = new InMemorySystemConfigService();
        List<Long> seenValues = new ArrayList<>();
        svc.onChange(LIMIT_KEY, (k, oldV, newV, src) -> seenValues.add(newV));

        svc.set(LIMIT_KEY, 5_000_000L, admin, "raise for EOD").get();

        assertThat(svc.get(LIMIT_KEY)).isEqualTo(5_000_000L);
        assertThat(seenValues).containsExactly(5_000_000L);
    }

    @Test
    @DisplayName("set rejects when validator fails")
    void setRejectsWhenValidatorFails() {
        SystemConfigService svc = new InMemorySystemConfigService();
        CompletableFuture<Void> future =
                svc.set(LIMIT_KEY, -1L, admin, "attempt negative");

        assertThat(future).isCompletedExceptionally();
        ConfigValidationException cve = extractValidationException(future);
        assertThat(cve.result().code()).isEqualTo("OUT_OF_RANGE");
        assertThat(cve.result().reason()).contains("must be positive");
        // State unchanged.
        assertThat(svc.get(LIMIT_KEY)).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("set rejects when reason missing")
    void setRejectsWhenReasonMissing() {
        SystemConfigService svc = new InMemorySystemConfigService();
        CompletableFuture<Void> future =
                svc.set(LIMIT_KEY, 2_000_000L, admin, "");

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("reason is mandatory");
    }

    @Test
    @DisplayName("set rejects when key is immutable")
    void setRejectsWhenKeyIsImmutable() {
        SystemConfigService svc = new InMemorySystemConfigService();
        CompletableFuture<Void> future =
                svc.set(IMMUTABLE_KEY, 8, admin, "tuning");

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get)
                .hasCauseInstanceOf(ConfigValidationException.class)
                .hasMessageContaining("IMMUTABLE");
    }

    @Test
    @DisplayName("reset reverts to default and fires listener")
    void resetRevertsToDefaultAndFiresListener() throws Exception {
        SystemConfigService svc = new InMemorySystemConfigService();
        svc.set(LIMIT_KEY, 5_000_000L, admin, "raise").get();

        List<Long> seenValues = new ArrayList<>();
        svc.onChange(LIMIT_KEY, (k, oldV, newV, src) -> seenValues.add(newV));

        svc.reset(LIMIT_KEY, admin, "revert to baseline").get();

        assertThat(svc.get(LIMIT_KEY)).isEqualTo(1_000_000L);
        assertThat(seenValues).containsExactly(1_000_000L);
    }

    /// T-0195: with the legacy provider the venue wires (SystemConfigCoreConfiguration), a set is
    /// mirrored into it and get() falls back to it — a reset must revert the mirror too, or the key
    /// keeps reporting the overridden value (found by the admin UI's config panel).
    @Test
    @DisplayName("reset with a legacy mirror reverts to default")
    void resetWithALegacyMirrorRevertsToDefault() throws Exception {
        InMemorySystemConfigService svc = new InMemorySystemConfigService(new InMemoryConfigProvider());
        svc.set(LIMIT_KEY, 5_000_000L, admin, "raise").get();

        svc.reset(LIMIT_KEY, admin, "revert to baseline").get();

        assertThat(svc.get(LIMIT_KEY)).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("a replayed reset with a legacy mirror reverts to default")
    void aReplayedResetWithALegacyMirrorRevertsToDefault() {
        InMemorySystemConfigService svc = new InMemorySystemConfigService(new InMemoryConfigProvider());
        svc.applyReplayed(LIMIT_KEY, 5_000_000L);

        svc.applyReplayed(LIMIT_KEY, null);

        assertThat(svc.get(LIMIT_KEY)).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("listener receives old and new values")
    void listenerReceivesOldAndNewValues() throws Exception {
        SystemConfigService svc = new InMemorySystemConfigService();
        List<long[]> transitions = new ArrayList<>();
        svc.onChange(LIMIT_KEY,
                (k, oldV, newV, src) -> transitions.add(new long[] { oldV, newV }));

        svc.set(LIMIT_KEY, 2_000_000L, admin, "first").get();
        svc.set(LIMIT_KEY, 3_000_000L, admin, "second").get();

        assertThat(transitions).hasSize(2);
        assertThat(transitions.get(0)).containsExactly(1_000_000L, 2_000_000L);
        assertThat(transitions.get(1)).containsExactly(2_000_000L, 3_000_000L);
    }

    @Test
    @DisplayName("listener exception does not block other listeners")
    void listenerExceptionDoesNotBlockOtherListeners() throws Exception {
        SystemConfigService svc = new InMemorySystemConfigService();
        List<Long> captured = new ArrayList<>();
        svc.onChange(LIMIT_KEY, (k, oldV, newV, src) -> {
            throw new RuntimeException("boom");
        });
        svc.onChange(LIMIT_KEY, (k, oldV, newV, src) -> captured.add(newV));

        svc.set(LIMIT_KEY, 2_000_000L, admin, "test").get();

        assertThat(captured).containsExactly(2_000_000L);
    }

    @Test
    @DisplayName("boolean key roundtrips")
    void booleanKeyRoundtrips() throws Exception {
        SystemConfigService svc = new InMemorySystemConfigService();
        assertThat(svc.get(FLAG_KEY)).isFalse();

        svc.set(FLAG_KEY, Boolean.TRUE, admin, "enable").get();

        assertThat(svc.get(FLAG_KEY)).isTrue();
    }

    @Test
    @DisplayName("snapshot reads current values")
    void snapshotReadsCurrentValues() throws Exception {
        SystemConfigService svc = new InMemorySystemConfigService();
        svc.set(LIMIT_KEY, 7_000_000L, admin, "test").get();

        ConfigSnapshot snap = svc.snapshot();
        assertThat(snap.get(LIMIT_KEY)).isEqualTo(7_000_000L);
        assertThat(snap.get(FLAG_KEY)).isFalse();
    }

    @Test
    @DisplayName("validator sees consistent snapshot")
    void validatorSeesConsistentSnapshot() throws Exception {
        // Cross-key invariant: LIMIT_KEY cannot exceed 10x FLAG_KEY-style
        // reference. For simplicity use two keys and assert the validator
        // reads the current snapshot value of a cross-reference.
        ConfigKey<Long> referenceKey = new ConfigKey<>(
                "test.reference",
                Long.class,
                100L,
                Mutability.LIVE,
                TakesEffect.IMMEDIATE,
                Validator.alwaysValid());
        ConfigKey<Long> boundedKey = new ConfigKey<>(
                "test.bounded",
                Long.class,
                50L,
                Mutability.LIVE,
                TakesEffect.IMMEDIATE,
                (v, snap) -> v <= snap.get(referenceKey) * 10
                        ? ValidationResult.OK
                        : ValidationResult.reject("CROSS_KEY_INVARIANT",
                                "bounded must be <= 10 * reference"));

        SystemConfigService svc = new InMemorySystemConfigService();
        svc.set(referenceKey, 50L, admin, "lower reference").get();

        // Now bounded can only be up to 500.
        CompletableFuture<Void> rejected =
                svc.set(boundedKey, 600L, admin, "too high");
        ConfigValidationException cve = extractValidationException(rejected);
        assertThat(cve.result().code()).isEqualTo("CROSS_KEY_INVARIANT");

        svc.set(boundedKey, 400L, admin, "OK").get();
        assertThat(svc.get(boundedKey)).isEqualTo(400L);
    }

    // ------------------------------------------------------------------
    // Legacy ConfigProvider bridge
    // ------------------------------------------------------------------

    @Test
    @DisplayName("legacy bridge mirrors long sets")
    void legacyBridgeMirrorsLongSets() throws Exception {
        ConfigProvider legacy = new InMemoryConfigProvider();
        SystemConfigService svc = new InMemorySystemConfigService(legacy);

        svc.set(LIMIT_KEY, 9_000_000L, admin, "test").get();

        assertThat(legacy.getLong(LIMIT_KEY.name(), -1L)).isEqualTo(9_000_000L);
    }

    @Test
    @DisplayName("legacy bridge surfaces legacy values on get")
    void legacyBridgeSurfacesLegacyValuesOnGet() {
        ConfigProvider legacy = new InMemoryConfigProvider();
        legacy.set(LIMIT_KEY.name(), 12_345L);

        SystemConfigService svc = new InMemorySystemConfigService(legacy);

        assertThat(svc.get(LIMIT_KEY)).isEqualTo(12_345L);
    }

    @Test
    @DisplayName("legacy bridge boolean key mirrors as long flag")
    void legacyBridgeBooleanKeyMirrorsAsLongFlag() throws Exception {
        ConfigProvider legacy = new InMemoryConfigProvider();
        SystemConfigService svc = new InMemorySystemConfigService(legacy);

        svc.set(FLAG_KEY, Boolean.TRUE, admin, "enable").get();

        assertThat(legacy.getLong(FLAG_KEY.name(), -1L)).isEqualTo(1L);
    }

    private static ConfigValidationException extractValidationException(
            final CompletableFuture<Void> future) {
        try {
            future.get();
            throw new AssertionError("expected failure; future completed normally");
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof ConfigValidationException cve) {
                return cve;
            }
            throw new AssertionError("expected ConfigValidationException, got " + e.getCause(), e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("validation exception exposes result")
    void validationExceptionExposesResult() {
        SystemConfigService svc = new InMemorySystemConfigService();
        CompletableFuture<Void> future =
                svc.set(LIMIT_KEY, 0L, admin, "zero");

        assertThatThrownBy(future::get)
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ConfigValidationException.class);

        try {
            future.get();
        } catch (final Exception e) {
            ConfigValidationException cve =
                    (ConfigValidationException) Objects.requireNonNull(e.getCause());
            assertThat(cve.result().valid()).isFalse();
            assertThat(cve.result().code()).isEqualTo("OUT_OF_RANGE");
            assertThat(cve.result().reason()).contains("must be positive");
        }
    }
}
