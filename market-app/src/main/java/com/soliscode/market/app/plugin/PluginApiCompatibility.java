/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.plugin;

import java.security.CodeSource;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.plugin.PluginApiVersion;

/// The plugin API's rule (ADR 051 §2, T-0585): before the API's 1.0 a venue loads only a plugin
/// that declares exactly its own version. Any other, older, newer, `null` or not a version at all,
/// refuses start-up and is told to be rebuilt ([#rebuild]).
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
    /// @throws IllegalStateException if the version is not the venue's (start-up fails)
    public static void check(final String formatId, final Class<?> pluginClass, final @Nullable String declared) {
        check(formatId, pluginClass, declared, PluginApiVersion.CURRENT);
    }

    /// Checks a plugin's declared version against a given venue version.
    ///
    /// @param formatId the plugin's format id
    /// @param pluginClass the plugin's class
    /// @param declared the version the plugin declares
    /// @param venue the venue's plugin API version
    /// @throws IllegalStateException if the version is not the venue's
    static void check(final String formatId, final Class<?> pluginClass, final @Nullable String declared,
            final String venue) {
        if (!venue.equals(declared)) {
            throw rebuild("'" + formatId + "' (" + pluginClass.getName() + ", " + jarOf(pluginClass) + ")", venue,
                    "it declares plugin API version " + declared, null);
        }
    }

    /// The refusal of a plugin built for another plugin API version, or that does not link against this one.
    ///
    /// @param plugin the plugin's name, class and jar, or where it is declared
    /// @param venue the venue's plugin API version
    /// @param why what is wrong
    /// @param cause the error, or `null`
    /// @return the exception, which refuses start-up
    static IllegalStateException rebuild(final String plugin, final String venue, final String why,
            final @Nullable Throwable cause) {
        return new IllegalStateException("Start-up refused. Plugin " + plugin + " does not work with plugin API "
                + venue + ": " + why + ". Rebuild it for API " + venue + ".", cause);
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
}
