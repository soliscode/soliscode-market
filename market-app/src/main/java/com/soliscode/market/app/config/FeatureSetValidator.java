/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;

import com.soliscode.market.api.features.AuxChannelFeature;
import com.soliscode.market.api.features.CrossMultilegFeature;
import com.soliscode.market.api.features.MarketDataFeature;
import com.soliscode.market.api.features.MarketFeatureSet;
import com.soliscode.market.api.features.MassOpFeature;
import com.soliscode.market.api.features.OrderTypeFeature;
import com.soliscode.market.api.features.PostTradeFeature;
import com.soliscode.market.api.features.PreTradeFeature;
import com.soliscode.market.api.features.QuoteFeature;
import com.soliscode.market.api.features.SideFeature;
import com.soliscode.market.api.features.TifFeature;

/// Inter-feature dependency-rule validator (Feature 034).
///
/// Encodes the closed set of dependency rules in
/// `docs/system-design/features/034-feature-catalog/requirements.md` §4.
/// Returns one human-readable violation message per rule that is
/// breached by the supplied [MarketFeatureSet]. Empty list = OK.
///
/// Plain Java collaborator — no Spring annotations. `MarketConfigValidator`
/// invokes it as part of the existing fail-fast batch.
public final class FeatureSetValidator {

    /// Creates a validator instance. The validator is stateless; one
    /// shared bean is enough.
    public FeatureSetValidator() {}

