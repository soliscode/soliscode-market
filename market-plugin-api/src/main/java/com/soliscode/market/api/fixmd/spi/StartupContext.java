/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixmd.spi;

import java.util.Map;
import java.util.Optional;

/// Lifecycle dependency surface handed to [MdFixFormatPlugin#start(StartupContext)].
///
/// The context is valid only for the duration of the `start` call; plugins MUST NOT
/// retain a reference past method return. Per-plugin dependencies captured here (typically
/// the base-plugin reference and the merged dictionary) should be unpacked into final
/// fields on the plugin instance.
public interface StartupContext {

    /// Returns the base plugin this overlay extends, or `Optional.empty()` for a
    /// standalone plugin. Overlay plugins MUST capture this reference into a final
    /// field for per-event delegation; the platform guarantees that the base plugin
    /// has already had `start` called before the overlay's `start` is invoked.
    ///
    /// @return the base plugin reference, or empty for standalone plugins
    Optional<MdFixFormatPlugin> base();

    /// Returns the plugin-specific configuration map bound from
    /// `market.md-fix.plugins.<formatId>.config.*`. Keys and values are opaque to
    /// the platform — interpretation is entirely the plugin's responsibility.
    ///
    /// @return an immutable view of the plugin configuration; empty if no keys are
    ///         configured
    Map<String, String> pluginConfig();

    /// Returns a JDK-only view over the post-merge FIX dictionary effective for this
    /// plugin. Plugins that drive their encoder off the dictionary may construct a
    /// `QuickFIX/J DataDictionary` (or any other engine-specific representation) from
    /// [MergedFixDictionary#xmlBytes()] once during `start` — this is a one-time boot
    /// cost. The platform retains its own pre-parsed dictionary internally for
    /// QuickFIX/J session binding.
    ///
    /// @return the merged dictionary view
    MergedFixDictionary effectiveDictionary();
}
