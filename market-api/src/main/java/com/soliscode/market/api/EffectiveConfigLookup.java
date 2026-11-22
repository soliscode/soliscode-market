/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Read-side lookup of an instrument's **effective** (three-tier resolved)
/// configuration value for a [GroupableField] (T-0144).
///
/// Business-logic modules (e.g. `market-rfq`'s `TimerWindowStrategy`)
/// depend on this interface; the canonical implementation —
/// `market-refdata`'s `InstrumentEffectiveConfigResolver`, which walks
/// instrument-override → group-override → venue-default and caches the
/// result — is wired by `market-app`.
public interface EffectiveConfigLookup {

    /// Returns the effective value of `field` for `instrumentId`, or
    /// null when no tier defines it.
    ///
    /// @param instrumentId the instrument
    /// @param field        the group-able field to resolve
    /// @param <T>          the field's value type
    /// @return the resolved value, or null
    <T> @Nullable T effectiveValue(int instrumentId, GroupableField<T> field);

    /// T-0289: the notional basis of `instrumentId` (its price basis and contract multiplier),
    /// read without boxing. The default resolves the two fields through [#effectiveValue].
    ///
    /// @param instrumentId the instrument
    /// @return the basis; PER_UNIT and 1 when no tier defines them
    default NotionalBasis notionalBasis(final int instrumentId) {
        PriceBasis basis = effectiveValue(instrumentId, GroupableField.PRICE_BASIS);
        Long multiplier = effectiveValue(instrumentId, GroupableField.CONTRACT_MULTIPLIER);
        return NotionalBasis.of(basis, multiplier);
    }
}
