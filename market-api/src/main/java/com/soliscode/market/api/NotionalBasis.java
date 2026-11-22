/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// An instrument's notional basis: its price basis and contract multiplier (T-0289). See
/// [Notional] for the formula.
///
/// @param priceBasis what the instrument's price is a price of
/// @param multiplier the contract multiplier, 1 or more
public record NotionalBasis(PriceBasis priceBasis, long multiplier) {

    /// Per unit, multiplier 1: the basis of an instrument that configures neither.
    public static final NotionalBasis DEFAULT = new NotionalBasis(PriceBasis.PER_UNIT, 1L);

    /// Validates the multiplier.
    public NotionalBasis {
        if (multiplier < 1) {
            throw new IllegalArgumentException("contract multiplier must be 1 or more; got " + multiplier);
        }
    }

    /// The basis with each absent part at its default.
    ///
    /// @param priceBasis the price basis, or null for PER_UNIT
    /// @param multiplier the multiplier, or null for 1
    /// @return the basis
    public static NotionalBasis of(final @Nullable PriceBasis priceBasis, final @Nullable Long multiplier) {
        if (priceBasis == null && multiplier == null) {
            return DEFAULT;
        }
        return new NotionalBasis(priceBasis != null ? priceBasis : PriceBasis.PER_UNIT,
                multiplier != null ? multiplier : 1L);
    }

    /// The notional of `quantity` at `price` on this basis ([Notional#of]).
    ///
    /// @param quantity the quantity
    /// @param price    the price, at the venue's scale ([PriceScale])
    /// @return the notional in currency × 10,000, or [Notional#TOO_LARGE]
    public long notional(final long quantity, final long price) {
        return Notional.of(quantity, price, priceBasis, multiplier);
    }
}
