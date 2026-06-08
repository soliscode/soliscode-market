package com.soliscode.market.matching;

import java.util.List;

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
    private final List<ClobMatchingEngine> engines;

    /// Creates a reloader binding the collar keys to the given engines.
    ///
    /// @param systemConfigServiceArg the typed-config service
    /// @param keysArg the collar keys to watch
    /// @param enginesArg the matching engines to update (one per shard)
    public CollarConfigReloader(final SystemConfigService systemConfigServiceArg,
                                final CollarKeys keysArg,
                                final List<ClobMatchingEngine> enginesArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.keys = keysArg;
        this.engines = List.copyOf(enginesArg);
    }

    /// Subscribes change listeners for all three collar keys. Idempotent
    /// callers should invoke this exactly once at startup.
    public void register() {
        systemConfigService.onChange(keys.priceProtection(), (k, o, n, s) -> applyCurrent());
        systemConfigService.onChange(keys.widthBps(), (k, o, n, s) -> applyCurrent());
        systemConfigService.onChange(keys.reference(), (k, o, n, s) -> applyCurrent());
    }

    private void applyCurrent() {
        MarketOrderPriceProtection protection = systemConfigService.get(keys.priceProtection());
        int width = systemConfigService.get(keys.widthBps());
        CollarReference ref = systemConfigService.get(keys.reference());
        for (ClobMatchingEngine engine : engines) {
            engine.updateCollar(protection, width, ref);
        }
    }
}
