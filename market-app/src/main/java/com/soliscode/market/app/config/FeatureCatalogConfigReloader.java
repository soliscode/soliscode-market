/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.SystemConfigService;
import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.ExecInstFeature;
import com.soliscode.market.api.features.FeatureCategory;
import com.soliscode.market.api.features.FeatureSetHolder;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PegTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SessionLayerFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;

/// Rebuilds the live [FeatureSetHolder] from the runtime feature-catalog
/// keys (Feature 039 runtime reconfig, T-0161).
///
/// On [#register] it subscribes a listener to each of the 13
/// [FeatureCatalogKeys]. Because the venue catalog is a single
/// [MarketFeatureSet] snapshot, any one key changing rebuilds the whole set
/// from the current effective CSV value of all 13 keys and atomically swaps
/// it into the holder. Listeners fire synchronously on the config-apply
/// thread; the holder's `volatile` reference makes the new catalog visible
/// to the session thread on its next feature check.
public final class FeatureCatalogConfigReloader {

    private static final Logger LOG = LoggerFactory.getLogger(FeatureCatalogConfigReloader.class);

    private final SystemConfigService systemConfigService;
    private final FeatureCatalogKeys keys;
    private final FeatureSetHolder holder;
    /// T-0181: order-entry dialect negotiation as it was at start-up, which it stays.
    private final boolean negotiationAtStartUp;

    /// Creates a reloader binding the feature-catalog keys to the holder.
    ///
    /// @param systemConfigServiceArg the typed-config service
    /// @param keysArg the feature-catalog keys to watch
    /// @param holderArg the live feature-set holder to update
    public FeatureCatalogConfigReloader(final SystemConfigService systemConfigServiceArg,
                                        final FeatureCatalogKeys keysArg,
                                        final FeatureSetHolder holderArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.keys = keysArg;
        this.holder = holderArg;
        this.negotiationAtStartUp = holderArg.supports(SessionLayerFeature.OE_DIALECT_NEGOTIATION);
    }

    /// Subscribes change listeners for all 13 feature-catalog keys.
    public void register() {
        for (final FeatureCategory category : FeatureCategory.values()) {
            systemConfigService.onChange(keys.key(category), (k, o, n, s) -> rebuild());
        }
    }

    private void rebuild() {
        MarketFeatureSet next = new MarketFeatureSet(
                parse(FeatureCategory.ORDER_TYPES, OrderTypeFeature.class),
                parse(FeatureCategory.TIME_IN_FORCE, TifFeature.class),
                parse(FeatureCategory.SIDES, SideFeature.class),
                parse(FeatureCategory.PEG_TYPES, PegTypeFeature.class),
                parse(FeatureCategory.EXEC_INST, ExecInstFeature.class),
                parse(FeatureCategory.MASS_OPERATIONS, MassOpFeature.class),
                parse(FeatureCategory.QUOTE_MANAGEMENT, QuoteFeature.class),
                parse(FeatureCategory.CROSS_AND_MULTILEG, CrossMultilegFeature.class),
                parse(FeatureCategory.POST_TRADE, PostTradeFeature.class),
                parse(FeatureCategory.MARKET_DATA, MarketDataFeature.class),
                parse(FeatureCategory.PRE_TRADE, PreTradeFeature.class),
                parse(FeatureCategory.SESSION_LAYER, SessionLayerFeature.class),
                parse(FeatureCategory.AUXILIARY_CHANNELS, AuxChannelFeature.class));
        warnIfStartUpOnly(negotiationAtStartUp, next);
        holder.update(next);
    }

    /// T-0181: order-entry dialect negotiation is read at start-up only (Feature 040 Rule NEG-5), so a
    /// reload that leaves it otherwise than at start-up is said to wait for the next start.
    ///
    /// @return the WARN logged, or `null` if none
    static @Nullable String warnIfStartUpOnly(final boolean atStartUp, final MarketFeatureSet next) {
        boolean now = next.supports(SessionLayerFeature.OE_DIALECT_NEGOTIATION);
        if (now == atStartUp) {
            return null;
        }
        String warning = "market.features.session-layer: OE_DIALECT_NEGOTIATION " + (now ? "added" : "removed")
                + " takes effect at the next start; order-entry dialect negotiation stays "
                + (atStartUp ? "on" : "off") + " until then";
        LOG.warn(warning);
        return warning;
    }

    private <E extends Enum<E>> EnumSet<E> parse(final FeatureCategory category,
                                                 final Class<E> type) {
        String csv = systemConfigService.get(keys.key(category));
        List<String> parts = csv == null || csv.isBlank()
                ? List.of()
                : Arrays.asList(csv.split(","));
        return FeatureCatalogConfiguration.parseSet(parts, type, category);
    }
}
