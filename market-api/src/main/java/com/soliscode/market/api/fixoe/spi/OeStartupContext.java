/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

import java.util.Map;

/// Startup-time dependency surface handed to an order-entry plugin's
/// [OeFixFormatPlugin#start(OeStartupContext)] (F-040 / ADR-036). Not retained
/// past the `start(...)` return.
///
/// Carries the plugin-private configuration delivered opaquely under
/// `market.oe-fix.plugins.<formatId>.config.*` (Rule DEP-4) — the venue does not
/// interpret it.
public interface OeStartupContext {

    /// Returns the `formatId` of the plugin being started.
    ///
    /// @return the `formatId` of the plugin being started
    String formatId();

    /// Returns the plugin-private configuration map (opaque to the platform).
    ///
    /// @return the plugin-private configuration map (opaque to the platform);
    ///         never null, possibly empty
    Map<String, String> pluginConfig();
}
