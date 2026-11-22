/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Typed key that identifies a single runtime-mutable configuration
/// property. The catalog of `ConfigKey` constants across all modules IS
/// the schema registry — the list of keys is the list of properties
/// that can be changed at runtime through `SystemConfigService`.
/// Properties without a corresponding `ConfigKey` are restart-only
/// by construction.
///
/// Keys are declared as `public static final ConfigKey<T>` constants
/// in module-local `*Keys` classes (e.g. `RiskKeys`, `RateLimitKeys`,
/// `SessionPolicyKeys`). See ADR 015.
///
/// @param name dotted-path property identifier (matches the YAML
///             binding path, e.g. `market.risk.max-order-notional`)
/// @param type runtime type of the value; used for parsing string-valued
///             wire payloads and admin-REST input
/// @param defaultValue fallback returned by `get()` when no override
///             is in effect and the baseline (MarketProperties) has no
///             corresponding YAML value
/// @param mutability service-behavior classification — controls whether
///             `set()` is accepted and when listeners fire
/// @param takesEffect operator-facing documentation — when an accepted
///             change becomes visible to existing vs. new consumers
/// @param requiredRole minimum role required for mutation. `VENUE_OPERATOR`
///             is the default — every key admits venue operators. More
///             restrictive values (`RISK_ADMIN`, `FIRM_ADMIN`) are
///             explicitly declared per-key
/// @param validator ingress-time validation hook; must return
///             `ValidationResult.OK` for the change to be accepted
/// @param <T> the value type
public record ConfigKey<T>(
        String name,
        Class<T> type,
        T defaultValue,
        Mutability mutability,
        TakesEffect takesEffect,
        ConfigRole requiredRole,
        Validator<T> validator
) {

    /// Compact constructor — rejects obviously-broken keys early.
    public ConfigKey {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("ConfigKey.name must be non-blank");
        }
        if (type == null) {
            throw new IllegalArgumentException("ConfigKey.type is required");
        }
        if (mutability == null) {
            throw new IllegalArgumentException("ConfigKey.mutability is required");
        }
        if (takesEffect == null) {
            throw new IllegalArgumentException("ConfigKey.takesEffect is required");
        }
        if (requiredRole == null) {
            throw new IllegalArgumentException("ConfigKey.requiredRole is required "
                    + "(default ConfigRole.VENUE_OPERATOR)");
        }
        if (validator == null) {
            throw new IllegalArgumentException("ConfigKey.validator is required "
                    + "(use Validator.alwaysValid() for no-op)");
        }
    }

    /// Six-arg convenience constructor for keys that only require
    /// `VENUE_OPERATOR` (the default). Equivalent to calling the canonical
    /// seven-arg form with `requiredRole = ConfigRole.VENUE_OPERATOR`.
    ///
    /// @param nameArg         the config key name (non-blank)
    /// @param typeArg         the value type
    /// @param defaultValueArg the boot-seeded default value
    /// @param mutabilityArg   whether the key is runtime-mutable
    /// @param takesEffectArg  when a changed value takes effect
    /// @param validatorArg    validator applied to candidate values
    public ConfigKey(final String nameArg, final Class<T> typeArg, final T defaultValueArg,
                     final Mutability mutabilityArg, final TakesEffect takesEffectArg,
                     final Validator<T> validatorArg) {
        this(nameArg, typeArg, defaultValueArg, mutabilityArg, takesEffectArg,
                ConfigRole.VENUE_OPERATOR, validatorArg);
    }
}
