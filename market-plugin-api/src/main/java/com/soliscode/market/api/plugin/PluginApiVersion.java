/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.plugin;

/// The version of the plugin API (ADR 051 §2, T-0585): `0.1.n` until the API's 1.0, the
/// `market-plugin-api` artifact's own number, independent of the venue's. `n` goes up by one when,
/// and only when, the API changes: a signature, or what a type, method or value means.
///
/// A plugin declares the version it was built against by implementing `pluginApiVersion()` of its
/// plugin interface with `return PluginApiVersion.CURRENT;`. `CURRENT` is a compile-time constant,
/// so the compiler copies its value into the plugin's class file: the plugin answers the version
/// it was compiled against, not the venue's.
///
/// **The rule.** Before 1.0 a venue loads only a plugin that declares exactly its own version; one
/// that declares any other refuses start-up and is told to be rebuilt.
public final class PluginApiVersion {

    /// The version of the plugin API this artifact is, copied into a plugin when it is compiled.
    public static final String CURRENT = "0.1.0";

    private PluginApiVersion() {
    }
}
