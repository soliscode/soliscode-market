/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/// Immutable resolved venue feature catalog. Holds 13 read-only
/// [EnumSet] fields, one per category, and exposes one allocation-free
/// `supports(...)` overload per category enum so consumers do a single
/// bitmap test on the hot path.
///
/// Constructed once at `ApplicationContext` refresh by
/// `FeatureCatalogConfiguration`; injected by constructor into every
/// consumer (`SessionHandler`, `FIXTranslator`,
/// `MarketDataRequestHandler`, `AdminFIXHandler`, the matching engine).
/// V1 catalog is restart-only (see ADR 017 §3 and Feature 034 R-13);
/// the set never mutates after construction.
///
/// @param orderTypes        enabled values from [OrderTypeFeature]
/// @param timeInForce       enabled values from [TifFeature]
/// @param sides             enabled values from [SideFeature]
/// @param pegTypes          enabled values from [PegTypeFeature]
/// @param execInst          enabled values from [ExecInstFeature]
/// @param massOperations    enabled values from [MassOpFeature]
/// @param quoteManagement   enabled values from [QuoteFeature]
/// @param crossAndMultileg  enabled values from [CrossMultilegFeature]
/// @param postTrade         enabled values from [PostTradeFeature]
/// @param marketData        enabled values from [MarketDataFeature]
/// @param preTrade          enabled values from [PreTradeFeature]
/// @param sessionLayer      enabled values from [SessionLayerFeature]
/// @param auxChannels       enabled values from [AuxChannelFeature]
public record MarketFeatureSet(
        Set<OrderTypeFeature> orderTypes,
        Set<TifFeature> timeInForce,
        Set<SideFeature> sides,
        Set<PegTypeFeature> pegTypes,
        Set<ExecInstFeature> execInst,
        Set<MassOpFeature> massOperations,
        Set<QuoteFeature> quoteManagement,
        Set<CrossMultilegFeature> crossAndMultileg,
        Set<PostTradeFeature> postTrade,
        Set<MarketDataFeature> marketData,
        Set<PreTradeFeature> preTrade,
        Set<SessionLayerFeature> sessionLayer,
        Set<AuxChannelFeature> auxChannels) {

    /// Canonical constructor: defensive-copies each [EnumSet] into an
    /// unmodifiable view so the published [MarketFeatureSet] cannot be
    /// mutated through a leaked reference. `null` sets are normalised
    /// to empty.
    public MarketFeatureSet {
        orderTypes       = freeze(orderTypes,       OrderTypeFeature.class);
        timeInForce      = freeze(timeInForce,      TifFeature.class);
        sides            = freeze(sides,            SideFeature.class);
        pegTypes         = freeze(pegTypes,         PegTypeFeature.class);
        execInst         = freeze(execInst,         ExecInstFeature.class);
        massOperations   = freeze(massOperations,   MassOpFeature.class);
        quoteManagement  = freeze(quoteManagement,  QuoteFeature.class);
        crossAndMultileg = freeze(crossAndMultileg, CrossMultilegFeature.class);
        postTrade        = freeze(postTrade,        PostTradeFeature.class);
        marketData       = freeze(marketData,       MarketDataFeature.class);
        preTrade         = freeze(preTrade,         PreTradeFeature.class);
        sessionLayer     = freeze(sessionLayer,     SessionLayerFeature.class);
        auxChannels      = freeze(auxChannels,      AuxChannelFeature.class);
    }

    /// Returns a [MarketFeatureSet] with every category empty.
    /// Convenience for tests and the default-disabled platform contract.
    ///
    /// @return an empty resolved feature set
    public static MarketFeatureSet empty() {
        return new MarketFeatureSet(
                EnumSet.noneOf(OrderTypeFeature.class),
                EnumSet.noneOf(TifFeature.class),
                EnumSet.noneOf(SideFeature.class),
                EnumSet.noneOf(PegTypeFeature.class),
                EnumSet.noneOf(ExecInstFeature.class),
                EnumSet.noneOf(MassOpFeature.class),
                EnumSet.noneOf(QuoteFeature.class),
                EnumSet.noneOf(CrossMultilegFeature.class),
                EnumSet.noneOf(PostTradeFeature.class),
                EnumSet.noneOf(MarketDataFeature.class),
                EnumSet.noneOf(PreTradeFeature.class),
                EnumSet.noneOf(SessionLayerFeature.class),
                EnumSet.noneOf(AuxChannelFeature.class));
    }

    // Per-category accessors — one allocation-free EnumSet.contains per overload.
    /// True if the venue catalog enables this order type.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final OrderTypeFeature v)     { return orderTypes.contains(v); }
    /// True if the venue catalog enables this time-in-force.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final TifFeature v)            { return timeInForce.contains(v); }
    /// True if the venue catalog enables this side.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final SideFeature v)           { return sides.contains(v); }
    /// True if the venue catalog enables this peg type.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final PegTypeFeature v)        { return pegTypes.contains(v); }
    /// True if the venue catalog enables this exec-inst flag.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final ExecInstFeature v)       { return execInst.contains(v); }
    /// True if the venue catalog enables this mass-operation.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final MassOpFeature v)         { return massOperations.contains(v); }
    /// True if the venue catalog enables this quote-management feature.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final QuoteFeature v)          { return quoteManagement.contains(v); }
    /// True if the venue catalog enables this cross / multi-leg feature.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final CrossMultilegFeature v)  { return crossAndMultileg.contains(v); }
    /// True if the venue catalog enables this post-trade feature.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final PostTradeFeature v)      { return postTrade.contains(v); }
    /// True if the venue catalog enables this market-data feature.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final MarketDataFeature v)     { return marketData.contains(v); }
    /// True if the venue catalog enables this pre-trade behaviour.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final PreTradeFeature v)       { return preTrade.contains(v); }
    /// True if the venue catalog enables this session-layer feature.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final SessionLayerFeature v)   { return sessionLayer.contains(v); }
    /// True if the venue catalog enables this auxiliary channel.
    /// @param v the value to test
    /// @return whether the value is enabled
    public boolean supports(final AuxChannelFeature v)     { return auxChannels.contains(v); }

    /// Generic accessor for any [CatalogValue]. Useful in MsgType-gate
    /// code that looks up a value through a `Map<String, CatalogValue>`
    /// — the dispatch through the marker interface is one virtual call,
    /// avoiding a chain of `instanceof` tests at the call site.
    ///
    /// @param value any catalog value
    /// @return whether the value is enabled in the resolved set
    public boolean supports(final CatalogValue value) {
        return switch (value) {
            case OrderTypeFeature v     -> supports(v);
            case TifFeature v           -> supports(v);
            case SideFeature v          -> supports(v);
            case PegTypeFeature v       -> supports(v);
            case ExecInstFeature v      -> supports(v);
            case MassOpFeature v        -> supports(v);
            case QuoteFeature v         -> supports(v);
            case CrossMultilegFeature v -> supports(v);
            case PostTradeFeature v     -> supports(v);
            case MarketDataFeature v    -> supports(v);
            case PreTradeFeature v      -> supports(v);
            case SessionLayerFeature v  -> supports(v);
            case AuxChannelFeature v    -> supports(v);
            default -> throw new IllegalArgumentException(
                    "Unknown CatalogValue subtype: " + value.getClass().getName());
        };
    }

    private static <E extends Enum<E>> Set<E> freeze(final Set<E> in, final Class<E> type) {
        if (in == null || in.isEmpty()) {
            return Collections.unmodifiableSet(EnumSet.noneOf(type));
        }
        EnumSet<E> copy = (in instanceof EnumSet<E> es) ? EnumSet.copyOf(es) : EnumSet.copyOf(in);
        return Collections.unmodifiableSet(copy);
    }
}
