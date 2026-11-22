/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.NonContPhaseAction;
import com.soliscode.market.api.OffsetMode;
import com.soliscode.market.api.PegConfig;
import com.soliscode.market.api.PegType;
import com.soliscode.market.api.UnavailableRefAction;
import com.soliscode.market.matching.CancelReplacePriority;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.IcebergPriorityMode;
import com.soliscode.market.matching.MarketOrderNoLiquidity;
import com.soliscode.market.matching.MarketOrderPriceProtection;
import com.soliscode.market.matching.SelfMatchPrevention;

/// Maps `market.matching.*` configuration enums onto the matching-layer
/// engine types (T-0145). Extracted from `MatchingConfiguration` so the
/// `@Configuration` class only constructs the bean graph; binding-time
/// defaults live in [MatchingProperties]'s canonical constructor, and the
/// config-enum → engine-enum translation lives here.
final class MatchingPolicyResolver {

    private MatchingPolicyResolver() {
        // static utility
    }

    /// Maps the configured cancel-replace priority policy onto the engine enum.
    ///
    /// @param matching matching properties (defaults already applied)
    /// @return engine cancel-replace priority
    static CancelReplacePriority resolveCancelReplacePriority(final MatchingProperties matching) {
        return switch (matching.cancelReplacePriority()) {
            case RESET_ON_ANY_CHANGE       -> CancelReplacePriority.ALWAYS_RESET;
            case PRESERVE_ON_DECREASE_ONLY -> CancelReplacePriority.PRESERVE_ON_DECREASE;
        };
    }

    /// Maps the configured self-match prevention mode onto the engine enum.
    ///
    /// @param matching matching properties (defaults already applied)
    /// @return engine self-match prevention mode
    static SelfMatchPrevention resolveSelfMatchPrevention(final MatchingProperties matching) {
        return switch (matching.selfMatchPrevention()) {
            case NONE              -> SelfMatchPrevention.NONE;
            case CANCEL_AGGRESSIVE -> SelfMatchPrevention.CANCEL_AGGRESSIVE;
            case CANCEL_RESTING    -> SelfMatchPrevention.CANCEL_RESTING;
            case CANCEL_BOTH       -> SelfMatchPrevention.CANCEL_BOTH;
        };
    }

    /// Maps the configured no-liquidity behavior onto the engine enum.
    ///
    /// @param matching matching properties (defaults already applied)
    /// @return engine market-order no-liquidity behavior
    static MarketOrderNoLiquidity resolveMarketOrderNoLiquidity(final MatchingProperties matching) {
        return switch (matching.marketOrderNoLiquidity()) {
            case CANCEL          -> MarketOrderNoLiquidity.CANCEL;
            case HOLD            -> MarketOrderNoLiquidity.REJECT;   // map HOLD -> REJECT (closest)
            case REJECT_IF_EMPTY -> MarketOrderNoLiquidity.REJECT;
        };
    }

    /// Maps the configured price-protection mode onto the engine enum.
    ///
    /// @param matching matching properties (defaults already applied)
    /// @return engine market-order price protection mode
    static MarketOrderPriceProtection resolveMarketOrderPriceProtection(final MatchingProperties matching) {
        return switch (matching.marketOrderPriceProtection()) {
            case NONE   -> MarketOrderPriceProtection.NONE;
            case COLLAR -> MarketOrderPriceProtection.COLLAR;
        };
    }

    /// Maps the configured collar reference onto the engine enum;
    /// `LAST_TRADE` when no collar block (or no reference) is configured.
    ///
    /// @param matching matching properties
    /// @return engine collar reference
    static CollarReference resolveCollarReference(final MatchingProperties matching) {
        if (matching.marketOrderCollar() == null
                || matching.marketOrderCollar().reference() == null) {
            return CollarReference.LAST_TRADE;
        }
        return switch (matching.marketOrderCollar().reference()) {
            case LAST_TRADE    -> CollarReference.LAST_TRADE;
            case BEST_OPPOSITE -> CollarReference.BEST_OPPOSITE;
        };
    }

    /// Maps the configured iceberg display-priority rule onto the engine
    /// enum; `SAME_PRIORITY` when no iceberg block (or no rule) is
    /// configured.
    ///
    /// @param matching matching properties
    /// @return engine iceberg priority mode
    static IcebergPriorityMode resolveIcebergPriorityMode(final MatchingProperties matching) {
        if (matching.iceberg() == null
                || matching.iceberg().displayPriorityRule() == null) {
            return IcebergPriorityMode.SAME_PRIORITY;
        }
        return switch (matching.iceberg().displayPriorityRule()) {
            case SAME_PRIORITY -> IcebergPriorityMode.SAME_PRIORITY;
            case DISPLAY_FIRST -> IcebergPriorityMode.DISPLAY_FIRST;
        };
    }

