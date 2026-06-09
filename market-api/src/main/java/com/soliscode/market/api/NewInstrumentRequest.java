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
/// @param tickSize           minimum price increment (fixed-point × 10,000); must be positive
/// @param minPrice           minimum price (fixed-point × 10,000); 0 = no minimum
/// @param maxPrice           maximum price (fixed-point × 10,000); 0 = no maximum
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
        @Nullable String groupId
) {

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
