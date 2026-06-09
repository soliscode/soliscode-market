package com.soliscode.market.session;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [RateLimitKeys] (T-0164): per-boot ConfigKey construction,
/// classification (LIVE / IMMEDIATE / VENUE_OPERATOR), and validators.
@Tag("unit")
class RateLimitKeysTest {

    private RateLimitKeys keys;

    @BeforeEach
    void setUp() {
        keys = new RateLimitKeys(
                /*sessionCapacity*/ 100,
                /*sessionRefill*/ 50,
                /*firmCapacity*/ 200,
                /*firmRefill*/ 80,
                /*otrMaxRatio*/ 4.0,
                RateLimitChecker.OtrAction.MONITOR,
                /*warningThreshold*/ 90.0);
    }

    @Test
    void integerKeys_seedDefaultsFromBootConfig() {
        assertThat(keys.sessionCapacity().defaultValue()).isEqualTo(100);
        assertThat(keys.sessionRefillPerSecond().defaultValue()).isEqualTo(50);
        assertThat(keys.firmCapacity().defaultValue()).isEqualTo(200);
        assertThat(keys.firmRefillPerSecond().defaultValue()).isEqualTo(80);
    }

    @Test
    void doubleAndEnumKeys_seedDefaultsFromBootConfig() {
        assertThat(keys.otrMaxRatio().defaultValue()).isEqualTo(4.0);
        assertThat(keys.otrAction().defaultValue()).isEqualTo(RateLimitChecker.OtrAction.MONITOR);
        assertThat(keys.warningThresholdPct().defaultValue()).isEqualTo(90.0);
    }

    @Test
    void allKeys_areLiveImmediateVenueOperator() {
        for (ConfigKey<?> key : keys.all()) {
            assertThat(key.mutability())
                    .as("mutability of %s", key.name()).isEqualTo(Mutability.LIVE);
            assertThat(key.takesEffect())
                    .as("takesEffect of %s", key.name()).isEqualTo(TakesEffect.IMMEDIATE);
            assertThat(key.requiredRole())
                    .as("role of %s", key.name()).isEqualTo(ConfigRole.VENUE_OPERATOR);
        }
    }

    @Test
    void all_returnsSevenKeysInStableOrder() {
        List<ConfigKey<?>> all = keys.all();
        assertThat(all).hasSize(7);
        assertThat(all.stream().map(ConfigKey::name).toList()).containsExactly(
                RateLimitKeys.SESSION_CAPACITY_NAME,
                RateLimitKeys.SESSION_REFILL_NAME,
                RateLimitKeys.FIRM_CAPACITY_NAME,
                RateLimitKeys.FIRM_REFILL_NAME,
                RateLimitKeys.OTR_MAX_RATIO_NAME,
                RateLimitKeys.OTR_ACTION_NAME,
                RateLimitKeys.WARNING_THRESHOLD_NAME);
        // Same instances returned each call (no per-call allocation of keys).
        assertThat(keys.all()).containsExactlyElementsOf(all);
    }

    @Test
    void integerValidators_acceptPositive_rejectZeroAndNegative() {
        for (ConfigKey<Integer> key : List.of(
                keys.sessionCapacity(), keys.sessionRefillPerSecond(),
                keys.firmCapacity(), keys.firmRefillPerSecond())) {
            assertThat(key.validator().validate(1, null).valid())
                    .as("accept 1 for %s", key.name()).isTrue();

            ValidationResult zero = key.validator().validate(0, null);
            assertThat(zero.valid()).as("reject 0 for %s", key.name()).isFalse();
            assertThat(zero.code()).isEqualTo("OUT_OF_RANGE");

            ValidationResult neg = key.validator().validate(-5, null);
            assertThat(neg.valid()).as("reject -5 for %s", key.name()).isFalse();
            assertThat(neg.code()).isEqualTo("OUT_OF_RANGE");

            ValidationResult nul = key.validator().validate(null, null);
            assertThat(nul.valid()).as("reject null for %s", key.name()).isFalse();
            assertThat(nul.code()).isEqualTo("OUT_OF_RANGE");
        }
    }

    @Test
    void otrMaxRatioValidator_acceptsPositive_rejectsZeroAndNegative() {
        assertThat(keys.otrMaxRatio().validator().validate(0.5, null).valid()).isTrue();

        ValidationResult zero = keys.otrMaxRatio().validator().validate(0.0, null);
        assertThat(zero.valid()).isFalse();
        assertThat(zero.code()).isEqualTo("OUT_OF_RANGE");

        assertThat(keys.otrMaxRatio().validator().validate(-1.0, null).valid()).isFalse();
        assertThat(keys.otrMaxRatio().validator().validate(null, null).valid()).isFalse();
    }

    @Test
    void warningThresholdValidator_acceptsZero_rejectsNegative() {
        assertThat(keys.warningThresholdPct().validator().validate(0.0, null).valid()).isTrue();
        assertThat(keys.warningThresholdPct().validator().validate(75.0, null).valid()).isTrue();

        ValidationResult neg = keys.warningThresholdPct().validator().validate(-0.01, null);
        assertThat(neg.valid()).isFalse();
        assertThat(neg.code()).isEqualTo("OUT_OF_RANGE");

        assertThat(keys.warningThresholdPct().validator().validate(null, null).valid()).isFalse();
    }

    @Test
    void otrActionValidator_isAlwaysValid() {
        assertThat(keys.otrAction().validator()
                .validate(RateLimitChecker.OtrAction.REJECT, null).valid()).isTrue();
    }
}
