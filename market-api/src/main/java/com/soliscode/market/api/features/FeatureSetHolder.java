/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Mutable holder for the venue feature catalog (Feature 039 runtime
/// reconfig, T-0161).
///
/// Feature 034's [MarketFeatureSet] is an immutable snapshot constructed
/// once at boot. To make selected feature toggles runtime-adjustable without
/// giving up that immutability, the snapshot is wrapped in this holder: the
/// reference is `volatile` and swapped atomically by a config-change
/// reloader, while each published [MarketFeatureSet] stays immutable.
///
/// The holder mirrors [MarketFeatureSet]'s allocation-free `supports(...)`
/// API so consumers (`ArtioFixTranslator`, `ArtioMarketAcceptor`, …) call it
/// exactly as they called the snapshot — each check is one `volatile` read
/// plus the underlying `EnumSet.contains`.
///
/// Threading: the catalog is written from the admin/config-apply thread via
/// [#update] and read on the session thread (T1) on the order-entry hot
/// path; the `volatile` reference gives the cross-thread visibility.
public final class FeatureSetHolder {

    private volatile MarketFeatureSet current;

    /// Creates a holder over the given initial catalog.
    ///
    /// @param initial the boot-time feature catalog
    public FeatureSetHolder(final MarketFeatureSet initial) {
        this.current = initial;
    }

    /// Returns the currently published feature catalog.
    ///
    /// @return the current immutable feature catalog
    public MarketFeatureSet get() {
        return current;
    }

    /// Atomically swaps in a new feature catalog.
    ///
    /// @param next the replacement catalog
    public void update(final MarketFeatureSet next) {
        this.current = next;
    }

    /// Tests whether the current catalog enables the given order-type feature.
    ///
    /// @param v the value to test
    /// @return `true` when the order type is enabled
    public boolean supports(final OrderTypeFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given time-in-force feature.
    ///
    /// @param v the value to test
    /// @return `true` when the time-in-force is enabled
    public boolean supports(final TifFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given side feature.
    ///
    /// @param v the value to test
    /// @return `true` when the side is enabled
    public boolean supports(final SideFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given peg-type feature.
    ///
    /// @param v the value to test
    /// @return `true` when the peg type is enabled
    public boolean supports(final PegTypeFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given exec-inst feature.
    ///
    /// @param v the value to test
    /// @return `true` when the exec-inst flag is enabled
    public boolean supports(final ExecInstFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given mass-operation feature.
    ///
    /// @param v the value to test
    /// @return `true` when the mass-operation is enabled
    public boolean supports(final MassOpFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given quote feature.
    ///
    /// @param v the value to test
    /// @return `true` when the quote feature is enabled
    public boolean supports(final QuoteFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given cross/multi-leg feature.
    ///
    /// @param v the value to test
    /// @return `true` when the cross/multi-leg feature is enabled
    public boolean supports(final CrossMultilegFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given post-trade feature.
    ///
    /// @param v the value to test
    /// @return `true` when the post-trade feature is enabled
    public boolean supports(final PostTradeFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given market-data feature.
    ///
    /// @param v the value to test
    /// @return `true` when the market-data feature is enabled
    public boolean supports(final MarketDataFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given pre-trade feature.
    ///
    /// @param v the value to test
    /// @return `true` when the pre-trade behaviour is enabled
    public boolean supports(final PreTradeFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given session-layer feature.
    ///
    /// @param v the value to test
    /// @return `true` when the session-layer feature is enabled
    public boolean supports(final SessionLayerFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given auxiliary-channel feature.
    ///
    /// @param v the value to test
    /// @return `true` when the auxiliary channel is enabled
    public boolean supports(final AuxChannelFeature v) {
        return current.supports(v);
    }

    /// Tests whether the current catalog enables the given catalog value.
    ///
    /// @param value any catalog value
    /// @return `true` when the value is enabled
    public boolean supports(final CatalogValue value) {
        return current.supports(value);
    }
}
