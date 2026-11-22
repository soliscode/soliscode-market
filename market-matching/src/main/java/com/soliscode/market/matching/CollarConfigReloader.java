/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.function.Supplier;

import com.soliscode.market.api.SystemConfigService;

/// Applies runtime market-order collar config changes to the live matching
/// engines (Feature 039 runtime reconfig, T-0161).
///
/// On [#register] it subscribes a `ConfigChangeListener` for each of the
/// three [CollarKeys]. Because the three values are applied together to the
/// engine (`ClobMatchingEngine#updateCollar`), every listener re-reads the
/// full effective triple from `SystemConfigService` and pushes it to each
/// engine — so a change to any one key leaves the others intact.
///
/// Listeners fire synchronously on the config-apply thread (the admin REST
/// thread in Topology A, the broadcast/command-log apply thread in
/// multi-process topologies). The engines' collar fields are `volatile`, so
/// the matching thread observes the new values on its next market order
/// without additional synchronisation.
public final class CollarConfigReloader {

    private final SystemConfigService systemConfigService;
    private final CollarKeys keys;
    private final Supplier<InstrumentProcessor[]> processors;

    /// Creates a reloader binding the collar keys to every instrument's engine.
    ///
    /// T-0202: engines are per instrument and can be created after startup, so the reloader reads
    /// the current processors on every change, and [#apply] seeds a new engine with the current
    /// values.
    ///
    /// @param systemConfigServiceArg the typed-config service
    /// @param keysArg the collar keys to watch
    /// @param instrumentsArg the per-instrument processors whose engines to update
    public CollarConfigReloader(final SystemConfigService systemConfigServiceArg,
                                final CollarKeys keysArg,
                                final MatchingInstruments instrumentsArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.keys = keysArg;
        this.processors = instrumentsArg::all;
    }

    /// Subscribes change listeners for all three collar keys. Idempotent
    /// callers should invoke this exactly once at startup.
    public void register() {
        systemConfigService.onChange(keys.priceProtection(), (k, o, n, s) -> applyCurrent());
        systemConfigService.onChange(keys.widthBps(), (k, o, n, s) -> applyCurrent());
        systemConfigService.onChange(keys.reference(), (k, o, n, s) -> applyCurrent());
    }

    /// Applies the current collar values to one engine — e.g. an instrument's new engine.
    ///
    /// @param engine the engine
    public void apply(final ClobMatchingEngine engine) {
        engine.updateCollar(systemConfigService.get(keys.priceProtection()),
                systemConfigService.get(keys.widthBps()),
                systemConfigService.get(keys.reference()));
    }

    private void applyCurrent() {
        MarketOrderPriceProtection protection = systemConfigService.get(keys.priceProtection());
        int width = systemConfigService.get(keys.widthBps());
        CollarReference ref = systemConfigService.get(keys.reference());
        for (final InstrumentProcessor processor : processors.get()) {
            processor.matchingEngine.updateCollar(protection, width, ref);
        }
    }
}
