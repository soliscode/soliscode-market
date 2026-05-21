package com.soliscode.market.marketdata.fixmd;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.MergedFixDictionary;
import com.soliscode.market.api.fixmd.spi.StartupContext;

/// Internal implementation of the [StartupContext] SPI, constructed once per plugin
/// at boot by [MdFixPluginRegistry] and discarded immediately after `start` returns.
///
/// Plugins MUST NOT retain a reference past `start` — there is no thread safety
/// guarantee on this implementation past the startup thread's window.
public final class StartupContextImpl implements StartupContext {

    private final @Nullable MdFixFormatPlugin basePlugin;
    private final Map<String, String> pluginConfigMap;
    private final MergedFixDictionary effectiveDict;

    public StartupContextImpl(
            final @Nullable MdFixFormatPlugin basePluginArg,
            final Map<String, String> pluginConfigMapArg,
            final MergedFixDictionary effectiveDictArg) {
        this.basePlugin = basePluginArg;
        this.pluginConfigMap = Map.copyOf(Objects.requireNonNull(pluginConfigMapArg, "pluginConfigMap"));
        this.effectiveDict = Objects.requireNonNull(effectiveDictArg, "effectiveDict");
    }

    @Override
    public Optional<MdFixFormatPlugin> base() {
        return Optional.ofNullable(basePlugin);
    }

    @Override
    public Map<String, String> pluginConfig() {
        return pluginConfigMap;
    }

    @Override
    public MergedFixDictionary effectiveDictionary() {
        return effectiveDict;
    }
}
