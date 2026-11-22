/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.Consumer;

import com.soliscode.market.api.ConfigKey;
import com.soliscode.market.api.SystemConfigService;

/// Bridges runtime changes of the throttle's keys into the venue settings and the sessions'
/// overrides (Feature 027 Rule RL-19, Feature 039).
///
/// On [#register] it subscribes a listener for each [RateLimitKeys] key. A listener fires on the
/// command-draining thread (the REST thread in Topology A, the broadcast tailer in B and C) and
/// copies the new value into [RateLimitSettings] or the session's [SessionRateLimitOverride];
/// each setter bumps only its own concern's generation, so each session applies the change on
/// its next message. A RESET fires with the key's default, its boot value.
public final class RateLimitConfigReloader {

    private final SystemConfigService systemConfigService;
    private final RateLimitKeys keys;
    private final RateLimitSettings settings;
    private final Runnable capacityChanged;

    /// Creates a reloader.
    ///
    /// @param systemConfigServiceArg the typed-config service
    /// @param keysArg the rate-limit keys to watch
    /// @param settingsArg the venue settings to update
    /// @param capacityChangedArg run after a capacity changes (it logs a capacity below the
    ///        largest weight)
    public RateLimitConfigReloader(final SystemConfigService systemConfigServiceArg,
                                   final RateLimitKeys keysArg,
                                   final RateLimitSettings settingsArg,
                                   final Runnable capacityChangedArg) {
        this.systemConfigService = systemConfigServiceArg;
        this.keys = keysArg;
        this.settings = settingsArg;
        this.capacityChanged = capacityChangedArg;
    }

    /// Creates a reloader that does nothing after a capacity changes.
    ///
    /// @param systemConfigServiceArg the typed-config service
    /// @param keysArg the rate-limit keys to watch
    /// @param settingsArg the venue settings to update
    public RateLimitConfigReloader(final SystemConfigService systemConfigServiceArg,
                                   final RateLimitKeys keysArg,
                                   final RateLimitSettings settingsArg) {
        this(systemConfigServiceArg, keysArg, settingsArg, () -> { });
    }

    /// Subscribes the listeners. Called once at startup.
    public void register() {
        watch(keys.enabled(), settings::setEnabled);
        watch(keys.sessionCapacity(), v -> {
            settings.setSessionCapacity(v);
            capacityChanged.run();
        });
        watch(keys.sessionRefillPerSecond(), v -> settings.setSessionRefillPerSecond(v));
        watch(keys.action(), settings::setAction);
        watch(keys.queueMaxMessages(), settings::setQueueMaxMessages);
        watch(keys.queueMaxWaitMillis(), v -> settings.setQueueMaxWaitMillis(v));
        watch(keys.disconnectEnabled(), settings::setDisconnectEnabled);
        watch(keys.disconnectMaxThrottled(), settings::setDisconnectMaxThrottled);
        watch(keys.disconnectWindowSeconds(), settings::setDisconnectWindowSeconds);
        watch(keys.otrMaxRatio(), settings::setOtrMaxRatio);
        watch(keys.otrAction(), settings::setOtrAction);
        watch(keys.warningThresholdPct(), settings::setWarningThresholdPct);
        for (final RateLimitKeys.SessionKey sk : keys.sessionKeys()) {
            watch(sk.key(), text -> {
                sk.field().applyText(sk.override(), text);
                if (sk.field() == SessionOverrideField.CAPACITY) {
                    capacityChanged.run();
                }
            });
        }
    }

    private <T> void watch(final ConfigKey<T> key, final Consumer<T> sink) {
        systemConfigService.onChange(key, (k, oldValue, newValue, source) ->
                sink.accept(newValue != null ? newValue : key.defaultValue()));
    }
}
