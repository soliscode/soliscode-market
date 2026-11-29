/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.security.CodeSource;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.plugin.PluginApiVersion;

/// The plugin API's compatibility rule (T-0413, ADR 051 §2): a venue whose plugin API is `M.n.p`
/// loads a plugin that declares `M.m.q` with `m ≤ n`, whatever `q`; anything else refuses
/// start-up.
///
/// Thread safety: stateless.
public final class PluginApiCompatibility {

    private PluginApiCompatibility() {
    }

    /// Checks a plugin's declared version against the venue's.
    ///
    /// @param formatId the plugin's format id
    /// @param pluginClass the plugin's class
    /// @param declared the version the plugin declares (its `pluginApiVersion()`)
    /// @throws IllegalStateException if the version is malformed or incompatible (start-up fails)
    public static void check(final String formatId, final Class<?> pluginClass, final @Nullable String declared) {
        check(formatId, pluginClass, declared, PluginApiVersion.CURRENT);
    }

    /// Checks a plugin's declared version against a given venue version.
    ///
    /// @param formatId the plugin's format id
    /// @param pluginClass the plugin's class
    /// @param declared the version the plugin declares
    /// @param venue the venue's plugin API version
    /// @throws IllegalStateException if the version is malformed or incompatible
    static void check(final String formatId, final Class<?> pluginClass, final @Nullable String declared,
            final String venue) {
        int @Nullable [] v = parse(venue);
        int @Nullable [] p = declared == null ? null : parse(declared);
        if (p == null || v == null || p[0] != v[0] || p[1] > v[1]) {
            throw new IllegalStateException("Plugin '" + formatId + "' (" + pluginClass.getName() + ", "
                    + jarOf(pluginClass) + ") declares plugin API version " + declared + ", which this venue's "
                    + venue + " does not load (the same major version and a minor version no newer is needed,"
                    + " ADR 051); start-up refused");
        }
    }

    /// Where a class was loaded from, for messages.
    ///
    /// @param type the class
    /// @return its code source's location, or "an unknown location"
    static String jarOf(final Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        return source == null || source.getLocation() == null ? "an unknown location"
                : source.getLocation().toString();
    }

    /// Parses `MAJOR.MINOR.PATCH`, each a non-negative decimal integer, into the major and minor
    /// numbers the rule compares. The patch number is checked to be digits but not read, so its size
    /// does not matter; a major or minor too large for an `int` is malformed.
    private static int @Nullable [] parse(final String version) {
        String[] parts = version.split("\\.", -1);
        if (parts.length != 3) {
            return null;
        }
        for (final String part : parts) {
            if (part.isEmpty() || !part.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return null;
            }
        }
        if (parts[0].length() > 9 || parts[1].length() > 9) {
            return null;
        }
        return new int[] {Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
    }
}
