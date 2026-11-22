/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigRole;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.ValidationResult;
import com.soliscode.market.api.Validator;

/// Typed `ConfigKey` instances for the runtime-adjustable market-order
/// collar parameters (Feature 039 runtime reconfig, T-0161).
///
/// Built per boot from the configured matching values so `defaultValue`
/// equals the booted configuration — a `RESET_CONFIG_TYPED` therefore
/// restores exactly what the venue started with (matching the
/// {@code RateLimitKeys} pattern in the session layer).
///
/// `LIVE` + `PER_ORDER`: a change is observed by the matching thread on the
/// next market order via the `volatile` collar fields in
/// [ClobMatchingEngine] (see `ClobMatchingEngine#updateCollar`). They
/// require `RISK_ADMIN` (the collar is a risk control).
///
/// Note: enablement is effectively `width-bps > 0` — a collar of width 0 is
/// inert even when `price-protection = COLLAR`, so a venue can boot with
/// `COLLAR` + width 0 (transparent) and tighten the band at runtime.
public final class CollarKeys {

    /// Market-order price-protection mode (NONE / COLLAR).
    public static final String PRICE_PROTECTION_NAME = "matching.market-order-price-protection";
    /// Market-order collar width in basis points.
    public static final String WIDTH_BPS_NAME = "matching.market-order-collar.width-bps";
    /// Market-order collar reference (LAST_TRADE / BEST_OPPOSITE).
    public static final String REFERENCE_NAME = "matching.market-order-collar.reference";

    private final ConfigKey<MarketOrderPriceProtection> priceProtection;
    private final ConfigKey<Integer> widthBps;
    private final ConfigKey<CollarReference> reference;

    /// Builds the collar keys seeded with the boot-time matching values.
    ///
    /// @param priceProtectionBoot booted price-protection mode
    /// @param widthBpsBoot booted collar width in basis points
    /// @param referenceBoot booted collar reference
    public CollarKeys(final MarketOrderPriceProtection priceProtectionBoot,
                      final int widthBpsBoot,
                      final CollarReference referenceBoot) {
        this.priceProtection = new ConfigKey<>(
                PRICE_PROTECTION_NAME, MarketOrderPriceProtection.class, priceProtectionBoot,
                Mutability.LIVE, TakesEffect.PER_ORDER, ConfigRole.RISK_ADMIN,
                Validator.alwaysValid());
        this.widthBps = new ConfigKey<>(
                WIDTH_BPS_NAME, Integer.class, widthBpsBoot,
                Mutability.LIVE, TakesEffect.PER_ORDER, ConfigRole.RISK_ADMIN,
                nonNegativeInt(WIDTH_BPS_NAME));
        this.reference = new ConfigKey<>(
                REFERENCE_NAME, CollarReference.class, referenceBoot,
                Mutability.LIVE, TakesEffect.PER_ORDER, ConfigRole.RISK_ADMIN,
                Validator.alwaysValid());
    }

    /// Returns the runtime key controlling the market-order price-protection mode.
    ///
    /// @return the price-protection key
    public ConfigKey<MarketOrderPriceProtection> priceProtection() {
        return priceProtection;
    }

    /// Returns the runtime key controlling the collar width in basis points.
    ///
    /// @return the collar-width key
    public ConfigKey<Integer> widthBps() {
        return widthBps;
    }

    /// Returns the runtime key controlling the collar reference price source.
    ///
    /// @return the collar-reference key
    public ConfigKey<CollarReference> reference() {
        return reference;
    }

    /// Returns all collar keys for catalog registration.
    ///
    /// @return all collar keys, in a stable order, for catalog registration
    public List<ConfigKey<?>> all() {
        return List.of(priceProtection, widthBps, reference);
    }

    private static Validator<Integer> nonNegativeInt(final String name) {
        return (v, snap) -> v == null || v < 0
                ? ValidationResult.reject("OUT_OF_RANGE", name + " must be >= 0; got " + v)
                : ValidationResult.OK;
    }
}
