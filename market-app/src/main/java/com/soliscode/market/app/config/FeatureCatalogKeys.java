/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.Mutability;
import com.soliscode.market.api.TakesEffect;
import com.soliscode.market.api.Validator;
import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.api.features.MarketFeatureSet;

/// Typed `ConfigKey` instances for the runtime-adjustable venue feature
/// catalog (Feature 039 runtime reconfig, T-0161).
///
/// The Feature 034 catalog has 13 categories, each an `EnumSet`. The typed
/// admin-config pipeline carries only scalar values, so each category is
/// exposed as a single `ConfigKey<String>` whose value is the comma-separated
/// list of enabled enum names (e.g. `"LIMIT,MARKET"`; empty string = none).
/// Keys are boot-seeded from the resolved [MarketFeatureSet] so a RESET
/// restores the booted catalog (matching the [com.soliscode.market.session.RateLimitKeys]
/// / `CollarKeys` pattern).
///
/// `LIVE` + `IMMEDIATE`, `VENUE_OPERATOR`. A [FeatureCatalogConfigReloader]
/// rebuilds the [com.soliscode.market.api.features.FeatureSetHolder] from the
/// 13 keys whenever any of them changes.
public final class FeatureCatalogKeys {

    private final Map<FeatureCategory, ConfigKey<String>> keys;

    /// Builds the 13 feature-catalog keys, each seeded with the booted CSV.
    ///
    /// @param boot the resolved boot-time feature catalog
    public FeatureCatalogKeys(final MarketFeatureSet boot) {
        EnumMap<FeatureCategory, ConfigKey<String>> m = new EnumMap<>(FeatureCategory.class);
        m.put(FeatureCategory.ORDER_TYPES, key(FeatureCategory.ORDER_TYPES, boot.orderTypes()));
        m.put(FeatureCategory.TIME_IN_FORCE, key(FeatureCategory.TIME_IN_FORCE, boot.timeInForce()));
        m.put(FeatureCategory.SIDES, key(FeatureCategory.SIDES, boot.sides()));
        m.put(FeatureCategory.PEG_TYPES, key(FeatureCategory.PEG_TYPES, boot.pegTypes()));
        m.put(FeatureCategory.EXEC_INST, key(FeatureCategory.EXEC_INST, boot.execInst()));
        m.put(FeatureCategory.MASS_OPERATIONS, key(FeatureCategory.MASS_OPERATIONS, boot.massOperations()));
        m.put(FeatureCategory.QUOTE_MANAGEMENT, key(FeatureCategory.QUOTE_MANAGEMENT, boot.quoteManagement()));
        m.put(FeatureCategory.CROSS_AND_MULTILEG, key(FeatureCategory.CROSS_AND_MULTILEG, boot.crossAndMultileg()));
        m.put(FeatureCategory.POST_TRADE, key(FeatureCategory.POST_TRADE, boot.postTrade()));
        m.put(FeatureCategory.MARKET_DATA, key(FeatureCategory.MARKET_DATA, boot.marketData()));
        m.put(FeatureCategory.PRE_TRADE, key(FeatureCategory.PRE_TRADE, boot.preTrade()));
        m.put(FeatureCategory.SESSION_LAYER, key(FeatureCategory.SESSION_LAYER, boot.sessionLayer()));
        m.put(FeatureCategory.AUXILIARY_CHANNELS, key(FeatureCategory.AUXILIARY_CHANNELS, boot.auxChannels()));
        this.keys = m;
    }

    /// Returns the key for the given category.
    ///
    /// @param category the feature category
    /// @return the typed key
    public ConfigKey<String> key(final FeatureCategory category) {
        return Objects.requireNonNull(keys.get(category), "no key for category " + category);
    }

    /// Returns every feature-catalog key for registration with the config catalog.
    ///
    /// @return all 13 keys for catalog registration
    public List<ConfigKey<?>> all() {
        return new ArrayList<>(keys.values());
    }

    private static ConfigKey<String> key(final FeatureCategory category,
                                         final Set<? extends Enum<?>> bootEnabled) {
        String name = "features." + yamlKey(category);
        String bootCsv = bootEnabled.stream().map(Enum::name).collect(Collectors.joining(","));
        return new ConfigKey<>(name, String.class, bootCsv,
                Mutability.LIVE, TakesEffect.IMMEDIATE, Validator.alwaysValid());
    }

    /// Converts a category to its dotted/kebab key segment (mirrors the YAML
    /// binding path under `market.features`).
    ///
    /// @param category the feature category
    /// @return the key segment
    static String yamlKey(final FeatureCategory category) {
        return switch (category) {
            case ORDER_TYPES        -> "order-types";
            case TIME_IN_FORCE      -> "time-in-force";
            case SIDES              -> "sides";
            case PEG_TYPES          -> "peg-types";
            case EXEC_INST          -> "exec-inst";
            case MASS_OPERATIONS    -> "mass-operations";
            case QUOTE_MANAGEMENT   -> "quote-management";
            case CROSS_AND_MULTILEG -> "cross-and-multileg";
            case POST_TRADE         -> "post-trade";
            case MARKET_DATA        -> "market-data";
            case PRE_TRADE          -> "pre-trade";
            case SESSION_LAYER      -> "session-layer";
            case AUXILIARY_CHANNELS -> "auxiliary-channels";
        };
    }
}