    /// Runs every dependency rule against `set` and returns the list of
    /// violation messages. Each message starts with the rule ID
    /// (e.g. `"D-09: ..."`) so operators can correlate logs to the rule
    /// table.
    ///
    /// @param set the resolved feature set to validate
    /// @return a list of violation messages; empty when all rules pass
    public List<String> validate(final MarketFeatureSet set) {
        List<String> v = new ArrayList<>();

        // D-01: STOP_LIMIT requires STOP
        require(v, "D-01",
                set.supports(OrderTypeFeature.STOP_LIMIT),
                set.supports(OrderTypeFeature.STOP),
                "STOP_LIMIT requires STOP. Add STOP to market.features.order-types.");

        // D-02: GTD requires LIMIT
        require(v, "D-02",
                set.supports(TifFeature.GTD),
                set.supports(OrderTypeFeature.LIMIT),
                "GTD requires LIMIT. Add LIMIT to market.features.order-types.");

        // D-03: GTC requires LIMIT
        require(v, "D-03",
                set.supports(TifFeature.GTC),
                set.supports(OrderTypeFeature.LIMIT),
                "GTC requires LIMIT. Add LIMIT to market.features.order-types.");

        // D-04: OPG requires LIMIT
        require(v, "D-04",
                set.supports(TifFeature.OPG),
                set.supports(OrderTypeFeature.LIMIT),
                "OPG requires LIMIT. Add LIMIT to market.features.order-types.");

        // D-05: CLO requires LIMIT or MARKET
        require(v, "D-05",
                set.supports(TifFeature.CLO),
                set.supports(OrderTypeFeature.LIMIT) || set.supports(OrderTypeFeature.MARKET),
                "CLO requires LIMIT or MARKET. Add LIMIT or MARKET to market.features.order-types.");

        // D-06: MASS_CANCEL requires at least one cancellable order type
        boolean anyCancellable =
                set.supports(OrderTypeFeature.LIMIT)
                        || set.supports(OrderTypeFeature.MARKET)
                        || set.supports(OrderTypeFeature.STOP)
                        || set.supports(OrderTypeFeature.STOP_LIMIT);
        require(v, "D-06",
                set.supports(MassOpFeature.MASS_CANCEL),
                anyCancellable,
                "MASS_CANCEL requires at least one cancellable order type "
                        + "(LIMIT, MARKET, STOP, or STOP_LIMIT) in market.features.order-types.");

        // D-08: BRACKET requires OCO
        require(v, "D-08",
                set.supports(OrderTypeFeature.BRACKET),
                set.supports(OrderTypeFeature.OCO),
                "BRACKET requires OCO. Add OCO to market.features.order-types.");

        // D-09: MASS_QUOTE requires RFQ
        require(v, "D-09",
                set.supports(QuoteFeature.MASS_QUOTE),
                set.supports(QuoteFeature.RFQ),
                "MASS_QUOTE is enabled but RFQ is disabled. "
                        + "Add RFQ to market.features.quote-management.");

        // D-10: QUOTE_STATUS_REQUEST requires RFQ
        require(v, "D-10",
                set.supports(QuoteFeature.QUOTE_STATUS_REQUEST),
                set.supports(QuoteFeature.RFQ),
                "QUOTE_STATUS_REQUEST requires RFQ. "
                        + "Add RFQ to market.features.quote-management.");

        // D-11: RFS requires RFQ
        require(v, "D-11",
                set.supports(QuoteFeature.RFS),
                set.supports(QuoteFeature.RFQ),
                "RFS requires RFQ. Add RFQ to market.features.quote-management.");

        // D-12: MULTILEG requires SECURITY_DEFINITION_REQUEST
        require(v, "D-12",
                set.supports(CrossMultilegFeature.MULTILEG),
                set.supports(CrossMultilegFeature.SECURITY_DEFINITION_REQUEST),
                "MULTILEG requires SECURITY_DEFINITION_REQUEST. "
                        + "Add SECURITY_DEFINITION_REQUEST to market.features.cross-and-multileg.");

        // D-13: MULTI_LEG_TRADE_CAPTURE requires MULTILEG
        require(v, "D-13",
                set.supports(PostTradeFeature.MULTI_LEG_TRADE_CAPTURE),
                set.supports(CrossMultilegFeature.MULTILEG),
                "MULTI_LEG_TRADE_CAPTURE requires MULTILEG. "
                        + "Add MULTILEG to market.features.cross-and-multileg.");

        // D-14: INCREMENTAL requires SNAPSHOT
        require(v, "D-14",
                set.supports(MarketDataFeature.INCREMENTAL),
                set.supports(MarketDataFeature.SNAPSHOT),
                "INCREMENTAL requires SNAPSHOT. Add SNAPSHOT to market.features.market-data.");

        // D-15: LULD_STATUS requires SECURITY_STATUS
        require(v, "D-15",
                set.supports(MarketDataFeature.LULD_STATUS),
                set.supports(MarketDataFeature.SECURITY_STATUS),
                "LULD_STATUS requires SECURITY_STATUS. "
                        + "Add SECURITY_STATUS to market.features.market-data.");

        // D-16: SHORT_SALE_PRICE_TEST requires SELL_SHORT
        require(v, "D-16",
                set.supports(PreTradeFeature.SHORT_SALE_PRICE_TEST),
                set.supports(SideFeature.SELL_SHORT),
                "SHORT_SALE_PRICE_TEST requires SELL_SHORT. "
                        + "Add SELL_SHORT to market.features.sides.");

        // D-17: SELL_SHORT_EXEMPT requires SELL_SHORT
        require(v, "D-17",
                set.supports(SideFeature.SELL_SHORT_EXEMPT),
                set.supports(SideFeature.SELL_SHORT),
                "SELL_SHORT_EXEMPT requires SELL_SHORT. "
                        + "Add SELL_SHORT to market.features.sides.");

        // D-18: WASH_TRADE_PREVENTION requires SELF_MATCH_PREVENTION
        require(v, "D-18",
                set.supports(PreTradeFeature.WASH_TRADE_PREVENTION),
                set.supports(PreTradeFeature.SELF_MATCH_PREVENTION),
                "WASH_TRADE_PREVENTION requires SELF_MATCH_PREVENTION. "
                        + "Add SELF_MATCH_PREVENTION to market.features.pre-trade.");

        // D-20: LOO requires LIMIT and OPG
        requireBoth(v, "D-20",
                set.supports(OrderTypeFeature.LOO),
                set.supports(OrderTypeFeature.LIMIT), "LIMIT in market.features.order-types",
                set.supports(TifFeature.OPG), "OPG in market.features.time-in-force",
                "LOO");

        // D-21: MOC requires MARKET and CLO
        requireBoth(v, "D-21",
                set.supports(OrderTypeFeature.MOC),
                set.supports(OrderTypeFeature.MARKET), "MARKET in market.features.order-types",
                set.supports(TifFeature.CLO), "CLO in market.features.time-in-force",
                "MOC");

        // D-22: LOC requires LIMIT and CLO
        requireBoth(v, "D-22",
                set.supports(OrderTypeFeature.LOC),
                set.supports(OrderTypeFeature.LIMIT), "LIMIT in market.features.order-types",
                set.supports(TifFeature.CLO), "CLO in market.features.time-in-force",
                "LOC");

        // D-23: MOO requires MARKET and OPG
        requireBoth(v, "D-23",
                set.supports(OrderTypeFeature.MOO),
                set.supports(OrderTypeFeature.MARKET), "MARKET in market.features.order-types",
                set.supports(TifFeature.OPG), "OPG in market.features.time-in-force",
                "MOO");

        // PEGGED requires at least one peg-types value (informational rule
        // beyond §4 D-NN; a PEGGED venue with no peg type cannot route).
        if (set.supports(OrderTypeFeature.PEGGED) && set.pegTypes().isEmpty()) {
            v.add("D-25: PEGGED is enabled but market.features.peg-types is empty. "
                    + "Add at least one peg type (PRIMARY, MIDPOINT, MARKET, BID_ASK, or LAST).");
        }

        // Reference unused-import suppressors: AuxChannelFeature is referenced
        // implicitly because the validator's API exposes the entire feature set
        // surface; explicit usage keeps the type imported even if no rule
        // references it directly.
        @SuppressWarnings("unused")
        AuxChannelFeature auxAnchor = AuxChannelFeature.DROP_COPY;

        return v;
    }

    private static void require(final List<String> out, final String ruleId,
                                final boolean antecedent, final boolean consequent,
                                final String message) {
        if (antecedent && !consequent) {
            out.add(ruleId + ": " + message);
        }
    }

    private static void requireBoth(final List<String> out, final String ruleId,
                                    final boolean antecedent,
                                    final boolean leftHeld,  final String leftDescription,
                                    final boolean rightHeld, final String rightDescription,
                                    final String compositeName) {
        if (!antecedent) {
            return;
        }
        if (!leftHeld && !rightHeld) {
            out.add(ruleId + ": " + compositeName + " requires both "
                    + leftDescription + " and " + rightDescription + ".");
        } else if (!leftHeld) {
            out.add(ruleId + ": " + compositeName + " requires " + leftDescription + ".");
        } else if (!rightHeld) {
            out.add(ruleId + ": " + compositeName + " requires " + rightDescription + ".");
        }
    }
}
