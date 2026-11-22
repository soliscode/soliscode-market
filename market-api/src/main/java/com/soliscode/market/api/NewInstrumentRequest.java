/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Request DTO for `InstrumentService.createInstrument(...)`.
///
/// All config fields are required except `priceBandReference` (required only
/// when `priceBandEnabled=true`) and the optional upper-bound fields which
/// default to "no limit" when passed as 0.
///
/// @param id                 unique positive instrument identifier
/// @param symbol             FIX Symbol (tag 55); non-blank, unique
/// @param tickSize           minimum price increment ([PriceScale]); must be positive
/// @param minPrice           minimum price ([PriceScale]); 0 = no minimum
/// @param maxPrice           maximum price ([PriceScale]); 0 = no maximum
/// @param lotSize            minimum order quantity; must be positive
/// @param maxOrderSize       maximum single-order quantity; 0 = no limit
/// @param tradingMode        ORDER, RFQ, or BOTH
/// @param minQty             minimum order quantity
/// @param maxQty             maximum order quantity; 0 = no limit
/// @param priceBandEnabled   true to enable price-band validation
/// @param priceBandReference reference type ("LAST_TRADE" or "BEST_OPPOSITE"); required if enabled
/// @param priceBandWidthBps  price band width in basis points
/// @param minDisplayQty      minimum iceberg display quantity; 0 = no minimum
/// @param groupId            instrument group assignment (Feature 033); null →
///                           `InstrumentGroup.DEFAULT_GROUP_ID`
/// @param reference          reference data (Feature 041); null → none
/// @param configOverrides    the instrument's group-able overrides (T-0311); null → none
public record NewInstrumentRequest(
        int id,
        String symbol,
        long tickSize,
        long minPrice,
        long maxPrice,
        long lotSize,
        long maxOrderSize,
        TradingMode tradingMode,
        long minQty,
        long maxQty,
        boolean priceBandEnabled,
        @Nullable String priceBandReference,
        int priceBandWidthBps,
        long minDisplayQty,
        @Nullable String groupId,
        @Nullable InstrumentReference reference,
        @Nullable InstrumentConfigOverrides configOverrides
) {

    /// A request without group-able overrides (before T-0311).
    ///
    /// @param idArg                 unique positive instrument identifier
    /// @param symbolArg             FIX Symbol (tag 55)
    /// @param tickSizeArg           minimum price increment ([PriceScale]); positive
    /// @param minPriceArg           minimum price; 0 = no minimum
    /// @param maxPriceArg           maximum price; 0 = no maximum
    /// @param lotSizeArg            minimum order quantity; positive
    /// @param maxOrderSizeArg       maximum single-order quantity; 0 = no limit
    /// @param tradingModeArg        ORDER, RFQ, or BOTH
    /// @param minQtyArg             minimum order quantity
    /// @param maxQtyArg             maximum order quantity; 0 = no limit
    /// @param priceBandEnabledArg   true to enable price-band validation
    /// @param priceBandReferenceArg reference type; required if enabled
    /// @param priceBandWidthBpsArg  price band width in basis points
    /// @param minDisplayQtyArg      minimum iceberg display quantity; 0 = no minimum
    /// @param groupIdArg            instrument group assignment; null = default group
    /// @param referenceArg          reference data; null = none
    public NewInstrumentRequest(final int idArg, final String symbolArg, final long tickSizeArg,
            final long minPriceArg, final long maxPriceArg, final long lotSizeArg, final long maxOrderSizeArg,
            final TradingMode tradingModeArg, final long minQtyArg, final long maxQtyArg,
            final boolean priceBandEnabledArg, final @Nullable String priceBandReferenceArg,
            final int priceBandWidthBpsArg, final long minDisplayQtyArg, final @Nullable String groupIdArg,
            final @Nullable InstrumentReference referenceArg) {
        this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, referenceArg, null);
    }

    /// A request without reference data (before T-0294).
    ///
    /// @param idArg                 unique positive instrument identifier
    /// @param symbolArg             FIX Symbol (tag 55)
    /// @param tickSizeArg           minimum price increment ([PriceScale]); positive
    /// @param minPriceArg           minimum price; 0 = no minimum
    /// @param maxPriceArg           maximum price; 0 = no maximum
    /// @param lotSizeArg            minimum order quantity; positive
    /// @param maxOrderSizeArg       maximum single-order quantity; 0 = no limit
    /// @param tradingModeArg        ORDER, RFQ, or BOTH
    /// @param minQtyArg             minimum order quantity
    /// @param maxQtyArg             maximum order quantity; 0 = no limit
    /// @param priceBandEnabledArg   true to enable price-band validation
    /// @param priceBandReferenceArg reference type; required if enabled
    /// @param priceBandWidthBpsArg  price band width in basis points
    /// @param minDisplayQtyArg      minimum iceberg display quantity; 0 = no minimum
    /// @param groupIdArg            instrument group assignment; null = default group
    public NewInstrumentRequest(final int idArg, final String symbolArg, final long tickSizeArg,
            final long minPriceArg, final long maxPriceArg, final long lotSizeArg, final long maxOrderSizeArg,
            final TradingMode tradingModeArg, final long minQtyArg, final long maxQtyArg,
            final boolean priceBandEnabledArg, final @Nullable String priceBandReferenceArg,
            final int priceBandWidthBpsArg, final long minDisplayQtyArg, final @Nullable String groupIdArg) {
        this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, null);
    }

    /// The requested group-able overrides, or none.
    ///
    /// @return the overrides
    public InstrumentConfigOverrides configOverridesOrNone() {
        return configOverrides != null ? configOverrides : InstrumentConfigOverrides.NONE;
    }

    /// The requested reference data, or none.
    ///
    /// @return the reference data
    public InstrumentReference referenceOrNone() {
        return reference != null ? reference : InstrumentReference.NONE;
    }

    /// Returns the requested groupId, or `InstrumentGroup.DEFAULT_GROUP_ID`
    /// when null. Convenience for callers that don't want to handle the
    /// null case at every site.
    ///
    /// @return the requested group id, or the default group id when none
    ///   was supplied
    public String groupIdOrDefault() {
        return groupId != null ? groupId : InstrumentGroup.DEFAULT_GROUP_ID;
    }
}
