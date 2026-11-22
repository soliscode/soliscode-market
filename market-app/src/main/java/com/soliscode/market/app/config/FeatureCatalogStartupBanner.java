/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.api.features.MarketFeatureSet;

/// Emits one INFO log line per category at startup so operators can
/// confirm what venue their config produced (Feature 034 Rule R-11).
/// Format:
///
/// ```
/// FEATURE_CATALOG order-types: [LIMIT, MARKET, STOP, STOP_LIMIT]
/// FEATURE_CATALOG time-in-force: [DAY, IOC, FOK]
/// ...
/// ```
///
/// Eager singleton — the banner runs once at construction. Constructed
/// after the [MarketFeatureSet] bean is available.
public final class FeatureCatalogStartupBanner {

    private static final Logger LOG = LoggerFactory.getLogger(FeatureCatalogStartupBanner.class);

    /// Constructs the banner and emits the log lines immediately.
    ///
    /// @param set the resolved feature set
    public FeatureCatalogStartupBanner(final MarketFeatureSet set) {
        emit(FeatureCategory.ORDER_TYPES,        set.orderTypes());
        emit(FeatureCategory.TIME_IN_FORCE,      set.timeInForce());
        emit(FeatureCategory.SIDES,              set.sides());
        emit(FeatureCategory.PEG_TYPES,          set.pegTypes());
        emit(FeatureCategory.EXEC_INST,          set.execInst());
        emit(FeatureCategory.MASS_OPERATIONS,    set.massOperations());
        emit(FeatureCategory.QUOTE_MANAGEMENT,   set.quoteManagement());
        emit(FeatureCategory.CROSS_AND_MULTILEG, set.crossAndMultileg());
        emit(FeatureCategory.POST_TRADE,         set.postTrade());
        emit(FeatureCategory.MARKET_DATA,        set.marketData());
        emit(FeatureCategory.PRE_TRADE,          set.preTrade());
        emit(FeatureCategory.SESSION_LAYER,      set.sessionLayer());
        emit(FeatureCategory.AUXILIARY_CHANNELS, set.auxChannels());
    }

    private static void emit(final FeatureCategory cat, final Set<? extends Enum<?>> values) {
        List<String> sorted = values.stream()
                .map(Enum::name)
                .sorted(Comparator.naturalOrder())
                .toList();
        LOG.info("FEATURE_CATALOG {}: {}", yamlKey(cat), sorted);
    }

    private static String yamlKey(final FeatureCategory cat) {
        return cat.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
