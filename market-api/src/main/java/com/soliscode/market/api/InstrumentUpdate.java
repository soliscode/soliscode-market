package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Partial-update DTO for `InstrumentService.updateInstrument(id, InstrumentUpdate, ...)`.
///
/// Every field is nullable; null means "leave unchanged." Halt and suspend
/// state are mutated through dedicated `haltInstrument` / `resumeInstrument`
/// / `suspendInstrument` / `unsuspendInstrument` commands — those are
/// audit-trail-distinct operations that must not be bundled into this DTO.
///
/// @param tickSize           new tick size (fixed-point × 10,000); null = unchanged
/// @param minPrice           new minimum price; null = unchanged
/// @param maxPrice           new maximum price; null = unchanged
/// @param lotSize            new lot size; null = unchanged
/// @param maxOrderSize       new maximum order size; null = unchanged
/// @param tradingMode        new trading mode; null = unchanged
/// @param minQty             new minimum quantity; null = unchanged
/// @param maxQty             new maximum quantity; null = unchanged
/// @param priceBandEnabled   new price-band flag; null = unchanged
/// @param priceBandReference new price-band reference; null = unchanged
/// @param priceBandWidthBps  new price-band width in bps; null = unchanged
/// @param minDisplayQty      new minimum display quantity; null = unchanged
/// @param groupId            new group assignment (Feature 033); null = unchanged
public record InstrumentUpdate(
        @Nullable Long tickSize,
        @Nullable Long minPrice,
        @Nullable Long maxPrice,
        @Nullable Long lotSize,
        @Nullable Long maxOrderSize,
        @Nullable TradingMode tradingMode,
        @Nullable Long minQty,
        @Nullable Long maxQty,
        @Nullable Boolean priceBandEnabled,
        @Nullable String priceBandReference,
        @Nullable Integer priceBandWidthBps,
        @Nullable Long minDisplayQty,
        @Nullable String groupId
) {

    /// Returns true if every field is null — i.e. the update is a no-op.
    public boolean isEmpty() {
        return tickSize == null && minPrice == null && maxPrice == null
                && lotSize == null && maxOrderSize == null && tradingMode == null
                && minQty == null && maxQty == null && priceBandEnabled == null
                && priceBandReference == null && priceBandWidthBps == null
                && minDisplayQty == null && groupId == null;
    }
}
