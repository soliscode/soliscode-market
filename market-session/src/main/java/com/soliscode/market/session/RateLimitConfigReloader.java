package com.soliscode.market.session;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.SystemConfigService;

/// Bridges runtime rate-limit config changes into the live
/// [RateLimitSettings] holder (Feature 039 runtime reconfig, T-0159).
///
/// On [#register], it subscribes a `ConfigChangeListener` for each of the
/// four [RateLimitKeys]. When an operator pushes a typed-config admin
/// command (`UPDATE_CONFIG_TYPED` / `RESET_CONFIG_TYPED`) through
/// `SystemConfigService`, the listener fires synchronously on the
/// command-draining thread (REST thread in Topology A, broadcast tailer
/// thread in Topology B/C) and copies the new effective value into the
/// settings holder. The setters bump the holder's generation, so every
/// already-connected session's bucket refills to the new capacity on its
/// next message — see [RateLimitSettings].
///
/// Listeners read the resolved value from `newValue`, so a RESET (which
/// fires with `ConfigKey.defaultValue()`, i.e. the boot value — see
/// [RateLimitKeys]) restores the booted caps without any special case.
public final class RateLimitConfigReloader {

    private final SystemConfigService systemConfigService;
    private final RateLimitKeys keys;
    private final RateLimitSettings settings;

    /// Creates a reloader binding the given keys to the given settings via
    /// the typed-config service.
    ///
    /// @param systemConfigServiceArg the typed-config service
    /// @param keysArg the rate-limit keys to watch
    /// @param settingsArg the live settings holder to update
    public RateLimitConfigReloader(final SystemConfigService systemConfigServiceArg,
                                   final RateLimitKeys keysArg,
                                   final RateLimitSettings settingsArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.keys = keysArg;
        this.settings = settingsArg;
    }

    /// Subscribes change listeners for every runtime-adjustable rate-limit
    /// key. Idempotent callers should invoke this exactly once at startup.
    public void register() {
        watchInt(keys.sessionCapacity(), settings::setSessionCapacity);
        watchInt(keys.sessionRefillPerSecond(), settings::setSessionRefillPerSecond);
        watchInt(keys.firmCapacity(), settings::setFirmCapacity);
        watchInt(keys.firmRefillPerSecond(), settings::setFirmRefillPerSecond);
        systemConfigService.onChange(keys.otrMaxRatio(),
                (k, oldValue, newValue, source) -> settings.setOtrMaxRatio(newValue));
        systemConfigService.onChange(keys.otrAction(),
                (k, oldValue, newValue, source) -> settings.setOtrAction(newValue));
        systemConfigService.onChange(keys.warningThresholdPct(),
                (k, oldValue, newValue, source) -> settings.setWarningThresholdPct(newValue));
    }

    private void watchInt(final ConfigKey<Integer> key, final DoubleSink sink) {
        systemConfigService.onChange(key, (k, oldValue, newValue, source) ->
                sink.accept(newValue != null ? newValue : key.defaultValue()));
    }

    @FunctionalInterface
    private interface DoubleSink {
        void accept(double value);
    }
}