    /// Resolves the tick size for a shard: the first configured instrument
    /// on the shard with a positive tick size wins; otherwise the peg
    /// instrument's configured tick (T-0290: the peg block's `defaultTickSize` is retired).
    ///
    /// @param instruments configured instrument list (null permitted)
    /// @param shard the matching shard
    /// @param peg the peg configuration block
    /// @return resolved tick size in fixed-point units
    static long resolveTickSize(
            final @Nullable List<InstrumentsProperties.InstrumentConfig> instruments,
            final int shard,
            final MatchingProperties.Peg peg) {
        if (instruments != null) {
            for (final InstrumentsProperties.InstrumentConfig cfg : instruments) {
                if (cfg.shard() == shard && cfg.tickUnits() > 0) {
                    return cfg.tickUnits();
                }
            }
        }
        // T-0290: market.matching.peg.default-tick-size is retired (start-up refuses it); every
        // instrument has a tick, so this is reached only for a shard or id with no instrument.
        return 1L;
    }

    /// T-0202: resolves the peg tick size of one instrument — its configured `tickSize`, else the
    /// peg instrument's configured tick (T-0290: the peg block's `defaultTickSize` is retired).
    ///
    /// @param instruments configured instrument list (null permitted)
    /// @param instrumentId the instrument
    /// @param peg the peg configuration block
    /// @return resolved tick size in fixed-point units
    static long resolveInstrumentTickSize(
            final @Nullable List<InstrumentsProperties.InstrumentConfig> instruments,
            final int instrumentId,
            final MatchingProperties.Peg peg) {
        if (instruments != null) {
            for (final InstrumentsProperties.InstrumentConfig cfg : instruments) {
                if (cfg.id() == instrumentId && cfg.tickUnits() > 0) {
                    return cfg.tickUnits();
                }
            }
        }
        // T-0290: market.matching.peg.default-tick-size is retired (start-up refuses it); every
        // instrument has a tick, so this is reached only for a shard or id with no instrument.
        return 1L;
    }

    /// Builds the engine `PegConfig` from the `market.matching.peg` block.
    ///
    /// @param peg the peg configuration block
    /// @return engine peg config
    static PegConfig buildPegConfig(final MatchingProperties.Peg peg) {
        Set<Byte> enabledTypes = resolveEnabledPegTypes(peg.enabledTypes());
        OffsetMode offsetMode = peg.offsetMode() != null
                ? mapOffsetMode(peg.offsetMode()) : OffsetMode.NO_OFFSET;
        UnavailableRefAction unavailableRefAction = peg.unavailableReferenceAction() != null
                ? mapUnavailableRefAction(peg.unavailableReferenceAction())
                : UnavailableRefAction.ACCEPT_AND_HOLD;
        NonContPhaseAction nonContPhaseAction = peg.nonContinuousPhaseAction() != null
                ? mapNonContPhaseAction(peg.nonContinuousPhaseAction())
                : NonContPhaseAction.HOLD_DORMANT;
        return new PegConfig(peg.enabled(), enabledTypes, offsetMode, unavailableRefAction,
                nonContPhaseAction, peg.repriceCascadeDepthLimit());
    }

    private static Set<Byte> resolveEnabledPegTypes(final List<String> names) {
        Set<Byte> result = new HashSet<>();
        for (final String name : names) {
            switch (name.trim().toUpperCase(Locale.ROOT)) {
                case "BID_PEG"    -> result.add(PegType.BID_PEG.wireValue());
                case "ASK_PEG"    -> result.add(PegType.ASK_PEG.wireValue());
                case "MID_PEG"    -> result.add(PegType.MID_PEG.wireValue());
                case "MARKET_PEG" -> result.add(PegType.MARKET_PEG.wireValue());
                default -> { /* unknown type ignored */ }
            }
        }
        return result;
    }

    private static OffsetMode mapOffsetMode(final MatchingProperties.Peg.OffsetMode mode) {
        return switch (mode) {
            case NO_OFFSET     -> OffsetMode.NO_OFFSET;
            case POSITIVE_ONLY -> OffsetMode.POSITIVE_ONLY;
            case ANY_OFFSET    -> OffsetMode.ANY_OFFSET;
        };
    }

    private static UnavailableRefAction mapUnavailableRefAction(
            final MatchingProperties.Peg.UnavailableReferenceAction action) {
        return switch (action) {
            case ACCEPT_AND_HOLD -> UnavailableRefAction.ACCEPT_AND_HOLD;
            case REJECT          -> UnavailableRefAction.REJECT;
        };
    }

    private static NonContPhaseAction mapNonContPhaseAction(
            final MatchingProperties.Peg.NonContinuousPhaseAction action) {
        return switch (action) {
            case HOLD_DORMANT -> NonContPhaseAction.HOLD_DORMANT;
            case REJECT       -> NonContPhaseAction.REJECT;
        };
    }
}
