/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

/// A trading instrument registered with the exchange.
///
/// Combines static configuration (tick size, price bounds, lot size, etc.)
/// with operator-controlled dynamic state (`halted`, `suspended`).
/// Ingress-validated and runtime-mutable via `InstrumentService`.
///
/// **Field semantics:**
/// - `id` — stable integer identity; unique, positive, never reused.
/// - `symbol` — FIX Symbol (tag 55); unique, non-blank.
/// - `tickSize` — minimum price increment ([PriceScale], 10⁹).
/// - `minPrice` / `maxPrice` — price bounds ([PriceScale]); 0 = no limit.
/// - `lotSize` — minimum order quantity.
/// - `maxOrderSize` — maximum single-order quantity; 0 = no limit.
/// - `tradingMode` — ORDER, RFQ, or BOTH.
/// - `minQty` / `maxQty` — order quantity bounds; 0 = no limit.
/// - `priceBandEnabled` — whether price-band validation is active.
/// - `priceBandReference` — reference type ("LAST_TRADE" or "BEST_OPPOSITE").
/// - `priceBandWidthBps` — price band width in basis points.
/// - `minDisplayQty` — minimum iceberg display quantity; 0 = no minimum.
/// - `halted` — if true, `PreTradeValidator` rejects new orders with reason
///   "Instrument halted". Cleared by `resumeInstrument`.
/// - `suspended` — if true, new orders are rejected with reason
///   "Instrument suspended". Distinct from `halted`: suspensions are
///   longer-term regulatory or operational holds.
/// - `groupId` — instrument group assignment (Feature 033). Non-blank;
///   `"DEFAULT"` for unassigned. Reassignment goes through
///   `UPDATE_INSTRUMENT` (the post-state Instrument carries the new
///   groupId). The `InstrumentEffectiveConfigResolver` consumes this
///   field to walk three-tier (instrument → group → venue) overrides.
/// - `createdAtNanos` — wall-clock nanos when `CREATE_INSTRUMENT` committed.
/// - `updatedAtNanos` — wall-clock nanos of the most recent mutation.
/// - `configOverrides` — per-instrument (Tier 1) effective-config overrides
///   (Feature 033 / T-0162); never null (normalized to
///   `InstrumentConfigOverrides.NONE`). The `InstrumentEffectiveConfigResolver`
///   reads these as the highest-precedence tier (instrument → group → venue).
///   Runtime-mutable through `UPDATE_INSTRUMENT` ([InstrumentUpdate]); the
///   post-state Instrument carries the updated overrides cross-process.
/// - `reference` — reference data (Feature 041): security type and id, coupon, dates,
///   currency; never null (normalized to `InstrumentReference.NONE`).
///
/// @param id               stable instrument identifier
/// @param symbol           FIX Symbol (tag 55)
/// @param tickSize         minimum price increment (fixed-point × 10,000)
/// @param minPrice         minimum allowable price (fixed-point × 10,000); 0 = no minimum
/// @param maxPrice         maximum allowable price (fixed-point × 10,000); 0 = no maximum
/// @param lotSize          minimum order quantity
/// @param maxOrderSize     maximum single-order quantity; 0 = no limit
/// @param tradingMode      ORDER, RFQ, or BOTH
/// @param minQty           minimum order quantity
/// @param maxQty           maximum order quantity; 0 = no limit
/// @param priceBandEnabled true if price-band validation is active
/// @param priceBandReference reference type for price-band checks
/// @param priceBandWidthBps price band width in basis points
/// @param minDisplayQty    minimum iceberg display quantity; 0 = no minimum
/// @param halted           true if the instrument is operator-halted
/// @param suspended        true if the instrument is operator-suspended
/// @param groupId          instrument group assignment (Feature 033); non-blank
/// @param createdAtNanos   wall-clock nanos of creation (0 for YAML seed)
/// @param updatedAtNanos   wall-clock nanos of the most recent mutation
/// @param configOverrides  per-instrument (Tier 1) effective-config overrides;
///                         normalized to `InstrumentConfigOverrides.NONE` when null
/// @param reference        reference data (Feature 041); normalized to `InstrumentReference.NONE`
///                         when null
public record Instrument(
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
        boolean halted,
        boolean suspended,
        String groupId,
        long createdAtNanos,
        long updatedAtNanos,
        InstrumentConfigOverrides configOverrides,
        InstrumentReference reference
) {

    /// Compact constructor validating identity and symbol and normalizing
    /// `configOverrides` (a missing value — e.g. from a pre-T-0162 broadcast
    /// frame deserialized by Jackson — becomes `InstrumentConfigOverrides.NONE`).
    public Instrument {
        if (id <= 0) {
            throw new IllegalArgumentException("instrument id must be positive: " + id);
        }
        Objects.requireNonNull(symbol, "instrument symbol");
        if (symbol.isBlank()) {
            throw new IllegalArgumentException("instrument symbol must not be blank");
        }
        Objects.requireNonNull(tradingMode, "tradingMode");
        if (tickSize <= 0) {
            throw new IllegalArgumentException("tickSize must be positive: " + tickSize);
        }
        if (lotSize <= 0) {
            throw new IllegalArgumentException("lotSize must be positive: " + lotSize);
        }
        Objects.requireNonNull(groupId, "groupId");
        if (groupId.isBlank()) {
            throw new IllegalArgumentException("groupId must not be blank");
        }
        configOverrides = Objects.requireNonNullElse(configOverrides, InstrumentConfigOverrides.NONE);
        reference = Objects.requireNonNullElse(reference, InstrumentReference.NONE);
    }

    /// Back-compatible constructor without reference data (Feature 041 / T-0294): delegates with
    /// `InstrumentReference.NONE`.
    ///
    /// @param idArg               stable instrument identifier
    /// @param symbolArg           FIX Symbol (tag 55)
    /// @param tickSizeArg         minimum price increment
    /// @param minPriceArg         minimum allowable price; 0 = no minimum
    /// @param maxPriceArg         maximum allowable price; 0 = no maximum
    /// @param lotSizeArg          minimum order quantity
    /// @param maxOrderSizeArg     maximum single-order quantity; 0 = no limit
    /// @param tradingModeArg      ORDER, RFQ, or BOTH
    /// @param minQtyArg           minimum order quantity
    /// @param maxQtyArg           maximum order quantity; 0 = no limit
    /// @param priceBandEnabledArg true if price-band validation is active
    /// @param priceBandReferenceArg reference type for price-band checks
    /// @param priceBandWidthBpsArg price band width in basis points
    /// @param minDisplayQtyArg    minimum iceberg display quantity; 0 = no minimum
    /// @param haltedArg           true if the instrument is operator-halted
    /// @param suspendedArg        true if the instrument is operator-suspended
    /// @param groupIdArg          instrument group assignment (Feature 033); non-blank
    /// @param createdAtNanosArg   wall-clock nanos of creation (0 for YAML seed)
    /// @param updatedAtNanosArg   wall-clock nanos of the most recent mutation
    /// @param configOverridesArg  per-instrument effective-config overrides
    public Instrument(final int idArg, final String symbolArg, final long tickSizeArg,
                      final long minPriceArg, final long maxPriceArg, final long lotSizeArg,
                      final long maxOrderSizeArg, final TradingMode tradingModeArg,
                      final long minQtyArg, final long maxQtyArg, final boolean priceBandEnabledArg,
                      final @Nullable String priceBandReferenceArg, final int priceBandWidthBpsArg,
                      final long minDisplayQtyArg, final boolean haltedArg, final boolean suspendedArg,
                      final String groupIdArg, final long createdAtNanosArg,
                      final long updatedAtNanosArg, final InstrumentConfigOverrides configOverridesArg) {
        this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg,
                tradingModeArg, minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg,
                priceBandWidthBpsArg, minDisplayQtyArg, haltedArg, suspendedArg, groupIdArg,
                createdAtNanosArg, updatedAtNanosArg, configOverridesArg, InstrumentReference.NONE);
    }

    /// Back-compatible constructor without per-instrument config overrides
    /// (Feature 033 / T-0162). Delegates to the canonical constructor with
    /// `InstrumentConfigOverrides.NONE`. Existing construction sites that
    /// pre-date T-0162 bind to this overload unchanged.
    ///
    /// @param idArg               stable instrument identifier
    /// @param symbolArg           FIX Symbol (tag 55)
    /// @param tickSizeArg         minimum price increment (fixed-point × 10,000)
    /// @param minPriceArg         minimum allowable price (fixed-point × 10,000); 0 = no minimum
    /// @param maxPriceArg         maximum allowable price (fixed-point × 10,000); 0 = no maximum
    /// @param lotSizeArg          minimum order quantity
    /// @param maxOrderSizeArg     maximum single-order quantity; 0 = no limit
    /// @param tradingModeArg      ORDER, RFQ, or BOTH
    /// @param minQtyArg           minimum order quantity
    /// @param maxQtyArg           maximum order quantity; 0 = no limit
    /// @param priceBandEnabledArg true if price-band validation is active
    /// @param priceBandReferenceArg reference type for price-band checks
    /// @param priceBandWidthBpsArg price band width in basis points
    /// @param minDisplayQtyArg    minimum iceberg display quantity; 0 = no minimum
    /// @param haltedArg           true if the instrument is operator-halted
    /// @param suspendedArg        true if the instrument is operator-suspended
    /// @param groupIdArg          instrument group assignment (Feature 033); non-blank
    /// @param createdAtNanosArg   wall-clock nanos of creation (0 for YAML seed)
    /// @param updatedAtNanosArg   wall-clock nanos of the most recent mutation
    public Instrument(final int idArg, final String symbolArg, final long tickSizeArg,
                      final long minPriceArg, final long maxPriceArg, final long lotSizeArg,
                      final long maxOrderSizeArg, final TradingMode tradingModeArg,
                      final long minQtyArg, final long maxQtyArg, final boolean priceBandEnabledArg,
                      final @Nullable String priceBandReferenceArg, final int priceBandWidthBpsArg,
                      final long minDisplayQtyArg, final boolean haltedArg, final boolean suspendedArg,
                      final String groupIdArg, final long createdAtNanosArg,
                      final long updatedAtNanosArg) {
        this(idArg, symbolArg, tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg,
                tradingModeArg, minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg,
                priceBandWidthBpsArg, minDisplayQtyArg, haltedArg, suspendedArg, groupIdArg,
                createdAtNanosArg, updatedAtNanosArg, InstrumentConfigOverrides.NONE);
    }

    /// Returns a copy of this instrument with `halted=true` and `updatedAtNanos`
    /// set to the given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the halt event
    /// @return halted copy
    public Instrument withHalted(final long timestampNanos) {
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, true, suspended, groupId,
                createdAtNanos, timestampNanos, configOverrides, reference);
    }

    /// Returns a copy of this instrument with `halted=false` and `updatedAtNanos`
    /// set to the given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the resume event
    /// @return resumed copy
    public Instrument withResumed(final long timestampNanos) {
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, false, suspended, groupId,
                createdAtNanos, timestampNanos, configOverrides, reference);
    }

    /// Returns a copy of this instrument with `suspended=true` and `updatedAtNanos`
    /// set to the given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the suspension event
    /// @return suspended copy
    public Instrument withSuspended(final long timestampNanos) {
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, halted, true, groupId,
                createdAtNanos, timestampNanos, configOverrides, reference);
    }

    /// Returns a copy of this instrument with `suspended=false` and `updatedAtNanos`
    /// set to the given timestamp.
    ///
    /// @param timestampNanos wall-clock nanos of the unsuspend event
    /// @return unsuspended copy
    public Instrument withUnsuspended(final long timestampNanos) {
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, halted, false, groupId,
                createdAtNanos, timestampNanos, configOverrides, reference);
    }

    /// Returns a copy of this instrument assigned to the given group with
    /// `updatedAtNanos` set to the given timestamp. Used for
    /// instrument-to-group reassignment (Feature 033).
    ///
    /// @param newGroupId      the new group identifier (non-blank)
    /// @param timestampNanos  wall-clock nanos of the reassignment
    /// @return copy assigned to the new group
    public Instrument withGroupId(final String newGroupId, final long timestampNanos) {
        Objects.requireNonNull(newGroupId, "groupId");
        if (newGroupId.isBlank()) {
            throw new IllegalArgumentException("groupId must not be blank");
        }
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, halted, suspended, newGroupId,
                createdAtNanos, timestampNanos, configOverrides, reference);
    }

    /// Returns a copy of this instrument with the given reference data and `updatedAtNanos` set to
    /// the given timestamp (Feature 041).
    ///
    /// @param newReference   the new reference data (`InstrumentReference.NONE` for none)
    /// @param timestampNanos wall-clock nanos of the change
    /// @return copy carrying the new reference data
    public Instrument withReference(final InstrumentReference newReference, final long timestampNanos) {
        Objects.requireNonNull(newReference, "reference");
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, halted, suspended, groupId,
                createdAtNanos, timestampNanos, configOverrides, newReference);
    }

    /// Returns a copy of this instrument with the given per-instrument
    /// (Tier 1) effective-config overrides and `updatedAtNanos` set to the
    /// given timestamp (Feature 033 / T-0162).
    ///
    /// @param newOverrides   the new per-instrument overrides (non-null;
    ///                       use `InstrumentConfigOverrides.NONE` to clear all)
    /// @param timestampNanos wall-clock nanos of the override change
    /// @return copy carrying the new overrides
    public Instrument withConfigOverrides(final InstrumentConfigOverrides newOverrides,
                                          final long timestampNanos) {
        Objects.requireNonNull(newOverrides, "configOverrides");
        return new Instrument(id, symbol, tickSize, minPrice, maxPrice, lotSize, maxOrderSize,
                tradingMode, minQty, maxQty, priceBandEnabled, priceBandReference,
                priceBandWidthBps, minDisplayQty, halted, suspended, groupId,
                createdAtNanos, timestampNanos, newOverrides, reference);
    }
}
