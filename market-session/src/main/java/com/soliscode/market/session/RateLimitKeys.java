package com.soliscode.market.session;

import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;

/// Typed `ConfigKey` instances for the runtime-adjustable rate-limit caps
/// (Feature 027 + Feature 039 runtime reconfig, T-0159).
///
/// Unlike [RiskKeys] (which declares `static final` constants with
/// fixed production defaults and bridges its YAML baseline through the
/// long-keyed `ConfigProvider`), these keys are built **per boot from the
/// configured YAML values**. The rate-limit baseline is not representable
/// in the legacy `ConfigProvider` bridge (it only carries `Long` reads),
/// so `SystemConfigService.reset()` — which reverts an override to
/// `ConfigKey.defaultValue()` — would otherwise drop back to an arbitrary
/// compiled-in constant rather than the operator's booted configuration.
/// Setting `defaultValue` to the boot value makes RESET restore exactly
/// what the venue started with, which is also what
/// `TestResetService.resetAll()` depends on between system tests.
///
/// All four caps are `LIVE` + `IMMEDIATE`: a change is visible to every
/// already-connected session on its next message via the generation bump
/// in [RateLimitSettings], not only to sessions that log on afterwards.
/// They require only `VENUE_OPERATOR` (the default role).
public final class RateLimitKeys {

    /// Per-session token-bucket capacity.
    public static final String SESSION_CAPACITY_NAME = "rate-limit.session.capacity";
    /// Per-session token-bucket refill rate (tokens/second).
    public static final String SESSION_REFILL_NAME = "rate-limit.session.refill-per-second";
    /// Per-firm token-bucket capacity.
    public static final String FIRM_CAPACITY_NAME = "rate-limit.firm.capacity";
    /// Per-firm token-bucket refill rate (tokens/second).
    public static final String FIRM_REFILL_NAME = "rate-limit.firm.refill-per-second";

    private final ConfigKey<Integer> sessionCapacity;
    private final ConfigKey<Integer> sessionRefillPerSecond;
    private final ConfigKey<Integer> firmCapacity;
    private final ConfigKey<Integer> firmRefillPerSecond;

    /// Builds the rate-limit keys with their `defaultValue` seeded from the
    /// boot-time caps.
    ///
    /// @param sessionCapacityBoot booted per-session capacity
    /// @param sessionRefillBoot booted per-session refill rate
    /// @param firmCapacityBoot booted per-firm capacity
    /// @param firmRefillBoot booted per-firm refill rate
    public RateLimitKeys(final int sessionCapacityBoot,
                         final int sessionRefillBoot,
                         final int firmCapacityBoot,
                         final int firmRefillBoot) {
        this.sessionCapacity = key(SESSION_CAPACITY_NAME, sessionCapacityBoot);
        this.sessionRefillPerSecond = key(SESSION_REFILL_NAME, sessionRefillBoot);
        this.firmCapacity = key(FIRM_CAPACITY_NAME, firmCapacityBoot);
        this.firmRefillPerSecond = key(FIRM_REFILL_NAME, firmRefillBoot);
    }

    /// @return the per-session capacity key
    public ConfigKey<Integer> sessionCapacity() {
        return sessionCapacity;
    }

    /// @return the per-session refill-rate key
    public ConfigKey<Integer> sessionRefillPerSecond() {
        return sessionRefillPerSecond;
    }

    /// @return the per-firm capacity key
    public ConfigKey<Integer> firmCapacity() {
        return firmCapacity;
    }

    /// @return the per-firm refill-rate key
    public ConfigKey<Integer> firmRefillPerSecond() {
        return firmRefillPerSecond;
    }

    /// @return all four keys, in a stable order, for catalog registration
    public List<ConfigKey<?>> all() {
        return List.of(sessionCapacity, sessionRefillPerSecond,
                firmCapacity, firmRefillPerSecond);
    }

    private static ConfigKey<Integer> key(final String name, final int bootDefault) {
        return new ConfigKey<>(
                name,
                Integer.class,
                bootDefault,
                Mutability.LIVE,
                TakesEffect.IMMEDIATE,
                positiveInt(name));
    }

    private static Validator<Integer> positiveInt(final String name) {
        return (v, snap) -> v == null || v <= 0
                ? ValidationResult.reject(
                        "OUT_OF_RANGE",
                        name + " must be positive; got " + v)
                : ValidationResult.OK;
    }
}
