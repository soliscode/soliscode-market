package com.soliscode.market.session;

import java.util.List;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.ConfigKeyRegistrar;

/// Registers the runtime-adjustable rate-limit caps (T-0159) with the
/// global `ConfigKeyCatalog`. Wired as a `@Bean` in `market-app` (only
/// when `market.rate-limit.enabled=true`) so `market-session` stays
/// annotation-free per the constitution.
public final class RateLimitKeysRegistrar implements ConfigKeyRegistrar {

    private final RateLimitKeys keys;

    /// Creates a registrar exposing the given rate-limit keys.
    ///
    /// @param keysArg the boot-seeded rate-limit keys
    public RateLimitKeysRegistrar(final RateLimitKeys keysArg) {
        this.keys = keysArg;
    }

    @Override
    public List<ConfigKey<?>> keys() {
        return keys.all();
    }
}
